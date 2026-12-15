package com.wuzhu.treedownloader

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

class DownloadConfigTest {
    @get:Rule val directory = TemporaryFolder()

    @Test fun invalidSizesAndLimitsAreRejected() {
        assertNull(DownloadConfig().maxBytesPerSecond)
        assertThrows(IllegalArgumentException::class.java) { DownloadConfig(maxBytesPerSecond = 0) }
        assertThrows(IllegalArgumentException::class.java) { DownloadConfig(maxBytesPerSecond = -1) }
        assertThrows(IllegalArgumentException::class.java) { DownloadConfig(segmentSizeBytes = 0) }
        assertThrows(IllegalArgumentException::class.java) { DownloadConfig(maxConcurrentRequests = 0) }
    }

    @Test fun nestedSequentialAndSegmentedDownloadsShareOneRateLimit() = runBlocking {
        withTimeout(10.seconds) {
            val content = ByteArray(32 * 1024) { it.toByte() }
            val config = DownloadConfig(segmentSizeBytes = 8192, maxBytesPerSecond = 64 * 1024)
            val root = DownloadGroup("limited", config)
            MockWebServer().use { server ->
                server.setDispatcher(object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        if (request.path == "/full") return MockResponse().setBody(Buffer().write(content))
                        val range = request.getHeader("Range")!!.removePrefix("bytes=")
                        val (start, end) = range.split('-').map(String::toInt)
                        return MockResponse().setResponseCode(206).setHeader("ETag", "\"v1\"")
                            .setHeader("Content-Range", "bytes $range/${content.size}")
                            .setBody(Buffer().write(content, start, end - start + 1))
                    }
                })
                try {
                    val full = File(directory.root, "full")
                    val ranged = File(directory.root, "ranged")
                    root.addTask(server.url("/full").toString(), full.path)
                    root.addGroup("nested").addTask(server.url("/ranged").toString(), ranged.path)
                    val start = System.nanoTime()
                    root.start()
                    root.snapshot.first { it.state == NodeState.Completed || it.state is NodeState.Failed }
                    val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
                    assertEquals(NodeState.Completed, root.getState())
                    assertTrue("64 KiB at 64 KiB/s took $elapsed ms", elapsed >= 980)
                    assertEquals(6, server.requestCount) // Full response, range probe, four data ranges.
                    assertArrayEquals(content, full.readBytes())
                    assertArrayEquals(content, ranged.readBytes())
                } finally { root.destroy() }
            }
        }
    }

    @Test fun standaloneTaskCanPauseAndRestartWhileRateLimited() = runBlocking {
        withTimeout(8.seconds) {
            MockWebServer().use { server ->
                server.enqueue(MockResponse().setBody("long first response"))
                server.enqueue(MockResponse().setBody("x"))
                val target = File(directory.root, "slow")
                val task = DownloadTask(server.url("/slow").toString(), target.path,
                    config = DownloadConfig(maxBytesPerSecond = 1))
                val first = task.start()
                task.snapshot.first { it.downloadedBytes == 1L }
                task.stop()
                first.join()
                assertEquals(NodeState.Paused, task.getState())
                assertFalse(target.exists())
                task.download()
                assertEquals(NodeState.Completed, task.getState())
                assertEquals("x", target.readText())
            }
        }
    }

    @Test fun resumeKeepsSavedRangesWhenTheConfiguredSizeChanges() {
        val temp = directory.newFile()
        val version = Representation("https://example.test/file", "\"v1\"", 33)
        val first = DownloadSegments.open(temp, version, segmentSizeBytes = 8)
        assertEquals(listOf(7L, 7L, 7L, 6L, 6L), first.segments.map { it.endExclusive - it.start })
        temp.writeBytes(byteArrayOf(1, 2))
        first.saveTestOffset(temp, first.segments.first(), 2)
        val resumed = DownloadSegments.open(temp, version, segmentSizeBytes = 16)
        assertEquals(first.snapshot(), resumed.snapshot())
        assertEquals(2L, resumed.downloaded)
    }

    @Test fun unsafeInitialRangeFallsBackToFreshFullResponse() = runBlocking {
        withTimeout(10.seconds) {
            MockWebServer().use { server ->
                for ((index, headers) in listOf(
                    "bytes 0-0/3" to "\"v1\"", "bytes 1-2/3" to "\"v1\"",
                    "bytes 0-2/3" to "W/\"weak\"", "bytes 0-2/3" to "\"v1\"",
                ).withIndex()) {
                    server.enqueue(MockResponse().setResponseCode(206).setBody("x")
                        .setHeader("ETag", headers.second).setHeader("Content-Range", headers.first))
                    server.enqueue(MockResponse().setBody("new"))
                    val target = File(directory.root, "fallback-$index")
                    val task = DownloadTask(server.url("/file").toString(), target.path)
                    task.download()
                    assertEquals(NodeState.Completed, task.getState())
                    assertEquals("bytes=0-", server.takeRequest().getHeader("Range"))
                    assertNull(server.takeRequest().getHeader("Range"))
                    assertEquals("new", target.readText())
                }
            }
        }
    }

    @Test fun defaultSingleRangeResumesAfterAnInterruptedResponse() = runBlocking {
        withTimeout(15.seconds) {
            val content = ByteArray(2 * 1024 * 1024) { (it % 251).toByte() }
            val received = content.size * 3 / 4
            val target = File(directory.root, "resumed")
            val end = content.lastIndex
            fun response(start: Int, last: Int) = MockResponse().setResponseCode(206)
                .setHeader("ETag", "\"v1\"").setHeader("Content-Range", "bytes $start-$last/${content.size}")
                .setBody(Buffer().write(content, start, last - start + 1))
            MockWebServer().use { server ->
                val url = server.url("/asset").toString()
                server.enqueue(response(0, end).setBody(Buffer().write(content, 0, received))
                    .setHeader("Content-Length", content.size).setSocketPolicy(SocketPolicy.DISCONNECT_AT_END))
                val first = DownloadTask(url, target.path)
                first.download()
                assertTrue(first.getState() is NodeState.Failed)
                assertEquals("bytes=0-", server.takeRequest().getHeader("Range"))
                assertEquals(1, server.requestCount)
                val offset = first.snapshot.value.downloadedBytes.toInt()
                assertTrue(offset in 1..received)
                assertFalse(target.exists())

                server.enqueue(response(0, 0))
                server.enqueue(response(offset, end))
                val next = DownloadTask(url, target.path)
                next.download()
                assertEquals(NodeState.Completed, next.getState())
                assertEquals("bytes=0-0", server.takeRequest().getHeader("Range"))
                val resumed = server.takeRequest()
                assertEquals("bytes=$offset-$end", resumed.getHeader("Range"))
                assertEquals("\"v1\"", resumed.getHeader("If-Range"))
                assertArrayEquals(content, target.readBytes())
            }
        }
    }

    @Test fun defaultRootDownloadsEightDistinctFilesConcurrently() = runBlocking {
        withTimeout(15.seconds) {
            val root = DownloadGroup("default")
            val ready = CountDownLatch(8)
            val active = AtomicInteger()
            val peak = AtomicInteger()
            val paths = ConcurrentLinkedQueue<String>()
            MockWebServer().use { server ->
                server.setDispatcher(object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        if (request.getHeader("Range") != "bytes=0-") return MockResponse().setResponseCode(400)
                        paths.add(request.path!!)
                        val count = active.incrementAndGet()
                        peak.updateAndGet { maxOf(it, count) }
                        ready.countDown()
                        try {
                            if (!ready.await(5, TimeUnit.SECONDS)) return MockResponse().setResponseCode(503)
                        } finally {
                            active.decrementAndGet()
                        }
                        return MockResponse().setResponseCode(206).setHeader("ETag", "\"v1\"")
                            .setHeader("Content-Range", "bytes 0-1/2").setBody("ab")
                    }
                })
                try {
                    val nested = root.addGroup("nested")
                    repeat(9) { index ->
                        val group = if (index % 2 == 0) root else nested
                        group.addTask(server.url("/$index").toString(), File(directory.root, "$index").path)
                    }
                    assertEquals(8, root.config.maxConcurrentRequests)
                    root.start()
                    root.snapshot.first { it.state == NodeState.Completed || it.state is NodeState.Failed }
                    assertEquals(NodeState.Completed, root.getState())
                    assertEquals(8, peak.get())
                    assertEquals((0..8).map { "/$it" }.sorted(), paths.sorted())
                } finally { root.destroy() }
            }
        }
    }

    @Test fun moreRangesThanPermitsRunToCompletionForAStandaloneTaskAndNestedGroup() = runBlocking {
        withTimeout(15.seconds) {
            val config = DownloadConfig(segmentSizeBytes = 2, maxConcurrentRequests = 2)
            for (standalone in listOf(true, false)) {
                val active = AtomicInteger()
                val peak = AtomicInteger()
                val firstPair = CountDownLatch(2)
                val requests = ConcurrentLinkedQueue<String>()
                val content = "abcdefghijklmnop"
                val server = MockWebServer()
                server.setDispatcher(object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val range = request.getHeader("Range")!!.removePrefix("bytes=")
                        val (start, end) = range.split('-').map(String::toInt)
                        val count = active.incrementAndGet()
                        try {
                            peak.updateAndGet { maxOf(it, count) }
                            if (request.getHeader("If-Range") != null) {
                                requests.add(range)
                                firstPair.countDown()
                                check(firstPair.await(3, TimeUnit.SECONDS))
                            }
                            return MockResponse().setResponseCode(206).setHeader("ETag", "\"v1\"")
                                .setHeader("Content-Range", "bytes $range/${content.length}")
                                .setBody(content.substring(start, end + 1))
                        } finally {
                            active.decrementAndGet()
                        }
                    }
                })
                val root = Downloader.createDownloadGroup("config-test", config)
                try {
                    val url = server.url("/asset").toString()
                    val target = File(directory.root, "download-$standalone")
                    if (standalone) {
                        val task = DownloadTask(url, target.path, config = config)
                        task.download()
                        assertEquals(NodeState.Completed, task.getState())
                    } else {
                        val subgroup = root.addGroup("nested")
                        subgroup.addTask(url, target.path)
                        subgroup.addTask(url, File(directory.root, "second").path)
                        root.start()
                        root.snapshot.first { it.state == NodeState.Completed || it.state is NodeState.Failed }
                        assertEquals(NodeState.Completed, root.getState())
                    }
                    assertEquals(content, target.readText())
                    assertEquals(2, peak.get())
                    assertEquals(if (standalone) 8 else 16, requests.size)
                    assertEquals((0..14 step 2).map { "$it-${it + 1}" }.toSet(), requests.toSet())
                } finally {
                    root.destroy()
                    server.shutdown()
                }
            }
        }
    }
}
