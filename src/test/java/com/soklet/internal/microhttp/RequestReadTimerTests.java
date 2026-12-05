/*
 * Copyright 2022-2026 Revetware LLC.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package com.soklet.internal.microhttp;

import com.soklet.MetricsCollector.TransportFailureReason;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketOption;
import java.nio.ByteBuffer;
import java.nio.channels.SelectableChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.nio.channels.spi.SelectorProvider;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The request-read deadline on a manual clock. Each connection reuses one timer: dispatching a request leaves it queued
 * for the old deadline, so these cases check that a timer queued earlier than the current deadline waits for it, and
 * that one queued later is moved up.
 */
@Timeout(30)
class RequestReadTimerTests {
    private static final String KEEP = "GET /keep HTTP/1.1\r\nHost: localhost\r\n\r\n";
    // Two of five body bytes: the parser waits in the body phase.
    private static final String PARTIAL_POST = "POST /post HTTP/1.1\r\nHost: localhost\r\nContent-Length: 5\r\n\r\nab";

    @Test
    void keepAliveIdleDeadlineCountsFromTheResponseNotFromTheEarlierRequest() throws Exception {
        try (Fixture fixture = new Fixture(Duration.ofSeconds(3), Duration.ofSeconds(60))) {
            fixture.read(KEEP);
            assertEquals(1, fixture.requests.size());
            fixture.clock.now = millis(2_999);
            fixture.reply("first");

            // The timer is still queued for the first wait's deadline. It must not end the new wait.
            fixture.clock.now = millis(3_000);
            fixture.runExpired();
            assertTrue(fixture.socket.isOpen());

            fixture.clock.now = millis(5_999) - 1;
            assertTrue(fixture.scheduler().expired().isEmpty());
            fixture.clock.now = millis(5_999);
            fixture.runExpired();
            fixture.assertReleased();
            assertEquals(List.of(), fixture.failures(), "An idle keep-alive connection closes quietly");
            assertEquals(1, fixture.responseCount());
        }
    }

    @Test
    void bodyDeadlineLongerThanTheHeaderDeadlineIsNotCutShort() throws Exception {
        try (Fixture fixture = new Fixture(Duration.ofSeconds(3), Duration.ofSeconds(10))) {
            fixture.clock.now = millis(1_000);
            fixture.read(PARTIAL_POST);
            assertEquals(0, fixture.requests.size());

            fixture.clock.now = millis(3_000);
            fixture.runExpired();
            assertTrue(fixture.socket.isOpen());
            assertEquals("", fixture.socket.wire());

            fixture.clock.now = millis(11_000) - 1;
            assertTrue(fixture.scheduler().expired().isEmpty());
            fixture.clock.now = millis(11_000);
            fixture.runExpired();
            fixture.assertTimedOut(0);
        }
    }

    @Test
    void bodyDeadlineShorterThanTheHeaderDeadlineFiresOnTime() throws Exception {
        try (Fixture fixture = new Fixture(Duration.ofSeconds(10), Duration.ofSeconds(3))) {
            fixture.clock.now = millis(1_000);
            fixture.read(PARTIAL_POST);
            assertEquals(0, fixture.requests.size());

            fixture.clock.now = millis(4_000) - 1;
            assertTrue(fixture.scheduler().expired().isEmpty());
            fixture.clock.now = millis(4_000);
            fixture.runExpired();
            fixture.assertTimedOut(0);
        }
    }

    @Test
    void pipelinedPartialBodyAfterAResponseGetsItsOwnShorterDeadline() throws Exception {
        try (Fixture fixture = new Fixture(Duration.ofSeconds(10), Duration.ofSeconds(3))) {
            fixture.read(KEEP + PARTIAL_POST);
            assertEquals(1, fixture.requests.size());

            // Writing the response parses the buffered POST head. The timer is still queued for the header deadline
            // at 10 s; the body deadline is 4 s.
            fixture.clock.now = millis(1_000);
            fixture.reply("first");
            assertEquals(1, fixture.requests.size());

            fixture.clock.now = millis(4_000) - 1;
            assertTrue(fixture.scheduler().expired().isEmpty());
            fixture.clock.now = millis(4_000);
            fixture.runExpired();
            fixture.assertTimedOut(1);
        }
    }

    private static long millis(long value) {
        return Duration.ofMillis(value).toNanos();
    }

