package com.wuzhu.rx.downloader

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.Collections

internal data class DownloadSegment(val start: Long, val endExclusive: Long, var nextOffset: Long)

internal data class Representation(val url: String, val etag: String, val size: Long)

/** Only durable offsets are serialized. The data file may also contain uncommitted writes or holes. */
internal class DownloadSegments private constructor(
    private val checkpoint: File,
    val version: Representation,
    val segments: List<DownloadSegment>,
) {
    var checksum: FileChecksum? = null
        private set

    @Synchronized
    fun remember(value: FileChecksum?) {
        val merged = FileChecksum.merge(checksum, value)
        if (merged == checksum) return
        checksum = merged
        save()
    }

    val downloaded: Long get() = segments.sumOf { it.nextOffset - it.start }

    fun snapshot() = SegmentProgress.Ranges(Collections.unmodifiableList(segments.map {
        SegmentSnapshot(it.start, it.endExclusive, it.nextOffset)
    }))

    /** Each writer syncs its own descriptor before entering this serialized checkpoint update. */
    @Synchronized
    fun commit(segment: DownloadSegment, offset: Long, progress: (Long, Long, SegmentProgress) -> Unit) {
        val previous = segment.nextOffset
        segment.nextOffset = offset
        try {
            save()
        } catch (e: IOException) {
            segment.nextOffset = previous
            throw e
        }
        progress(downloaded, version.size, snapshot())
    }

    private fun save() {
        val staging = File(checkpoint.path + ".new")
        staging.outputStream().use { file ->
            val out = DataOutputStream(file.buffered())
            out.writeInt(MAGIC)
            out.writeUTF(version.url)
            out.writeUTF(version.etag)
            out.writeLong(version.size)
            out.writeInt(segments.size)
            for (segment in segments) {
                out.writeLong(segment.start)
                out.writeLong(segment.endExclusive)
                out.writeLong(segment.nextOffset)
            }
            when (val digest = checksum) {
                null -> Unit
                is FileChecksum.Md5 -> {
                    out.writeByte(2)
                    out.writeUTF(digest.base64)
                }
                is FileChecksum.Crc64 -> if (digest.value == null) {
                    out.writeByte(3)
                } else {
                    out.writeByte(1)
                    out.writeLong(digest.value.toLong())
                }
            }
            out.flush()
            file.fd.sync()
        }
        if (!staging.renameTo(checkpoint)) throw IOException("无法替换区间断点文件")
    }

    companion object {
        private const val MAGIC = 0x52585331
        const val MAX_REQUESTS_PER_FILE = 3
        private const val SEGMENT_BYTES = 256L * 1024

        fun checkpoint(temp: File) = File(temp.path + ".ranges")

        fun discard(temp: File) {
            val file = checkpoint(temp)
            if (file.exists() && !file.delete()) throw IOException("无法移除旧区间断点")
        }

        fun open(temp: File, version: Representation): DownloadSegments {
            val file = checkpoint(temp)
            if (file.isFile && temp.isFile) {
                val saved = try {
                    DataInputStream(file.inputStream().buffered()).use { read(it, file, temp, version) }
                } catch (_: IOException) {
                    null
                }
                if (saved != null) return saved
            }
            discard(temp)
            RandomAccessFile(temp, "rw").use {
                it.setLength(0)
                it.fd.sync()
            }
            val count = minOf((version.size - 1) / SEGMENT_BYTES + 1, MAX_REQUESTS_PER_FILE.toLong()).toInt()
            var start = 0L
            val segments = List(count) { index ->
                val length = version.size / count + if (index < version.size % count) 1 else 0
                DownloadSegment(start, start + length, start).also { start = it.endExclusive }
            }
            return DownloadSegments(file, version, segments).also { it.save() }
        }

        private fun read(input: DataInputStream, file: File, temp: File, version: Representation): DownloadSegments? {
            if (input.readInt() != MAGIC || input.readUTF() != version.url ||
                input.readUTF() != version.etag || input.readLong() != version.size) return null
            val count = input.readInt()
            if (count !in 1..MAX_REQUESTS_PER_FILE) return null
            val length = temp.length()
            if (length > version.size) return null
            var expected = 0L
            val ranges = List(count) {
                val range = DownloadSegment(input.readLong(), input.readLong(), input.readLong())
                if (range.start != expected || range.endExclusive <= expected || range.endExclusive > version.size ||
                    range.nextOffset !in expected..range.endExclusive ||
                    (range.nextOffset > expected && range.nextOffset > length)) return null
                expected = range.endExclusive
                range
            }
            if (expected != version.size) return null
            val plan = DownloadSegments(file, version, ranges)
            when (input.read()) {
                -1 -> return plan // Existing checkpoints may contain just the ranges.
                1 -> plan.checksum = FileChecksum.Crc64(input.readLong().toULong())
                2 -> plan.checksum = FileChecksum.Md5(input.readUTF())
                3 -> plan.checksum = FileChecksum.Crc64(null)
                else -> return null
            }
            return plan.takeIf { input.read() == -1 }
        }
    }
}
