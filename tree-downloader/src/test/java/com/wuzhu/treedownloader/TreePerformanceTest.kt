package com.wuzhu.treedownloader

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class TreePerformanceTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun startReservesImmediatelyButChecksWorkPathsOnTheWorker() = runBlocking {
        val tree = DownloadTree(DownloadConfig(maxConcurrentRequests = 1))
        val target = folder.newFile().apply { writeText("ab") }
        val files = DownloadFiles(target.path, null)
        val task = DownloadTask("https://example.invalid/file", target.path,
            "187ef4436122d1cc2f40dc2b92f0eba0", tree, null, files)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        tree.scope.launch(tree.starts) {
            entered.countDown()
            release.await(10, TimeUnit.SECONDS)
        }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            files.temp.parentFile!!.mkdirs()
            Files.createSymbolicLink(files.temp.toPath(), target.toPath())
            val job = task.start()
            assertEquals(NodeState.Queued, task.getState())
            assertFalse(files.reserve())
            assertTrue(files.temp.delete())
            release.countDown()
            job.join()
            assertEquals(NodeState.Completed, task.getState())
            assertEquals(SegmentProgress.Cached, task.segmentProgress.value)

            Files.createSymbolicLink(files.temp.toPath(), target.toPath())
            task.start().join()
            assertTrue(task.getState() is NodeState.Failed)
        } finally {
            release.countDown()
            task.destroy()
        }
    }

    @Test fun buildingWideAndNestedTreesDoesNotScanExistingSiblings() {
        var visits = 0
        val members = object : LinkedHashSet<INode>() {
            override fun iterator(): MutableIterator<INode> {
                val original = super.iterator()
                return object : MutableIterator<INode> by original {
                    override fun next(): INode {
                        visits++
                        return original.next()
                    }
                }
            }
        }
        val root = DownloadGroup("root", DownloadTree(DownloadConfig(maxConcurrentRequests = 1)), null, null, members)
        try {
            repeat(1024) { i ->
                root.addTask("http://example.invalid", File(folder.root, "flat-$i").path)
                root.addGroup("dir-$i").addTask("http://example.invalid", File(folder.root, "nested-$i").path)
            }
            assertEquals(0, visits)
            assertEquals(NodeSnapshot(NodeState.Idle, 0, null), root.snapshot.value)
            assertEquals(2048, root.children.size)
            assertThrows(IllegalArgumentException::class.java) { root.addGroup("dir-0") }
        } finally {
            root.destroy()
        }
    }

    @Test fun addingAnIdleLeafToACompletedSubtreeUpdatesOnlyItsAncestors() = runBlocking {
        val root = DownloadGroup("root")
        try {
            val branch = root.addGroup("branch")
            val done = folder.newFile().apply { writeText("ab") }
            branch.addTask("http://example.invalid", done.path, "187ef4436122d1cc2f40dc2b92f0eba0").download()
            val completed = NodeSnapshot(NodeState.Completed, 2, 2)
            assertEquals(completed, root.snapshot.value)
            val other = root.addGroup("other")
            val pending = other.addGroup("inner").addTask("http://example.invalid", File(folder.root, "new").path)
            assertEquals(NodeSnapshot(NodeState.Idle, 2, null), root.snapshot.value)
            assertEquals(completed, branch.snapshot.value)
            pending.destroy()
            assertEquals(completed, root.snapshot.value)
            other.destroy()
            assertTrue(root.addGroup("other").children.isEmpty())
        } finally {
            root.destroy()
        }
    }
}