    private static final class Fixture implements AutoCloseable {
        final ScriptedSocket socket = new ScriptedSocket();
        final AtomicInteger admitted = new AtomicInteger(1);
        final AtomicInteger releases = new AtomicInteger();
        final ManualClock clock = new ManualClock();
        final List<FailureObservation> observations = new ArrayList<>();
        final List<MicrohttpRequest> requests = new ArrayList<>();
        final Queue<Consumer<MicrohttpResponse>> replies = new ArrayDeque<>();
        final ConnectionEventLoop loop;
        final RecordingKey key;
        final Object connection;

        Fixture(Duration headerTimeout, Duration bodyTimeout) throws Exception {
            Handler handler = new Handler() {
                @Override public void handle(MicrohttpRequest request, Consumer<MicrohttpResponse> callback) {
                    requests.add(request);
                    replies.add(callback);
                }
            };
            Options options = OptionsBuilder.newBuilder().withPort(0).withConcurrency(1)
                    .withRequestHeaderTimeout(headerTimeout).withRequestBodyTimeout(bodyTimeout).build();
            loop = new ConnectionEventLoop(options, NoopLogger.instance(), handler, new AtomicLong(),
                    new AtomicBoolean(), new AtomicBoolean(), failure -> fail(failure), () -> {}, reason -> {
                        FailureObservation observation = new FailureObservation(reason);
                        observations.add(observation);
                        return observation;
                    });
            // Install the manual clock before the connection creates its timer, which belongs to this scheduler.
            Field schedulerField = loop.getClass().getDeclaredField("timeoutQueue");
            schedulerField.setAccessible(true);
            schedulerField.set(loop, new Scheduler(clock));
            key = new RecordingKey(socket, (Selector) field(loop, "selector"));
            Constructor<EventLoop.ConnectionAdmission> admissionConstructor =
                    EventLoop.ConnectionAdmission.class.getDeclaredConstructor(AtomicInteger.class, Runnable.class);
            admissionConstructor.setAccessible(true);
            EventLoop.ConnectionAdmission admission = admissionConstructor.newInstance(admitted,
                    (Runnable) releases::incrementAndGet);
            Class<?> type = Class.forName(ConnectionEventLoop.class.getName() + "$Connection");
            Constructor<?> constructor = type.getDeclaredConstructor(ConnectionEventLoop.class,
                    SocketChannel.class, SelectionKey.class, EventLoop.ConnectionAdmission.class);
            constructor.setAccessible(true);
            connection = constructor.newInstance(loop, socket, key, admission);
            ((AtomicInteger) field(loop, "connectionCount")).incrementAndGet();
        }

        Scheduler scheduler() throws Exception {
            return (Scheduler) field(loop, "timeoutQueue");
        }

        void read(String input) throws Exception {
            socket.input.add(ByteBuffer.wrap(ascii(input)));
            invoke("runReadableTask");
            runQueuedTasks();
        }

        // A keep-alive response: no Connection header.
        void reply(String body) throws Exception {
            assertFalse(replies.isEmpty());
            replies.remove().accept(new MicrohttpResponse(200, "OK", List.of(), ascii(body)));
            runQueuedTasks();
        }

        void runExpired() throws Exception {
            List<Runnable> expired = scheduler().expired();
            assertFalse(expired.isEmpty(), "A timer must be due");
            expired.forEach(Runnable::run);
            runQueuedTasks();
        }

        @SuppressWarnings("unchecked")
        void runQueuedTasks() throws Exception {
            Queue<Runnable> tasks = (Queue<Runnable>) field(loop, "taskQueue");
            for (int turn = 0; turn < 16; turn++) {
                Runnable task = tasks.poll();
                if (task == null) return;
                task.run();
            }
            fail("Unexpectedly unbounded connection-task chain");
        }

        void invoke(String name) throws Exception {
            Method method = connection.getClass().getDeclaredMethod(name);
            method.setAccessible(true);
            try { method.invoke(connection); }
            catch (InvocationTargetException wrapped) {
                if (wrapped.getCause() instanceof Exception exception) throw exception;
                if (wrapped.getCause() instanceof Error error) throw error;
                throw new AssertionError(wrapped.getCause());
            }
        }

        List<TransportFailureReason> failures() {
            return observations.stream().filter(observation -> !observation.discarded)
                    .map(observation -> observation.reason).toList();
        }

        int responseCount() {
            return socket.wire().split("HTTP/1.1 ", -1).length - 1;
        }

