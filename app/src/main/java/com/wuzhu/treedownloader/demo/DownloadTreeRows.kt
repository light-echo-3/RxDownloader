package com.wuzhu.treedownloader.demo

import android.text.format.Formatter
import android.view.LayoutInflater
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.wuzhu.treedownloader.DownloadGroup
import com.wuzhu.treedownloader.DownloadTask
import com.wuzhu.treedownloader.INode
import com.wuzhu.treedownloader.NodeSnapshot
import com.wuzhu.treedownloader.NodeState
import com.wuzhu.treedownloader.SegmentProgress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import java.io.File

/** Each expanded directory owns the collectors for its visible children. */
internal class DownloadTreeRows(
    private val tree: LinearLayout,
    private val expandedPaths: MutableSet<String>,
) {
    private val context = tree.context

    suspend fun show(root: DownloadGroup) = coroutineScope {
        tree.removeAllViews()
        bind(tree, root, "/", context.getString(R.string.source_folder))
    }

    private fun CoroutineScope.bind(parent: LinearLayout, node: INode, path: String, label: String) {
        val row = LayoutInflater.from(context).inflate(R.layout.download_node, parent, false)
        val toggle = row.findViewById<Button>(R.id.node_toggle)
        val children = row.findViewById<LinearLayout>(R.id.node_children)
        parent.addView(row)

        val expanded = MutableStateFlow(path in expandedPaths)
        toggle.setOnClickListener {
            if (expanded.value) expandedPaths.remove(path) else expandedPaths.add(path)
            expanded.value = !expanded.value
        }

        val mode = (node as? DownloadTask)?.segmentProgress ?: flowOf(null)
        launch {
            combine(node.snapshot, mode, expanded, ::Triple).collect { (snapshot, segments, open) ->
                val title = context.getString(if (open) R.string.node_expanded else R.string.node_collapsed, label)
                val parts = mutableListOf(title, describe(snapshot))
                if (segments is SegmentProgress.Ranges) parts.add(context.getString(R.string.range_count, segments.segments.size))
                toggle.text = parts.joinToString(" · ")
                if (node is DownloadTask) {
                    val lines = if (open && segments != null) segmentLines(segments, snapshot) else emptyList()
                    renderLeaves(children, lines)
                }
            }
        }
        if (node is DownloadGroup) launch {
            expanded.collectLatest { open ->
                children.removeAllViews()
                if (open) coroutineScope {
                    for (child in node.children) {
                        when (child) {
                            is DownloadGroup -> bind(children, child, "$path${child.key}/", "${child.key}/")
                            is DownloadTask -> {
                                val name = File(child.localFileName).name
                                bind(children, child, path + name, name)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun describe(file: NodeSnapshot): String = when (val state = file.state) {
        NodeState.Idle -> context.getString(R.string.pending)
        NodeState.Queued -> context.getString(R.string.queued)
        NodeState.Paused -> context.getString(R.string.paused) + " · " + amount(file)
        is NodeState.Failed -> context.getString(R.string.failed, state.cause.localizedMessage)
        NodeState.Completed -> context.getString(R.string.finished_download)
        NodeState.Running -> amount(file)
    }

    private fun segmentLines(mode: SegmentProgress, file: NodeSnapshot): List<String> = when (mode) {
        is SegmentProgress.Ranges -> mode.segments.mapIndexed { index, segment ->
            context.getString(R.string.segment_line, index + 1, bytes(segment.downloadedBytes),
                bytes(segment.totalBytes), (segment.downloadedBytes * 100.0 / segment.totalBytes).toInt())
        }
        SegmentProgress.Sequential -> listOf(context.getString(R.string.sequential) + " · " + bytes(file.downloadedBytes))
        SegmentProgress.Cached -> listOf(context.getString(R.string.cached))
        SegmentProgress.Probing -> listOf(if (file.state == NodeState.Running) context.getString(R.string.probing) else describe(file))
        SegmentProgress.Pending -> listOf(describe(file))
    }

    private fun renderLeaves(container: LinearLayout, lines: List<String>) {
        while (container.childCount > lines.size) container.removeViewAt(container.childCount - 1)
        lines.forEachIndexed { index, line ->
            val text = container.getChildAt(index) as? TextView ?: TextView(context).also { container.addView(it) }
            text.text = line
        }
    }

    private fun amount(file: NodeSnapshot) = file.progressPercent?.let { "${it.toInt()}%" } ?: bytes(file.downloadedBytes)

    private fun bytes(value: Long) = Formatter.formatShortFileSize(context, value)
}
