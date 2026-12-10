package com.wuzhu.rx.downloader

import androidx.annotation.Keep
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Semaphore
import okhttp3.OkHttpClient
import java.io.File

/** 同一棵树共享执行作用域、并发许可和节点更新锁。 */
internal class DownloadTree(limit: Int) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val permits = Semaphore(limit)
    val destinations = mutableSetOf<File>()
}

@Keep
class DownloadGroup private constructor(
    val key: String,
    private val tree: DownloadTree,
    parent: DownloadGroup?,
    var client: OkHttpClient?,
) : INode {
    constructor(key: String, limit: Int = 5, client: OkHttpClient? = null) :
        this(key, DownloadTree(limit), null, client)

    @Volatile
    override var parent = parent
        private set
    private val members = mutableListOf<INode>()
    override val children: List<INode> get() = synchronized(tree) { members.toList() }

    private val current = MutableStateFlow(NodeSnapshot(NodeState.Idle, 0, 0))
    override val snapshot = current.asStateFlow()
    private val headers = mutableMapOf<String, String>()
    private var started = false
    private var destroyed = false
    private var containsTasks = false

    fun addGroup(key: String): DownloadGroup = synchronized(tree) {
        check(!destroyed) { "下载组已销毁" }
        require(members.filterIsInstance<DownloadGroup>().none { it.key == key }) { "子组名称重复：$key" }
        DownloadGroup(key, tree, this, client).also {
            it.headers.putAll(headers)
            it.started = started
            members.add(it)
        }
    }

    fun addTask(downloadUrl: String, localFileName: String, md5: String? = null): DownloadTask =
        synchronized(tree) {
            check(!destroyed) { "下载组已销毁" }
            val task = DownloadTask(downloadUrl, localFileName, md5, tree, this)
            task.client = client
            task.addHeaders(headers)
            members.add(task)
            refresh()
            if (started) task.start()
            task
        }

    fun start(): Unit = synchronized(tree) {
        check(!destroyed) { "下载组已销毁" }
        started = true
        for (child in members) {
            when (child) {
                is DownloadGroup -> child.start()
                is DownloadTask -> if (child.getState() != NodeState.Completed || !File(child.localFileName).isFile) {
                    child.start()
                }
            }
        }
    }

    fun stop(): Unit = synchronized(tree) {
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
        members.remove(child)
        refresh()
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
