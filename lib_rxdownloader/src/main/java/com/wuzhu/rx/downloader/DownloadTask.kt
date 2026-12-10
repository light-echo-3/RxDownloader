package com.wuzhu.rx.downloader

import androidx.annotation.Keep
import com.wuzhu.rx.downloader.utils.MD5Utils
import com.wuzhu.rx.downloader.exceptions.DownloadException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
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
        private val activeStates = setOf(NodeState.Queued, NodeState.Running)
        private val defaultClient by lazy {
            OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).build()
        }
    }

    @Volatile
    override var parent = parent
        private set
    override val children: List<INode> = emptyList()
    private val files = DownloadFiles(localFileName, md5)
    private val temp = files.temp
    private val current = MutableStateFlow(NodeSnapshot(NodeState.Idle, 0, null))
    override val snapshot = current.asStateFlow()
    private val currentSegments = MutableStateFlow<SegmentProgress>(SegmentProgress.Pending)
    val segmentProgress = currentSegments.asStateFlow()

    private val fileLock = Mutex()
    private var publishedChecksum: FileChecksum? = null
    private var publishedSize: Long? = null
    private var lastRun: Job? = null
    private var pendingRuns = 0
    private val destination = files.target
    private var isDestroyed = false
    private val headers = mutableMapOf<String, String>()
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

    /** 返回任务持有的 Job。正在执行时复用 Job；已完成任务在 IO 线程复验本地文件。 */
    fun start(): Job = synchronized(tree) {
        check(!isDestroyed) { "任务已销毁" }
        val previous = lastRun
        val state = getState()
        if (previous != null && state in activeStates && !previous.isCancelled) return previous
        val requestHeaders = headers.toMap()
        val httpClient = client!!
        // 在调用线程按入队顺序申请许可，再把网络和文件操作派发到 IO。
        val job = tree.scope.launch(Dispatchers.Unconfined, start = CoroutineStart.LAZY) {
            // 暂停后立即重启时，等上一次关闭文件再打开同一临时文件。
            fileLock.withLock {
                val run = coroutineContext.job
                try {
                    check(files.acquire()) { "目标文件正在使用：$localFileName" }
                    try {
                        transfer(run, httpClient, requestHeaders)
                    } finally {
                        files.release()
                    }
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
        lastRun = job
        pendingRuns++
        job.invokeOnCompletion { cause ->
            synchronized(tree) {
                pendingRuns--
                if (isDestroyed && pendingRuns == 0) tree.destinations.remove(destination)
                if (lastRun === job && cause is CancellationException && getState() in activeStates) {
                    setState(NodeState.Paused)
                }
            }
        }
        if (!job.isCancelled) {
            currentSegments.value = SegmentProgress.Pending
            if (state == NodeState.Completed) publish(NodeSnapshot(NodeState.Queued, 0, null))
            else setState(NodeState.Queued)
        }
        job.start()
        job
    }

    /** 启动或加入同一次下载。取消等待者只结束等待，暂停传输使用 stop()。 */
    suspend fun download() {
        currentCoroutineContext().ensureActive()
        start().join()
    }

    fun stop(): Unit = synchronized(tree) {
        if (getState() !in activeStates) return
        val running = lastRun
        setState(NodeState.Paused)
        running?.cancel()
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
        val target = files.target
        var checksum = publishedChecksum
        val cached = (!md5.isNullOrBlank() || checksum != null) && withContext(Dispatchers.IO) {
            if (!target.isFile || (publishedSize != null && target.length() != publishedSize)) return@withContext false
            try {
                FileChecksum.verify(target, md5, checksum, run)
                true
            } catch (_: ChecksumMismatch) {
                false
            }
        }
        if (!cached) {
            val transfer = RangeTransfer(
                httpClient, downloadUrl, requestHeaders, tree.permits, temp,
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
                        if (lastRun === run) {
                            currentSegments.value = segments
                            val state = if (run.isActive) NodeState.Running else NodeState.Paused
                            publish(NodeSnapshot(state, bytes, total))
                        }
                    }
                },
            )
            try {
                checksum = transfer.download()
                withContext(Dispatchers.IO) {
                    if (md5.isNullOrBlank() && checksum == null) {
                        // No server digest: remember the content we actually publish for later cache checks.
                        checksum = FileChecksum.Md5(MD5Utils.digest(temp, run).base64())
                    } else {
                        FileChecksum.verify(temp, md5, checksum, run)
                    }
                }
            } catch (error: ChecksumMismatch) {
                files.deletePartial()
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
            publishedChecksum = checksum
            val size = target.length()
            publishedSize = size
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
