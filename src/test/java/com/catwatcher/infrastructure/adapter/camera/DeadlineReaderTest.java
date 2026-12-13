package com.catwatcher.infrastructure.adapter.camera;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DeadlineReaderTest {

    @Test
    void returnsTheValueOfAQuickRead() throws Exception {
        DeadlineReader reader = new DeadlineReader("test");

        assertEquals("frame", reader.read(() -> "frame", 1_000));
    }

    @Test
    void propagatesTheReadFailure() {
        DeadlineReader reader = new DeadlineReader("test");

        assertThrows(IOException.class, () -> reader.read(() -> {
            throw new IOException("connection dropped");
        }, 1_000));
    }

    /**
     * The real hang: the read gets stuck and never returns. The caller must be
     * released on time, and closing the grabber may only run after the stuck
     * read returns - never in parallel with it.
     */
    @Test
    void stuckReadTimesOutAndCleanupWaitsForIt() throws Exception {
        DeadlineReader reader = new DeadlineReader("test");
        CountDownLatch releaseStuckRead = new CountDownLatch(1);
        AtomicBoolean readStillRunning = new AtomicBoolean(true);
        AtomicBoolean cleanupOverlappedRead = new AtomicBoolean(false);
        CountDownLatch cleanedUp = new CountDownLatch(1);

        long start = System.nanoTime();
        assertThrows(TimeoutException.class, () -> reader.read(() -> {
            releaseStuckRead.await();
            readStillRunning.set(false);
            return "too late";
        }, 200));
        long waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(waitedMs < 2_000, "caller released on time, waited " + waitedMs + "ms");

        reader.abandon(() -> {
            cleanupOverlappedRead.set(readStillRunning.get());
            cleanedUp.countDown();
        });
        assertFalse(cleanedUp.await(200, TimeUnit.MILLISECONDS), "cleanup must not run while the read is stuck");

        releaseStuckRead.countDown();
        assertTrue(cleanedUp.await(2, TimeUnit.SECONDS), "cleanup runs once the read returns");
        assertFalse(cleanupOverlappedRead.get());
    }
}
