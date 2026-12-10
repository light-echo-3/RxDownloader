package com.wuzhu.treedownloader

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile

class PublishedFileTest {
    @get:Rule val directory = TemporaryFolder()
    private val server = MockWebServer()
    private val target get() = File(directory.root, "target")
    private val temp get() = DownloadFiles(target.path, null).temp
    private val tag = "\"one\""
    private val payload = "123456789"
    private val digest = ByteString.encodeUtf8(payload).md5()

    @After fun close() = server.shutdown()

    private suspend fun download(header: String = "first", md5: String? = null, path: String = "/asset"): DownloadTask {
        val task = DownloadTask(server.url(path).toString(), target.path, md5)
        task.addHeader("Authorization", header)
        task.download()
        return task
    }

    private fun range(start: Int, end: Int) = MockResponse().setResponseCode(206)
        .setHeader("ETag", tag)
        .setHeader("Content-Range", "bytes $start-$end/9")
        .setBody(payload.substring(start, end + 1))

    @Test fun publishedRangesReuseWithCurrentHeadersAndPersistOnlyRepresentationMetadata() = runBlocking {
        server.enqueue(range(0, 0))
        server.enqueue(range(0, 8))
        assertEquals(NodeState.Completed, download("private-token-one").getState())
        repeat(2) { server.takeRequest() }
        val record = PublishedFile.read(temp)!!
        assertEquals(server.url("/asset").toString(), record.url)
        assertEquals(tag, record.etag)
        assertEquals(9L, record.size)
        assertEquals(FileChecksum.Md5(digest.base64()), record.checksum)
        assertFalse(DownloadSegments.checkpoint(temp).readText(Charsets.ISO_8859_1).contains("private-token"))

        server.enqueue(MockResponse().setResponseCode(304).setHeader("ETag", tag)
            .setHeader(OssCrc64.HEADER, "11051210869376104954"))
        assertEquals(SegmentProgress.Cached, download("private-token-two").segmentProgress.value)
        val check = server.takeRequest()
        assertEquals("private-token-two", check.getHeader("Authorization"))
        assertEquals(tag, check.getHeader("If-None-Match"))
        assertEquals(3, server.requestCount)

        server.enqueue(MockResponse().setBody("abcdefghi").setHeader("ETag", "\"two\""))
        assertEquals(NodeState.Completed, download("private-token-three").getState())
        assertEquals("abcdefghi", target.readText())
        assertEquals("\"two\"", PublishedFile.read(temp)!!.etag)
        assertEquals(4, server.requestCount)
    }

    @Test fun sequentialFileReusesByRemoteChecksumOrCallerMd5ButNeverBySizeAlone() = runBlocking {
        val response = { MockResponse().setBody(payload).setHeader("Content-MD5", digest.base64()) }
        server.enqueue(response())
        assertEquals(NodeState.Completed, download(md5 = digest.hex()).getState())
        assertNull(PublishedFile.read(temp)!!.etag)
        assertEquals(SegmentProgress.Cached, download(md5 = digest.hex()).segmentProgress.value)
        assertEquals(1, server.requestCount)

        server.enqueue(response())
        assertEquals(SegmentProgress.Cached, download("fresh").segmentProgress.value)
        server.enqueue(MockResponse().setBody("abcdefghi").setHeader("ETag", "W/\"weak\""))
        assertEquals(SegmentProgress.Sequential, download().segmentProgress.value)
        assertEquals("abcdefghi", target.readText())
        server.enqueue(MockResponse().setResponseCode(503))
        assertTrue(download().getState() is NodeState.Failed)
        assertEquals("abcdefghi", target.readText())
    }

