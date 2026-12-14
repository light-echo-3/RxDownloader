package com.wuzhu.treedownloader

import androidx.annotation.Keep
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Semaphore
import okhttp3.CacheControl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.io.File

/** 同一棵树共享执行作用域、并发许可和节点更新锁。 */
internal class DownloadTree(val config: DownloadConfig) {
    // Admit starts in order off the caller thread. HTTP requests and file hashing use the shared IO pool.
    @OptIn(ExperimentalCoroutinesApi::class)
    val starts = Dispatchers.IO.limitedParallelism(1)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val permits = Semaphore(config.maxConcurrentRequests)
    val rateLimiter = config.maxBytesPerSecond?.let(::DownloadRateLimiter)
    val destinations = mutableSetOf<File>()
}

@Keep
class DownloadGroup internal constructor(
    val key: String,
    private val tree: DownloadTree,
    parent: DownloadGroup?,
    var client: OkHttpClient?,
    private val members: MutableSet<INode> = linkedSetOf(),
) : INode {
    constructor(key: String, config: DownloadConfig = DownloadConfig(), client: OkHttpClient? = null) :
        this(key, DownloadTree(config), null, client)

    constructor(key: String, limit: Int, client: OkHttpClient? = null) :
        this(key, DownloadConfig(maxConcurrentRequests = limit), client)

    /** All groups in the tree share the configuration of the root. */
    val config: DownloadConfig get() = tree.config

    @Volatile
    override var parent = parent
        private set
    private val groupKeys = mutableSetOf<String>()
    override val children: List<INode> get() = synchronized(tree) { members.toList() }

    private val current = MutableStateFlow(NodeSnapshot(NodeState.Idle, 0, 0))
    override val snapshot = current.asStateFlow()
    private val headers = mutableMapOf<String, String>()
    private var warmup: Job? = null
    private var started = false
    private var destroyed = false
    private var containsTasks = false

    fun addGroup(key: String): DownloadGroup = synchronized(tree) {
        check(!destroyed) { "下载组已销毁" }
        require(groupKeys.add(key)) { "子组名称重复：$key" }
        DownloadGroup(key, tree, this, client).also {
            it.headers.putAll(headers)
            it.started = started
            members.add(it)
        }
    }

    fun addTask(downloadUrl: String, localFileName: String, md5: String? = null): DownloadTask {
        val files = DownloadFiles(localFileName, md5)
        return synchronized(tree) {
            check(!destroyed) { "下载组已销毁" }
            val task = DownloadTask(downloadUrl, localFileName, md5, tree, this, files)
            task.client = client
            task.addHeaders(headers)
            members.add(task)
            if (started) task.start() else includePendingTask(queued = false)
            task
        }
    }

    /**
     * Warm the connection pool for [url] with concurrent HEAD requests. [networkFiles] counts
     * files on that origin expected to need the network. A new warm-up replaces this group's
     * previous one. Network failures are best effort and never change the download snapshot.
     */
    @JvmOverloads
    fun warmUp(url: String, networkFiles: Int, limit: Int = 3): Job = synchronized(tree) {
        check(!destroyed) { "下载组已销毁" }
        require(networkFiles >= 0) { "需要联网的文件数不能为负数" }
        val count = minOf(networkFiles, config.maxConcurrentRequests, limit.coerceIn(0, 3))
        val request = Request.Builder().url(url).head().apply {
            headers.forEach { (key, value) -> header(key, value) }
        }.cacheControl(CacheControl.FORCE_NETWORK).build()
        val configuredClient = client
        warmup?.cancel()
        tree.scope.launch {
            repeat(count) {
                launch {
                    tree.permits.withPermit {
                        try {
                            (configuredClient ?: defaultDownloadClient).newCall(request).executeCancellable { }
                        } catch (_: IOException) {
                            // Downloads retry with their own requests when the caller starts the group.
                        }
                    }
                }
            }
        }.also { warmup = it }
    }

    fun start(): Unit = synchronized(tree) {
        check(!destroyed) { "下载组已销毁" }
        warmup?.cancel()
        started = true
        for (child in members) {
            when (child) {
                is DownloadGroup -> child.start()
                is DownloadTask -> child.start()
            }
        }
    }

    fun stop(): Unit = synchronized(tree) {
        warmup?.cancel()
        started = false
        for (child in members) {
            when (child) {
                is DownloadTask -> child.stop()
                is DownloadGroup -> child.stop()
            }
        }
    }

    fun destroy(): Unit = synchronized(tree) {
        if (destroyed) return
        if (parent == null) Downloader.unregister(this)
        destroyed = true
        warmup?.cancel()
        started = false
        for (child in members.toList()) {
            when (child) {
                is DownloadTask -> child.destroy()
                is DownloadGroup -> child.destroy()
            }
        }
        containsTasks = false
        current.value = NodeSnapshot(NodeState.Paused, 0, 0)
        val owner = parent
        parent = null
        if (owner == null) tree.scope.cancel() else owner.detach(this)
    }

    internal fun detach(child: INode) {
        if (child is DownloadGroup) groupKeys.remove(child.key)
        members.remove(child)
        refresh()
    }

    /** A new idle/queued file contributes zero bytes and an unknown total at each ancestor. */
    internal fun includePendingTask(queued: Boolean) {
        val before = current.value
        val state = when {
            before.state == NodeState.Running -> NodeState.Running
            queued -> NodeState.Queued
            before.state == NodeState.Completed -> NodeState.Idle
            else -> before.state
        }
        if (containsTasks && before.totalBytes == null && before.state == state) return
        containsTasks = true
        current.value = before.copy(state = state, totalBytes = null)
        parent?.includePendingTask(queued)
    }

    /** 调用方持有树锁。空分组没有文件，不参与祖先的状态判定。 */
    internal fun refresh() {
        if (destroyed) return
        val values = members.filter { it !is DownloadGroup || it.containsTasks }.map { it.snapshot.value }
        containsTasks = values.isNotEmpty()
        val state = when {
            values.isEmpty() -> NodeState.Idle
            values.any { it.state == NodeState.Running } -> NodeState.Running
            values.any { it.state == NodeState.Queued } -> NodeState.Queued
            else -> values.firstOrNull { it.state is NodeState.Failed }?.state ?: when {
                values.any { it.state == NodeState.Paused } -> NodeState.Paused
                values.any { it.state == NodeState.Idle } -> NodeState.Idle
                else -> NodeState.Completed
            }
        }
        val total = if (values.any { it.totalBytes == null }) null else values.sumOf { it.totalBytes!! }
        current.value = NodeSnapshot(state, values.sumOf { it.downloadedBytes }, total)
        parent?.refresh()
    }

    fun addHeader(key: String, value: String) = synchronized(tree) { headers[key] = value }
    fun addHeaders(headers: Map<String, String>) = synchronized(tree) { this.headers.putAll(headers) }
}
