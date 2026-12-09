# RxDownloader

基于 Kotlin 协程和 OkHttp 的 Android 下载库，支持 HTTP 断点续传、MD5 校验、自定义请求头和嵌套下载组。

## 下载树

```kotlin
val root = Downloader.findOrCreateDownloadGroup("assets", limit = 3)
val images = root.addGroup("images")
val icons = images.addGroup("icons")
val task = icons.addTask(url, File(filesDir, "icon.png").path)

lifecycleScope.launch {
    repeatOnLifecycle(Lifecycle.State.STARTED) {
        root.snapshot.collect { value ->
            renderProgress(value.downloadedBytes, value.totalBytes, value.progressPercent)
        }
    }
}
root.start()
```

任务和分组都实现 `INode`。通过 `parent` 和 `children` 遍历树，通过 `snapshot` 观察状态和字节数。分组累加子树中的文件大小和已下载字节数。任一文件的总大小未知时，总大小和百分比均为 `null`。空分组的大小为零，状态为 `Idle`，不影响其他文件的完成判定。

分组中有任务运行或排队时，分别优先报告 `Running`、`Queued`。其余情况依次报告失败（含异常）、暂停、尚未启动或全部完成。

`root.start()` 启动整棵树；在运行的分组中新增任务会自动排队。所有后代共享根组的并发上限。`images.stop()` 只暂停该子树，保留临时文件；`images.start()` 恢复下载。`images.destroy()` 将子树从父组移除。使用完根组后，调用 `Downloader.destroyGroup("assets")` 清理注册项并取消下载。

## 单任务下载

```kotlin
val task = DownloadTask(url, File(filesDir, "asset.zip").path)
lifecycleScope.launch {
    task.download()
    when (val state = task.getState()) {
        NodeState.Completed -> openFile(task.localFileName)
        is NodeState.Failed -> showError(state.cause)
        else -> Unit
    }
}
```

`download()` 挂起等待任务结束。也可用 `task.start(lifecycleScope)` 取得 `Job`，通过 `job.cancel()` 或 `task.stop()` 暂停下载。
