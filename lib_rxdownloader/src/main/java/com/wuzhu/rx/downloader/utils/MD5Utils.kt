package com.wuzhu.rx.downloader.utils

import android.os.Build
import android.util.Base64
import okhttp3.Headers
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException
import java.util.Locale
import java.util.logging.Logger

object MD5Utils {
    private val logger = Logger.getLogger("RxDownloader")

    fun calculateMD5(file: File): String? {
        try {
            val digest = MessageDigest.getInstance("MD5")
            var computeNanos = 0L
            FileInputStream(file).use { input ->
                val buffer = ByteArray(8192)
                while (true) {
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
            val hexChars = CharArray(md5sum.size * 2)
            for (i in md5sum.indices) {
                val v = md5sum[i].toInt() and 0xFF
                hexChars[i * 2] = "0123456789abcdef"[v ushr 4]
                hexChars[i * 2 + 1] = "0123456789abcdef"[v and 0x0F]
            }
            val actual = String(hexChars)
            val millis = String.format(Locale.US, "%.3f", computeNanos / 1_000_000.0)
            logger.info("MD5 file=${file.name} bytes=${file.length()} actual=$actual md5ComputeMs=$millis")
            return actual
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return null
    }

    fun getContentMD5Header(headers: Headers): String? {
        return headers.get("content-md5")
    }

    fun transContentMD5HeaderToHex(contentMd5: String?): String? {
        if (!contentMd5.isNullOrBlank() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.FROYO) {
            val byteArray = Base64.decode(contentMd5, Base64.DEFAULT)
            return byteArray.joinToString("") {
                "%02x".format(it)
            }
        }
        return null
    }

    /**
     * http response header Content-MD5 的计算方式
     * Consume the stream and return its Base-64 encoded MD5 checksum.
     * [link](https://docs.developer.amazonservices.com/zh_CN/dev_guide/DG_MD5.html)
     */
    fun computeContentMD5Header(inputStream: InputStream?): String? {
        // Consume the stream to compute the MD5 as a side effect.
        val s: DigestInputStream
        return try {
            s = DigestInputStream(inputStream, MessageDigest.getInstance("MD5"))
            // drain the buffer, as the digest is computed as a side-effect
            val buffer = ByteArray(8192)
            while (s.read(buffer) > 0);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.FROYO) {
                Base64.encodeToString(s.messageDigest.digest(), Base64.DEFAULT)
            } else {
                null
            }
        } catch (e: NoSuchAlgorithmException) {
            null
        } catch (e: IOException) {
            null
        }
    }

}