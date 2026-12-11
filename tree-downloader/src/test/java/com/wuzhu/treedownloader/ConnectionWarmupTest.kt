package com.wuzhu.treedownloader

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

class ConnectionWarmupTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun requestCountUsesNetworkFilesRootConcurrencyAndCallerLimit() = runBlocking {
        MockWebServer().use { server ->
            val url = server.url("/asset").toString()
            for ((files, concurrency, limit, expected) in listOf(
                listOf(0, 4, 3, 0), listOf(1, 4, 3, 1), listOf(18, 2, 3, 2),
                listOf(18, 4, 9, 3), listOf(18, 4, 1, 1), listOf(18, 4, 0, 0)
            )) {
                val root = DownloadGroup("root", concurrency)
                try {
                    val group = root.addGroup("branch")
                    group.addHeader("X-Group", "branch")
                    repeat(expected) { server.enqueue(MockResponse()) }
                    val before = server.requestCount
                    withTimeout(5.seconds) { group.warmUp(url, files, limit).join() }
                    assertEquals(expected, server.requestCount - before)
                    repeat(expected) {
                        val request = server.takeRequest()
                        assertEquals("HEAD", request.method)
                        assertEquals("branch", request.getHeader("X-Group"))
                    }
                    assertEquals(NodeState.Idle, group.getState())
                } finally { root.destroy() }
            }
        }
    }

    @Test fun warmupAndDownloadReuseTheSameConnectionWithDefaultAndCustomClient() = runBlocking {
        for (client in listOf(null, OkHttpClient())) {
            MockWebServer().use { server ->
                val root = DownloadGroup("pool", limit = 1, client = client)
                try {
                    val url = server.url("/asset").toString()
                    val task = root.addTask(url, folder.newFile().path)
                    server.enqueue(MockResponse())
                    server.enqueue(MockResponse().setBody("asset"))
                    withTimeout(5.seconds) {
                        root.warmUp(url, 1).join()
                        task.download()
                    }
                    assertEquals(NodeState.Completed, task.getState())
                    assertEquals(0, server.takeRequest().sequenceNumber)
                    assertEquals(1, server.takeRequest().sequenceNumber)
                } finally { root.destroy() }
            }
        }
    }

    @Test fun startingGroupCancelsStalledWarmupAndReleasesPermitForDownload() = runBlocking {
        MockWebServer().use { server ->
            val root = DownloadGroup("start", 1)
            try {
                val url = server.url("/asset").toString()
                val task = root.addTask(url, folder.newFile().path)
                server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
                val warmup = root.warmUp(url, 3)
                assertEquals("HEAD", server.takeRequest(5, TimeUnit.SECONDS)?.method)
                server.enqueue(MockResponse().setBody("asset"))
                root.start()
                withTimeout(5.seconds) { task.snapshot.first { it.state == NodeState.Completed } }
                assertTrue(warmup.isCancelled)
                assertEquals("GET", server.takeRequest().method)
            } finally { root.destroy() }
        }
    }
}
