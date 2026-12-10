package com.wuzhu.treedownloader.utils

import okio.ByteString
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.logging.Logger

object MD5Utils {
    private val logger = Logger.getLogger("TreeDownloader")

    @JvmOverloads
    fun calculateMD5(file: File, job: Job? = null): String = digest(file, job).hex()

    internal fun digest(file: File, job: Job?): ByteString {
        val digest = MessageDigest.getInstance("MD5")
        var computeNanos = 0L
        FileInputStream(file).use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                job?.ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                val start = System.nanoTime()
                digest.update(buffer, 0, read)
                computeNanos += System.nanoTime() - start
            }
        }
        val start = System.nanoTime()
        val md5sum = digest.digest()
        computeNanos += System.nanoTime() - start
        val actual = ByteString.of(*md5sum)
        val millis = String.format(Locale.US, "%.3f", computeNanos / 1_000_000.0)
        logger.info("MD5 file=${file.name} bytes=${file.length()} actual=${actual.hex()} md5ComputeMs=$millis")
        return actual
    }
}
