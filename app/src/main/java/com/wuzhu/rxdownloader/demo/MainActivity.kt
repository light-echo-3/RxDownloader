package com.wuzhu.rxdownloader.demo

import android.os.Bundle
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.wuzhu.rx.downloader.Downloader
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val group = Downloader.findOrCreateDownloadGroup("test")
        val progress = findViewById<TextView>(R.id.download_progress)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                group.progressFlow.collect {
                    progress.text = getString(R.string.download_progress, it.progress.toInt())
                }
            }
        }
    }
}
