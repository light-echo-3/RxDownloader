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
import java.net.ProtocolException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal data class FileChecksums(val contentMd5: String? = null, val crc64: ULong? = null)

/** One transfer attempt. All HTTP calls, including discovery and fallback, acquire a root permit. */
internal class RangeTransfer(
    private val client: OkHttpClient,
    url: String,
    headers: Map<String, String>,
    private val permits: Semaphore,
    private val temp: File,
    private val hasExpectedMd5: Boolean,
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
        data class Version(val value: Representation, val crc64: ULong?) : Probe
        data class Full(val checksums: FileChecksums) : Probe
        object Fallback : Probe
    }

    suspend fun download(): FileChecksums {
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
            is Probe.Full -> return probe.checksums
            is Probe.Version -> {
                try {
                    return downloadRanges(probe)
                } catch (_: UnsafeRange) {
                    // coroutineScope has cancelled and joined all writers before reusing the file.
                }
            }
            Probe.Fallback -> Unit
        }
        withContext(Dispatchers.IO) { DownloadSegments.discard(temp) }
        progress(0, null, SegmentProgress.Sequential)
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
        if (body.contentLength() !in -1L..1L || input.read() < 0 || input.read() != -1) {
            throw UnsafeRange()
        }
        return Probe.Version(Representation(response.request().url().toString(), etag, size), crc64For(response))
    }

    private suspend fun downloadRanges(probe: Probe.Version): FileChecksums {
        val version = probe.value
        val plan = withContext(Dispatchers.IO) {
            DownloadSegments.open(temp, version).also { it.rememberCrc64(probe.crc64) }
        }
        progress(plan.downloaded, version.size, plan.snapshot())
        coroutineScope {
            for (segment in plan.segments) {
                if (segment.nextOffset < segment.endExclusive) launch { downloadSegment(plan, segment) }
            }
        }
        if (plan.downloaded != version.size || temp.length() != version.size) throw UnsafeRange()
        return FileChecksums(crc64 = plan.crc64)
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

            plan.rememberCrc64(crc64For(response))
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
                    if (count < 0) throw UnsafeRange()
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

    private fun writeFull(job: Job, response: Response): FileChecksums {
        if (!identity(response) || response.header("Content-Range") != null) throw IOException("无效的完整文件响应")
        val body = response.body() ?: throw IOException("响应体为空")
        val total = body.contentLength().takeIf { it >= 0 }
        DownloadSegments.discard(temp)
        RandomAccessFile(temp, "rw").use { file ->
            file.setLength(0)
            progress(0, total, SegmentProgress.Sequential)
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            val input = body.byteStream()
            var written = 0L
            while (true) {
                job.ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                if (total != null && count > total - written) throw IOException("完整响应超过声明长度")
                file.write(buffer, 0, count)
                written += count
                progress(written, total, SegmentProgress.Sequential)
            }
            if (total != null && written != total) throw IOException("完整响应长度不匹配")
            file.fd.sync()
        }
        val contentMd5 = response.header("Content-MD5")?.takeIf { it.isNotBlank() }
        return FileChecksums(contentMd5, if (contentMd5 == null) crc64For(response) else null)
    }

    private fun crc64For(response: Response): ULong? =
        if (hasExpectedMd5) null else OssCrc64.parse(response.header(OssCrc64.HEADER))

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
                            if (response.code() == 206 && e is ProtocolException) throw UnsafeRange()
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
        private const val CHECKPOINT_BYTES = 1024 * 1024
        private const val CHECKPOINT_NANOS = 500_000_000L
        private val PROBE_RANGE = Regex("""bytes 0-0/(\d+)""", RegexOption.IGNORE_CASE)
        private val STRONG_ETAG = Regex(""""[!#-~\u0080-\u00ff]*"""")
    }
}