        void assertTimedOut(int earlierResponses) {
            String wire = socket.wire();
            assertEquals(earlierResponses + 1, responseCount(), wire);
            assertTrue(wire.contains("HTTP/1.1 408 Request Timeout\r\n"), wire);
            assertEquals(List.of(TransportFailureReason.REQUEST_READ_TIMEOUT), failures());
            assertEquals(earlierResponses, requests.size());
        }

        void assertReleased() {
            assertFalse(socket.isOpen());
            assertFalse(key.isValid());
            assertEquals(1, socket.closes);
            assertEquals(1, key.cancels);
            assertEquals(0, admitted.get());
            assertEquals(1, releases.get());
            assertEquals(0, loop.numConnections());
        }

        @Override public void close() throws Exception {
            try { invoke("failSafeClose"); }
            finally { loop.closeBeforeStart(); }
            assertReleased();
            assertEquals(0, scheduler().size(), "A closed connection leaves no timer queued");
            assertTrue(loop.resourcesClosed());
        }
    }

    private static final class ManualClock implements Clock {
        long now;
        @Override public long nanoTime() { return now; }
    }

    private static final class FailureObservation implements TransportFailureObserver.Observation {
        final TransportFailureReason reason;
        boolean discarded;
        FailureObservation(TransportFailureReason reason) { this.reason = reason; }
        @Override public void discard() { discarded = true; }
        @Override public void close() {}
    }

    private static Object field(Object instance, String name) throws Exception {
        Field field = instance.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(instance);
    }

    private static final class RecordingKey extends SelectionKey {
        final SocketChannel socket;
        final Selector selector;
        boolean valid = true;
        int interests = SelectionKey.OP_READ;
        int cancels;
        RecordingKey(SocketChannel socket, Selector selector) { this.socket = socket; this.selector = selector; }
        @Override public SelectableChannel channel() { return socket; }
        @Override public Selector selector() { return selector; }
        @Override public boolean isValid() { return valid; }
        @Override public void cancel() { valid = false; cancels++; }
        @Override public int interestOps() { return interests; }
        @Override public SelectionKey interestOps(int value) { interests = value; return this; }
        @Override public int readyOps() { return interests; }
    }

    private static final class ScriptedSocket extends SocketChannel {
        final Queue<ByteBuffer> input = new ArrayDeque<>();
        final ByteArrayOutputStream output = new ByteArrayOutputStream();
        boolean outputShutdown;
        int closes;
        ScriptedSocket() { super(SelectorProvider.provider()); }
        @Override public int read(ByteBuffer bytes) {
            ByteBuffer next = input.peek();
            if (next == null) return 0;
            int count = Math.min(bytes.remaining(), next.remaining());
            int limit = next.limit();
            next.limit(next.position() + count);
            bytes.put(next);
            next.limit(limit);
            if (!next.hasRemaining()) input.remove();
            return count;
        }
        @Override public long read(ByteBuffer[] bytes, int offset, int length) { throw new AssertionError(); }
        @Override public int write(ByteBuffer bytes) {
            int count = bytes.remaining();
            byte[] written = new byte[count];
            bytes.get(written);
            output.writeBytes(written);
            return count;
        }
        @Override public long write(ByteBuffer[] bytes, int offset, int length) {
            long count = 0;
            for (int index = offset; index < offset + length; index++) count += write(bytes[index]);
            return count;
        }
        String wire() { return output.toString(StandardCharsets.US_ASCII); }
        @Override public SocketChannel bind(SocketAddress address) { return this; }
        @Override public <T> SocketChannel setOption(SocketOption<T> option, T value) { return this; }
        @Override public <T> T getOption(SocketOption<T> option) { throw new UnsupportedOperationException(); }
        @Override public Set<SocketOption<?>> supportedOptions() { return Set.of(); }
        @Override public SocketChannel shutdownInput() { return this; }
        @Override public SocketChannel shutdownOutput() { outputShutdown = true; return this; }
        @Override public Socket socket() { return new Socket(); }
        @Override public boolean isConnected() { return true; }
        @Override public boolean isConnectionPending() { return false; }
        @Override public boolean connect(SocketAddress address) { return true; }
        @Override public boolean finishConnect() { return true; }
        @Override public SocketAddress getRemoteAddress() { return null; }
        @Override public SocketAddress getLocalAddress() { return null; }
        @Override protected void implCloseSelectableChannel() { closes++; }
        @Override protected void implConfigureBlocking(boolean blocking) {}
    }

    private static byte[] ascii(String text) { return text.getBytes(StandardCharsets.US_ASCII); }
}
