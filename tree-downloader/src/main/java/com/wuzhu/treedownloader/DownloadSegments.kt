package com.wuzhu.treedownloader

import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.io.UTFDataFormatException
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
        writeRecord(checkpoint) { out ->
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
            out.writeChecksum(checksum)
        }
    }

    companion object {
        private const val MAGIC = 0x52585332
        // Each entry costs 24 bytes on disk. Bound the plan for extremely small requested ranges.
        private const val MAX_PLAN_ENTRIES = 65536

        fun checkpoint(temp: File) = File(temp.path + ".ranges")

        fun discard(temp: File) {
            val file = checkpoint(temp)
            if (file.exists() && !file.delete()) throw IOException("无法移除旧区间断点")
        }

        fun open(temp: File, version: Representation, segmentSizeBytes: Long = DownloadConfig().segmentSizeBytes): DownloadSegments {
            val file = checkpoint(temp)
            val saved = file.openIfPresent()?.use { stream ->
                // File.length() also returns zero on a stat error. Confirm an ambiguous zero
                // through a descriptor before treating any committed ranges as invalid.
                val length = temp.length().takeIf { it > 0 }
                    ?: temp.openIfPresent()?.use { it.channel.size() }
                    ?: return@use null
                val input = DataInputStream(stream.buffered())
                try {
                    read(input, file, length, version)
                } catch (_: EOFException) {
                    null // A required field was truncated.
                } catch (_: InvalidRecord) {
                    null
                } catch (_: UTFDataFormatException) {
                    null
                }
            }
            if (saved != null) return saved
            discard(temp)
            RandomAccessFile(temp, "rw").use {
                it.setLength(0)
                it.fd.sync()
            }
            val count = minOf((version.size - 1) / segmentSizeBytes + 1, MAX_PLAN_ENTRIES.toLong()).toInt()
            var start = 0L
            val segments = List(count) { index ->
                val length = version.size / count + if (index < version.size % count) 1 else 0
                DownloadSegment(start, start + length, start).also { start = it.endExclusive }
            }
            return DownloadSegments(file, version, segments).also { it.save() }
        }

        private fun read(input: DataInputStream, file: File, length: Long, version: Representation): DownloadSegments? {
            if (input.readInt() != MAGIC || input.readUTF() != version.url ||
                input.readUTF() != version.etag || input.readLong() != version.size) return null
            val count = input.readInt()
            if (count !in 1..MAX_PLAN_ENTRIES || count > version.size) return null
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
            plan.checksum = input.readChecksum()
            return plan.takeIf { input.read() == -1 }
        }
    }
}
