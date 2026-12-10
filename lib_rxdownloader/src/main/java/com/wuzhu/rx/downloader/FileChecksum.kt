package com.wuzhu.rx.downloader

import com.wuzhu.rx.downloader.utils.MD5Utils
import kotlinx.coroutines.Job
import okhttp3.Response
import okio.ByteString
import java.io.File
import java.io.IOException

internal class ChecksumMismatch(message: String) : IOException(message)

/** A checksum of the complete representation. Partial-body Content-MD5 never enters the plan. */
internal sealed class FileChecksum {
    data class Md5(val base64: String) : FileChecksum()
    // An invalid/conflicting CRC remains unusable unless superseded by a whole-file MD5.
    data class Crc64(val value: ULong?) : FileChecksum()

    companion object {
        fun from(response: Response, wholeBody: Boolean): FileChecksum? {
            if (wholeBody) {
                response.header("Content-MD5")?.takeIf { it.isNotBlank() }?.let { return Md5(it) }
            }
            return response.header(OssCrc64.HEADER)?.let { header ->
                Crc64(header.takeIf { it.all { c -> c in '0'..'9' } }?.toULongOrNull())
            }
        }

        fun merge(current: FileChecksum?, incoming: FileChecksum?): FileChecksum? = when {
            incoming == null || current == incoming -> current
            current == null -> incoming
            current is Md5 && incoming is Md5 -> throw ChecksumMismatch("同一版本的整文件 MD5 不一致")
            current is Md5 -> current
            incoming is Md5 -> incoming
            else -> Crc64(null)
        }

        fun verify(file: File, expectedMd5: String?, remote: FileChecksum?, job: Job) {
            if (!expectedMd5.isNullOrBlank() || remote is Md5) {
                val actual = MD5Utils.calculateMD5(file, job)
                if ((!expectedMd5.isNullOrBlank() && !expectedMd5.equals(actual, ignoreCase = true)) ||
                    (remote is Md5 && ByteString.decodeBase64(remote.base64)?.hex() != actual)) {
                    throw ChecksumMismatch("下载文件 MD5 校验失败")
                }
            } else if (remote is Crc64) {
                val crc = remote.value ?: throw ChecksumMismatch("整文件 CRC64 无效或不一致")
                OssCrc64.verify(file, crc, job)
            }
        }
    }
}
