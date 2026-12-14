package com.example.waterworld.transition

import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Bounded, single-drain writer for click and T0 events; event bursts do not flood the journal worker. */
internal class TransitionEventWriteQueue(
    private val capacity: Int = DEFAULT_CAPACITY,
    private val worker: ExecutorService = TransitionWorkerPool.single("OrbGlyphClickEventWriter", queueCapacity = 1),
    private val appendLine: (File, String) -> Unit = { file, line ->
        check(file.parentFile?.mkdirs() == true || file.parentFile?.isDirectory == true)
        file.appendText(line, Charsets.UTF_8)
    },
) : AutoCloseable {
    private data class Write(val file: File, val line: String)

    private val queue = ArrayBlockingQueue<Write>(capacity)
    private val drainScheduled = AtomicBoolean(false)
    private val droppedCount = AtomicInteger(0)
    private val writeFailureCount = AtomicInteger(0)
    @Volatile private var closed = false

    init { require(capacity > 0) }

    val pendingCount: Int get() = queue.size
    val droppedWrites: Int get() = droppedCount.get()
    val failedWrites: Int get() = writeFailureCount.get()

    fun append(file: File, line: String): Boolean {
        if (closed || !queue.offer(Write(file, line))) {
            droppedCount.incrementAndGet()
            return false
        }
        scheduleDrain()
        return true
    }

    private fun scheduleDrain() {
        if (!drainScheduled.compareAndSet(false, true)) return
        try {
            worker.execute {
                while (true) {
                    val write = queue.poll() ?: break
                    runCatching { appendLine(write.file, write.line) }
                        .onFailure { writeFailureCount.incrementAndGet() }
                }
                drainScheduled.set(false)
                if (queue.isNotEmpty()) scheduleDrain()
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            drainScheduled.set(false)
            droppedCount.addAndGet(queue.size)
            queue.clear()
        }
    }

    fun awaitDrained(timeoutMs: Long = 2_000L): Boolean {
        val completed = CountDownLatch(1)
        return try {
            worker.execute { completed.countDown() }
            completed.await(timeoutMs, TimeUnit.MILLISECONDS) && queue.isEmpty() && !drainScheduled.get()
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            queue.isEmpty() && !drainScheduled.get()
        }
    }

    override fun close() {
        closed = true
        scheduleDrain()
        worker.shutdown()
    }

    companion object { const val DEFAULT_CAPACITY = 1024 }
}
