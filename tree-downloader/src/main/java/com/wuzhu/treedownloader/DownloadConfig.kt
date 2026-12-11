package com.wuzhu.treedownloader

/** Target range size in bytes and simultaneous HTTP requests per root (or standalone task). */
data class DownloadConfig @JvmOverloads constructor(
    val segmentSizeBytes: Long = 512L * 1024,
    val maxConcurrentRequests: Int = 8,
) {
    init {
        require(segmentSizeBytes > 0) { "segmentSizeBytes must be positive" }
        require(maxConcurrentRequests > 0) { "maxConcurrentRequests must be positive" }
    }
}
