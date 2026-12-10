package com.wuzhu.treedownloader

/** 下载方式和最近一次已保存的分块断点。 */
sealed interface SegmentProgress {
    object Pending : SegmentProgress
    object Probing : SegmentProgress
    object Sequential : SegmentProgress
    object Cached : SegmentProgress
    data class Ranges(val segments: List<SegmentSnapshot>) : SegmentProgress
}

/** 字节区间为 [start, endExclusive)，nextOffset 是下次续传的位置。 */
data class SegmentSnapshot(val start: Long, val endExclusive: Long, val nextOffset: Long) {
    val downloadedBytes: Long get() = nextOffset - start
    val totalBytes: Long get() = endExclusive - start
}