    @Test fun matchingRemoteVersionStillChecksLocalBytesAndFinalRedirectUrl() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/first"))
        server.enqueue(MockResponse().setBody(payload).setHeader("ETag", tag))
        download()
        assertEquals(server.url("/first").toString(), PublishedFile.read(temp)!!.url)
        target.writeText("bad bytes")
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/first"))
        server.enqueue(MockResponse().setResponseCode(304).setHeader("ETag", tag))
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/first"))
        server.enqueue(MockResponse().setBody(payload).setHeader("ETag", tag))
        assertEquals(NodeState.Completed, download().getState())
        assertEquals(payload, target.readText())
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/other"))
        server.enqueue(MockResponse().setBody("new bytes").setHeader("ETag", tag))
        assertEquals(SegmentProgress.Sequential, download().segmentProgress.value)
        assertEquals("new bytes", target.readText())
        assertEquals(server.url("/other").toString(), PublishedFile.read(temp)!!.url)
    }

    @Test fun allRangesWrittenBeforeVerificationCannotMarkOldTargetComplete() = runBlocking {
        target.writeText("old bytes")
        temp.parentFile!!.mkdirs()
        val plan = DownloadSegments.open(temp, Representation(server.url("/asset").toString(), tag, 9))
        plan.remember(FileChecksum.Md5(digest.base64()))
        temp.writeText("bad bytes")
        plan.commit(plan.segments.single(), 9) { _, _, _ -> }
        assertNull(PublishedFile.read(temp))
        server.enqueue(range(0, 0))
        assertTrue(download().getState() is NodeState.Failed)
        assertEquals("old bytes", target.readText())
        assertNull(PublishedFile.read(temp))
    }

    @Test fun missingCompletionRecordAfterRenameRecoversWithoutTrustingTheTarget() = runBlocking {
        temp.parentFile!!.mkdirs()
        val staging = File(DownloadSegments.checkpoint(temp).path + ".new")
        assertTrue(staging.mkdir()) // Simulate an I/O failure between publication and recording it.
        server.enqueue(MockResponse().setBody(payload).setHeader("ETag", tag))
        assertTrue(download().getState() is NodeState.Failed)
        assertEquals(payload, target.readText())
        assertNull(PublishedFile.read(temp))
        assertTrue(staging.delete())
        server.enqueue(MockResponse().setBody("new bytes").setHeader("ETag", "\"two\""))
        assertEquals(NodeState.Completed, download().getState())
        assertEquals("new bytes", target.readText())
        assertEquals("\"two\"", PublishedFile.read(temp)!!.etag)
    }

    @Test fun renameFailureKeepsVerifiedRangesForRetryAndNeverWritesCompletionEarly() = runBlocking {
        assertTrue(target.mkdir())
        server.enqueue(range(0, 0))
        server.enqueue(range(0, 8))
        assertTrue(download().getState() is NodeState.Failed)
        assertNull(PublishedFile.read(temp))
        assertEquals(payload, temp.readText())
        assertTrue(target.delete())
        server.enqueue(range(0, 0))
        assertEquals(NodeState.Completed, download().getState())
        assertEquals(payload, target.readText())
        assertEquals(tag, PublishedFile.read(temp)!!.etag)
        assertEquals(3, server.requestCount)
    }

    @Test fun rangedProbeConfirmsCrcButWeakNotModifiedCannotConfirmVersion() = runBlocking {
        val crc = "11051210869376104954"
        server.enqueue(range(0, 0).setHeader(OssCrc64.HEADER, crc))
        server.enqueue(range(0, 8))
        download()
        assertEquals(FileChecksum.Crc64(crc.toULong()), PublishedFile.read(temp)!!.checksum)
        server.enqueue(range(0, 0).removeHeader("ETag").setHeader(OssCrc64.HEADER, crc))
        assertEquals(SegmentProgress.Cached, download("rotated").segmentProgress.value)
        server.enqueue(MockResponse().setResponseCode(304).setHeader("ETag", "W/\"one\""))
        server.enqueue(MockResponse().setBody("new bytes"))
        assertEquals(NodeState.Completed, download().getState())
        assertEquals("new bytes", target.readText())
        assertEquals(5, server.requestCount)
    }

    @Test fun truncatedChecksumTrailerNeverBecomesAnUncheckedRecord() = runBlocking {
        temp.parentFile!!.mkdirs()
        val version = Representation(server.url("/asset").toString(), tag, 9)
        val plan = DownloadSegments.open(temp, version)
        plan.remember(FileChecksum.Crc64(11051210869376104954uL))
        temp.writeText("bad bytes")
        plan.commit(plan.segments.single(), 9) { _, _, _ -> }
        RandomAccessFile(DownloadSegments.checkpoint(temp), "rw").use { it.setLength(it.length() - 9) }
        server.enqueue(range(0, 0))
        server.enqueue(range(0, 8))
        assertEquals(NodeState.Completed, download().getState())
        assertEquals(payload, target.readText())
        assertEquals(2, server.requestCount)
    }
}
