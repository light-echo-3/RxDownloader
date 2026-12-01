package com.wuzhu.rx.downloader

import androidx.annotation.Keep
import com.wuzhu.rx.downloader.model.GroupProgressModel
import com.wuzhu.rx.downloader.model.GroupStateModel
import com.wuzhu.rx.downloader.model.State
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Semaphore
import okhttp3.OkHttpClient
import java.io.File

@Keep
class DownloadGroup(limit: Int) {
    lateinit var key: String
    var client: OkHttpClient? = null
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val permits = Semaphore(limit)
    private val tasks = linkedMapOf<String, DownloadTask>()
    private val headers = mutableMapOf<String, String>()
    private var started = false
    private var destroyed = false

    private val progress = MutableStateFlow(GroupProgressModel(this))
    private val state = MutableStateFlow(GroupStateModel(this))
    val progressFlow = progress.asStateFlow()
    val stateFlow = state.asStateFlow()

    fun create(key: String, client: OkHttpClient? = null) {
        this.key = key
        this.client = client
    }

    fun start() = synchronized(lock) {
        check(!destroyed) { "下载组已销毁" }
        if (!started) {
            started = true
            tasks.values.forEach { schedule(it) }
            refresh()
        }
    }

    fun stop() = synchronized(lock) {
        started = false
        tasks.values.forEach { it.stop() }
    }

    fun destroy() = synchronized(lock) {
        started = false
        destroyed = true
        tasks.values.forEach { it.destroy() }
        tasks.clear()
        scope.cancel()
        progress.value = GroupProgressModel(this)
        state.value = GroupStateModel(this, State.STOPPED)
    }

    @JvmOverloads
    fun addTask(
        downloadUrl: String, localFileName: String, weight: Float = 1f, md5: String? = null,
    ): DownloadTask = synchronized(lock) {
        check(!destroyed) { "下载组已销毁" }
        val task = tasks.getOrPut(downloadUrl) {
            DownloadTask(lock, permits, scope, ::refresh).also {
                it.create(downloadUrl, localFileName, weight)
                it.client = client
                it.addHeaders(headers)
            }
        }
        task.md5 = md5
        if (started) schedule(task)
        refresh()
        task
    }

    private fun schedule(task: DownloadTask) {
        if (task.isDestroyed) return
        if (task.getState() == State.SUCCESS && File(task.localFileName).exists()) return
        task.start()
    }

    // 任务和分组共用同一把锁，确保加权进度和状态来自同一次更新。
    private fun refresh() {
        if (destroyed || tasks.isEmpty()) return
        val members = tasks.values
        val weight = members.sumOf { it.weight.toDouble() }
        val percent = members.sumOf { it.getProgress() * it.weight.toDouble() } / weight
        progress.value = GroupProgressModel(this, percent.toFloat())
        val groupState = when {
            members.any { it.getState() == State.DOWNLOADING } -> State.DOWNLOADING
            members.any { it.getState() == State.START } -> State.START
            members.any { it.getState() == State.PREPARE } -> if (started) State.START else State.PREPARE
            else -> members.maxOf { it.getState() }
        }
        val error = if (groupState == State.ERROR) {
            members.first { it.getState() == State.ERROR }.stateFlow.value.exception
        } else null
        state.value = GroupStateModel(this, groupState, error)
    }

    fun findTask(url: String): DownloadTask? = synchronized(lock) { tasks[url] }
    fun hasTasks() = synchronized(lock) { tasks.isNotEmpty() }
    fun getProgress() = progress.value.progress
    fun getState(): @State Int = state.value.state
    fun addHeader(key: String, value: String) = synchronized(lock) { headers[key] = value }
    fun addHeaders(headers: Map<String, String>) = synchronized(lock) { this.headers.putAll(headers) }
}
