package com.example.waterworld.transition

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Fixed single-worker executor with a hard task-count bound and explicit rejection. */
internal object TransitionWorkerPool {
    fun single(name: String, queueCapacity: Int): ThreadPoolExecutor {
        require(name.isNotBlank() && queueCapacity > 0)
        return ThreadPoolExecutor(
            1,
            1,
            0L,
            TimeUnit.MILLISECONDS,
            ArrayBlockingQueue(queueCapacity),
            { task -> Thread(task, name).apply { isDaemon = true } },
            ThreadPoolExecutor.AbortPolicy(),
        )
    }
}
