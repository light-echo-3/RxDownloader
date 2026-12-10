package com.wuzhu.rx.downloader.utils

object FilePathUtils {
    private const val NO_MD5 = "nomd5"

    @JvmStatic
    fun getTempFileName(localFileName: String, md5: String?): String {
        val md5L = if (md5.isNullOrBlank()) {
            NO_MD5
        } else {
            md5
        }
        return "$localFileName.tmp.$md5L"
    }
}
