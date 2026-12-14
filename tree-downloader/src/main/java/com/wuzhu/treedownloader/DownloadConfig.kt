package com.wuzhu.treedownloader

/** By default each file uses one resumable range. Set a smaller target size to enable splitting. */
data class DownloadConfig @JvmOverloads constructor(
    val segmentSizeBytes: Long = Long.MAX_VALUE,
    val maxConcurrentRequests: Int = 8,
) {
    init {
        require(segmentSizeBytes > 0) { "segmentSizeBytes must be positive" }
        require(maxConcurrentRequests > 0) { "maxConcurrentRequests must be positive" }
    }
}
