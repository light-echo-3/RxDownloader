# TreeDownloader

基于 Kotlin 协程和 OkHttp 的 Android 下载库，支持 HTTP 断点续传、MD5 校验、自定义请求头和嵌套下载组。

## Android Demo

打开示例应用，点击 **下载文件夹**，即可下载 `oss://tietie-static-res/games/game/test/` 的示例清单。每个子目录对应一个下载组，每个文件对应一个任务。页面显示总进度和实际保存路径，支持暂停、继续和重试。默认保存到应用专属的 `Download/games/game/test/` 目录。

该前缀的对象支持公开读取，列目录需要授权。APK 内置 `app/src/main/assets/game-test.json`，可直接运行。OSS 内容变更后，在本机配置具备列目录和读取对象权限的 `OSS_ACCESS_KEY_ID`、`OSS_ACCESS_KEY_SECRET`（临时凭据另设 `OSS_SESSION_TOKEN`），用安装了 `oss2` 的 Python 运行 `python3 app/scripts/refresh_game_test.py`，再构建 Demo。

首次建立 Demo 下载树时，页面向 OSS 的 `gameList.json` 并发发送 `min(需要联网的文件数, 根组并发上限, 3)` 个 `HEAD` 请求。清单固定发布时的整文件 MD5。本地文件存在、大小符合清单且有预期 MD5 时，不计入预热数；启动时仍读取文件计算 MD5，校验失败就重新下载。所有文件均可本地校验时跳过预热，点击下载无需等待预热完成。对照测试可以传入 `--ei ossWarmupCount 1` 降低上限，或用 `--ez ossWarmup false` 关闭预热。

用 `adb logcat -s OssTiming:I` 查看首批 4 个请求。`req=0` 表示预热，`conn` 是进程内的连接编号，`connects` 是本次调用触发建连的次数，`protocol` 是协商的协议。`event=body` 在应用首次读到响应体字节时记录，`clickMs` 和 `callMs` 分别从点击和 OkHttp 调用开始计时。

Pixel 7（Android 16、Wi-Fi）各 6 轮实测均为 HTTP/1.1。每轮使用新进程和空下载目录，预热组在 HEAD 完成后点击。点击到首个响应体字节的中位数从 331 ms 降至 120 ms；首批 4 个请求中，预热组每轮复用 1 条连接、新建 3 条。详见[逐请求数据](app/benchmarks/oss-first-byte-pixel7.csv)。

同机另做 1 条与 3 条预热的交错对照，各 8 轮，均为 HTTP/1.1。点击到首个响应体字节的中位数分别为 103 和 97.5 ms，首批 4 个请求全部读到首字节分别为 395.5 和 295 ms。两组各有 32 个下载请求，分别有 8 个和 26 个使用了预热连接。详见[逐请求数据](app/benchmarks/oss-prewarm-1-vs-3-pixel7.csv)。

## SDK 连接预热

`group.warmUp(url, networkFiles)` 异步向指定资源发送 HEAD，返回可取消的 `Job`。业务方在预计即将下载时调用，传入同一来源下本次需要联网的文件数。SDK 使用该组的请求头、下载客户端和根组并发许可，最多预热 3 条，可用 `limit` 进一步调低。实际连接数取决于协商协议和连接复用情况。

同组再次预热会替换上一批；调用该组的 `start()`、`stop()` 或 `destroy()` 会取消其未完成的预热。已建立且空闲的连接可由后续下载复用。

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

每个任务始终对应一个文件。默认单块首次下载直接请求 `Range: bytes=0-`。响应覆盖整个文件并带强 ETag 时，同一次 GET 建立断点并传输正文；服务端返回 200 时直接顺序下载。显式分块、已有临时文件或断点时，用 `Range: bytes=0-0` 探测资源。支持字节范围、已知总长度且带强 ETag 时，根据目标块大小向上取整得到块数，再把文件均分为连续区间。每次分块请求携带 `If-Range`，探测、分块和顺序请求都占用根组的并发许可。

