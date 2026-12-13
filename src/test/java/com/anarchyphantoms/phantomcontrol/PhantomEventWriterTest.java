package com.anarchyphantoms.phantomcontrol;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PhantomEventWriterTest {

    private static final Logger LOGGER = Logger.getLogger("PhantomEventWriterTest");

    /** Records each batch; can be told to fail the next N writes. */
    private static final class RecordingStore implements PhantomEventWriter.EventStore {
        final List<List<PhantomEvent>> batches = new ArrayList<>();
        int failuresRemaining;

        @Override
        public void writeBatch(List<PhantomEvent> batch) {
            if (failuresRemaining > 0) {
                failuresRemaining--;
                throw new IllegalStateException("database unavailable");
            }
            batches.add(List.copyOf(batch));
        }

        List<Long> writtenTimestamps() {
            List<Long> all = new ArrayList<>();
            batches.forEach(batch -> batch.forEach(event -> all.add(event.atMillis())));
            return all;
        }
    }

    private static PhantomEvent event(long at) {
        return PhantomEvent.builder(PhantomEvent.Type.SPAWN_VETOED).atMillis(at).build("abc1234", false);
    }

    @Test
    void flushWritesEverythingInOrderInBoundedBatches() {
        PhantomEventWriter writer = new PhantomEventWriter(LOGGER);
        RecordingStore store = new RecordingStore();
        int total = PhantomEventWriter.BATCH_SIZE + 10;
        for (int i = 0; i < total; i++) {
            writer.onEvent(event(i));
        }

        assertTrue(writer.flush(store));

        assertEquals(2, store.batches.size());
        assertEquals(PhantomEventWriter.BATCH_SIZE, store.batches.get(0).size());
        assertEquals(total, store.writtenTimestamps().size());
        assertEquals(0L, store.writtenTimestamps().get(0));
        assertEquals(total, writer.writtenCount());
        assertEquals(0, writer.pendingCount());
    }

    @Test
    void aFailedBatchIsRetriedOnceTheDatabaseIsBackWithoutDuplicates() {
        PhantomEventWriter writer = new PhantomEventWriter(LOGGER);
        RecordingStore store = new RecordingStore();
        writer.onEvent(event(1));
        writer.onEvent(event(2));
        store.failuresRemaining = 2;

        assertFalse(writer.flush(store));
        assertFalse(writer.flush(store));
        assertEquals(2, writer.pendingCount(), "Nothing is lost while the database is down");
        assertNotNull(writer.lastError());

        writer.onEvent(event(3));
        assertTrue(writer.flush(store));

        assertEquals(List.of(1L, 2L, 3L), store.writtenTimestamps(), "Retried first, in order, exactly once");
        assertEquals(0, writer.droppedCount());
        assertNull(writer.lastError());
    }

    @Test
    void aBatchThatKeepsFailingIsEventuallyDropped() {
        PhantomEventWriter writer = new PhantomEventWriter(LOGGER);
        RecordingStore store = new RecordingStore();
        writer.onEvent(event(1));
        store.failuresRemaining = PhantomEventWriter.MAX_ATTEMPTS;

        for (int i = 0; i < PhantomEventWriter.MAX_ATTEMPTS; i++) {
            writer.flush(store);
        }

        assertEquals(1, writer.droppedCount());
        assertEquals(0, writer.pendingCount());
        assertEquals(PhantomEventWriter.MAX_ATTEMPTS, writer.failedFlushCount());
    }

    @Test
    void theBufferIsCappedByDroppingTheOldestEvents() {
        PhantomEventWriter writer = new PhantomEventWriter(LOGGER, 3);
        RecordingStore store = new RecordingStore();
        for (int i = 1; i <= 5; i++) {
            writer.onEvent(event(i));
        }

        assertEquals(3, writer.pendingCount());
        assertEquals(2, writer.droppedCount());
        writer.flush(store);
        assertEquals(List.of(3L, 4L, 5L), store.writtenTimestamps());
    }

    @Test
    void flushingWithNothingQueuedWritesNothing() {
        PhantomEventWriter writer = new PhantomEventWriter(LOGGER);
        RecordingStore store = new RecordingStore();

        assertTrue(writer.flush(store));
        assertTrue(writer.flushBlocking(store, 100));
        assertTrue(store.batches.isEmpty());
    }
}
