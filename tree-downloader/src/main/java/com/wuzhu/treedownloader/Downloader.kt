package com.wuzhu.treedownloader

import android.util.Log
import androidx.annotation.Keep
import com.wuzhu.treedownloader.exceptions.DownloadException
import okhttp3.OkHttpClient
import java.util.concurrent.ConcurrentHashMap

/**
 * @author hardy on 2021/3/10.
 */
@Keep
object Downloader {
    private const val TAG = "----Downloader"
    private val downloadGroups = ConcurrentHashMap<String, DownloadGroup>()
    var client: OkHttpClient? = null

    @JvmStatic
    fun init(client: OkHttpClient?) {
        Log.d(TAG, "init: ")
        this.client = client
    }

    /**
     * 最大并发下载数量
     *
     * @param limit
     * @return
     */
    @JvmOverloads
    @JvmStatic
    @Synchronized
    fun createDownloadGroup(key: String, limit: Int = 5): DownloadGroup {
        if (downloadGroups.containsKey(key)) {
            throw DownloadException("key重复：：以key=$key 创建的任务已经存在")
        }
        val downloadGroup = DownloadGroup(key, limit, client)
        downloadGroups[key] = downloadGroup
        return downloadGroup
    }

    @JvmStatic
    fun findDownloadGroup(key: String): DownloadGroup? {
        return downloadGroups[key]
    }

    @JvmOverloads
    @JvmStatic
    @Synchronized
    fun findOrCreateDownloadGroup(key: String, limit: Int = 5): DownloadGroup {
        return downloadGroups[key] ?: createDownloadGroup(key, limit)
    }

    @Suppress("unused")
    @JvmStatic
    fun isExistDownloadGroup(key: String): Boolean {
        return downloadGroups.containsKey(key)
    }

    @Suppress("unused")
    @JvmStatic
    fun getDownloadGroups() = downloadGroups.toMap()

    @JvmOverloads
    @JvmStatic
    @Synchronized
    fun startDownloadGroup(key: String, limit: Int = 5): DownloadGroup {
        val downloadGroup = findOrCreateDownloadGroup(key, limit)
        downloadGroup.start()
        return downloadGroup
    }

    @JvmStatic
    @Synchronized
    fun stopDownloadGroup(key: String) {
        findDownloadGroup(key)?.stop()
    }


    @JvmStatic
    @Synchronized
    fun destroyAllGroup() {
        downloadGroups.values.toList().forEach { it.destroy() }
    }

    @JvmStatic
    @Synchronized
    fun destroyGroup(key: String) {
        findDownloadGroup(key)?.destroy()
    }

    internal fun unregister(group: DownloadGroup) {
        downloadGroups.remove(group.key, group)
    }

    @JvmStatic
    fun deleteTempFile(localFile: String, downloadingMd5: String?): Boolean {
        val files = DownloadFiles(localFile, downloadingMd5)
        if (!files.reserve()) return false
        return try {
            files.checkWorkPaths()
            files.deletePartial()
        } finally {
            files.release()
        }
    }
}
