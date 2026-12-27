package com.romit.doubtbubble.data

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Process-scoped daemon executors so long-running backup, import, and storage maintenance
 * tasks survive Activity recreation, rotation, theme switches, and Back navigation.
 */
object AppExecutors {
    val backupExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "DoubtBubbleBackup").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }

    val imageImportExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "DoubtBubbleImport").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }

    val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "DoubtBubbleIO").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }
}
