package com.wuzhu.rx.downloader

import com.wuzhu.rx.downloader.utils.FilePathUtils
import java.io.File
import java.io.IOException

/** A transfer and external cleanup take the same process-wide reservation, including sidecars. */
internal class DownloadFiles(path: String, md5: String?) {
    val target = File(path).canonicalFile
    val temp = File(FilePathUtils.getTempFileName(target.path, md5)).canonicalFile
    private val checkpoint = DownloadSegments.checkpoint(temp).canonicalFile
    private val staging = File(checkpoint.path + ".new").canonicalFile
    private val paths = setOf(target, temp, checkpoint, staging)

    fun acquire(): Boolean = synchronized(inUse) {
        if (paths.any { it in inUse }) return false
        inUse.addAll(paths)
    }

    fun release() = synchronized(inUse) { inUse.removeAll(paths) }

    fun deletePartial(): Boolean {
        DownloadSegments.discard(temp)
        if (staging.exists() && !staging.delete()) throw IOException("无法删除断点暂存文件")
        return temp.delete()
    }

    private companion object {
        val inUse = mutableSetOf<File>()
    }
}