根组及其后代共享创建时的 `DownloadConfig`。独立任务可通过 `DownloadTask(url, path, config = config)` 配置。默认每个文件使用 **1 个数据块**。支持 Range 和强 ETag 时，单块也会定期保存断点。整棵树共享 **8 个 HTTP 请求**的并发上限，不同文件可以同时下载。显式设置 `segmentSizeBytes`（如 `DownloadConfig(segmentSizeBytes = 4L * 1024 * 1024)`）即可为较大的文件启用分块下载。恢复已有断点时沿用已保存的区间，新并发限制立即生效。极端参数下，单个断点最多保存 65,536 个区间，超过时自动增大实际块长。

**下载限速**可通过 `DownloadConfig(maxBytesPerSecond = 5L * 1024 * 1024)` 设置为 **5 MiB/s**。同一根组下的所有文件和分块共享这个额度，独立任务可单独配置。单位是字节/秒，默认 `null` 表示不限速。限速作用于文件响应体的持续读取，不计 HTTP 头、连接预热和本地文件校验。

精简后的 Demo 清单包含 6 个文件（127.01 MiB）。在 Pixel 7（Android 16、Wi-Fi）上固定 8 并发，关闭连接预热，使用空目录冷下载，计时到校验发布完成。7 档块大小共测 24 轮，按每档最后 3 轮取中位数。512 KiB 耗时 58.065 秒，比最快的 128 KiB 慢 0.016 秒，每轮请求数从 1,027 降到 264。4 MiB 对照组耗时 58.521 秒，每轮 42 个请求。见[精简清单逐轮数据](app/benchmarks/oss-small-ranges-6-files-pixel7.csv)。

此前在同机对原清单做过冷下载测试。先用 4 个文件筛选 12 种配置，再用全部 18 个文件（343.18 MiB）对入围配置各测 3 次。每轮使用新的 HTTP 客户端和空下载目录，关闭连接预热，从启动根组计时到所有文件校验发布。完整清单中位数为 4 MiB / 8 并发 154.09 秒、16 MiB / 4 并发 154.78 秒、8 MiB / 4 并发 155.00 秒。每轮分别发出 115、53、74 个 HTTP 请求。原策略（最多 3 块、4 并发）的三轮中位数为 155.39 秒，每轮 70 个请求。见[逐轮数据](app/benchmarks/oss-download-config-pixel7.csv)。

Pixel 7 在同一 Wi-Fi 下关闭预热和限速，各测两轮，耗时从启动计到发布。8 个并发小文件任务分别将同一份 674 B JSON 下载到不同目标，GET 从 16 次降到 8 次，平均耗时从 596 ms 降到 326 ms。33.78 MiB ZIP 单块首次下载从 2 次 GET 降到 1 次，总耗时分别为 15.92 秒和 15.85 秒；按 512 KiB 分块时，数据与记录同步次数之和平均从 486 次降到 166 次。强杀续传各测一次，计数包含应用已读、尚未提交的正文。见[逐轮数据](app/benchmarks/oss-cold-checkpoints-pixel7.csv)。

临时文件和断点存放在目标文件所在目录的 `.treedownloader/` 保留目录；业务文件不能放入该目录。同一目标文件共用一个 `.ranges` 记录。下载时它保存已落盘的区间，整文件校验并成功发布后，原子替换为完成记录，保存最终 URL、强 ETag（如有）、文件大小和整文件摘要。请求头由调用方每次提供。旧格式断点会在下次下载时重建。

进度按各区间已确认写入的字节求和。同一文件各区间累计新写入 1 MiB、写入时距上次提交达到 500 ms，或任一区间完成时，共享一次数据同步和断点保存。断点只记录已同步的区间，重新创建任务时会再次确认资源版本，然后从各区间的断点继续。服务端忽略 Range 时使用完整响应；下载中发现版本或区间不一致时，先取消并等待旧请求退出，确认完整响应可用后再从头顺序下载。分块响应中途断流会保留已提交的区间。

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
