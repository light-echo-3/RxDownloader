package com.wuzhu.rx.downloader

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.io.EOFException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** One transfer attempt. All HTTP calls, including discovery and fallback, acquire a root permit. */
internal class RangeTransfer(
    private val client: OkHttpClient,
    url: String,
    headers: Map<String, String>,
    private val permits: Semaphore,
    private val temp: File,
    private val onRunning: () -> Unit,
    private val progress: (Long, Long?, SegmentProgress) -> Unit,
) {
    private val base = Request.Builder().url(url).apply {
        headers.forEach { (name, value) -> header(name, value) }
        removeHeader("Range")
        removeHeader("If-Range")
        header("Accept-Encoding", "identity")
    }.build()

    private class UnsafeRange : IOException()
    private sealed interface Probe {
        data class Version(val value: Representation, val checksum: FileChecksum?) : Probe
        data class Full(val checksum: FileChecksum?) : Probe
        object Fallback : Probe
    }

    suspend fun download(): FileChecksum? {
        val probe = try {
            request(base.newBuilder().header("Range", "bytes=0-0").build()) { job, response ->
                ensureDirectory()
                when (response.code()) {
                    200 -> Probe.Full(writeFull(job, response))
                    400, 416, 501 -> Probe.Fallback
                    206 -> probe(response)
                    else -> throw IOException("HTTP ${response.code()}")
                }
            }
        } catch (_: UnsafeRange) {
            Probe.Fallback
        }
        when (probe) {
            is Probe.Full -> return probe.checksum
            is Probe.Version -> {
                try {
                    return downloadRanges(probe)
                } catch (_: UnsafeRange) {
                    // coroutineScope has cancelled and joined all writers before reusing the file.
                }
            }
            Probe.Fallback -> Unit
        }
        return request(base) { job, response ->
            if (response.code() != 200) throw IOException("完整下载返回 HTTP ${response.code()}")
            writeFull(job, response)
        }
    }

    private fun probe(response: Response): Probe {
        val range = PROBE_RANGE.matchEntire(response.header("Content-Range").orEmpty()) ?: throw UnsafeRange()
        val size = range.groupValues[1].toLongOrNull() ?: throw UnsafeRange()
        val etag = response.header("ETag").orEmpty()
        if (size <= 0 || !STRONG_ETAG.matches(etag) || !identity(response)) throw UnsafeRange()
        val body = response.body() ?: throw UnsafeRange()
        val input = body.byteStream()
        if (body.contentLength() != -1L && body.contentLength() != 1L) throw UnsafeRange()
        if (input.read() < 0) throw EOFException("探测响应提前结束")
        if (input.read() != -1) throw UnsafeRange()
        val version = Representation(response.request().url().toString(), etag, size)
        return Probe.Version(version, FileChecksum.from(response, wholeBody = size == 1L))
    }

    private suspend fun downloadRanges(probe: Probe.Version): FileChecksum? {
        val version = probe.value
        val plan = withContext(Dispatchers.IO) {
            DownloadSegments.open(temp, version).also { it.remember(probe.checksum) }
        }
        progress(plan.downloaded, version.size, plan.snapshot())
        coroutineScope {
            for (segment in plan.segments) {
                if (segment.nextOffset < segment.endExclusive) launch { downloadSegment(plan, segment) }
            }
        }
        if (plan.downloaded != version.size || temp.inputStream().use { it.channel.size() } != version.size) {
            throw IOException("已下载区间与临时文件长度不一致")
        }
        return plan.checksum
    }

    private suspend fun downloadSegment(plan: DownloadSegments, segment: DownloadSegment) {
        val version = plan.version
        val offset = segment.nextOffset
        val end = segment.endExclusive - 1
        val part = base.newBuilder()
            .header("Range", "bytes=$offset-$end")
            .header("If-Range", version.etag)
            .build()
        request(part) { job, response ->
            when (response.code()) {
                206 -> Unit
                200, 400, 412, 416, 501 -> throw UnsafeRange()
                else -> throw IOException("HTTP ${response.code()}")
            }
            val body = response.body() ?: throw UnsafeRange()
            val expected = "bytes $offset-$end/${version.size}"
            if (response.request().url().toString() != version.url || response.header("ETag") != version.etag ||
                !expected.equals(response.header("Content-Range"), ignoreCase = true) || !identity(response) ||
                (body.contentLength() >= 0 && body.contentLength() != segment.endExclusive - offset)) throw UnsafeRange()

            plan.remember(FileChecksum.from(response, wholeBody = offset == 0L && segment.endExclusive == version.size))
            RandomAccessFile(temp, "rw").use { file ->
                file.seek(offset)
                val input = body.byteStream()
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var position = offset
                var committed = offset
                var lastSync = System.nanoTime()
                while (position < segment.endExclusive) {
                    job.ensureActive()
                    val remaining = minOf(buffer.size.toLong(), segment.endExclusive - position).toInt()
                    val count = input.read(buffer, 0, remaining)
                    if (count < 0) throw EOFException("分块响应提前结束")
                    file.write(buffer, 0, count)
                    position += count
                    val now = System.nanoTime()
                    if (position < segment.endExclusive &&
                        (position - committed >= CHECKPOINT_BYTES || now - lastSync >= CHECKPOINT_NANOS)) {
                        file.fd.sync()
                        plan.commit(segment, position, progress)
                        committed = position
                        lastSync = now
                    }
                }
                if (input.read() != -1) throw UnsafeRange()
                job.ensureActive()
                file.fd.sync()
                plan.commit(segment, position, progress)
            }
        }
    }

    private fun writeFull(job: Job, response: Response): FileChecksum? {
        if (!identity(response) || response.header("Content-Range") != null) throw IOException("无效的完整文件响应")
        val body = response.body() ?: throw IOException("响应体为空")
        val total = body.contentLength().takeIf { it >= 0 }
        RandomAccessFile(temp, "rw").use { file ->
            job.ensureActive()
            DownloadSegments.discard(temp)
            file.setLength(0)
            progress(0, total, SegmentProgress.Sequential)
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            val input = body.byteStream()
            var written = 0L
            var reported = 0L
            var lastReport = System.nanoTime()
            try {
                while (true) {
                    job.ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (total != null && count > total - written) throw IOException("完整响应超过声明长度")
                    file.write(buffer, 0, count)
                    written += count
                    val now = System.nanoTime()
                    if (reported == 0L || written - reported >= PROGRESS_BYTES || now - lastReport >= PROGRESS_NANOS) {
                        progress(written, total, SegmentProgress.Sequential)
                        reported = written
                        lastReport = now
                    }
                }
                if (total != null && written != total) throw EOFException("完整响应提前结束")
                file.fd.sync()
            } finally {
                if (written != reported) progress(written, total, SegmentProgress.Sequential)
            }
        }
        return FileChecksum.from(response, wholeBody = true)
    }

    private fun ensureDirectory() {
        temp.parentFile?.let {
            if (!it.isDirectory && !it.mkdirs() && !it.isDirectory) throw IOException("无法创建目录 $it")
        }
    }

    private suspend fun <T> request(req: Request, consume: (Job, Response) -> T): T = permits.withPermit {
        withContext(Dispatchers.IO) {
            val job = coroutineContext.job
            job.ensureActive()
            onRunning()
            suspendCancellableCoroutine { continuation ->
                val call = client.newCall(req)
                continuation.invokeOnCancellation { call.cancel() }
                try {
                    val value = call.execute().use { response ->
                        try {
                            job.ensureActive()
                            consume(job, response)
                        } catch (e: Exception) {
                            call.cancel()
                            throw e
                        }
                    }
                    continuation.resume(value)
                } catch (e: Exception) {
                    continuation.resumeWithException(e)
                }
            }
        }
    }

    private fun identity(response: Response) = response.header("Content-Encoding", "identity").equals("identity", true)

    companion object {
        private const val PROGRESS_BYTES = 256 * 1024
        private const val PROGRESS_NANOS = 100_000_000L
        private const val CHECKPOINT_BYTES = 1024 * 1024
        private const val CHECKPOINT_NANOS = 500_000_000L
        private val PROBE_RANGE = Regex("""bytes 0-0/(\d+)""", RegexOption.IGNORE_CASE)
        private val STRONG_ETAG = Regex(""""[!#-~\u0080-\u00ff]*"""")
    }
}
