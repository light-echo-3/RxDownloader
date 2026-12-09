package com.wuzhu.rx.downloader

import androidx.annotation.Keep
import com.wuzhu.rx.downloader.exceptions.DownloadException
import com.wuzhu.rx.downloader.utils.FilePathUtils
import com.wuzhu.rx.downloader.utils.MD5Utils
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
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

@Keep
class DownloadTask internal constructor(
    val downloadUrl: String,
    val localFileName: String,
    val md5: String?,
    private val tree: DownloadTree,
    parent: DownloadGroup?,
) : INode {
    constructor(downloadUrl: String, localFileName: String, md5: String? = null) :
        this(downloadUrl, localFileName, md5, DownloadTree(1), null)

    init {
        require(downloadUrl.isNotBlank() && localFileName.isNotBlank())
    }

    companion object {
        private val pendingStates = setOf(NodeState.Idle, NodeState.Queued, NodeState.Running)
        private val defaultClient by lazy {
            OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).build()
        }
        private val contentRange = Regex("""bytes (\d+)-(\d+)/(\d+|\*)""", RegexOption.IGNORE_CASE)
    }

    @Volatile
    override var parent = parent
        private set
    override val children: List<INode> = emptyList()
    private val temp = File(FilePathUtils.getTempFileName(localFileName, md5))
    private val current = MutableStateFlow(NodeSnapshot(NodeState.Idle, temp.length(), null))
    override val snapshot = current.asStateFlow()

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
        val url = downloadUrl
        val target = File(localFileName)
        val checksum = md5
        val requestHeaders = headers.toMap()
        val httpClient = client!!
        // 在调用线程按入队顺序申请许可，再把网络和文件操作派发到 IO。
        val job = scope.launch(Dispatchers.Unconfined, start = CoroutineStart.LAZY) {
            // 暂停后立即重启时，等上一次关闭文件再打开同一临时文件。
            fileLock.withLock {
                tree.permits.withPermit {
                    withContext(Dispatchers.IO) {
                        val current = coroutineContext.job
                        try {
                            synchronized(tree) {
                                current.ensureActive()
                                updateFromDisk(NodeState.Running)
                            }
                            transfer(current, url, target, checksum, requestHeaders, httpClient)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            synchronized(tree) {
                                current.ensureActive()
                                updateFromDisk(NodeState.Failed(e))
                            }
                        }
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
                        updateFromDisk(NodeState.Paused)
                    }
                }
            }
        }
        if (!job.isCancelled) updateFromDisk(NodeState.Queued)
        job.start()
        job
    }

    /** 在调用方的作用域中等待下载，结束状态可从 snapshot.value 读取。 */
    suspend fun download() = coroutineScope { start(this).join() }

    fun stop() = synchronized(tree) {
        active?.cancel()
        if (getState() in pendingStates) updateFromDisk(NodeState.Paused)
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

    private fun publish(value: NodeSnapshot) {
        current.value = value
        parent?.refresh()
    }

    private fun updateFromDisk(state: NodeState) {
        val bytes = temp.length()
        val total = current.value.totalBytes?.takeIf { bytes <= it && temp.exists() }
        publish(NodeSnapshot(state, bytes, total))
    }

    private fun finish(job: Job, target: File, temp: File? = null) = synchronized(tree) {
        job.ensureActive()
        if (temp != null && !temp.renameTo(target)) throw DownloadException("临时文件重命名失败")
        val size = target.length()
        publish(NodeSnapshot(NodeState.Completed, size, size))
    }

    private suspend fun transfer(
        job: Job, url: String, target: File, checksum: String?,
        requestHeaders: Map<String, String>, httpClient: OkHttpClient,
    ) {
        if (business.checkFileNameTooLong(target.path)) throw DownloadException("本地路径超过 200 个字符")
        if (checksum != null) {
            if (business.checkExistedLocalFile(target.path, checksum)) return finish(job, target)
            if (business.checkTempFileIsDownloadComplete(temp, checksum)) return finish(job, target, temp)
        }

        val offset = temp.length()
        val request = Request.Builder().url(url).apply {
            requestHeaders.forEach { (name, value) -> addHeader(name, value) }
            header("Range", "bytes=$offset-")
        }.build()
        val call = httpClient.newCall(request)
        // 在 IO 协程中读写。取消钩子在阻塞的 execute/read 返回之前就能关闭 socket。
        val contentMd5 = suspendCancellableCoroutine<String?> { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            try {
                val header = call.execute().use { response ->
                    job.ensureActive()
                    if (!response.isSuccessful) {
                        if (response.code() == 416) temp.delete()
                        throw DownloadException("HTTP ${response.code()}")
                    }
                    val body = response.body() ?: throw DownloadException("响应体为空")
                    val start = if (response.code() == 206) offset else 0L
                    val length = expectedLength(response, offset, body.contentLength())
                    writeBody(job, body, temp, start, length)
                    MD5Utils.getContentMD5Header(response.headers())
                }
                continuation.resume(header)
            } catch (e: Exception) {
                continuation.resumeWithException(e)
            }
        }
        job.ensureActive()
        if (!business.checkMd5AfterDownloadComplete(temp, checksum, contentMd5)) {
            temp.delete()
            throw DownloadException("下载文件 MD5 校验失败")
        }
        finish(job, target, temp)
    }

    private fun expectedLength(response: Response, offset: Long, bodyLength: Long): Long {
        if (response.code() != 206) return bodyLength
        val range = contentRange.matchEntire(response.header("Content-Range").orEmpty())
            ?: throw DownloadException("无效的 Content-Range")
        val (first, last, size) = range.destructured
        val end = last.toLong()
        if (first.toLong() != offset || end < offset ||
            (size != "*" && size.toLong() - 1 != end) ||
            (bodyLength >= 0 && bodyLength != end - offset + 1)) {
            throw DownloadException("续传范围与请求不匹配")
        }
        return end + 1
    }

    private fun writeBody(job: Job, body: ResponseBody, temp: File, start: Long, length: Long) {
        temp.parentFile?.let {
            if (!it.isDirectory && !it.mkdirs() && !it.isDirectory) throw DownloadException("无法创建目录 $it")
        }
        val total = length.takeIf { it >= 0 }
        RandomAccessFile(temp, "rw").use { file ->
            synchronized(tree) {
                job.ensureActive()
                file.setLength(start)
                publish(NodeSnapshot(NodeState.Running, start, total))
            }
            file.seek(start)
            val input = body.byteStream()
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var written = start
            var lastUpdate = 0L
            while (true) {
                job.ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                if (total != null && count > total - written) throw DownloadException("响应超过文件总长度")
                file.write(buffer, 0, count)
                written += count
                val now = System.nanoTime()
                if (lastUpdate == 0L || now - lastUpdate >= 16_000_000L) {
                    synchronized(tree) {
                        job.ensureActive()
                        publish(NodeSnapshot(NodeState.Running, written, total))
                    }
                    lastUpdate = now
                }
            }
            if (length >= 0 && written != length) throw DownloadException("下载长度与响应不匹配")
        }
    }
}
