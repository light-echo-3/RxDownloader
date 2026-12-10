package com.wuzhu.treedownloader

/** Target range size in bytes and simultaneous HTTP requests per root (or standalone task). */
data class DownloadConfig @JvmOverloads constructor(
    val segmentSizeBytes: Long = 8L * 1024 * 1024,
    val maxConcurrentRequests: Int = 4,
) {
    init {
        require(segmentSizeBytes > 0) { "segmentSizeBytes must be positive" }
        require(maxConcurrentRequests > 0) { "maxConcurrentRequests must be positive" }
    }
}
