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
        plan.saveTestOffset(temp, plan.segments.single(), prefix.size.toLong())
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

    @Test fun siblingCannotCommitFailedWritesWhileCancellationIsPending() {
        val temp = folder.newFile()
        val plan = DownloadSegments.open(temp, version, segmentSizeBytes = 5)
        val (first, second) = plan.segments
        temp.writeText("1234567890")
        assertThrows(IOException::class.java) {
            plan.checkpointWritten(first, first.endExclusive, java.io.FileDescriptor()) { _, _, _ -> fail() }
        }
        java.io.RandomAccessFile(temp, "rw").use { file ->
            assertThrows(IOException::class.java) {
                plan.checkpointWritten(second, second.endExclusive, file.fd) { _, _, _ -> fail() }
            }
        }
        assertEquals(0L, DownloadSegments.open(temp, version).downloaded)
    }

    @Test fun failedRecordReplacementKeepsThePreviousCheckpointUntilReopen() {
        val temp = partial()
        val plan = DownloadSegments.open(temp, version)
        val segment = plan.segments.single()
        temp.appendText("12345")
        val staging = File(DownloadSegments.checkpoint(temp).path + ".new")
        assertTrue(staging.mkdir())
        assertThrows(IOException::class.java) { plan.saveTestOffset(temp, segment, version.size) }
        assertTrue(staging.delete())
        assertThrows(IOException::class.java) { plan.saveTestOffset(temp, segment, version.size) }
        val resumed = DownloadSegments.open(temp, version)
        assertEquals(prefix.size.toLong(), resumed.downloaded)
        resumed.saveTestOffset(temp, resumed.segments.single(), version.size)
        assertEquals(version.size, DownloadSegments.open(temp, version).downloaded)
    }

    @Test fun oneCheckpointPersistsOffsetsFromSeveralSegmentsAndFailedSyncCannotAdvanceIt() {
        val temp = folder.newFile()
        val large = version.copy(size = 4L * 1024 * 1024)
        val plan = DownloadSegments.open(temp, large, large.size / 2)
        val (first, second) = plan.segments
        val half = ByteArray(512 * 1024)
        java.io.RandomAccessFile(temp, "rw").use { file ->
            file.write(half)
            plan.checkpointWritten(first, half.size.toLong(), file.fd) { _, _, _ -> }
            file.seek(second.start)
            file.write(half)
            plan.checkpointWritten(second, second.start + half.size, file.fd) { _, _, _ -> }
        }
        val persisted = DownloadSegments.open(temp, large)
        assertEquals(listOf(half.size.toLong(), second.start + half.size), persisted.segments.map { it.nextOffset })
        val before = DownloadSegments.checkpoint(temp).readBytes()
        assertThrows(IOException::class.java) {
            plan.checkpointWritten(first, first.endExclusive, java.io.FileDescriptor()) { _, _, _ -> fail() }
        }
        assertArrayEquals(before, DownloadSegments.checkpoint(temp).readBytes())
        assertEquals(persisted.snapshot(), plan.snapshot())
    }

    private fun assertRebuilt(temp: File, nextVersion: Representation) {
        assertEquals(0L, DownloadSegments.open(temp, nextVersion).downloaded)
        assertEquals(0L, temp.length())
        assertEquals(nextVersion, DownloadSegments.open(temp, nextVersion).version)
    }
}

internal fun DownloadSegments.saveTestOffset(temp: File, segment: DownloadSegment, offset: Long) {
    java.io.RandomAccessFile(temp, "rw").use { file ->
        checkpointWritten(segment, offset, file.fd) { _, _, _ -> }
        flush(file.fd) { _, _, _ -> }
    }
}
