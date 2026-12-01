package com.wuzhu.rx.downloader.model

import androidx.annotation.Keep
import com.wuzhu.rx.downloader.DownloadGroup

/**
 * @author Hdq on 2021/9/8.
 */
@Keep
data class GroupProgressModel @JvmOverloads constructor(
    val group: DownloadGroup,
    val progress: Float = 0f,//范围 0 - 100
)
