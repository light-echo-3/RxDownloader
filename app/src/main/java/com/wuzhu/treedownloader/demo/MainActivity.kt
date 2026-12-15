package com.wuzhu.treedownloader.demo

import android.os.Bundle
import android.os.Environment
import android.text.format.Formatter
import android.widget.LinearLayout
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.wuzhu.treedownloader.DownloadGroup
import com.wuzhu.treedownloader.Downloader
import com.wuzhu.treedownloader.NodeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import org.json.JSONArray
import java.io.File

class MainActivity : AppCompatActivity() {
    private val expandedNodes = mutableSetOf<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        savedInstanceState?.getStringArrayList("expandedNodes")?.let { expandedNodes.addAll(it) }
        val tree = DownloadTreeRows(findViewById<LinearLayout>(R.id.download_tree), expandedNodes)
        val progress = findViewById<ProgressBar>(R.id.download_progress)
        val status = findViewById<TextView>(R.id.download_status)
        val action = findViewById<Button>(R.id.download_action)
        action.isEnabled = false
        lifecycleScope.launch {
            val root = Downloader.findOrCreateDownloadGroup("games/game/test")
            val (destination, entries) = withContext(Dispatchers.IO) {
                val folder = File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir, "games/game/test")
                val manifest = assets.open("game-test.json").bufferedReader().use { JSONArray(it.readText()) }
                // A recreated Activity can arrive while its predecessor is still building the same tree.
                synchronized(root) {
                    if (root.children.isEmpty()) {
                        root.client = OssNetwork.client
                        val networkFiles = addFiles(root, manifest, folder)
                        if (intent.getBooleanExtra("ossWarmup", true)) {
                            val url = OssNetwork.base.newBuilder().addPathSegment("gameList.json").build()
                            root.warmUp(url.toString(), networkFiles,
                                limit = intent.getIntExtra("ossWarmupCount", Int.MAX_VALUE))
                        }
                    }
                }
                folder to manifest
            }
            val expectedBytes = (0 until entries.length()).sumOf { entries.getJSONObject(it).getLong("size") }
            findViewById<TextView>(R.id.download_folder).text = destination.path
            action.setOnClickListener {
                when (root.getState()) {
                    NodeState.Running, NodeState.Queued -> root.stop()
                    else -> {
                        OssNetwork.beginBatch()
                        root.start()
                    }
                }
            }
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { tree.show(root) }
                root.snapshot.collect { value ->
                    val state = value.state
                    val total = value.totalBytes ?: expectedBytes
                    val percent = if (total > 0) value.downloadedBytes * 100.0 / total else 0.0
                    progress.progress = percent.toInt().coerceIn(0, 100)
                    status.text = when (state) {
                        NodeState.Completed -> getString(R.string.complete, entries.length(), formatBytes(value.downloadedBytes))
                        is NodeState.Failed -> getString(R.string.failed, state.cause.localizedMessage)
                        else -> getString(R.string.transfer, entries.length(), formatBytes(value.downloadedBytes), formatBytes(total))
                    }
                    action.isEnabled = state != NodeState.Completed
                    action.setText(when (state) {
                        NodeState.Queued, NodeState.Running -> R.string.pause_download
                        NodeState.Paused -> R.string.resume_download
                        is NodeState.Failed -> R.string.retry_download
                        NodeState.Completed -> R.string.finished_download
                        else -> R.string.start_download
                    })
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArrayList("expandedNodes", ArrayList(expandedNodes))
    }

    private fun addFiles(root: DownloadGroup, entries: JSONArray, destination: File): Int {
        var networkFiles = 0
        val groups = mutableMapOf("" to root)
        for (index in 0 until entries.length()) {
            val entry = entries.getJSONObject(index)
            val relative = entry.getString("path")
            val parts = relative.split('/')
            require(parts.none { it.isEmpty() || it == "." || it == ".." || '\\' in it })
            var group = root
            var prefix = ""
            for (directory in parts.dropLast(1)) {
                prefix += "$directory/"
                group = groups.getOrPut(prefix) { group.addGroup(directory) }
            }
            val url = OssNetwork.base.newBuilder().apply { parts.forEach { addPathSegment(it) } }.build()
            val file = File(destination, relative)
            val md5 = entry.optString("md5").takeIf { it.isNotBlank() }
            if (md5 == null || !file.isFile || file.length() != entry.getLong("size")) networkFiles++
            group.addTask(url.toString(), file.path, md5)
        }
        return networkFiles
    }

    private fun formatBytes(bytes: Long): String = Formatter.formatShortFileSize(this, bytes)
}
