package com.wuzhu.treedownloader

import com.wuzhu.treedownloader.utils.FilePathUtils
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
    private val config = DownloadConfig(segmentSizeBytes = block.toLong(), maxConcurrentRequests = 4)
    private val group = DownloadGroup("root", config)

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

    @Test fun interruptedRangesAndFailedFullFallbackRetainTheCheckpoint() = runBlocking {
        withTimeout(10000) {
            for (mode in listOf("fixed", "chunked", "fallback")) {
                val target = File(directory.root, mode)
                val url = server.url("/$mode").toString()
                val files = DownloadFiles(target.path, null)
                files.temp.parentFile!!.mkdirs()
                val plan = DownloadSegments.open(files.temp, Representation(url, tag, 9))
                files.temp.writeText("123")
                plan.saveTestOffset(files.temp, plan.segments.single(), 3)
                val checkpoint = DownloadSegments.checkpoint(files.temp)
                val saved = checkpoint.readBytes()
                val retry = AtomicBoolean()
                val fullRequests = AtomicInteger()
                dispatch { req ->
                    when (req.getHeader("Range")) {
                        "bytes=0-0" -> MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 0-0/9")
                            .setHeader("ETag", tag).setBody("1")
                        "bytes=3-8" -> {
                            val part = MockResponse().setResponseCode(206).setHeader("ETag", tag)
                                .setHeader("Content-Range", "bytes 3-8/9")
                            when {
                                retry.get() -> part.setBody("456789")
                                mode == "chunked" -> part.setChunkedBody("45", 2)
                                mode == "fixed" -> part.setBody("45").setHeader("Content-Length", 6)
                                    .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)
                                else -> MockResponse().setResponseCode(416)
                            }
                        }
                        else -> {
                            fullRequests.incrementAndGet()
                            MockResponse().setResponseCode(503)
                        }
                    }
                }
                val task = DownloadTask(url, target.path)
                task.download()
                assertTrue(task.getState() is NodeState.Failed)
                assertEquals(if (mode == "fallback") 1 else 0, fullRequests.get())
                assertArrayEquals(saved, checkpoint.readBytes())
                assertFalse(target.exists())
                retry.set(true)
                task.download()
                assertEquals(NodeState.Completed, task.getState())
                assertEquals("123456789", target.readText())
            }
        }
    }

    @Test fun sequentialProgressCoalescesReadsAndFlushesTheLastBytesEvenOnFailure() = runBlocking {
        withTimeout(8000) {
            val payload = ByteArray(3 * 1024 * 1024 + 37)
            for (truncate in listOf(false, true)) {
                val response = MockResponse().setBody(Buffer().write(payload))
                if (truncate) response.setHeader("Content-Length", payload.size + 1)
                    .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)
                server.enqueue(response)
                val reports = mutableListOf<Long>()
                val transfer = RangeTransfer(OkHttpClient(), server.url("/full").toString(), emptyMap(),
                    DownloadTree(DownloadConfig(maxConcurrentRequests = 1)), File(directory.root, "body"), {}, { count, _, _ -> reports.add(count) })
                val result = runCatching { transfer.download() }
                if (truncate) assertTrue(result.exceptionOrNull() is IOException) else result.getOrThrow()
                assertEquals(0L, reports.first())
                assertEquals(payload.size.toLong(), reports.last())
                assertTrue(reports.zipWithNext().all { (a, b) -> b > a })
                assertTrue("reports: ${reports.size}", reports.size in 2..50)
            }
        }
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
            val first = DownloadTask(url, target.path, config = config)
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
                            .setHeader(OssCrc64.HEADER, "8210113651987602450")
                    }
                    bounds(req) == 0..0 -> part(0..0).setHeader(OssCrc64.HEADER, "4146849319335415756")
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

    @Test fun wholeBody206UsesMd5WhilePartialProbeMd5IsIgnored() = runBlocking {
        val valid = "JfnnlDI7RTiF9RgfG2JNCw=="
        val wrong = "AAAAAAAAAAAAAAAAAAAAAA=="
        withTimeout(5000) {
            for (correct in listOf(false, true)) {
                server.enqueue(MockResponse().setResponseCode(206).setHeader("ETag", tag)
                    .setHeader("Content-Range", "bytes 0-0/9").setHeader("Content-MD5", wrong)
                    .setHeader(OssCrc64.HEADER, "invalid").setBody("1"))
                server.enqueue(MockResponse().setResponseCode(206).setHeader("ETag", tag)
                    .setHeader("Content-Range", "bytes 0-8/9").setHeader("Content-MD5", if (correct) valid else wrong)
                    .setHeader(OssCrc64.HEADER, "11051210869376104954").setBody("123456789"))
                val target = File(directory.root, "full-range").apply { writeText("previous") }
                val task = DownloadTask(server.url("/range").toString(), target.path, config = config)
                task.download()
                if (correct) {
                    assertEquals(NodeState.Completed, task.getState())
                    assertEquals("123456789", target.readText())
                } else {
                    val failure = task.getState() as NodeState.Failed
                    assertTrue(failure.cause.message!!.contains("MD5"))
                    assertEquals("previous", target.readText())
                }
            }
        }
    }

    @Test fun md5ReadFailureKeepsRangesForRetry() = runBlocking {
        withTimeout(5000) {
            val url = server.url("/retry-verification").toString()
            val target = File(directory.root, "retry-md5").apply { writeText("previous") }
            val temp = File(FilePathUtils.getTempFileName(target.path, null)).also { it.parentFile!!.mkdirs() }
            val plan = DownloadSegments.open(temp, Representation(url, tag, 9))
            plan.remember(FileChecksum.Md5("JfnnlDI7RTiF9RgfG2JNCw=="))
            temp.writeText("123456789")
            plan.saveTestOffset(temp, plan.segments.single(), 9)
            val task = DownloadTask(url, target.path)
            dispatch {
                MockResponse().setResponseCode(206).setHeader("ETag", tag)
                    .setHeader("Content-Range", "bytes 0-0/9").setBody("1")
            }
            try {
                temp.setReadable(false, false)
                org.junit.Assume.assumeFalse("requires file read permissions to be enforced", temp.canRead())
                task.download()
                val cause = (task.getState() as NodeState.Failed).cause
                assertTrue(cause is IOException && cause !is ChecksumMismatch)
                assertTrue(temp.exists())
                assertTrue(DownloadSegments.checkpoint(temp).isFile)
                assertEquals("previous", target.readText())
            } finally {
                temp.setReadable(true)
            }
            task.download()
            assertEquals(NodeState.Completed, task.getState())
            assertEquals("123456789", target.readText())
            assertEquals(2, server.requestCount) // Only the two version probes.
        }
    }

    @Test fun completeResponseUsesContentMd5EvenWithInvalidCrc64() = runBlocking {
        val target = File(directory.root, "full-md5")
        val validMd5 = "JfnnlDI7RTiF9RgfG2JNCw==" // MD5 of "123456789", Base64.
        for (correct in listOf(false, true)) {
            target.writeText("previous")
            server.enqueue(MockResponse().setBody("123456789")
                .setHeader("Content-MD5", if (correct) validMd5 else "AAAAAAAAAAAAAAAAAAAAAA==")
                .setHeader(OssCrc64.HEADER, if (correct) "invalid" else "11051210869376104954"))
            val task = DownloadTask(server.url("/full").toString(), target.path)
            task.download()
            if (correct) {
                assertEquals(NodeState.Completed, task.getState())
                assertEquals("123456789", target.readText())
            } else {
                assertTrue(task.getState() is NodeState.Failed)
                assertEquals("previous", target.readText())
            }
        }
    }

    @Test fun rangedDownloadWithExpectedMd5IgnoresProbeAndPartCrc64() = runBlocking {
        dispatch { req ->
            val range = bounds(req)
            part(range).setHeader(OssCrc64.HEADER, if (range == 0..0) "invalid" else "0")
        }
        val target = File(directory.root, "range-md5")
        val md5 = okio.ByteString.of(*bytes).md5().hex()
        val task = DownloadTask(server.url("/range").toString(), target.path, md5, config)
        withTimeout(8000) { task.download() }
        assertEquals(NodeState.Completed, task.getState())
        assertArrayEquals(bytes, target.readBytes())
    }

    @Test fun sequentialCrc64ChecksUnsignedValueBeforePublishing() = runBlocking {
        val target = File(directory.root, "sequential-crc")
        val expected = "11051210869376104954" // CRC-64/XZ check vector for "123456789".
        for (header in listOf("1", "invalid", "18446744073709551616", expected)) {
            target.writeText("original")
            server.enqueue(MockResponse().setBody("123456789").setHeader(OssCrc64.HEADER, header))
            val task = DownloadTask(server.url("/crc").toString(), target.path)
            task.download()
            if (header == expected) {
                assertEquals(NodeState.Completed, task.getState())
                assertEquals("123456789", target.readText())
            } else {
                assertTrue(task.getState() is NodeState.Failed)
                assertEquals("original", target.readText())
                assertFalse(task.isTempFileExists())
            }
        }
    }

    @Test fun restoredRangesVerifySavedCrcEvenWhenNewProbeOmitsHeader() = runBlocking {
        val url = server.url("/restored").toString()
        val target = File(directory.root, "restored").apply { writeText("previous") }
        val temp = File(FilePathUtils.getTempFileName(target.path, null)).also { it.parentFile!!.mkdirs() }
        val plan = DownloadSegments.open(temp, Representation(url, tag, 9))
        plan.remember(FileChecksum.Crc64(11051210869376104954uL))
        temp.writeText("123456780")
        plan.saveTestOffset(temp, plan.segments.single(), 9)
        server.enqueue(MockResponse().setResponseCode(206).setHeader("ETag", tag)
            .setHeader("Content-Range", "bytes 0-0/9").setBody("1"))
        val task = DownloadTask(url, target.path)
        withTimeout(5000) { task.download() }
        assertTrue(task.getState() is NodeState.Failed)
        assertEquals("previous", target.readText())
        assertFalse(temp.exists())
        assertFalse(DownloadSegments.checkpoint(temp).exists())
    }

    @Test fun rangeCrc64FromProbeOrPartChecksAssembledFile() = runBlocking {
        withTimeout(10000) {
            val valid = "4146849319335415756"
            val cases = listOf(null to valid, valid to null, null to "0", "0" to null, valid to "0")
            for ((probeCrc, segmentCrc) in cases) {
                dispatch { req ->
                    val range = bounds(req)
                    part(range).apply {
                        val crc = when {
                            range == 0..0 -> probeCrc
                            range.first == block -> segmentCrc
                            else -> null
                        }
                        if (crc != null) setHeader(OssCrc64.HEADER, crc)
                    }
                }
                val target = File(directory.root, "range-crc").apply { writeText("previous") }
                val task = DownloadTask(server.url("/ranges").toString(), target.path, config = config)
                task.download()
                if (probeCrc == "0" || segmentCrc == "0") {
                    assertTrue(task.getState() is NodeState.Failed)
                    assertEquals("previous", target.readText())
                    assertFalse(task.isTempFileExists())
                } else {
                    assertEquals(NodeState.Completed, task.getState())
                    assertArrayEquals(bytes, target.readBytes())
                }
            }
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
