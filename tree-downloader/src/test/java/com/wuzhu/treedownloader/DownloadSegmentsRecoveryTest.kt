package com.wuzhu.treedownloader

import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class DownloadSegmentsRecoveryTest {
    @get:Rule val folder = TemporaryFolder()
    private val version = Representation("https://example.test/file", "\"v1\"", 10)
    private val prefix = "saved".toByteArray()

    private fun partial(): File {
        val temp = folder.newFile()
        val plan = DownloadSegments.open(temp, version)
        temp.writeBytes(prefix)
        plan.commit(plan.segments.single(), prefix.size.toLong()) { _, _, _ -> }
        return temp
    }

    @Test fun unreadableCheckpointPreservesBothFilesAndRetryResumes() {
        val temp = partial()
        val checkpoint = DownloadSegments.checkpoint(temp)
        val original = checkpoint.readBytes()
        try {
            assertTrue(checkpoint.setReadable(false, false))
            assumeFalse("requires enforced file permissions", checkpoint.canRead())
            assertThrows(IOException::class.java) { DownloadSegments.open(temp, version) }
            assertArrayEquals(prefix, temp.readBytes())
        } finally {
            checkpoint.setReadable(true)
        }
        assertArrayEquals(original, checkpoint.readBytes())
        val resumed = DownloadSegments.open(temp, version)
        assertEquals(prefix.size.toLong(), resumed.segments.single().nextOffset)
        assertArrayEquals(prefix, temp.readBytes())
    }

    @Test fun checkpointPathThatCannotBeOpenedIsNotRemoved() {
        val temp = partial()
        val checkpoint = DownloadSegments.checkpoint(temp)
        val original = folder.newFile()
        assertTrue(checkpoint.renameTo(original))
        assertTrue(checkpoint.mkdir())
        assertThrows(IOException::class.java) { DownloadSegments.open(temp, version) }
        assertTrue(checkpoint.isDirectory)
        assertArrayEquals(prefix, temp.readBytes())
        assertTrue(checkpoint.delete())
        assertTrue(original.renameTo(checkpoint))
        assertEquals(prefix.size.toLong(), DownloadSegments.open(temp, version).downloaded)
    }

    @Test fun truncatedAndMalformedCheckpointsAreRebuilt() {
        for (bad in listOf(byteArrayOf(0x52, 0x58), byteArrayOf(0x52, 0x58, 0x53, 0x31, 0, 1, 0xff.toByte()))) {
            val temp = partial()
            DownloadSegments.checkpoint(temp).writeBytes(bad)
            assertRebuilt(temp, version)
        }
    }

    @Test fun changedVersionDiscardsOldOffsetsEvenWithSameSize() {
        assertRebuilt(partial(), version.copy(etag = "\"v2\""))
    }

    private fun assertRebuilt(temp: File, nextVersion: Representation) {
        assertEquals(0L, DownloadSegments.open(temp, nextVersion).downloaded)
        assertEquals(0L, temp.length())
        assertEquals(nextVersion, DownloadSegments.open(temp, nextVersion).version)
    }
}
