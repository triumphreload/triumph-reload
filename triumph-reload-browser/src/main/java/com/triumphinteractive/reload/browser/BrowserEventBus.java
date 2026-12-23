package com.triumphinteractive.reload.browser;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * In-process fan-out for browser events. Publishing only queues an event for each connected browser and
 * wakes whatever writes to it. It never waits for a browser.
 */
public final class BrowserEventBus {
    private final AtomicLong sequence = new AtomicLong();
    private final AtomicReference<BrowserEvent> last = new AtomicReference<>();
    private final List<Subscriber> subscribers = new CopyOnWriteArrayList<>();

    /**
     * Publishes one terminal event and wakes connected browsers.
     *
     * @param type event name, such as {@code reload} or {@code error}
     * @param data single-line JSON payload
     * @return the published event
     */
    public synchronized BrowserEvent publish(final String type, final String data) {
        final BrowserEvent event = new BrowserEvent(Long.toString(sequence.incrementAndGet()), type, data);
        last.set(event);
        for (final Subscriber subscriber : subscribers) {
            final LinkedBlockingQueue<BrowserEvent> queue = subscriber.queue();
            if (!queue.offer(event)) {
                queue.clear();
                queue.offer(new BrowserEvent(event.id(), "reload", "{}"));
                subscriber.overflow().run();
            }
            subscriber.wakeUp().run();
        }
        return event;
    }

    /**
     * Latest missed event, a full reload for a history gap, or a fresh-page checkpoint.
     *
     * <p>A fresh document receives a non-reloading checkpoint to establish Last-Event-ID, so its
     * first reconnect can replay missed successes without causing a fresh-page reload loop.</p>
     *
     * @param lastEventId the {@code Last-Event-ID} header, or null
     * @return the event to replay, or null
     */
    public BrowserEvent replayAfter(final String lastEventId) {
        if (lastEventId == null || lastEventId.isBlank()) {
            final BrowserEvent event = last.get();
            return event != null && "error".equals(event.type()) ? event
                : new BrowserEvent(event == null ? "0" : event.id(), "checkpoint", "{}");
        }
        final BrowserEvent event = last.get();
        if (event == null || event.id().equals(lastEventId)) {
            return null;
        }
        // Only the latest event is retained. Earlier missed events could require a full reload.
        if (!Long.toString(Long.parseLong(event.id()) - 1L).equals(lastEventId)) {
            return new BrowserEvent(event.id(), "reload", "{}");
        }
        return event;
    }

    /**
     * The most recently published event.
     *
     * @return the last event, or null when nothing has been published
     */
    public BrowserEvent last() {
        return last.get();
    }

    /**
     * Registers a subscriber queue. The caller removes it with {@link #unsubscribe}.
     *
     * @return a queue that receives later events
     */
    public LinkedBlockingQueue<BrowserEvent> subscribe() {
        return subscribe(() -> { }, () -> { });
    }

    /**
     * Registers a subscriber queue whose owner doesn't wait in {@link #poll}.
     *
     * @param wakeUp called on the publishing thread after each new event. It must not block or throw.
     * @param overflow called before {@code wakeUp} when a full queue was replaced by one full reload, under the
     *     same conditions
     * @return a queue that receives later events
     */
    LinkedBlockingQueue<BrowserEvent> subscribe(final Runnable wakeUp, final Runnable overflow) {
        final LinkedBlockingQueue<BrowserEvent> queue = new LinkedBlockingQueue<>(32);
        subscribers.add(new Subscriber(queue, wakeUp, overflow));
        return queue;
    }

    int subscriberCount() {
        return subscribers.size();
    }

    /**
     * Drops a subscriber queue.
     *
     * @param queue the queue returned by {@link #subscribe}
     */
    public void unsubscribe(final LinkedBlockingQueue<BrowserEvent> queue) {
        subscribers.removeIf(subscriber -> subscriber.queue() == queue);
    }

    /**
     * Waits for the next event or returns null on timeout.
     *
     * @param queue subscriber queue
     * @param timeoutSeconds maximum wait
     * @return the next event, or null when the wait expires
     * @throws InterruptedException when the servlet thread is interrupted
     */
    public BrowserEvent poll(final LinkedBlockingQueue<BrowserEvent> queue, final long timeoutSeconds)
        throws InterruptedException {
        return queue.poll(timeoutSeconds, TimeUnit.SECONDS);
    }

    /** Drops published history. Test-only. */
    void clear() {
        last.set(null);
        sequence.set(0L);
    }

    private record Subscriber(LinkedBlockingQueue<BrowserEvent> queue, Runnable wakeUp, Runnable overflow) {
    }

    /**
     * One server-sent event.
     *
     * @param id monotonic id
     * @param type event name
     * @param data single-line JSON payload
     */
    public record BrowserEvent(String id, String type, String data) {
    }
}
