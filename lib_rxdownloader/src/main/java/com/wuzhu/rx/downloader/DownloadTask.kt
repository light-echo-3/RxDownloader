package com.wuzhu.rx.downloader

import androidx.annotation.Keep
import com.wuzhu.rx.downloader.exceptions.DownloadException
import com.wuzhu.rx.downloader.utils.FilePathUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

@Keep
class DownloadTask internal constructor(
    val downloadUrl: String,
    val localFileName: String,
    val md5: String?,
    private val tree: DownloadTree,
    parent: DownloadGroup?,
) : INode {
    constructor(downloadUrl: String, localFileName: String, md5: String? = null) :
        this(downloadUrl, localFileName, md5, DownloadTree(DownloadSegments.MAX_REQUESTS_PER_FILE), null)

    init {
        require(downloadUrl.isNotBlank() && localFileName.isNotBlank())
    }

    companion object {
        private val pendingStates = setOf(NodeState.Idle, NodeState.Queued, NodeState.Running)
        private val defaultClient by lazy {
            OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).build()
        }
    }

    @Volatile
    override var parent = parent
        private set
    override val children: List<INode> = emptyList()
    private val temp = File(FilePathUtils.getTempFileName(localFileName, md5))
    private val current = MutableStateFlow(NodeSnapshot(NodeState.Idle, 0, null))
    override val snapshot = current.asStateFlow()
    private val currentSegments = MutableStateFlow<SegmentProgress>(SegmentProgress.Pending)
    val segmentProgress = currentSegments.asStateFlow()

    private val fileLock = Mutex()
    private var active: Job? = null
    private var pendingRuns = 0
    private val destination = File(localFileName).canonicalFile
    private var isDestroyed = false
    private val headers = mutableMapOf<String, String>()
    private val business = DownloadTaskBusiness()
    var client: OkHttpClient? = null
        get() = field ?: defaultClient

    init {
        synchronized(tree) {
            require(tree.destinations.add(destination)) { "树中已有任务写入 $localFileName" }
        }
    }

    fun addHeader(key: String, value: String) = synchronized(tree) { headers[key] = value }
    fun addHeaders(headers: Map<String, String>) = synchronized(tree) { this.headers.putAll(headers) }

    fun isTempFileExists() = temp.exists()

    /** 同一任务运行期间重复调用会返回同一个 Job。下载错误通过 snapshot 报告。 */
    @JvmOverloads
    fun start(scope: CoroutineScope = tree.scope): Job = synchronized(tree) {
        check(!isDestroyed) { "任务已销毁" }
        val previous = active
        if (previous != null && !previous.isCompleted && !previous.isCancelled && getState() in pendingStates) {
            return previous
        }
        val requestHeaders = headers.toMap()
        val httpClient = client!!
        // 在调用线程按入队顺序申请许可，再把网络和文件操作派发到 IO。
        val job = scope.launch(Dispatchers.Unconfined, start = CoroutineStart.LAZY) {
            // 暂停后立即重启时，等上一次关闭文件再打开同一临时文件。
            fileLock.withLock {
                val run = coroutineContext.job
                try {
                    transfer(run, httpClient, requestHeaders)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    synchronized(tree) {
                        run.ensureActive()
                        setState(NodeState.Failed(e))
                    }
                }
            }
        }
        active = job
        pendingRuns++
        job.invokeOnCompletion { cause ->
            synchronized(tree) {
                pendingRuns--
                if (isDestroyed && pendingRuns == 0) tree.destinations.remove(destination)
                if (active === job) {
                    active = null
                    if (cause is CancellationException && getState() != NodeState.Completed && getState() !is NodeState.Failed) {
                        setState(NodeState.Paused)
                    }
                }
            }
        }
        if (!job.isCancelled) {
            currentSegments.value = SegmentProgress.Pending
            setState(NodeState.Queued)
        }
        job.start()
        job
    }

    /** 在调用方的作用域中等待下载，结束状态可从 snapshot.value 读取。 */
    suspend fun download() = coroutineScope { start(this).join() }

    fun stop() = synchronized(tree) {
        active?.cancel()
        if (getState() in pendingStates) setState(NodeState.Paused)
    }

    fun destroy() = synchronized(tree) {
        if (isDestroyed) return@synchronized
        isDestroyed = true
        stop()
        if (pendingRuns == 0) tree.destinations.remove(destination)
        val group = parent
        parent = null
        if (group == null) tree.scope.cancel() else group.detach(this)
    }

    private suspend fun transfer(run: Job, httpClient: OkHttpClient, requestHeaders: Map<String, String>) {
        val target = File(localFileName)
        if (business.checkFileNameTooLong(target.path)) throw DownloadException("本地路径超过 200 个字符")
        val cached = md5 != null && withContext(Dispatchers.IO) { business.checkExistedLocalFile(target.path, md5) }
        if (!cached) {
            val transfer = RangeTransfer(
                httpClient, downloadUrl, requestHeaders, tree.permits, temp,
                hasExpectedMd5 = !md5.isNullOrBlank(),
                onRunning = {
                    synchronized(tree) {
                        run.ensureActive()
                        if (getState() == NodeState.Queued) {
                            currentSegments.value = SegmentProgress.Probing
                            setState(NodeState.Running)
                        }
                    }
                },
                progress = { bytes, total, segments ->
                    synchronized(tree) {
                        run.ensureActive()
                        currentSegments.value = segments
                        publish(NodeSnapshot(NodeState.Running, bytes, total))
                    }
                },
            )
            try {
                val checksums = transfer.download()
                withContext(Dispatchers.IO) {
                    if (!md5.isNullOrBlank() || checksums.contentMd5 != null) {
                        if (!business.checkMd5AfterDownloadComplete(temp, md5, checksums.contentMd5)) {
                            throw ChecksumMismatch("下载文件 MD5 校验失败")
                        }
                    } else {
                        checksums.crc64?.let { OssCrc64.verify(temp, it, run) }
                    }
                }
            } catch (error: ChecksumMismatch) {
                DownloadSegments.discard(temp)
                temp.delete()
                synchronized(tree) {
                    run.ensureActive()
                    currentSegments.value = SegmentProgress.Pending
                    publish(NodeSnapshot(NodeState.Running, 0, null))
                }
                throw error
            }
        }
        synchronized(tree) {
            run.ensureActive()
            if (!cached && !temp.renameTo(target)) throw DownloadException("临时文件重命名失败")
            DownloadSegments.checkpoint(temp).delete()
            if (cached) currentSegments.value = SegmentProgress.Cached
            val size = target.length()
            publish(NodeSnapshot(NodeState.Completed, size, size))
        }
    }

    private fun publish(value: NodeSnapshot) {
        current.value = value
        parent?.refresh()
    }

    private fun setState(state: NodeState) {
        publish(current.value.copy(state = state))
    }
}
