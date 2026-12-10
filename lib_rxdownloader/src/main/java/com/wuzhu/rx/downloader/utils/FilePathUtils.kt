package com.wuzhu.rx.downloader.utils

import okio.ByteString
import java.io.File

object FilePathUtils {
    internal const val WORK_DIR = ".rxdownloader"

    /** One destination has one record, including when a later caller supplies a different MD5. */
    @Suppress("UNUSED_PARAMETER")
    @JvmStatic
    fun getTempFileName(localFileName: String, md5: String?): String {
        val target = File(localFileName).canonicalFile
        val directory = File(target.parentFile, WORK_DIR)
        val key = ByteString.encodeUtf8(target.name + '\u0000').sha256().hex()
        return File(directory, key).path
    }
}
