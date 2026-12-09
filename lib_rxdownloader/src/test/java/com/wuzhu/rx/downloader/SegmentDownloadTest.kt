package com.wuzhu.rx.downloader

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class SegmentDownloadTest {
    @get:Rule val directory = TemporaryFolder()
    private val server = MockWebServer()
    private val block = 256 * 1024
    private val bytes = ByteArray(3 * block) { ((it * 17 + it / block) % 251).toByte() }
    private val tag = "\"v1\""
    private val group = DownloadGroup("root", limit = 4)

    @After fun close() {
        group.destroy()
        server.shutdown()
    }

    private fun dispatch(handler: (RecordedRequest) -> MockResponse) {
        server.setDispatcher(object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = handler(request)
        })
    }

    private fun bounds(request: RecordedRequest): IntRange {
        val (first, last) = request.getHeader("Range")!!.removePrefix("bytes=").split('-')
        return first.toInt()..last.toInt()
    }

    private fun part(range: IntRange, etag: String = tag): MockResponse = MockResponse()
        .setResponseCode(206).setHeader("ETag", etag)
        .setHeader("Content-Range", "bytes ${range.first}-${range.last}/${bytes.size}")
        .setBody(Buffer().write(bytes, range.first, range.last - range.first + 1))

    private class Peak {
        private var active = 0
        var max = 0
            private set
        @Synchronized fun enter() { active++; max = maxOf(max, active) }
        @Synchronized fun leave() { active-- }
    }

    @Test fun actualRequestsShareRootLimitAndProgressCountsOutOfOrderBytes() = runBlocking {
        withTimeout(15000) {
            val global = Peak()
            val files = listOf(Peak(), Peak())
            group.client = OkHttpClient.Builder().eventListenerFactory { call ->
                val file = files[call.request().url().encodedPath().last().digitToInt()]
                object : EventListener() {
                    override fun callStart(call: Call) { global.enter(); file.enter() }
                    override fun callEnd(call: Call) { global.leave(); file.leave() }
                    override fun callFailed(call: Call, ioe: IOException) { global.leave(); file.leave() }
                }
            }.build()
            val allowFirst = CountDownLatch(1)
            dispatch { req ->
                val range = bounds(req)
                val result = part(range)
                if (range != 0..0) {
                    assertEquals(tag, req.getHeader("If-Range"))
                    if (range.first == 0) allowFirst.await(8, TimeUnit.SECONDS)
                    else result.setBodyDelay(180, TimeUnit.MILLISECONDS)
                }
                result
            }
            val nested = group.addGroup("assets").addGroup("icons")
            val targets = (0..1).map { File(directory.root, "file$it") }
            val tasks = targets.mapIndexed { i, file -> nested.addTask(server.url("/file$i").toString(), file.path) }
            val observed = mutableListOf<SegmentSnapshot>()
            group.start()
            try {
                val partial = group.snapshot.first { it.downloadedBytes == 4L * block }
                assertEquals(2L * bytes.size, partial.totalBytes)
                assertEquals(200.0 / 3, partial.progressPercent!!, 0.0001)
                for (task in tasks) {
                    val ranges = task.segmentProgress.value as SegmentProgress.Ranges
                    assertEquals(listOf(0L, block.toLong(), 2L * block), ranges.segments.map { it.start })
                    assertEquals(listOf(0L, block.toLong(), block.toLong()), ranges.segments.map { it.downloadedBytes })
                    observed.add(ranges.segments.first())
                    assertTrue(task.children.isEmpty())
                    assertEquals(2L * block, task.snapshot.value.downloadedBytes)
                }
                assertTrue(targets.none { it.exists() })
            } finally {
                allowFirst.countDown()
            }
            group.snapshot.first { it.state == NodeState.Completed }
            assertEquals(2L * bytes.size, nested.snapshot.value.downloadedBytes)
            assertTrue(observed.all { it.nextOffset == 0L })
            for (task in tasks) {
                val ranges = task.segmentProgress.value as SegmentProgress.Ranges
                assertTrue(ranges.segments.all { it.nextOffset == it.endExclusive })
            }
            assertEquals(4, global.max)
            assertTrue(files.all { it.max in 1..3 })
            targets.forEach { assertArrayEquals(bytes, it.readBytes()) }
        }
    }

    @Test fun newTaskResumesDurableRangesAfterPause() = runBlocking {
        withTimeout(15000) {
            val resumed = AtomicBoolean()
            val offsets = Collections.synchronizedList(mutableListOf<Int>())
            dispatch { req ->
                val range = bounds(req)
                val result = part(range)
                if (range != 0..0) {
                    assertEquals(tag, req.getHeader("If-Range"))
                    if (resumed.get()) offsets.add(range.first)
                    else if (range.first == 0) result.throttleBody(65536, 1, TimeUnit.SECONDS)
                }
                result
            }
            val url = server.url("/restart").toString()
            val target = File(directory.root, "restart")
            val first = DownloadTask(url, target.path)
            val job = first.start()
            first.snapshot.first { it.downloadedBytes in (block * 2 + 65536L) until bytes.size.toLong() }
            first.stop()
            job.join()
            val paused = first.segmentProgress.value as SegmentProgress.Ranges
            assertEquals(first.snapshot.value.downloadedBytes, paused.segments.sumOf { it.downloadedBytes })
            assertFalse(target.exists())
            assertTrue(first.snapshot.value.downloadedBytes < bytes.size)
            first.destroy()
            resumed.set(true)
            val second = DownloadTask(url, target.path)
            second.download()
            assertEquals(NodeState.Completed, second.getState())
            val finished = second.segmentProgress.value as SegmentProgress.Ranges
            assertEquals(bytes.size.toLong(), finished.segments.sumOf { it.downloadedBytes })
            assertTrue(offsets.size == 1 && offsets.single() in 65536 until block)
            assertArrayEquals(bytes, target.readBytes())
        }
    }

    @Test fun changedVersionCancelsBlockedSiblingAndRestartsWholeFile() = runBlocking {
        withTimeout(10000) {
            val waiting = CountDownLatch(1)
            val replacement = "new representation".toByteArray()
            val completeRequests = AtomicInteger()
            val target = File(directory.root, "published").apply { writeText("old destination") }
            dispatch { req ->
                when {
                    req.getHeader("Range") == null -> {
                        assertEquals("old destination", target.readText())
                        completeRequests.incrementAndGet()
                        MockResponse().setBody(Buffer().write(replacement))
                    }
                    bounds(req) == 0..0 -> part(0..0)
                    bounds(req).first == 0 -> {
                        waiting.countDown()
                        MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                    }
                    else -> {
                        assertTrue(waiting.await(3, TimeUnit.SECONDS))
                        part(bounds(req), "\"v2\"")
                    }
                }
            }
            val task = group.addTask(server.url("/changing").toString(), target.path)
            task.download()
            assertEquals(NodeState.Completed, task.getState())
            assertEquals(SegmentProgress.Sequential, task.segmentProgress.value)
            assertEquals(1, completeRequests.get())
            assertArrayEquals(replacement, target.readBytes())
            assertEquals(replacement.size.toLong(), group.getSize())
        }
    }

    @Test fun checksumFailureAfterAllRangesLeavesPreviousFileIntact() = runBlocking {
        withTimeout(8000) {
            dispatch { req -> part(bounds(req)) }
            val target = File(directory.root, "verified").apply { writeText("previous") }
            val checksum = "00000000000000000000000000000000"
            val task = group.addTask(server.url("/checksum").toString(), target.path, checksum)
            task.download()
            assertTrue(task.getState() is NodeState.Failed)
            assertEquals("previous", target.readText())
            assertFalse(task.isTempFileExists())
            assertEquals(0L, group.snapshot.value.downloadedBytes)
        }
    }

    @Test fun invalidRangesAndWeakValidatorsFallBackToUnconditionalGet() = runBlocking {
        withTimeout(10000) {
            for (mode in listOf("weak", "ignored", "wrong-range", "wrong-length", "extra-byte")) {
                val full = AtomicInteger()
                dispatch { req ->
                    when {
                        req.getHeader("Range") == null -> {
                            full.incrementAndGet()
                            MockResponse().setBody("safe")
                        }
                        bounds(req) == 0..0 -> part(0..0, if (mode == "weak") "W/$tag" else tag)
                        mode == "ignored" -> MockResponse().setBody("ignored")
                        mode == "wrong-range" -> part(1..1)
                        mode == "wrong-length" -> part(bounds(req)).setHeader("Content-Length", 1)
                        else -> part(bounds(req)).setChunkedBody(Buffer().write(bytes, 0, block + 1), 8192)
                    }
                }
                val target = File(directory.root, mode)
                val task = group.addTask(server.url("/$mode").toString(), target.path)
                task.download()
                assertEquals(mode, NodeState.Completed, task.getState())
                assertEquals(1, full.get())
                assertEquals("safe", target.readText())
            }
        }
    }
}
