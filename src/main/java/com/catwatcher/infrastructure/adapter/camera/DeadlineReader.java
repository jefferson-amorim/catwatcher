package com.catwatcher.infrastructure.adapter.camera;

import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Runs blocking reads on a thread of its own, with a deadline.
 *
 * <p>It exists because of a real hang: the RTSP read of the litter box camera
 * got stuck inside {@code av_read_frame} for almost 4 hours. The camera kept
 * sending a few bytes now and then, which reset FFmpeg's socket timeout, but
 * no complete video frame arrived. Since the call never returned, the
 * ingestion loop could not even notice it had stopped - and the cat's visit to
 * the litter box went unseen.
 *
 * <p>A stuck native call cannot be safely interrupted from outside. So when
 * the deadline passes, the thread is abandoned instead of interrupted:
 * {@link #abandon(Runnable)} queues the cleanup (closing the grabber) behind
 * the stuck read, so it only runs if and when that read returns - never in
 * parallel with it on the same native resource.
 */
final class DeadlineReader {

    private final ExecutorService executor;

    DeadlineReader(String threadName) {
        this.executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, threadName);
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * Runs the read and waits up to {@code timeoutMs}.
     *
     * @throws TimeoutException if the read does not finish in time; from then
     *                          on this reader must be abandoned
     * @throws Exception        whatever the read itself throws
     */
    <T> T read(Callable<T> task, long timeoutMs) throws Exception {
        Future<T> future = executor.submit(task);
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception exception) {
                throw exception;
            }
            throw e;
        }
    }

    /**
     * Gives up on this reader: the cleanup runs on the same thread, after any
     * read still in progress, and the thread ends right after.
     */
    void abandon(Runnable cleanup) {
        executor.execute(cleanup);
        executor.shutdown();
    }
}
