package com.xbrl.mapping;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * In-memory signal queue — simulates Cloud Pub/Sub locally.
 * <p>
 * In production (GCP):
 * - SignalDetector publishes to Cloud Pub/Sub topic
 * - CrosswalkService subscribes and processes asynchronously
 * - Messages are durable (survive restarts), ordered, at-least-once
 * - Dead-letter queue for failed processing
 * <p>
 * Here (local simulation):
 * - BlockingQueue provides same producer/consumer decoupling
 * - Not durable — messages lost on restart
 * (MAPPING_SIGNAL table in PostgreSQL is the durable record)
 * - CrosswalkService polls this queue on a schedule
 * <p>
 * WHY ASYNC / DECOUPLED:
 * Signal detection runs during ingestion (fast, automated).
 * Crosswalk creation requires human review (slow, manual).
 * Decoupling via queue means ingestion doesn't wait for
 * analyst approval — it fires the signal and moves on.
 * The analyst can review and create crosswalks hours later.
 * <p>
 * This is the same reason Pub/Sub exists in production:
 * decouple the fast automated pipeline from the slow
 * human-in-the-loop review process.
 */
@Component
public class MappingSignalQueue {

    private static final Logger log =
            LoggerFactory.getLogger(MappingSignalQueue.class);

    // Unbounded queue — in production: Pub/Sub handles backpressure
    private final BlockingQueue<MappingSignal> queue =
            new LinkedBlockingQueue<>();

    /**
     * Publish a signal to the queue.
     * Called by SignalDetector after detecting a candidate mapping.
     * Non-blocking — returns immediately.
     */
    public void publish(MappingSignal signal) {
        queue.offer(signal);
        log.info("Signal published to queue: {} for {}",
                signal.getSignalType(), signal.getEntity());
    }

    /**
     * Consume next signal from queue.
     * Called by CrosswalkService on schedule.
     * Returns null if queue is empty after timeout.
     * <p>
     * In production (Pub/Sub): the subscriber receives pushed
     * messages via HTTP callback or streaming pull.
     */
    public MappingSignal consume(long timeoutSeconds) {
        try {
            return queue.poll(timeoutSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /**
     * Drain all pending signals — used in tests and for
     * the manual "process all pending" API endpoint.
     */
    public List<MappingSignal> drainAll() {
        List<MappingSignal> all = new ArrayList<>();
        queue.drainTo(all);
        return all;
    }

    public int size() {
        return queue.size();
    }
}