package com.wuzhu.treedownloader

import com.wuzhu.treedownloader.utils.FilePathUtils
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds

class CoroutineDownloadTest {
    @get:Rule val folder = TemporaryFolder()
    private val server = MockWebServer()
    private val group = DownloadGroup("root", 1)

    @After fun close() {
        group.destroy()
        server.shutdown()
    }

    private fun url(path: String) = server.url("/$path").toString()
    private fun file(name: String) = File(folder.root, name)
    private fun respond(block: (RecordedRequest) -> MockResponse) {
        server.setDispatcher(object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = block(request)
        })
    }

    @Test fun stagingFilesAndCleanupNeverOverwriteLegacyLookingBusinessFiles(): Unit = runBlocking {
        val target = file("a")
        val business = file("a.tmp.nomd5")
        val adjacentCheckpoint = file("a.tmp.nomd5.ranges").apply { writeText("user checkpoint") }
        server.enqueue(MockResponse().setBody("business"))
        DownloadTask(url("business"), business.path).download()
        server.enqueue(MockResponse().setBody("asset"))
        val task = DownloadTask(url("asset"), target.path)
        task.download()
        assertEquals(NodeState.Completed, task.getState())
        assertEquals("asset", target.readText())
        val temp = File(FilePathUtils.getTempFileName(target.path, null))
        assertEquals(".treedownloader", temp.parentFile!!.name)
        temp.writeText("abandoned")
        assertTrue(Downloader.deleteTempFile(target.path, null))
        assertEquals("business", business.readText())
        assertEquals("user checkpoint", adjacentCheckpoint.readText())
        assertThrows(IllegalArgumentException::class.java) { DownloadTask(url("reserved"), temp.path) }
    }

    @Test fun pausingSequentialDownloadFlushesWrittenBytesToTheGroup() = runBlocking {
        withTimeout(5000.milliseconds) {
            val target = file("pause-before-next-report")
            val length = 65536L
            server.enqueue(MockResponse().setBody(Buffer().write(ByteArray(length.toInt())))
                .setHeader("Content-Length", length * 4))
            val task = group.addTask(url("slow"), target.path)
            val job = task.start()
            val temp = File(FilePathUtils.getTempFileName(target.path, null))
            while (temp.length() != length) delay(5.milliseconds)
            task.stop()
            job.join()
            assertEquals(NodeState.Paused, task.getState())
            assertEquals(length, task.snapshot.value.downloadedBytes)
            assertEquals(length, group.snapshot.value.downloadedBytes)
            assertFalse(target.exists())
        }
    }

    @Test fun completedTaskRechecksTruncationAndEqualLengthReplacement() = runBlocking {
        withTimeout(8000.milliseconds) {
            for (md5 in listOf(null, "25f9e794323b453885f5181f1b624d0b")) {
                val target = file("cache-$md5")
                val original = "123456789"
                val task = DownloadTask(url("A"), target.path, md5)
                server.enqueue(MockResponse().setBody(original))
                task.download()
                val initialRequests = server.requestCount
                if (md5 == null) server.enqueue(MockResponse().setBody(original))
                task.download()
                val revalidationRequests = if (md5 == null) 1 else 0
                assertEquals(initialRequests + revalidationRequests, server.requestCount)
                val timestamp = target.lastModified()
                server.enqueue(MockResponse().setBody("987654321"))
                DownloadTask(url("B"), target.path).download()
                assertTrue(target.setLastModified(timestamp))
                server.enqueue(MockResponse().setBody(original))
                task.download()
                assertEquals(original, target.readText())
                target.writeText("1")
                server.enqueue(MockResponse().setBody(original))
                task.download()
                assertEquals(original, target.readText())
                assertEquals(initialRequests + revalidationRequests + 3, server.requestCount)
            }
        }
    }

    @Test fun legalLongPathsKeepTheFilesystemErrorForAnInvalidDestination() = runBlocking {
        val target = File(file("deep-directory"), "x".repeat(230))
        assertTrue(target.path.length > 200)
        server.enqueue(MockResponse().setBody("long path"))
        val task = DownloadTask(url("long"), target.path)
        task.download()
        assertEquals(NodeState.Completed, task.getState())
        assertEquals("long path", target.readText())
        val invalid = DownloadTask(url("bad-parent"), File(target, "child").path)
        server.enqueue(MockResponse().setBody("child"))
        invalid.download()
        assertTrue((invalid.getState() as NodeState.Failed).cause is IOException)
    }

    @Test fun independentTreesTasksAndCleanupShareActiveFileOwnership() = runBlocking {
        withTimeout(5000.milliseconds) {
            val entered = CompletableDeferred<Unit>()
            respond { request ->
                if (request.path == "/owner") {
                    entered.complete(Unit)
                    MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                } else MockResponse().setBody("new")
            }
            val target = file("owned")
            val alias = File(folder.root, "./owned").path
            val owner = group.addTask(url("owner"), target.path)
            val running = owner.start()
            entered.await()
            val temp = File(FilePathUtils.getTempFileName(target.path, null)).also { it.parentFile!!.mkdirs() }.apply { writeText("saved") }
            val rivalGroup = DownloadGroup("rival")
            try {
                val rival = rivalGroup.addTask(url("rival"), alias)
                assertThrows(IllegalArgumentException::class.java) { DownloadTask(url("sidecar"), temp.path) }
                val standalone = DownloadTask(url("standalone"), alias)
                for (task in listOf(rival, standalone)) {
                    task.download()
                    assertTrue(task.getState() is NodeState.Failed)
                }
                assertFalse(Downloader.deleteTempFile(alias, null))
                assertEquals("saved", temp.readText())
                assertEquals(1, server.requestCount)
                owner.stop()
                running.join()
                assertTrue(Downloader.deleteTempFile(alias, null))
                rival.download()
                assertEquals(NodeState.Completed, rival.getState())
                assertEquals("new", target.readText())
            } finally {
                rivalGroup.destroy()
            }
        }
    }

    @Test fun directRootDestructionUnregistersOnlyThatInstance() {
        val key = "replace-root"
        val first = Downloader.createDownloadGroup(key)
        try {
            first.addGroup(key).destroy()
            DownloadGroup(key).destroy()
            assertSame(first, Downloader.findDownloadGroup(key))
            first.destroy()
            assertNull(Downloader.findDownloadGroup(key))
            val replacement = Downloader.findOrCreateDownloadGroup(key)
            first.destroy()
            assertNotSame(first, replacement)
            assertSame(replacement, Downloader.findDownloadGroup(key))
            replacement.addGroup("usable")
        } finally {
            Downloader.destroyGroup(key)
        }
    }

    @Test fun pauseAndImmediatelyResumeWithAQueuedTask() = runBlocking {
        withTimeout(8000.milliseconds) {
            val payload = ByteArray(65536) { (it % 251).toByte() }
            val requests = AtomicInteger()
            val queuedRequests = AtomicInteger()
            val restartRange = CompletableDeferred<String>()
            respond { request ->
                when {
                    request.path == "/second" -> {
                        queuedRequests.incrementAndGet()
                        MockResponse().setBody("7")
                    }
                    requests.incrementAndGet() == 1 -> MockResponse()
                        .setBody(Buffer().write(payload, 0, 8192))
                        .setHeader("Content-Length", payload.size)
                    else -> {
                        restartRange.complete(request.getHeader("Range")!!)
                        MockResponse().setBody(Buffer().write(payload))
                    }
                }
            }
            val subgroup = group.addGroup("nested").addGroup("assets")
            val first = subgroup.addTask(url("first"), file("first").path)
            group.start()
            first.snapshot.first { it.downloadedBytes > 0 }
            val second = group.addTask(url("second"), file("second").path)
            val partial = first.snapshot.value
            assertNull(group.getProgress())
            assertEquals(partial.downloadedBytes, group.snapshot.value.downloadedBytes)
            assertSame(subgroup, first.parent)
            assertEquals(listOf(first), subgroup.children)

            group.stop()
            assertEquals(NodeState.Paused, first.getState())
            assertEquals(NodeState.Paused, second.getState())
            assertEquals(0, queuedRequests.get())
            assertFalse(file("first").exists())
            group.start()
            group.snapshot.first { it.state == NodeState.Completed }
            assertArrayEquals(payload, file("first").readBytes())
            assertEquals("bytes=0-0", restartRange.await())
            assertEquals(2, requests.get())
            assertEquals(1, queuedRequests.get())
            assertTrue(partial.progressPercent!! < 100)
            assertEquals(100.0, group.getProgress()!!, 0.0)
            assertEquals(payload.size + 1L, group.getSize())
        }
    }

    @Test fun nestedProgressUsesBytesAndIgnoresEmptyGroups() = runBlocking {
        withTimeout(8000.milliseconds) {
            val assets = group.addGroup("assets")
            val nested = assets.addGroup("images")
            val empty = group.addGroup("empty")
            assertEquals(NodeSnapshot(NodeState.Idle, 0, 0), group.snapshot.value)
            server.enqueue(MockResponse().setBody("ab"))
            val small = assets.addTask(url("small"), file("small").path, "187ef4436122d1cc2f40dc2b92f0eba0")
            small.download()
            server.enqueue(MockResponse().setBody("12345678").throttleBody(2, 1, TimeUnit.SECONDS))
            nested.addTask(url("large"), file("large").path)
            assertNull(group.getSize())
            group.start()
            val partial = group.snapshot.first { it.totalBytes == 10L && it.downloadedBytes in 3..9 }
            assertEquals(partial.downloadedBytes * 10.0, partial.progressPercent!!, 0.0)
            val done = group.snapshot.first { it.state == NodeState.Completed }
            assertEquals(NodeSnapshot(NodeState.Completed, 10, 10), done)
            assertEquals(NodeState.Idle, empty.getState())
        }
    }

    @Test fun siblingGroupsCannotWriteToTheSameDestination() {
        val target = file("asset").path
        val first = group.addGroup("first")
        val second = group.addGroup("second")
        first.addTask(url("asset"), target)
        assertThrows(IllegalArgumentException::class.java) { second.addTask(url("other"), target) }
        assertTrue(second.children.isEmpty())
        first.destroy()
        assertSame(second, second.addTask(url("other"), target).parent)
    }

    @Test fun destroyingASubtreeReleasesTheRootPermitForItsSibling() = runBlocking {
        withTimeout(5000.milliseconds) {
            val entered = CompletableDeferred<Unit>()
            respond { request ->
                if (request.path == "/blocked") {
                    entered.complete(Unit)
                    MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                } else MockResponse().setChunkedBody("next", 2)
            }
            group.start()
            val branch = group.addGroup("blocked")
            val leaf = branch.addTask(url("blocked"), file("blocked").path)
            entered.await()
            val sibling = group.addGroup("sibling")
            val next = sibling.addTask(url("next"), file("next").path)
            assertEquals(NodeState.Queued, next.getState())
            branch.destroy()
            assertNull(branch.parent)
            assertNull(leaf.parent)
            assertEquals(listOf(sibling), group.children)
            assertEquals(NodeState.Paused, leaf.getState())
            group.snapshot.first { it.state == NodeState.Completed }
            assertEquals(4L, group.getSize())
            assertEquals("next", file("next").readText())
        }
    }

    @Test fun cancellingFirstWaiterAndObserverLeavesSharedDownloadRunning() = runBlocking {
        withTimeout(8000.milliseconds) {
            val entered = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            respond {
                entered.complete(Unit)
                release.await(5, TimeUnit.SECONDS)
                MockResponse().setBody("shared")
            }
            val task = group.addTask(url("shared"), file("shared").path)
            try {
                val first = launch { task.download() }
                entered.await()
                val second = launch(start = CoroutineStart.UNDISPATCHED) { task.download() }
                val observer = launch(start = CoroutineStart.UNDISPATCHED) {
                    task.snapshot.first { it.state == NodeState.Completed }
                }
                val otherObserver = async(start = CoroutineStart.UNDISPATCHED) {
                    task.snapshot.first { it.state == NodeState.Completed }
                }
                first.cancelAndJoin()
                observer.cancelAndJoin()
                assertEquals(NodeState.Running, task.getState())
                assertTrue(second.isActive)
                release.countDown()
                second.join()
                assertEquals(6L, otherObserver.await().downloadedBytes)
                assertEquals("shared", file("shared").readText())
                assertEquals(1, server.requestCount)
            } finally {
                release.countDown()
            }
        }
    }

    @Test fun concurrentStartsAndStopsAreIdempotentForQueuedAndRunningTasks() = runBlocking {
        withTimeout(8000.milliseconds) {
            val entered = CompletableDeferred<Unit>()
            respond { request ->
                if (request.path == "/first" && !entered.isCompleted) {
                    entered.complete(Unit)
                    MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                } else MockResponse().setBody("ok")
            }
            val branch = group.addGroup("branch")
            val first = branch.addTask(url("first"), file("first").path)
            val queued = group.addTask(url("second"), file("second").path)
            first.stop()
            assertEquals(NodeState.Idle, first.getState())

            val gate = CompletableDeferred<Unit>()
            val starts = List(16) { async(Dispatchers.Default) { gate.await(); first.start() } }
            gate.complete(Unit)
            val jobs = starts.awaitAll()
            assertTrue(jobs.all { it === jobs.first() })
            entered.await()
            group.start()
            assertEquals(NodeState.Queued, queued.getState())
            val pausedRun = queued.start()
            queued.stop()
            pausedRun.join()
            assertEquals(NodeState.Running, group.getState())
            group.start()
            assertEquals(NodeState.Queued, queued.getState())
            val queuedJob = queued.start()
            assertNotSame(pausedRun, queuedJob)

            val stopGate = CompletableDeferred<Unit>()
            val stops = List(16) { launch(Dispatchers.Default) { stopGate.await(); group.stop() } }
            stopGate.complete(Unit)
            stops.joinAll()
            jobs.first().join()
            queuedJob.join()
            assertEquals(1, server.requestCount)
            assertEquals(NodeState.Paused, first.getState())
            assertEquals(NodeState.Paused, queued.getState())

            group.start()
            group.snapshot.first { it.state == NodeState.Completed }
            val finished = first.start()
            finished.join()
            first.start().join()
            assertEquals(5, server.requestCount)
            group.stop()
            assertEquals(NodeState.Completed, first.getState())
            assertEquals(5, server.requestCount)
            assertTrue(file("first").delete())
            val newRun = first.start()
            assertNotSame(finished, newRun)
            newRun.join()
            assertEquals("ok", file("first").readText())
            assertEquals(6, server.requestCount)
        }
    }

    @Test fun errorReleasesPermitAndRetryHandlesServerIgnoringRange() = runBlocking {
        withTimeout(5000.milliseconds) {
            val requests = AtomicInteger()
            val payload = "new content".toByteArray()
            respond {
                when {
                    it.path == "/ok" -> MockResponse().setBody("ok")
                    requests.incrementAndGet() == 1 -> MockResponse().setResponseCode(503)
                    else -> MockResponse().setBody(Buffer().write(payload))
                }
            }
            val target = file("retry")
            File(FilePathUtils.getTempFileName(target.path, null)).also { it.parentFile!!.mkdirs() }.writeBytes(ByteArray(100))
            val retry = group.addTask(url("retry"), target.path)
            group.addTask(url("ok"), file("ok").path)
            group.start()
            group.snapshot.first { it.state is NodeState.Failed }
            assertTrue(file("ok").exists())
            retry.start()
            group.snapshot.first { it.state == NodeState.Completed }
            assertArrayEquals(payload, target.readBytes())
            assertEquals(NodeState.Completed, retry.getState())
        }
    }

    @Test fun startsQueuedTasksInOrderWithOnePermit() = runBlocking {
        withTimeout(5000.milliseconds) {
            repeat(4) { index ->
                server.enqueue(MockResponse().setBody("file$index"))
                group.addTask(url("file$index"), file("file$index").path)
            }
            group.start()
            group.snapshot.first { it.state == NodeState.Completed }
            repeat(4) { index -> assertEquals("/file$index", server.takeRequest().path) }
        }
    }

    @Test fun groupDestroyCancelsTwoActiveDownloadsAndOneWaiting() = runBlocking {
        withTimeout(5000.milliseconds) {
            val requests = AtomicInteger()
            val twoActive = CompletableDeferred<Unit>()
            respond {
                if (requests.incrementAndGet() == 2) twoActive.complete(Unit)
                MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
            }
            val key = "parallel"
            val parallel = Downloader.createDownloadGroup(key, limit = 2)
            try {
                val tasks = (1..3).map { parallel.addTask(url("file$it"), file("file$it").path) }
                parallel.start()
                twoActive.await()
                Downloader.destroyGroup(key)
                assertNull(Downloader.findDownloadGroup(key))
                assertEquals(2, requests.get())
                assertTrue(tasks.all { it.getState() == NodeState.Paused })
                assertTrue(parallel.children.isEmpty())
            } finally {
                Downloader.destroyGroup(key)
            }
        }
    }

    @Test fun checksumFailureLeavesDestinationIntact() = runBlocking {
        server.enqueue(MockResponse().setBody("wrong"))
        val target = file("existing").apply { writeText("old") }
        val task = DownloadTask(url("invalid"), target.path, "c1a5298f939e87e8f962a5edfc206918")
        withTimeout(5000.milliseconds) { task.download() }
        assertTrue(task.getState() is NodeState.Failed)
        assertEquals("old", target.readText())
        assertFalse(task.isTempFileExists())
    }
}
