package com.wuzhu.treedownloader

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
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
        assertThrows(IllegalArgumentException::class.java) { DownloadConfig(segmentSizeBytes = 0) }
        assertThrows(IllegalArgumentException::class.java) { DownloadConfig(maxConcurrentRequests = 0) }
    }

    @Test fun resumeKeepsSavedRangesWhenTheConfiguredSizeChanges() {
        val temp = directory.newFile()
        val version = Representation("https://example.test/file", "\"v1\"", 33)
        val first = DownloadSegments.open(temp, version, segmentSizeBytes = 8)
        assertEquals(listOf(7L, 7L, 7L, 6L, 6L), first.segments.map { it.endExclusive - it.start })
        temp.writeBytes(byteArrayOf(1, 2))
        first.commit(first.segments.first(), 2) { _, _, _ -> }
        val resumed = DownloadSegments.open(temp, version, segmentSizeBytes = 16)
        assertEquals(first.snapshot(), resumed.snapshot())
        assertEquals(2L, resumed.downloaded)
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
