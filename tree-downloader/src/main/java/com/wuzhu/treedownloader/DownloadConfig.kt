package com.wuzhu.treedownloader

/** 下载树的传输配置。 */
data class DownloadConfig @JvmOverloads constructor(
    /** 单文件的目标块大小，单位为字节。默认使用一个块；调小此值可对支持 Range 且提供强 ETag 的大文件分块。 */
    val segmentSizeBytes: Long = Long.MAX_VALUE,
    /** 整棵下载树同时执行的 HTTP 请求数上限，默认 8。所有子组、文件和分块共享此上限。 */
    val maxConcurrentRequests: Int = 8,
    /** 整棵下载树共享的文件数据下载速率上限，单位为字节/秒。默认值 null 表示不限速。 */
    val maxBytesPerSecond: Long? = null,
) {
    init {
        require(maxBytesPerSecond == null || maxBytesPerSecond > 0) { "maxBytesPerSecond must be positive" }
        require(segmentSizeBytes > 0) { "segmentSizeBytes must be positive" }
        require(maxConcurrentRequests > 0) { "maxConcurrentRequests must be positive" }
    }
}
