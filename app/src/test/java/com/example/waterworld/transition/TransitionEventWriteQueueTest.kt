package com.example.waterworld.transition

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executors

class TransitionEventWriteQueueTest {
    @Test
    fun burstIsWrittenInOrderThroughOneBoundedDrain() {
        val dir = Files.createTempDirectory("tab3-events").toFile()
        val worker = Executors.newSingleThreadExecutor()
        val writer = TransitionEventWriteQueue(capacity = 8, worker = worker)
        val output = File(dir, "events.jsonl")
        try {
            repeat(5) { index -> assertTrue(writer.append(output, "event-$index\n")) }
            assertTrue(writer.awaitDrained())
            assertEquals((0..4).map { "event-$it" }, output.readLines())
            assertEquals(0, writer.droppedWrites)
            assertEquals(0, writer.failedWrites)
        } finally {
            writer.close()
            dir.deleteRecursively()
        }
    }
}
