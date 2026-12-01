package com.wuzhu.rx.downloader

import androidx.annotation.Keep
import com.wuzhu.rx.downloader.exceptions.DownloadException
import com.wuzhu.rx.downloader.model.State
import com.wuzhu.rx.downloader.model.TaskProgressModel
import com.wuzhu.rx.downloader.model.TaskStateModel
import com.wuzhu.rx.downloader.utils.FilePathUtils
import com.wuzhu.rx.downloader.utils.MD5Utils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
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
    private val lock: Any,
    private val permits: Semaphore,
    private val owner: CoroutineScope,
    private val onChange: () -> Unit,
) {
    constructor() : this(Any(), Semaphore(1), CoroutineScope(SupervisorJob() + Dispatchers.IO), {})

    companion object {
        private val pendingStates = setOf(State.PREPARE, State.START, State.DOWNLOADING)
        private val defaultClient by lazy {
            OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).build()
        }
        private val contentRange = Regex("""bytes (\d+)-(\d+)/(\d+|\*)""", RegexOption.IGNORE_CASE)
    }

    private val progress = MutableStateFlow(TaskProgressModel(this))
    private val state = MutableStateFlow(TaskStateModel(this))
    val progressFlow = progress.asStateFlow()
    val stateFlow = state.asStateFlow()

    private val fileLock = Mutex()
    private var active: Job? = null
    internal var isDestroyed = false
        private set
    private val headers = mutableMapOf<String, String>()
    private val business = DownloadTaskBusiness()
    lateinit var downloadUrl: String
    lateinit var localFileName: String
    var weight: Float = 1f
    var md5: String? = null
    var client: OkHttpClient? = null
        get() = field ?: defaultClient

    fun create(downloadUrl: String, localFileName: String, weight: Float = 1f) {
        if (downloadUrl.isBlank()) throw DownloadException("下载 URL 为空")
        if (localFileName.isBlank()) throw DownloadException("本地文件路径为空")
        if (!weight.isFinite() || weight <= 0) throw DownloadException("任务权重必须是正数")
        synchronized(lock) {
            check(active?.isCompleted != false && !isDestroyed)
            this.downloadUrl = downloadUrl
            this.localFileName = localFileName
            this.weight = weight
            reset(true)
        }
    }

    fun getProgress() = progress.value.progress
    fun getState(): @State Int = state.value.state

    fun addHeader(key: String, value: String) = synchronized(lock) { headers[key] = value }
    fun addHeaders(headers: Map<String, String>) = synchronized(lock) { this.headers.putAll(headers) }

    fun isTempFileExists() = File(FilePathUtils.getTempFileName(localFileName, md5)).exists()

    fun reset(isResetProgress: Boolean) = synchronized(lock) {
        if (isResetProgress) progress.value = TaskProgressModel(this)
        setState(State.PREPARE)
    }

    /** 同一任务运行期间重复调用会返回同一个 Job。下载错误通过 stateFlow 报告。 */
    @JvmOverloads
    fun start(scope: CoroutineScope = owner): Job = synchronized(lock) {
        check(!isDestroyed) { "任务已销毁" }
        val previous = active
        if (previous != null && previous.isActive && getState() in pendingStates) {
            return previous
        }
        val url = downloadUrl
        val target = File(localFileName)
        val checksum = md5
        val requestHeaders = headers.toMap()
        val httpClient = client!!
        reset(!isTempFileExists())
        // 在调用线程按入队顺序申请许可，再把网络和文件操作派发到 IO。
        val job = scope.launch(Dispatchers.Unconfined, start = CoroutineStart.LAZY) {
            // 暂停后立即重启时，等上一次关闭文件再打开同一临时文件。
            fileLock.withLock {
                permits.withPermit {
                    withContext(Dispatchers.IO) {
                        val current = coroutineContext.job
                        try {
                            synchronized(lock) {
                                current.ensureActive()
                                setState(State.START)
                            }
                            transfer(current, url, target, checksum, requestHeaders, httpClient)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            synchronized(lock) {
                                current.ensureActive()
                                setState(State.ERROR, e)
                            }
                        }
                    }
                }
            }
        }
        active = job
        job.invokeOnCompletion { cause ->
            synchronized(lock) {
                if (active === job) {
                    active = null
                    if (cause is CancellationException && getState() in pendingStates) setState(State.STOPPED)
                }
            }
        }
        job.start()
        job
    }

    /** 在调用方的作用域中等待下载，结束状态可从 stateFlow.value 读取。 */
    suspend fun download() = coroutineScope { start(this).join() }

    @Deprecated("在协程中使用 download()", ReplaceWith("download()"))
    fun startSync() = runBlocking { download() }

    fun stop() = synchronized(lock) {
        active?.cancel()
        if (getState() in pendingStates) setState(State.STOPPED)
    }

    fun destroy() = synchronized(lock) {
        isDestroyed = true
        stop()
    }

    private fun setState(value: Int, error: Throwable? = null) {
        state.value = TaskStateModel(this, value, error)
        onChange()
    }

    private fun finish(job: Job, target: File, temp: File? = null) = synchronized(lock) {
        job.ensureActive()
        if (temp != null && !temp.renameTo(target)) throw DownloadException("临时文件重命名失败")
        progress.value = TaskProgressModel(this, 100f)
        setState(State.SUCCESS)
    }

    private suspend fun transfer(
        job: Job, url: String, target: File, checksum: String?,
        requestHeaders: Map<String, String>, httpClient: OkHttpClient,
    ) {
        if (business.checkFileNameTooLong(target.path)) throw DownloadException("本地路径超过 200 个字符")
        val temp = File(FilePathUtils.getTempFileName(target.path, checksum))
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
        synchronized(lock) {
            job.ensureActive()
            if (start == 0L) progress.value = TaskProgressModel(this)
            setState(State.DOWNLOADING)
        }
        RandomAccessFile(temp, "rw").use { file ->
            file.setLength(start)
            file.seek(start)
            val input = body.byteStream()
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var written = start
            var lastUpdate = 0L
            while (true) {
                job.ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                file.write(buffer, 0, count)
                written += count
                val now = System.nanoTime()
                if (length > 0 && (lastUpdate == 0L || now - lastUpdate >= 16_000_000L)) {
                    synchronized(lock) {
                        job.ensureActive()
                        val percent = (100.0 * written / length).toFloat().coerceAtMost(100f)
                        progress.value = TaskProgressModel(this, percent)
                        onChange()
                    }
                    lastUpdate = now
                }
            }
            if (length >= 0 && written != length) throw DownloadException("下载长度与响应不匹配")
        }
    }
}
