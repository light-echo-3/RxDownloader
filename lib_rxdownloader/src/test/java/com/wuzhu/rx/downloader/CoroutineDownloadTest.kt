package com.wuzhu.rx.downloader

import com.wuzhu.rx.downloader.model.State
import com.wuzhu.rx.downloader.utils.FilePathUtils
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
import java.util.concurrent.atomic.AtomicInteger

class CoroutineDownloadTest {
    @get:Rule val folder = TemporaryFolder()
    private val server = MockWebServer()
    private val group = DownloadGroup(1)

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

    @Test fun pauseAndImmediatelyResumeWithAQueuedTask() = runBlocking {
        withTimeout(8000) {
            val payload = ByteArray(65536) { (it % 251).toByte() }
            val requests = AtomicInteger()
            val queuedRequests = AtomicInteger()
            val resumedAt = AtomicInteger()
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
                        val start = request.getHeader("Range")!!.removePrefix("bytes=").removeSuffix("-").toInt()
                        resumedAt.set(start)
                        MockResponse().setResponseCode(206)
                            .setHeader("Content-Range", "bytes $start-${payload.lastIndex}/${payload.size}")
                            .setBody(Buffer().write(payload, start, payload.size - start))
                    }
                }
            }
            val first = group.addTask(url("first"), file("first").path)
            group.start()
            first.progressFlow.first { it.progress > 0 }
            val second = group.addTask(url("second"), file("second").path, weight = 3f)
            val partial = first.progressFlow.value
            assertEquals(partial.progress / 4, group.getProgress(), 0.001f)

            group.stop()
            assertEquals(State.STOPPED, first.getState())
            assertEquals(State.STOPPED, second.getState())
            assertEquals(0, queuedRequests.get())
            assertFalse(file("first").exists())
            group.start()
            group.stateFlow.first { it.state == State.SUCCESS }
            assertArrayEquals(payload, file("first").readBytes())
            assertTrue(resumedAt.get() in 1..8192)
            assertEquals(2, requests.get())
            assertEquals(1, queuedRequests.get())
            assertTrue(partial.progress < 100f)
            assertEquals(100f, group.progressFlow.value.progress, 0f)
        }
    }

    @Test fun cancellingCallerInterruptsBlockedHttpRequest() = runBlocking {
        withTimeout(5000) {
            val entered = CompletableDeferred<Unit>()
            respond {
                entered.complete(Unit)
                MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
            }
            val task = DownloadTask().apply { create(url("blocked"), file("blocked").path) }
            val caller = launch { task.download() }
            entered.await()
            caller.cancelAndJoin()
            assertEquals(State.STOPPED, task.getState())
            assertFalse(file("blocked").exists())
        }
    }

    @Test fun errorReleasesPermitAndRetryHandlesServerIgnoringRange() = runBlocking {
        withTimeout(5000) {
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
            File(FilePathUtils.getTempFileName(target.path, null)).writeBytes(ByteArray(100))
            val retry = group.addTask(url("retry"), target.path)
            group.addTask(url("ok"), file("ok").path)
            group.start()
            assertNotNull(group.stateFlow.first { it.state == State.ERROR }.exception)
            assertTrue(file("ok").exists())
            assertSame(retry, group.addTask(url("retry"), target.path))
            group.stateFlow.first { it.state == State.SUCCESS }
            assertArrayEquals(payload, target.readBytes())
            assertNull(retry.stateFlow.value.exception)
        }
    }

    @Test fun startsQueuedTasksInOrderWithOnePermit() = runBlocking {
        withTimeout(5000) {
            repeat(4) { index ->
                server.enqueue(MockResponse().setBody("file$index"))
                group.addTask(url("file$index"), file("file$index").path)
            }
            group.start()
            group.stateFlow.first { it.state == State.SUCCESS }
            repeat(4) { index -> assertEquals("/file$index", server.takeRequest().path) }
        }
    }

    @Test fun groupDestroyCancelsTwoActiveDownloadsAndOneWaiting() = runBlocking {
        withTimeout(5000) {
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
                assertTrue(tasks.all { it.getState() == State.STOPPED })
                assertFalse(parallel.hasTasks())
            } finally {
                Downloader.destroyGroup(key)
            }
        }
    }

    @Test fun checksumFailureLeavesDestinationIntact() = runBlocking {
        server.enqueue(MockResponse().setBody("wrong"))
        val target = file("existing").apply { writeText("old") }
        val task = DownloadTask().apply {
            create(url("invalid"), target.path)
            md5 = "c1a5298f939e87e8f962a5edfc206918"
        }
        withTimeout(5000) { task.download() }
        assertEquals(State.ERROR, task.getState())
        assertEquals("old", target.readText())
        assertFalse(task.isTempFileExists())
    }
}
