package com.wuzhu.treedownloader

import android.os.StrictMode
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.time.Duration.Companion.seconds

@RunWith(AndroidJUnit4::class)
class MainThreadStartTest {
    @Test fun startingNestedDownloadsOnMainPerformsNoDiskAccess() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val root = DownloadGroup("root")
        val target = File.createTempFile("strict", ".bin", instrumentation.targetContext.cacheDir)
        try {
            target.writeText("ab")
            root.addGroup("nested").addTask("http://example.invalid", target.path, "187ef4436122d1cc2f40dc2b92f0eba0")
            instrumentation.runOnMainSync {
                val previous = StrictMode.getThreadPolicy()
                StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.Builder()
                    .detectDiskReads().detectDiskWrites().penaltyDeath().build())
                try {
                    root.start()
                } finally {
                    StrictMode.setThreadPolicy(previous)
                }
            }
            val result = runBlocking {
                withTimeout(10.seconds) { root.snapshot.first { it.state == NodeState.Completed || it.state is NodeState.Failed } }
            }
            assertEquals(NodeSnapshot(NodeState.Completed, 2, 2), result)
        } finally {
            root.destroy()
            target.delete()
        }
    }
}
