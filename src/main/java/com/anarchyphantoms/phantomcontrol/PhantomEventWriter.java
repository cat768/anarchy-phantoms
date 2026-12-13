package com.anarchyphantoms.phantomcontrol;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Write-behind buffer between gameplay code and the database.
 *
 * <p>Gameplay threads only ever call {@link #onEvent}, which appends to a
 * lock-free queue and returns: no I/O and nothing that can block a Folia
 * region thread. A background task calls {@link #flush} every few seconds,
 * which writes everything queued in batches (one transaction per batch, see
 * {@link PlanStatsRepository#writeBatch}).
 *
 * <p>Why buffer instead of handing each event straight to Plan:
 * <ul>
 *   <li><b>Plan isn't always reachable.</b> While Plan's database is still
 *       starting, mid-{@code /plan reload}, or briefly down (MySQL), events
 *       wait here and are written once it's back, instead of being lost or
 *       throwing into gameplay code.</li>
 *   <li><b>Failures are visible and retried.</b> A failed batch is retried
 *       on the next flush, and dropped with a warning only after
 *       {@link #MAX_ATTEMPTS} tries, so one bad moment doesn't lose data,
 *       and a permanently broken database can't grow memory forever.</li>
 *   <li><b>Fewer, bigger transactions.</b> One batch updates the event log
 *       and the lifetime totals together.</li>
 *   <li><b>Clean shutdown.</b> onDisable flushes what's left, so events from
 *       the last few seconds before a restart aren't lost.</li>
 * </ul>
 *
 * <p>Memory is bounded: past {@link #capacity} queued events, the oldest are
 * dropped (and counted) rather than letting an outage exhaust the heap.
 *
 * <p>Plan-free on purpose, so it's unit-testable and loads without Plan.
 */
final class PhantomEventWriter implements PhantomStatsTracker.StatsPersistenceSink {

    /** Where a batch goes. Must either write the whole batch or throw. */
    interface EventStore {
        void writeBatch(List<PhantomEvent> batch) throws Exception;
    }

    static final int DEFAULT_CAPACITY = 20_000;
    static final int BATCH_SIZE = 500;
    static final int MAX_ATTEMPTS = 5;

    private final Logger logger;
    private final int capacity;

    private final ConcurrentLinkedQueue<PhantomEvent> queue = new ConcurrentLinkedQueue<>();
    private final AtomicInteger queued = new AtomicInteger();

    /** Serializes flushes: the periodic task and the shutdown flush must never write concurrently. */
    private final ReentrantLock flushLock = new ReentrantLock();

    /** A batch that failed and is waiting to be retried. Only written while holding flushLock. */
    private volatile List<PhantomEvent> retryBatch;
    private int retryAttempts;

    // Counters for /ap plan.
    private final AtomicLong written = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicLong failedFlushes = new AtomicLong();
    private volatile long lastSuccessfulFlushMillis;
    private volatile String lastError;
    private volatile boolean overflowWarned;

    PhantomEventWriter(Logger logger) {
        this(logger, DEFAULT_CAPACITY);
    }

    PhantomEventWriter(Logger logger, int capacity) {
        this.logger = logger;
        this.capacity = capacity;
    }

    @Override
    public void onEvent(PhantomEvent event) {
        queue.add(event);
        if (queued.incrementAndGet() > capacity) {
            // Drop the oldest so the newest (most useful) activity survives.
            if (queue.poll() != null) {
                queued.decrementAndGet();
                dropped.incrementAndGet();
            }
            if (!overflowWarned) {
                overflowWarned = true;
                logger.warning("Phantom event buffer is full (" + capacity + " events): Plan's database hasn't "
                        + "accepted writes for a while, so the oldest unsaved events are being dropped. "
                        + "Run /ap plan for details.");
            }
        }
    }

    /**
     * Writes everything queued so far. Safe to call from any thread; returns
     * without doing anything if another flush is in progress.
     *
     * @return true if the queue (and any retry) was fully written.
     */
    boolean flush(EventStore store) {
        if (!flushLock.tryLock()) {
            return false;
        }
        try {
            return flushLocked(store);
        } finally {
            flushLock.unlock();
        }
    }

    /**
     * Like {@link #flush} but waits up to {@code timeoutMillis} for an
     * in-progress flush to finish first. Used once, on shutdown.
     */
    boolean flushBlocking(EventStore store, long timeoutMillis) {
        try {
            if (!flushLock.tryLock(timeoutMillis, TimeUnit.MILLISECONDS)) {
                return false;
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
        try {
            return flushLocked(store);
        } finally {
            flushLock.unlock();
        }
    }

    private boolean flushLocked(EventStore store) {
        if (retryBatch != null && !writeOrHoldForRetry(store, retryBatch)) {
            return false;
        }
        while (true) {
            List<PhantomEvent> batch = drain();
            if (batch.isEmpty()) {
                return true;
            }
            if (!writeOrHoldForRetry(store, batch)) {
                return false;
            }
        }
    }

    private List<PhantomEvent> drain() {
        List<PhantomEvent> batch = new ArrayList<>(Math.min(BATCH_SIZE, Math.max(queued.get(), 1)));
        PhantomEvent event;
        while (batch.size() < BATCH_SIZE && (event = queue.poll()) != null) {
            queued.decrementAndGet();
            batch.add(event);
        }
        return batch;
    }

    /** @return true if written; false if held for retry (or dropped after too many tries). */
    private boolean writeOrHoldForRetry(EventStore store, List<PhantomEvent> batch) {
        try {
            store.writeBatch(batch);
        } catch (Exception failure) {
            failedFlushes.incrementAndGet();
            lastError = describe(failure);
            retryAttempts = (batch == retryBatch) ? retryAttempts + 1 : 1;
            if (retryAttempts >= MAX_ATTEMPTS) {
                dropped.addAndGet(batch.size());
                logger.log(Level.WARNING, "Gave up writing " + batch.size() + " phantom event(s) to Plan's database after "
                        + retryAttempts + " attempts; they were dropped.", failure);
                retryBatch = null;
                retryAttempts = 0;
            } else {
                if (retryAttempts == 1) {
                    logger.warning("Could not write " + batch.size() + " phantom event(s) to Plan's database ("
                            + lastError + "); will retry.");
                }
                retryBatch = batch;
            }
            return false;
        }
        written.addAndGet(batch.size());
        lastSuccessfulFlushMillis = System.currentTimeMillis();
        lastError = null;
        overflowWarned = false;
        if (batch == retryBatch) {
            retryBatch = null;
            retryAttempts = 0;
        }
        return true;
    }

    private static String describe(Throwable failure) {
        Throwable root = failure;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String message = root.getMessage();
        return root.getClass().getSimpleName() + (message != null ? ": " + message : "");
    }

    /** Events waiting to be written, including a batch held for retry. */
    int pendingCount() {
        List<PhantomEvent> retry = retryBatch;
        return queued.get() + (retry != null ? retry.size() : 0);
    }

    long writtenCount() {
        return written.get();
    }

    long droppedCount() {
        return dropped.get();
    }

    long failedFlushCount() {
        return failedFlushes.get();
    }

    long lastSuccessfulFlushMillis() {
        return lastSuccessfulFlushMillis;
    }

    String lastError() {
        return lastError;
    }
}
