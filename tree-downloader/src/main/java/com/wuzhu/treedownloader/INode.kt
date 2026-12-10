package com.wuzhu.treedownloader

import kotlinx.coroutines.flow.StateFlow

/** 下载树的只读视图。每个节点至多有一个父节点，父子关系双向一致且无环。 */
interface INode {
    /** 直接父节点，根节点为 null。 */
    val parent: INode?

    /** 直接子节点的只读快照。任务和空分组均返回空列表。 */
    val children: List<INode>

    /** 同一次更新中的状态和字节数。需要同时读取多个值时，读取一次 snapshot.value。 */
    val snapshot: StateFlow<NodeSnapshot>

    fun getState(): NodeState = snapshot.value.state

    /** 下载进度百分比，总大小未知时返回 null。 */
    fun getProgress(): Double? = snapshot.value.progressPercent

    /** 文件总字节数，未知时返回 null。 */
    fun getSize(): Long? = snapshot.value.totalBytes
}

/**
 * downloadedBytes 包含可用于续传的字节。分组累加直接子节点的已下载字节和总字节，
 * 任一子节点总大小未知时，分组的 totalBytes 为 null。空分组初始为 Idle，两个字节数均为 0。
 */
data class NodeSnapshot(
    val state: NodeState,
    val downloadedBytes: Long,
    val totalBytes: Long?,
) {
    init {
        require(downloadedBytes >= 0)
        require(totalBytes == null || downloadedBytes <= totalBytes)
        require(state != NodeState.Completed || totalBytes == downloadedBytes)
    }

    /** 字节进度范围为 0 到 100。零字节节点完成时为 100，其余时候为 0。 */
    val progressPercent: Double?
        get() = when (totalBytes) {
            null -> null
            0L -> if (state == NodeState.Completed) 100.0 else 0.0
            else -> downloadedBytes.toDouble() / totalBytes * 100.0
        }
}

sealed interface NodeState {
    object Idle : NodeState
    object Queued : NodeState
    object Running : NodeState
    object Paused : NodeState
    object Completed : NodeState
    data class Failed(val cause: Throwable) : NodeState
}
