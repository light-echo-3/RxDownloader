package com.wuzhu.treedownloader

import java.io.*

/** The same sidecar contains either a resumable plan or proof of a published file. */
internal data class PublishedFile(val url: String, val etag: String?, val size: Long, val checksum: FileChecksum) {
    fun save(temp: File) = writeRecord(DownloadSegments.checkpoint(temp)) { out ->
        out.writeInt(MAGIC)
        out.writeUTF(url)
        out.writeUTF(etag.orEmpty())
        out.writeLong(size)
        out.writeChecksum(checksum)
    }

    companion object {
        private const val MAGIC = 0x52585031

        fun read(temp: File): PublishedFile? {
            val file = DownloadSegments.checkpoint(temp)
            if (!file.parentFile!!.exists()) return null
            return file.openIfPresent()?.use { stream ->
                val input = DataInputStream(stream.buffered())
                try {
                    if (input.readInt() != MAGIC) return null
                    val url = input.readUTF()
                    val etag = input.readUTF().ifEmpty { null }
                    val size = input.readLong()
                    val checksum = input.readChecksum() ?: return null
                    if (size < 0 || checksum == FileChecksum.Crc64(null) || input.read() != -1) return null
                    PublishedFile(url, etag, size, checksum)
                } catch (_: EOFException) {
                    null
                } catch (_: UTFDataFormatException) {
                    null
                } catch (_: InvalidRecord) {
                    null
                }
            }
        }
    }
}

internal class InvalidRecord : IOException()

internal fun DataOutputStream.writeChecksum(value: FileChecksum?) {
    when (value) {
        null -> writeByte(0)
        is FileChecksum.Md5 -> {
            writeByte(2)
            writeUTF(value.base64)
        }
        is FileChecksum.Crc64 -> {
            if (value.value == null) writeByte(3) else {
                writeByte(1)
                writeLong(value.value.toLong())
            }
        }
    }
}

internal fun DataInputStream.readChecksum(): FileChecksum? = when (readUnsignedByte()) {
    0 -> null
    1 -> FileChecksum.Crc64(readLong().toULong())
    2 -> FileChecksum.Md5(readUTF())
    3 -> FileChecksum.Crc64(null)
    else -> throw InvalidRecord()
}

internal fun writeRecord(record: File, write: (DataOutputStream) -> Unit) {
    val staging = File(record.path + ".new")
    staging.outputStream().use { file ->
        val output = DataOutputStream(file.buffered())
        write(output)
        output.flush()
        file.fd.sync()
    }
    if (!staging.renameTo(record)) throw IOException("无法替换下载记录：$record")
}

internal fun File.openIfPresent(): FileInputStream? = try {
    inputStream()
} catch (error: FileNotFoundException) {
    // java.io uses this exception for missing files, access failures and directories.
    // A successful parent listing can confirm absence without truncating either file.
    if (exists()) throw error
    val names = absoluteFile.parentFile?.list() ?: throw error
    if (name in names) throw error
    null
}
