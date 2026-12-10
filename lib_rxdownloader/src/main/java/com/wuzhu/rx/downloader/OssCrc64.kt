package com.wuzhu.rx.downloader

import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.logging.Logger

internal class ChecksumMismatch(message: String) : IOException(message)

internal object OssCrc64 {
    const val HEADER = "x-oss-hash-crc64ecma"

    // OSS uses CRC-64/XZ: reflected ECMA polynomial, initial and final XOR all ones.
    private val table = LongArray(256) { index ->
        var value = index.toLong()
        repeat(8) {
            value = if (value and 1L == 0L) value ushr 1 else (value ushr 1) xor 0xC96C5795D7870F42uL.toLong()
        }
        value
    }
    private val logger = Logger.getLogger("RxDownloader")

    fun parse(header: String?): ULong? {
        if (header == null) return null
        if (header.isNotEmpty() && header.all { it in '0'..'9' }) {
            header.toULongOrNull()?.let { return it }
        }
        throw ChecksumMismatch("无效的 $HEADER")
    }

    fun verify(file: File, expected: ULong, job: Job) {
        val buffer = ByteArray(64 * 1024)
        var crc = -1L
        var computeNanos = 0L
        file.inputStream().use { input ->
            while (true) {
                job.ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                val start = System.nanoTime()
                for (i in 0 until count) {
                    val index = (crc.toInt() xor buffer[i].toInt()) and 0xff
                    crc = (crc ushr 8) xor table[index]
                }
                computeNanos += System.nanoTime() - start
            }
        }
        val actual = crc.inv().toULong()
        val millis = String.format(Locale.US, "%.3f", computeNanos / 1_000_000.0)
        logger.info("CRC64 file=${file.name} bytes=${file.length()} expected=$expected actual=$actual crc64ComputeMs=$millis")
        if (actual != expected) throw ChecksumMismatch("下载文件 CRC64 校验失败，期望 $expected，实际 $actual")
    }
}
