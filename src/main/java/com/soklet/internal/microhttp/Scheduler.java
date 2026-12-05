package com.soklet.internal.microhttp;

import org.jspecify.annotations.NonNull;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.SortedSet;
import java.util.TreeSet;

/**
 * Scheduler is a simple data structure for efficiently scheduling deferred tasks and draining
 * expired tasks. A {@link Cancelable} handle is returned to clients when a new task is scheduled.
 * That handle can be used to cancel a task.
 * <p>
 * Instances are owned by a single {@link ConnectionEventLoop} thread and are not thread-safe.
 */
class Scheduler {

    private final @NonNull Clock clock;
    private final long clockOrigin;
    private final @NonNull SortedSet<@NonNull Task> tasks;
    private long counter;

    Scheduler() {
        this(new SystemClock());
    }

    Scheduler(@NonNull Clock clock) {
        this.clock = clock;
        this.clockOrigin = clock.nanoTime();
        // Compare primitive fields directly; key-extractor comparators box both longs on every comparison.
        this.tasks = new TreeSet<>((a, b) -> {
            int c = Long.compare(a.time, b.time);
            return c != 0 ? c : Long.compare(a.id, b.id);
        });
    }

    int size() {
        return tasks.size();
    }

    long selectTimeoutMillis(long maximumMillis) {
        if (tasks.isEmpty())
            return maximumMillis;

        long remainingNanos = tasks.first().time - elapsedNanos();
        // select(0) blocks indefinitely. Round up both positive submillisecond
        // delays and already-due tasks so the selector cannot hide a deadline.
        long nextTaskMillis = remainingNanos <= 0 ? 1
                : (remainingNanos - 1) / 1_000_000 + 1;
        return maximumMillis == 0 ? nextTaskMillis
                : Math.min(maximumMillis, nextTaskMillis);
    }

    @NonNull Cancelable schedule(@NonNull Runnable task, @NonNull Duration duration) {
        Task t = new Task(task);
        reschedule(t, deadlineAfter(duration));
        return t;
    }

    /**
     * Creates a task that is not queued. Queue it with {@link #reschedule(Task, long)}; it can be queued again after it
     * runs or is canceled, without allocating.
     */
    @NonNull Task newTask(@NonNull Runnable task) {
        return new Task(task);
    }

    /** Queues the task to run at the deadline, first removing it from the queue if it is already queued. */
    void reschedule(@NonNull Task task, long deadline) {
        if (task.queued)
            tasks.remove(task);
        // The comparator reads time and id, so change them only while the task is out of the set.
        task.time = deadline;
        task.id = counter++;
        tasks.add(task);
        task.queued = true;
    }

    /** The current time on this scheduler's clock, comparable with deadlines. */
    long now() {
        return elapsedNanos();
    }

    /** The deadline that is the given duration from now, saturating at the end of the clock's range. */
    long deadlineAfter(@NonNull Duration duration) {
        if (duration.isNegative())
            throw new IllegalArgumentException("Scheduled duration must not be negative");
        long delay;
        try {
            delay = duration.toNanos();
        } catch (ArithmeticException overflow) {
            delay = Long.MAX_VALUE;
        }
        long now = elapsedNanos();
        return delay > Long.MAX_VALUE - now ? Long.MAX_VALUE : now + delay;
    }

    // Callers only read the result, so returning the shared empty list is safe.
    @SuppressWarnings("MixedMutabilityReturnType")
    @NonNull List<@NonNull Runnable> expired() {
        // The event loop polls every turn; most turns have nothing due, so allocate nothing.
        if (tasks.isEmpty())
            return Collections.emptyList();
        long time = elapsedNanos();
        if (tasks.first().time > time)
            return Collections.emptyList();
        List<Runnable> result = new ArrayList<>();
        Iterator<Task> it = tasks.iterator();
        while (it.hasNext()) {
            Task item = it.next();
            if (item.time > time) {
                break;
            }
            result.add(item.task);
            it.remove();
            item.queued = false;
        }
        return result;
    }

    private long elapsedNanos() {
        // Order deadlines relative to this scheduler's creation, rather than the
        // arbitrary signed nanoTime origin. Subtraction preserves short elapsed
        // intervals across the clock's signed wrap. As with nanoTime deltas, the
        // scheduler lifetime must remain below the signed-nanosecond horizon.
        return clock.nanoTime() - clockOrigin;
    }

    class Task implements Cancelable {
        final @NonNull Runnable task;
        long time;
        long id;
        boolean queued;

        Task(@NonNull Runnable task) {
            this.task = task;
        }

        /** Whether the task is waiting in the queue: false after it is returned by {@link #expired()} or canceled. */
        boolean isQueued() {
            return queued;
        }

        long time() {
            return time;
        }

        @Override
        public void cancel() {
            if (queued) {
                tasks.remove(this);
                queued = false;
            }
        }
    }

}
