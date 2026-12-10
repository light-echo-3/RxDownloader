package com.wuzhu.treedownloader

import com.wuzhu.treedownloader.utils.MD5Utils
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

        fun matches(file: File, expectedMd5: String?, checksum: FileChecksum?, job: Job): Boolean =
            try {
                verify(file, expectedMd5, checksum, job)
                true
            } catch (_: ChecksumMismatch) {
                false
            }

        fun verify(file: File, expectedMd5: String?, remote: FileChecksum?, job: Job): FileChecksum {
            if (!expectedMd5.isNullOrBlank() || remote is Md5 || remote == null) {
                val digest = MD5Utils.digest(file, job)
                val actual = digest.hex()
                if ((!expectedMd5.isNullOrBlank() && !expectedMd5.equals(actual, ignoreCase = true)) ||
                    (remote is Md5 && ByteString.decodeBase64(remote.base64)?.hex() != actual)) {
                    throw ChecksumMismatch("下载文件 MD5 校验失败")
                }
                return Md5(digest.base64())
            }
            val crc = (remote as Crc64).value ?: throw ChecksumMismatch("整文件 CRC64 无效或不一致")
            OssCrc64.verify(file, crc, job)
            return remote
        }
    }
}
