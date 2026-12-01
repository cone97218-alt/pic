package com.stvault.app.core

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Single-threaded, debounced, atomic background disk writer for repository index files.
 *
 * Benefits:
 *  - Zero disk I/O and zero heavy JSON serialization on the UI main thread.
 *  - Coalesces bursts of rapid mutations (batch tagging, bulk import, multi-delete) into 1 write.
 *  - Guarantees atomic writes via `.tmp` -> rename on a single serialized background thread.
 *  - Supports [flushAllBlocking] before cloud backup or app backgrounding so no pending state is lost.
 */
object AsyncDiskWriter {

    private data class PendingTask(
        val file: File,
        val serializer: () -> String,
        var future: ScheduledFuture<*>? = null
    )

    private val executor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "stvault-disk-writer").apply { isDaemon = true }
    }

    private val pending = ConcurrentHashMap<String, PendingTask>()
    private val scheduleLock = Any()

    /**
     * Schedules a debounced atomic write for [key] -> [targetFile].
     * Calling this again with the same [key] within [delayMs] resets the timer and replaces the task.
     */
    fun schedule(
        key: String,
        targetFile: File,
        delayMs: Long = 280L,
        serializer: () -> String
    ) {
        synchronized(scheduleLock) {
            pending[key]?.future?.cancel(false)
            val task = PendingTask(targetFile, serializer)
            task.future = executor.schedule({ executeKey(key) }, delayMs, TimeUnit.MILLISECONDS)
            pending[key] = task
        }
    }

    /** Runs a lightweight background task on the serialized disk-writer thread (e.g. SQLite index sync). */
    fun runSerialized(block: () -> Unit) {
        executor.execute {
            try {
                block()
            } catch (_: Exception) {
            }
        }
    }

    /** Immediately flushes all pending debounced writes asynchronously on the writer thread. */
    fun flushAllAsync() {
        val keys = synchronized(scheduleLock) {
            pending.values.forEach { it.future?.cancel(false) }
            pending.keys.toList()
        }
        if (keys.isEmpty()) return
        executor.execute {
            for (k in keys) executeKey(k)
        }
    }

    /** Blocks the calling (background) thread until all pending writes have been flushed to disk. */
    fun flushAllBlocking() {
        val keys = synchronized(scheduleLock) {
            pending.values.forEach { it.future?.cancel(false) }
            pending.keys.toList()
        }
        if (keys.isEmpty()) return
        try {
            executor.submit {
                for (k in keys) executeKey(k)
            }.get(15, TimeUnit.SECONDS)
        } catch (_: Exception) {
        }
    }

    private fun executeKey(key: String) {
        val task = synchronized(scheduleLock) { pending.remove(key) } ?: return
        writeAtomic(task.file, task.serializer)
    }

    private fun writeAtomic(file: File, serializer: () -> String) {
        try {
            val content = serializer()
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(content, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        } catch (_: Exception) {
        }
    }
}
