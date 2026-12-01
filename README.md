# RxDownloader

基于 Kotlin 协程和 OkHttp 的 Android 下载库。支持 HTTP 断点续传、MD5 校验、自定义请求头和分组并发下载。任务与分组都通过只读 `StateFlow` 提供状态和进度。

## 分组下载

```kotlin
val group = Downloader.findOrCreateDownloadGroup("assets", limit = 3)
val task = group.addTask(url, File(filesDir, "asset.zip").path, weight = 2f)

lifecycleScope.launch {
    repeatOnLifecycle(Lifecycle.State.STARTED) {
        launch { group.progressFlow.collect { renderProgress(it.progress) } }
        launch { task.stateFlow.collect { renderState(it.state, it.exception) } }
    }
}
group.start()
```

`weight` 决定任务在分组总进度中的占比。进度范围为 0–100。新收集者会立即收到最新值，慢速收集者可能跳过中间值。下载失败时，`stateFlow.value` 包含 `State.ERROR` 和异常。

`group.stop()` 暂停正在下载和排队的任务，保留临时文件。`group.start()` 继续未完成的任务。下载组运行期间也可以添加任务。使用完毕可调用 `Downloader.destroyGroup("assets")` 取消任务并移除分组。页面停止收集时，分组可以继续下载。

## 单任务下载

```kotlin
val task = DownloadTask().apply { create(url, File(filesDir, "asset.zip").path) }
lifecycleScope.launch {
    task.download()
    when (task.stateFlow.value.state) {
        State.SUCCESS -> openFile(task.localFileName)
        State.ERROR -> showError(task.stateFlow.value.exception)
    }
}
```

`download()` 挂起等待任务结束，网络和文件操作在 IO 调度器执行。也可用 `task.start(lifecycleScope)` 取得 `Job`，通过 `job.cancel()` 或 `task.stop()` 取消下载。已有任务运行时，重复启动会复用当前任务。原有的模块名和包名保留，曾经订阅状态或进度的调用方可以改为收集 `stateFlow` 或 `progressFlow`。
