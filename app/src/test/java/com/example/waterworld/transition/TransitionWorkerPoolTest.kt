package com.example.waterworld.transition

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

class TransitionWorkerPoolTest {
    @Test
    fun saturatedSingleWorkerRejectsInsteadOfGrowingAnUnboundedQueue() {
        val worker = TransitionWorkerPool.single("BoundedWorkerTest", queueCapacity = 1)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            worker.execute {
                started.countDown()
                check(release.await(2, TimeUnit.SECONDS))
            }
            assertTrue(started.await(1, TimeUnit.SECONDS))
            worker.execute { }
            val rejected = runCatching { worker.execute { } }.exceptionOrNull()
            assertTrue(rejected is RejectedExecutionException)
            assertEquals(1, worker.queue.size)
            assertEquals(1, worker.activeCount)
        } finally {
            release.countDown()
            worker.shutdown()
            assertTrue(worker.awaitTermination(2, TimeUnit.SECONDS))
        }
    }
}
