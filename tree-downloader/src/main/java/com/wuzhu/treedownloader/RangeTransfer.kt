package com.wuzhu.treedownloader

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.io.EOFException

internal data class RemoteFile(val url: String, val etag: String?, val size: Long?, val checksum: FileChecksum?) {
    fun confirmedChecksum(saved: PublishedFile?): FileChecksum? {
        if (saved == null || url != saved.url || (size != null && size != saved.size)) return null
        if (etag != null && saved.etag != null && etag != saved.etag) return null
        if (checksum == saved.checksum) return checksum
        if (etag == null || etag != saved.etag) return null
        // With the same strong validator, use the whole-file MD5 when the two responses
        // supply different algorithms. Conflicting values for one algorithm require a fresh transfer.
        return when {
            checksum == null -> saved.checksum
            checksum is FileChecksum.Md5 && saved.checksum is FileChecksum.Crc64 -> checksum
            saved.checksum is FileChecksum.Md5 && checksum is FileChecksum.Crc64 -> saved.checksum
            else -> null
        }
    }
}

/** One transfer attempt. All HTTP calls, including discovery and fallback, acquire a root permit. */
internal class RangeTransfer(
    private val client: OkHttpClient,
    url: String,
    headers: Map<String, String>,
    private val tree: DownloadTree,
    private val temp: File,
    private val onRunning: () -> Unit,
    private val progress: (Long, Long?, SegmentProgress) -> Unit,
) {
    private val base = Request.Builder().url(url).apply {
        headers.forEach { (name, value) -> header(name, value) }
        removeHeader("Range")
        removeHeader("If-Range")
        header("Accept-Encoding", "identity")
        addHeader("Cache-Control", "no-cache")
    }.build()

    private class UnsafeRange : IOException()
    private sealed interface Probe {
        data class Version(val value: Representation, val checksum: FileChecksum?) : Probe
        data class Full(val file: RemoteFile) : Probe
        data class Cached(val checksum: FileChecksum) : Probe
        object Fallback : Probe
    }

    /** null means that both the current representation and the published local file were verified. */
    suspend fun download(target: File? = null): RemoteFile? {
        var probe = inspect(target)
        if (probe is Probe.Cached) {
            val checksum = probe.checksum
            val matches = withContext(Dispatchers.IO) {
                FileChecksum.matches(checkNotNull(target), null, checksum, coroutineContext.job)
            }
            if (matches) return null
            probe = inspect(null)
        }
        if (probe is Probe.Full) return probe.file
        if (probe is Probe.Version) {
            try {
                return downloadRanges(probe)
            } catch (_: UnsafeRange) {
                // All sibling writers have stopped before the full response can reuse the file.
            }
        }
        return request(base) { job, response ->
            if (response.code() != 200) throw IOException("完整下载返回 HTTP ${response.code()}")
            writeFull(job, response)
        }
    }

    private suspend fun inspect(target: File?): Probe = withRequestPermit { job ->
        ensureDirectory()
        val saved = if (target != null && target.isFile) {
            PublishedFile.read(temp)?.takeIf { it.size == target.length() }
        } else null
        val direct = tree.config.segmentSizeBytes == Long.MAX_VALUE &&
            !temp.exists() && !DownloadSegments.checkpoint(temp).exists()
        val req = base.newBuilder().header("Range", if (direct) "bytes=0-" else "bytes=0-0").apply {
            if (saved?.etag != null) header("If-None-Match", saved.etag)
        }.build()
        client.newCall(req).executeCancellable { response ->
            when (response.code()) {
                200 -> {
                    val meta = metadata(response, response.body()?.contentLength()?.takeIf { it >= 0 }, true)
                    if (!identity(response) || response.header("Content-Range") != null) throw IOException("无效的完整文件响应")
                    meta.confirmedChecksum(saved)?.let(Probe::Cached) ?: Probe.Full(writeFull(job, response))
                }
                304 -> {
                    val meta = metadata(response, null, false)
                    if (meta.etag != null && meta.etag == saved?.etag) {
                        meta.confirmedChecksum(saved)?.let(Probe::Cached) ?: Probe.Fallback
                    } else Probe.Fallback
                }
                206 -> try {
                    if (direct) receiveFirstRange(job, response) else probe(response, saved)
                } catch (_: UnsafeRange) {
                    Probe.Fallback
                }
                400, 412, 416, 501 -> Probe.Fallback
                else -> throw IOException("HTTP ${response.code()}")
            }
        }
    }

    private fun metadata(response: Response, size: Long?, wholeBody: Boolean) = RemoteFile(
        response.request().url().toString(), response.header("ETag")?.takeIf(STRONG_ETAG::matches),
        size, FileChecksum.from(response, wholeBody),
    )

    private suspend fun receiveFirstRange(job: Job, response: Response): Probe.Full {
        val match = WHOLE_RANGE.matchEntire(response.header("Content-Range").orEmpty()) ?: throw UnsafeRange()
        val size = match.groupValues[2].toLongOrNull() ?: throw UnsafeRange()
        if (size <= 0 || match.groupValues[1].toLongOrNull() != size - 1) throw UnsafeRange()
        val meta = metadata(response, size, true)
        val version = Representation(meta.url, meta.etag ?: throw UnsafeRange(), size)
        val body = rangeBody(response, version, 0, size)
        val plan = DownloadSegments.open(temp, version, checksum = meta.checksum)
        progress(0, size, plan.snapshot())
        writeRange(job, body, plan, plan.segments.single())
        return Probe.Full(completedRanges(plan))
    }

    private fun probe(response: Response, saved: PublishedFile?): Probe {
        val range = PROBE_RANGE.matchEntire(response.header("Content-Range").orEmpty()) ?: throw UnsafeRange()
        val size = range.groupValues[1].toLongOrNull() ?: throw UnsafeRange()
        if (size <= 0 || !identity(response)) throw UnsafeRange()
        val body = response.body() ?: throw UnsafeRange()
        val input = body.byteStream()
        if (body.contentLength() != -1L && body.contentLength() != 1L) throw UnsafeRange()
        if (input.read() < 0) throw EOFException("探测响应提前结束")
        if (input.read() != -1) throw UnsafeRange()
        val meta = metadata(response, size, size == 1L)
        meta.confirmedChecksum(saved)?.let { return Probe.Cached(it) }
        val version = Representation(meta.url, meta.etag ?: throw UnsafeRange(), size)
        return Probe.Version(version, meta.checksum)
    }

    private suspend fun downloadRanges(probe: Probe.Version): RemoteFile {
        val version = probe.value
        val plan = withContext(Dispatchers.IO) {
            DownloadSegments.open(temp, version, tree.config.segmentSizeBytes, probe.checksum)
        }
        progress(plan.downloaded, version.size, plan.snapshot())
        coroutineScope {
            val pending = plan.segments.filter { it.nextOffset < it.endExclusive }
            val work = pending.iterator()
            repeat(minOf(pending.size, tree.config.maxConcurrentRequests)) {
                launch {
                    while (true) {
                        val segment = synchronized(work) { if (work.hasNext()) work.next() else null } ?: break
                        downloadSegment(plan, segment)
                    }
                }
            }
        }
        return completedRanges(plan)
    }

    private fun completedRanges(plan: DownloadSegments): RemoteFile {
        val version = plan.version
        if (plan.downloaded != version.size || temp.inputStream().use { it.channel.size() } != version.size) {
            throw IOException("已下载区间与临时文件长度不一致")
        }
        return RemoteFile(version.url, version.etag, version.size, plan.checksum)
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
            val body = rangeBody(response, version, offset, segment.endExclusive)
            plan.remember(FileChecksum.from(response, wholeBody = offset == 0L && segment.endExclusive == version.size))
            writeRange(job, body, plan, segment)
        }
    }

    private fun rangeBody(response: Response, version: Representation, start: Long, endExclusive: Long): ResponseBody {
        val body = response.body() ?: throw UnsafeRange()
        val expected = "bytes $start-${endExclusive - 1}/${version.size}"
        if (response.request().url().toString() != version.url || response.header("ETag") != version.etag ||
            !expected.equals(response.header("Content-Range"), ignoreCase = true) || !identity(response) ||
            (body.contentLength() >= 0 && body.contentLength() != endExclusive - start)) throw UnsafeRange()
        return body
    }

    private suspend fun writeRange(job: Job, body: ResponseBody, plan: DownloadSegments, segment: DownloadSegment) {
        val input = body.byteStream()
        val buffer = ByteArray(tree.rateLimiter?.bufferSize ?: DEFAULT_BUFFER_SIZE)
        var position = segment.nextOffset
        RandomAccessFile(temp, "rw").use { file ->
            file.seek(position)
            while (position < segment.endExclusive) {
                job.ensureActive()
                val count = input.read(buffer, 0, minOf(buffer.size.toLong(), segment.endExclusive - position).toInt())
                if (count < 0) throw EOFException("分块响应提前结束")
                tree.rateLimiter?.acquire(count)
                file.write(buffer, 0, count)
                position += count
                if (position == segment.endExclusive) {
                    if (input.read() != -1) throw UnsafeRange()
                    job.ensureActive()
                }
                plan.checkpointWritten(segment, position, file.fd, progress)
            }
        }
    }

    private suspend fun writeFull(job: Job, response: Response): RemoteFile {
        if (!identity(response) || response.header("Content-Range") != null) throw IOException("无效的完整文件响应")
        val body = response.body() ?: throw IOException("响应体为空")
        val total = body.contentLength().takeIf { it >= 0 }
        var written = 0L
        RandomAccessFile(temp, "rw").use { file ->
            job.ensureActive()
            DownloadSegments.discard(temp)
            file.setLength(0)
            progress(0, total, SegmentProgress.Sequential)
            val buffer = ByteArray(tree.rateLimiter?.bufferSize ?: DEFAULT_BUFFER_SIZE)
            val input = body.byteStream()
            var reported = 0L
            var lastReport = System.nanoTime()
            try {
                while (true) {
                    job.ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (total != null && count > total - written) throw IOException("完整响应超过声明长度")
                    tree.rateLimiter?.acquire(count)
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
        return metadata(response, written, true)
    }

    private fun ensureDirectory() {
        temp.parentFile?.let {
            if (!it.isDirectory && !it.mkdirs() && !it.isDirectory) throw IOException("无法创建目录 $it")
        }
    }

    private suspend fun <T> request(req: Request, consume: suspend (Job, Response) -> T): T =
        withRequestPermit { job -> client.newCall(req).executeCancellable { consume(job, it) } }

    private suspend fun <T> withRequestPermit(block: suspend (Job) -> T): T = tree.permits.withPermit {
        withContext(Dispatchers.IO) {
            val job = coroutineContext.job
            job.ensureActive()
            onRunning()
            block(job)
        }
    }

    private fun identity(response: Response) = response.header("Content-Encoding", "identity").equals("identity", true)

    companion object {
        private const val PROGRESS_BYTES = 256 * 1024
        private const val PROGRESS_NANOS = 100_000_000L
        private val WHOLE_RANGE = Regex("""bytes 0-(\d+)/(\d+)""", RegexOption.IGNORE_CASE)
        private val PROBE_RANGE = Regex("""bytes 0-0/(\d+)""", RegexOption.IGNORE_CASE)
        private val STRONG_ETAG = Regex(""""[!#-~\u0080-\u00ff]*"""")
    }
}
