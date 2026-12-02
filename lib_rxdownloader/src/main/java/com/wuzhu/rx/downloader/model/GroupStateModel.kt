package com.wuzhu.rx.downloader.model

import androidx.annotation.Keep
import com.wuzhu.rx.downloader.DownloadGroup

/**
 * @author Hdq on 2021/9/8.
 */
@Keep
data class GroupStateModel @JvmOverloads constructor(
    val group: DownloadGroup,
    @param:State val state: Int = State.PREPARE,
    val exception: Throwable? = null,
) {
    override fun toString(): String {
        return "GroupStateModel::${this.hashCode()}(state=${State.toString(state)})"
    }
}
