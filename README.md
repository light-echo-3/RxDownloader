# TreeDownloader

基于 Kotlin 协程和 OkHttp 的 Android 下载库，支持 HTTP 断点续传、MD5 校验、自定义请求头和嵌套下载组。

## Android Demo

打开示例应用，点击 **下载文件夹**，即可下载 `oss://tietie-static-res/games/game/test/` 的示例清单。每个子目录对应一个下载组，每个文件对应一个任务。页面显示总进度和实际保存路径，支持暂停、继续和重试。默认保存到应用专属的 `Download/games/game/test/` 目录。

该前缀的对象支持公开读取，列目录需要授权。APK 内置 `app/src/main/assets/game-test.json`，可直接运行。OSS 内容变更后，在本机配置具备列目录权限的 `OSS_ACCESS_KEY_ID`、`OSS_ACCESS_KEY_SECRET`（临时凭据另设 `OSS_SESSION_TOKEN`），用安装了 `oss2` 的 Python 运行 `python3 app/scripts/refresh_game_test.py`，再构建 Demo。

## 下载树

```kotlin
val config = DownloadConfig(segmentSizeBytes = 8L * 1024 * 1024, maxConcurrentRequests = 4)
val root = Downloader.findOrCreateDownloadGroup("assets", config)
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

## 分块与续传

每个任务始终对应一个文件。任务用 `Range: bytes=0-0` 探测资源；支持字节范围、已知总长度且带强 ETag 时，根据目标块大小向上取整得到块数，再把文件均分为连续区间。每次分块请求携带 `If-Range`，探测、分块和顺序请求都占用根组的并发许可。

根组及其后代共享创建时的 `DownloadConfig`。独立任务可通过 `DownloadTask(url, path, config = config)` 配置。省略配置时目标块大小为 **4 MiB**，整棵树最多同时发出 **8 个 HTTP 请求**。恢复已有断点时沿用已保存的区间，新并发限制立即生效。极端参数下，单个断点最多保存 65,536 个区间，超过时自动增大实际块长。

默认值取自 Pixel 7（Android 16、Wi-Fi）对 Demo OSS 清单的冷下载测试。先用 4 个文件筛选 12 种配置，再用全部 18 个文件（343.18 MiB）对入围配置各测 3 次。每轮使用新的 HTTP 客户端和空下载目录，关闭连接预热，从启动根组计时到所有文件校验发布。完整清单中位数为 4 MiB / 8 并发 154.09 秒、16 MiB / 4 并发 154.78 秒、8 MiB / 4 并发 155.00 秒。每轮分别发出 115、53、74 个 HTTP 请求。原策略（最多 3 块、4 并发）的三轮中位数为 155.39 秒，每轮 70 个请求。见[逐轮数据](app/benchmarks/oss-download-config-pixel7.csv)。

临时文件和断点存放在目标文件所在目录的 `.treedownloader/` 保留目录；业务文件不能放入该目录。同一目标文件共用一个 `.ranges` 记录。下载时它保存已落盘的区间，整文件校验并成功发布后，原子替换为完成记录，保存最终 URL、强 ETag（如有）、文件大小和整文件摘要。请求头由调用方每次提供。旧格式断点会在下次下载时重建。

进度按各区间已确认写入的字节求和。区间数据同步到磁盘后才保存断点，重新创建任务时会再次确认资源版本，然后从各区间的断点继续。服务端忽略 Range 时使用完整响应；下载中发现版本或区间不一致时，先取消并等待旧请求退出，确认完整响应可用后再从头顺序下载。分块响应中途断流会保留已提交的区间。

发布目标文件前会检查完整长度，并校验调用方提供的 MD5，以及覆盖整个文件的响应携带的 Content-MD5（包括完整范围的 HTTP 206）。读取文件计算 MD5 失败时保留临时文件和断点，可重试校验。仅当两种整文件 MD5 均未提供且 OSS 响应带有 `x-oss-hash-crc64ecma` 时，才会对组装完成的临时文件计算整文件 CRC64。Logcat 标签 `TreeDownloader` 中的 `md5ComputeMs` 和 `crc64ComputeMs` 分别以毫秒统计 MD5 和 CRC64 运算耗时，排除网络传输和文件读取。需要独立验证分块下载的文件内容时，可通过 `addTask(..., md5 = expectedMd5)` 提供整文件摘要。

同一进程内，独立任务和各根组共用文件占用检查。并发写入同一目标或其临时文件的任务会进入失败状态，可在写入结束后重试。`Downloader.deleteTempFile` 在文件被占用时返回 `false`。直接调用已注册根组的 `destroy()` 会同步注销该实例。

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

`download()` 挂起等待任务结束。下载 Job 由任务持有。多个协程可同时调用 `download()` 或订阅 `snapshot`；取消等待或订阅只影响该调用方。用 `task.stop()` 显式暂停，重复暂停无副作用。`task.start()` 对排队中或运行中的任务返回同一个 Job。进程重启后也可复用已发布文件。若本次提供预期 MD5，本地文件校验匹配即可离线完成。否则使用本次请求头探测最终 URL 和远端版本，凭强 ETag 或整文件摘要确认内容，再复验本地文件。缺少可确认的版本时重新下载；网络请求失败可重试。若进程在发布和写入完成记录之间退出，下次会重新验证或下载。
