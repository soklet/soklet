/*
 * Copyright 2022-2026 Revetware LLC.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.soklet;

import com.soklet.annotation.SseEventSource;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static com.soklet.TestSupport.findFreePort;

/**
 * Event groups ({@link SseBroadcaster#broadcastEvents(List)} and {@link SseUnicaster#unicastEvents(List)}) must behave
 * as the same events published one at a time, apart from the differences their Javadoc declares. Most tests here run
 * one scenario both ways and compare what a client, an observer and a metrics collector saw.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class SseEventGroupTests {
	private static final ResourcePath FEED = ResourcePath.fromPath("/feed");

	@Test
	void aGroupWritesTheBytesOfSeparateBroadcastsInOrder() throws Exception {
		List<SseEvent> events = new ArrayList<>();
		for (int i = 0; i < 9; i++)
			events.add(SseEvent.withData("small-" + i).id("id-" + i).event("tick").build());
		events.add(SseEvent.withData("first line\nsecond line\n\nfourth line").build());
		events.add(SseEvent.withEvent("only-a-name").build());
		events.add(SseEvent.withData("with retry").retry(Duration.ofSeconds(7)).build());
		events.add(SseEvent.withData("x".repeat(20_000)).id("large").build());
		for (int i = 0; i < 12; i++)
			events.add(SseEvent.withData("tail-" + i + "-" + "y".repeat(i * 300)).build());
		SseEvent last = SseEvent.withData("the end").build();
		events.add(last);

		String grouped = wireBytes(events, true);
		String separate = wireBytes(events, false);
		Assertions.assertEquals(separate, grouped);
		Assertions.assertTrue(grouped.endsWith("data: the end\n\n"));
	}

	private static String wireBytes(List<SseEvent> events, boolean grouped) throws Exception {
		try (Fixture fixture = new Fixture(128)) {
			return fixture.run(() -> {
				try (Socket client = fixture.connect("/feed")) {
					SseBroadcaster broadcaster = fixture.broadcaster();
					publish(broadcaster, events, grouped);
					String wire = readUntilEndsWith(client, "data: the end\n\n");
					// The did-write callbacks follow the bytes.
					await(() -> fixture.recorded("did").size() == events.size());
					Assertions.assertEquals(ids(events, "will"), fixture.recorded("will"));
					Assertions.assertEquals(ids(events, "did"), fixture.recorded("did"));
					Assertions.assertEquals(List.of(), fixture.recorded("fail"));
					return wire;
				}
			});
		}
	}

	@Test
	void aLongListIsWrittenInUnitsOfAtMostEightFramesAndSixteenKibibytes() throws Exception {
		// Events written as one unit report the very same write duration, so the units are visible to a collector.
		List<SseEvent> small = new ArrayList<>();
		for (int i = 0; i < 20; i++)
			small.add(SseEvent.withData("s" + i).build());
		Assertions.assertEquals(List.of(8, 8, 4), unitSizes(small));
		// A predicate broadcast and an initializer's list are grouped the same way.
		Assertions.assertEquals(List.of(8, 8, 4), unitSizes(small, "predicate"));
		Assertions.assertEquals(List.of(8, 8, 4), unitSizes(small, "initializer"));
		// Separate calls are separate writes, so the probe does tell units apart.
		Assertions.assertEquals(20, unitSizes(small, "separate").size());

		List<SseEvent> threeKilobytes = new ArrayList<>();
		for (int i = 0; i < 8; i++)
			threeKilobytes.add(SseEvent.withData("k".repeat(3_000)).build());
		Assertions.assertEquals(List.of(5, 3), unitSizes(threeKilobytes));

		List<SseEvent> oversizedInTheMiddle = List.of(
				SseEvent.withData("a").build(), SseEvent.withData("b").build(),
				SseEvent.withData("z".repeat(17_000)).build(),
				SseEvent.withData("c").build(), SseEvent.withData("d").build());
		Assertions.assertEquals(List.of(2, 1, 2), unitSizes(oversizedInTheMiddle));

		// "data: " + 4,088 + "\n\n" is 4,096 bytes: four such frames fill a unit exactly.
		List<SseEvent> exactFit = new ArrayList<>();
		for (int i = 0; i < 5; i++)
			exactFit.add(SseEvent.withData("e".repeat(4_088)).build());
		Assertions.assertEquals(List.of(4, 1), unitSizes(exactFit));
	}

	private static List<Integer> unitSizes(List<SseEvent> events) throws Exception {
		return unitSizes(events, "broadcast");
	}

	private static List<Integer> unitSizes(List<SseEvent> events, String how) throws Exception {
		try (Fixture fixture = new Fixture(128)) {
			return fixture.run(() -> {
				if (how.equals("initializer"))
					fixture.handshake = () -> SseHandshakeResult.Accepted.builder()
							.clientInitializer(unicaster -> unicaster.unicastEvents(events)).build();
				try (Socket client = fixture.connect("/feed")) {
					switch (how) {
						case "broadcast" -> fixture.broadcaster().broadcastEvents(events);
						case "predicate" -> fixture.broadcaster().broadcastEvents(connection -> true, events);
						case "separate" -> publish(fixture.broadcaster(), events, false);
						default -> { /* The initializer has published the list. */ }
					}
					await(() -> fixture.writeDurations.size() == events.size());
					List<Integer> sizes = new ArrayList<>();
					Duration previous = null;
					for (Duration duration : fixture.writeDurations) {
						if (duration == previous) sizes.set(sizes.size() - 1, sizes.get(sizes.size() - 1) + 1);
						else sizes.add(1);
						previous = duration;
					}
					return sizes;
				}
			});
		}
	}

	@Test
	void eachEventOfAGroupCountsAgainstTheQueueCapacity() throws Exception {
		// Capacity 4 with the writer held on a first event: four more events fit, a fifth does not.
		for (int groupSize : new int[]{4, 5, 6}) {
			List<String> grouped = capacityScenario(groupSize, true);
			List<String> separate = capacityScenario(groupSize, false);
			Assertions.assertEquals(separate, grouped, "group of " + groupSize);
			// The first event that does not fit is dropped and ends the connection; nothing after it is attempted.
			String dropped = groupSize == 4 ? "extra" : "e4";
			List<String> expected = new ArrayList<>();
			// The held first event, then the four that fill the queue.
			for (int i = 0; i < 5; i++)
				expected.add("broadcast attempted=1 enqueued=1 dropped=0");
			expected.add("drop " + dropped + "/" + (groupSize == 4 ? "8/one more" : "9/payload-4") + " QUEUE_FULL bytes="
					+ (groupSize == 4 ? "id: extra\ndata: one more\n\n" : "id: e4\ndata: payload-4\n\n").length() + " depth=4");
			expected.add("broadcast attempted=1 enqueued=0 dropped=1");
			expected.add("terminated BACKPRESSURE");
			Assertions.assertEquals(expected, separate, "group of " + groupSize);
		}
	}

	private static List<String> capacityScenario(int groupSize, boolean grouped) throws Exception {
		try (Fixture fixture = new Fixture(4)) {
			return fixture.run(() -> {
				CountDownLatch writerHeld = new CountDownLatch(1);
				CountDownLatch releaseWriter = new CountDownLatch(1);
				fixture.onWillWrite = event -> {
					if (event.getId().orElse("").equals("gate")) {
						writerHeld.countDown();
						awaitQuietly(releaseWriter);
					}
				};
				try (Socket client = fixture.connect("/feed")) {
					SseBroadcaster broadcaster = fixture.broadcaster();
					broadcaster.broadcastEvent(SseEvent.withData("gate").id("gate").build());
					Assertions.assertTrue(writerHeld.await(10, TimeUnit.SECONDS));

					List<SseEvent> events = new ArrayList<>();
					for (int i = 0; i < groupSize; i++)
						events.add(SseEvent.withData("payload-" + i).id("e" + i).build());
					publish(broadcaster, events, grouped);
					// One more single event shows whether the burst left the queue exactly full.
					broadcaster.broadcastEvent(SseEvent.withData("one more").id("extra").build());
					List<String> outcome = new ArrayList<>(fixture.metrics);
					// The held writer delivers the termination callback once it is released.
					releaseWriter.countDown();
					await(() -> !fixture.terminations.isEmpty());
					outcome.add("terminated " + fixture.terminations.get(0).getReason());
					return outcome;
				} finally {
					releaseWriter.countDown();
				}
			});
		}
	}

	@Test
	void eventsOfAGroupBeingWrittenStillCountAsPending() throws Exception {
		// The writer is held on the first event of a burst of four. With separate calls the other three stay
		// queued, so capacity 4 admits one more event and the one after it ends the connection.
		List<String> grouped = inFlightScenario(true);
		List<String> separate = inFlightScenario(false);
		Assertions.assertEquals(separate, grouped);
		List<String> expected = new ArrayList<>();
		for (int i = 0; i < 5; i++)
			expected.add("broadcast attempted=1 enqueued=1 dropped=0");
		expected.add("drop x1/2/x1 QUEUE_FULL bytes=" + "id: x1\ndata: x1\n\n".length() + " depth=4");
		expected.add("broadcast attempted=1 enqueued=0 dropped=1");
		expected.add("terminated BACKPRESSURE");
		Assertions.assertEquals(expected, grouped);
	}

	private static List<String> inFlightScenario(boolean grouped) throws Exception {
		try (Fixture fixture = new Fixture(4)) {
			return fixture.run(() -> {
				CountDownLatch writerHeld = new CountDownLatch(1);
				CountDownLatch releaseWriter = new CountDownLatch(1);
				fixture.onWillWrite = event -> {
					if (event.getId().orElse("").equals("e0")) {
						writerHeld.countDown();
						awaitQuietly(releaseWriter);
					}
				};
				try (Socket client = fixture.connect("/feed")) {
					SseBroadcaster broadcaster = fixture.broadcaster();
					List<SseEvent> events = new ArrayList<>();
					for (int i = 0; i < 4; i++)
						events.add(SseEvent.withData("payload-" + i).id("e" + i).build());
					publish(broadcaster, events, grouped);
					Assertions.assertTrue(writerHeld.await(10, TimeUnit.SECONDS));
					broadcaster.broadcastEvent(SseEvent.withData("x0").id("x0").build());
					broadcaster.broadcastEvent(SseEvent.withData("x1").id("x1").build());
					broadcaster.broadcastEvent(SseEvent.withData("x2").id("x2").build());
					List<String> outcome = new ArrayList<>(fixture.metrics);
					releaseWriter.countDown();
					await(() -> !fixture.terminations.isEmpty());
					outcome.add("terminated " + fixture.terminations.get(0).getReason());
					return outcome;
				} finally {
					releaseWriter.countDown();
				}
			});
		}
	}

	@Test
	void pendingWritesAreReleasedAsAGroupIsWritten() throws Exception {
		// Capacity 8, bursts of eight to a reading client: if written events kept counting, the second burst would not fit.
		try (Fixture fixture = new Fixture(8)) {
			fixture.run(() -> {
				try (Socket client = fixture.connect("/feed")) {
					SseBroadcaster broadcaster = fixture.broadcaster();
					for (int round = 0; round < 200; round++) {
						List<SseEvent> events = new ArrayList<>();
						for (int i = 0; i < 8; i++)
							events.add(SseEvent.withData(i == 7 ? "the end" : "r" + round + "-" + i).build());
						broadcaster.broadcastEvents(events);
						readUntilEndsWith(client, "data: the end\n\n");
						int written = (round + 1) * 8;
						await(() -> fixture.writeDurations.size() == written);
					}
					Assertions.assertEquals(List.of(), fixture.terminations);
					Assertions.assertFalse(fixture.metrics.toString().contains("dropped=1"));
				}
				return null;
			});
		}
	}

	@Test
	void aRetainedUnicasterRejectsGroupsAsItRejectsEvents() throws Exception {
		try (Fixture fixture = new Fixture(8)) {
			fixture.run(() -> {
				AtomicReference<SseUnicaster> retained = new AtomicReference<>();
				fixture.handshake = () -> SseHandshakeResult.Accepted.builder().clientInitializer(retained::set).build();
				try (Socket client = fixture.connect("/feed")) {
					await(() -> retained.get() != null);
					await(() -> fixture.broadcaster().getClientCount() == 1);
					List<SseEvent> events = List.of(SseEvent.withData("late-0").build(), SseEvent.withData("late-1").build());
					Assertions.assertThrows(IllegalStateException.class, () -> retained.get().unicastEvent(events.get(0)));
					Assertions.assertThrows(IllegalStateException.class, () -> retained.get().unicastEvents(events));
					retained.get().unicastEvents(List.of());
					Assertions.assertThrows(NullPointerException.class, () -> retained.get().unicastEvents(null));
				}
				return null;
			});
		}
	}

	@Test
	void terminationBetweenUnitsStopsAtTheAdmittedUnit() throws Exception {
		try (Fixture fixture = new Fixture(128)) {
			fixture.run(() -> {
				CountDownLatch secondUnitReached = new CountDownLatch(1);
				CountDownLatch release = new CountDownLatch(1);
				fixture.onWillWrite = event -> {
					if (event.getId().orElse("").equals("e8")) {
						secondUnitReached.countDown();
						awaitQuietly(release);
					}
				};
				try (Socket client = fixture.connect("/feed")) {
					List<SseEvent> events = new ArrayList<>();
					for (int i = 0; i < 16; i++)
						events.add(SseEvent.withData("payload-" + i).id("e" + i).build());
					fixture.broadcaster().broadcastEvents(events);
					Assertions.assertTrue(secondUnitReached.await(10, TimeUnit.SECONDS));

					Assertions.assertEquals(1L, fixture.server.terminateConnections(connection -> true));
					release.countDown();

					String wire = new String(client.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
					Assertions.assertEquals(8, wire.split("\n\n").length, wire);
					Assertions.assertTrue(wire.endsWith("id: e7\ndata: payload-7\n\n"), wire);
					await(() -> !fixture.terminations.isEmpty());
					Assertions.assertEquals(ids(events.subList(0, 8), "did"), fixture.recorded("did"));
					// The second unit was never admitted: no event of it reaches the socket. As for separately queued
					// events, the one whose will-write callback ran reports a failure and those behind it report nothing.
					Assertions.assertEquals(ids(events.subList(0, 9), "will"), fixture.recorded("will"));
					Assertions.assertEquals(ids(events.subList(8, 9), "fail"), fixture.recorded("fail"));
					Assertions.assertEquals(StreamTerminationReason.APPLICATION_CANCELED, fixture.terminations.get(0).getReason());
				} finally {
					release.countDown();
				}
				return null;
			});
		}
	}

	@Test
	void terminationBeforeAdmissionWritesNoEventOfTheGroup() throws Exception {
		try (Fixture fixture = new Fixture(128)) {
			fixture.run(() -> {
				AtomicReference<Long> terminated = new AtomicReference<>();
				// The will-write callback of the third event cancels the connection, before the group's one open check.
				fixture.onWillWrite = event -> {
					if (event.getId().orElse("").equals("e2"))
						terminated.set(fixture.server.terminateConnections(connection -> true));
				};
				try (Socket client = fixture.connect("/feed")) {
					List<SseEvent> events = new ArrayList<>();
					for (int i = 0; i < 6; i++)
						events.add(SseEvent.withData("payload-" + i).id("e" + i).build());
					fixture.broadcaster().broadcastEvents(events);
					Assertions.assertEquals(0, client.getInputStream().readAllBytes().length);
					// The socket closes before the canceling call returns on the writer thread.
					await(() -> terminated.get() != null && !fixture.terminations.isEmpty());
					Assertions.assertEquals(1L, terminated.get());
					await(() -> fixture.recorded("fail").size() == 3);
					Assertions.assertEquals(List.of(), fixture.recorded("did"));
					// Events up to the one whose callback canceled the connection were announced; each reports a failure.
					Assertions.assertEquals(ids(events.subList(0, 3), "will"), fixture.recorded("will"));
					Assertions.assertEquals(ids(events.subList(0, 3), "fail"), fixture.recorded("fail"));
					// Termination emptied the queue, so the events of the discarded group no longer count as pending:
					// each failure reports the one element left, the writer's stop marker, as a single event would.
					await(() -> fixture.failedWrites.size() == 3);
					Assertions.assertEquals(List.of("e0/9/payload-0 depth=1", "e1/9/payload-1 depth=1", "e2/9/payload-2 depth=1"),
							fixture.failedWrites);
				}
				return null;
			});
		}
	}

	@Test
	void schedulerRejectionReportsEveryAnnouncedWrite() throws Exception {
		for (int count : List.of(1, 3)) {
			try (Fixture fixture = new Fixture(16, Duration.ofSeconds(2))) {
				fixture.run(() -> {
					try (Socket client = fixture.connect("/feed")) {
						TimeoutScheduler scheduler = fixture.server.getRequestHandlerTimeoutScheduler().orElseThrow();
						Field failure = TimeoutScheduler.class.getDeclaredField("terminalFailure");
						failure.setAccessible(true);
						List<SseEvent> events = new ArrayList<>();
						for (int i = 0; i < count; i++)
							events.add(SseEvent.withData("event-" + i).build());
						failure.set(scheduler, new IllegalStateException("test scheduler failure"));
						try {
							if (count == 1)
								fixture.broadcaster().broadcastEvent(events.get(0));
							else
								fixture.broadcaster().broadcastEvents(events);
							await(() -> fixture.failedWrites.size() == count);
							Assertions.assertEquals(ids(events, "will"), fixture.recorded("will"));
							Assertions.assertEquals(ids(events, "fail"), fixture.recorded("fail"));
							Assertions.assertTrue(fixture.recorded("did").isEmpty());
							Assertions.assertEquals(-1, client.getInputStream().read());
						} finally {
							failure.set(scheduler, null);
						}
					}
					return null;
				});
			}
		}
	}

	@Test
	void partialWriteFailsExactlyTheFramesNotFullyAccepted() throws Exception {
		List<SseEvent> events = List.of(SseEvent.withData("a").build(), SseEvent.withData("b").build(),
				SseEvent.withData("c").build());
		for (int accepted : List.of(1, 9, 10, 18, 26)) {
			try (Fixture fixture = new Fixture(16)) {
				fixture.run(() -> {
					try (Socket client = fixture.connect("/feed");
							 SseTests.PartialWriteSocketChannel channel = new SseTests.PartialWriteSocketChannel(accepted) {
								 @Override public int write(ByteBuffer source) throws IOException {
									 if (source.position() != 0)
										 throw new IOException("partial group");
									 return super.write(source);
								 }
							 }) {
						Assertions.assertNotNull(writeWithChannel(fixture, events, channel));
						int completed = accepted / "data: a\n\n".length();
						Assertions.assertEquals(ids(events.subList(0, completed), "did"), fixture.recorded("did"));
						Assertions.assertEquals(ids(events.subList(completed, events.size()), "fail"), fixture.recorded("fail"));
						Assertions.assertEquals(completed, fixture.writes.size());
						Assertions.assertEquals(events.size() - completed, fixture.failedWrites.size());
					}
					return null;
				});
			}
		}
	}

	@Test
	void anAdmittedUnitCanFinishAfterTerminationReturns() throws Exception {
		try (Fixture fixture = new Fixture(16)) {
			fixture.run(() -> {
				List<SseEvent> events = new ArrayList<>();
				for (int i = 0; i < 8; i++)
					events.add(SseEvent.withData("x").build());
				AtomicReference<Long> terminated = new AtomicReference<>();
				try (Socket client = fixture.connect("/feed");
						 SseTests.PartialWriteSocketChannel channel = new SseTests.PartialWriteSocketChannel(9) {
							 @Override public int write(ByteBuffer source) throws IOException {
								 if (source.position() == 9)
									 terminated.set(fixture.server.terminateConnections(connection -> true));
								 return super.write(source);
							 }
						 }) {
					Assertions.assertNull(writeWithChannel(fixture, events, channel));
					Assertions.assertEquals(1L, terminated.get());
					Assertions.assertEquals("data: x\n\n".repeat(8), new String(channel.getWrittenBytes(), StandardCharsets.UTF_8));
					Assertions.assertEquals(ids(events, "did"), fixture.recorded("did"));
					Assertions.assertTrue(fixture.failedWrites.isEmpty());
				}
				return null;
			});
		}
	}

	// Drive the live connection's group writer with deterministic socket returns.
	// The real writer is idle with an empty queue and a ten-minute heartbeat.
	private static Throwable writeWithChannel(Fixture fixture, List<SseEvent> events, SocketChannel channel) throws Exception {
		Object connection = fixture.server.getGlobalConnections().keySet().iterator().next();
		Class<?> unitsType = Class.forName(DefaultSseServer.class.getName() + "$SseEventUnits");
		Constructor<?> units = unitsType.getDeclaredConstructor(List.class);
		units.setAccessible(true);
		Method next = unitsType.getDeclaredMethod("next");
		next.setAccessible(true);
		Object payloads = next.invoke(units.newInstance(events));
		Class<?> groupType = Class.forName(connection.getClass().getName() + "$PreSerializedGroup");
		Constructor<?> group = groupType.getDeclaredConstructor(payloads.getClass());
		group.setAccessible(true);
		Method write = DefaultSseServer.class.getDeclaredMethod("writeSseEventGroup", connection.getClass(),
				SocketChannel.class, groupType, long.class, TimeoutScheduler.class);
		write.setAccessible(true);
		return (Throwable) write.invoke(fixture.server, connection, channel, group.newInstance(payloads), System.nanoTime(), null);
	}

	@Test
	void anInitializerGroupFillsTheQueueExactlyAndOverflowsAsSingleEventsDo() throws Exception {
		for (int count : new int[]{10, 11, 19}) {
			List<String> grouped = initializerScenario(count, true);
			List<String> separate = initializerScenario(count, false);
			Assertions.assertEquals(separate, grouped, count + " events");
			Assertions.assertEquals(count == 10 ? "delivered 10" : "delivered 0", grouped.get(0));
		}
	}

	private static List<String> initializerScenario(int count, boolean grouped) throws Exception {
		try (Fixture fixture = new Fixture(10)) {
			return fixture.run(() -> {
				AtomicReference<String> failure = new AtomicReference<>("none");
				List<SseEvent> events = new ArrayList<>();
				for (int i = 0; i < count; i++)
					events.add(SseEvent.withData("history-" + i).id("h" + i).build());
				fixture.handshake = () -> SseHandshakeResult.Accepted.builder().clientInitializer(unicaster -> {
					try {
						if (grouped) unicaster.unicastEvents(events);
						else for (SseEvent event : events) unicaster.unicastEvent(event);
					} catch (IllegalStateException e) {
						failure.set(e.getClass().getName());
						throw e;
					}
				}).build();

				try (Socket client = fixture.connect("/feed")) {
					String wire = new String(client.getInputStream().readNBytes(count == 10 ? expectedBytes(events) : 1), StandardCharsets.UTF_8);
					List<String> outcome = new ArrayList<>();
					outcome.add("delivered " + (wire.isEmpty() ? 0 : wire.split("\n\n").length));
					outcome.add(wire);
					// The connection is terminated before the exception reaches the initializer's own handler.
					if (count != 10)
						await(() -> !failure.get().equals("none"));
					outcome.add("initializer failure " + failure.get());
					if (count != 10) {
						await(() -> !fixture.terminations.isEmpty());
						outcome.add("terminated " + fixture.terminations.get(0).getReason());
					}
					return outcome;
				}
			});
		}
	}

	@Test
	void groupsHeldDuringReplayCountEachEventAndFollowTheHistory() throws Exception {
		for (int capacity : new int[]{6, 5}) {
			List<String> grouped = replayScenario(capacity, true);
			List<String> separate = replayScenario(capacity, false);
			Assertions.assertEquals(separate, grouped, "capacity " + capacity);
			if (capacity == 6)
				Assertions.assertEquals("history-0,history-1,history-2,live-0,live-1,live-2", grouped.get(0));
			else
				Assertions.assertTrue(grouped.contains("terminated BACKPRESSURE " + SseReplayOverflowException.class.getName()), grouped.toString());
		}
	}

	private static List<String> replayScenario(int capacity, boolean grouped) throws Exception {
		try (Fixture fixture = new Fixture(capacity)) {
			return fixture.run(() -> {
				List<SseEvent> live = new ArrayList<>(), history = new ArrayList<>();
				for (int i = 0; i < 3; i++) {
					live.add(SseEvent.withData("live-" + i).build());
					history.add(SseEvent.withData("history-" + i).build());
				}
				AtomicReference<String> failure = new AtomicReference<>("none");
				fixture.handshake = () -> SseHandshakeResult.Accepted.builder().replayInitializer(null, (cursor, unicaster) -> {
					try {
						// Live events published while history is read are held behind it.
						publish(fixture.broadcaster(), live, grouped);
						if (grouped) unicaster.unicastEvents(history);
						else for (SseEvent event : history) unicaster.unicastEvent(event);
					} catch (IllegalStateException e) {
						failure.set(e.getClass().getName());
						throw e;
					}
				}).build();

				try (Socket client = fixture.connect("/feed")) {
					List<String> outcome = new ArrayList<>();
					if (capacity >= 6) {
						String wire = new String(client.getInputStream().readNBytes(expectedBytes(history) + expectedBytes(live)), StandardCharsets.UTF_8);
						if (grouped) {
							await(() -> fixture.writeDurations.size() == 6);
							// The live group survives the replay hold as a single write.
							Assertions.assertSame(fixture.writeDurations.get(3), fixture.writeDurations.get(5));
						}
						outcome.add(wire.replace("data: ", "").replace("\n\n", ",").replaceAll(",$", ""));
					} else {
						Assertions.assertEquals(-1, client.getInputStream().read());
						await(() -> !fixture.terminations.isEmpty());
						StreamTermination termination = fixture.terminations.get(0);
						outcome.add("terminated " + termination.getReason() + " "
								+ termination.getCause().map(cause -> cause.getClass().getName()).orElse("no cause"));
						await(() -> !failure.get().equals("none"));
					}
					outcome.add("initializer failure " + failure.get());
					outcome.addAll(fixture.metrics);
					return outcome;
				}
			});
		}
	}

	@Test
	void aSlowReaderTimesOutOnAGroupAsOnASingleEvent() throws Exception {
		String grouped = slowReaderScenario(true);
		String separate = slowReaderScenario(false);
		Assertions.assertEquals(separate, grouped);
		Assertions.assertTrue(grouped.startsWith("WRITE_FAILED java.net.SocketTimeoutException"), grouped);
	}

	private static String slowReaderScenario(boolean grouped) throws Exception {
		try (Fixture fixture = new Fixture(40_000, Duration.ofMillis(500))) {
			return fixture.run(() -> {
				// The client never reads: once the socket buffers fill, a write blocks until its deadline.
				try (Socket client = fixture.connect("/feed", 8_192)) {
					SseBroadcaster broadcaster = fixture.broadcaster();
					List<SseEvent> burst = new ArrayList<>();
					for (int i = 0; i < 8; i++)
						burst.add(SseEvent.withData("p".repeat(1_900)).build());
					for (int i = 0; i < 4_000 && fixture.terminations.isEmpty(); i++)
						publish(broadcaster, burst, grouped);
					await(() -> !fixture.terminations.isEmpty());
					StreamTermination termination = fixture.terminations.get(0);
					await(() -> !fixture.recorded("fail").isEmpty());
					// Every announced event is reported once, as written or as failed.
					await(() -> fixture.recorded("will").size() == fixture.recorded("did").size() + fixture.recorded("fail").size());
					List<String> outcomes = new ArrayList<>(fixture.observed);
					outcomes.removeIf(entry -> entry.startsWith("will "));
					int written = fixture.recorded("did").size();
					Assertions.assertEquals(fixture.recorded("did"), outcomes.subList(0, written), "nothing is written after a failed write");
					// The frames the socket accepted in full are the events reported as written. A deadline that is
					// elected just as the last byte is accepted reports that one frame as failed.
					String wire = new String(client.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
					int frames = wire.split("\n\n", -1).length - 1;
					Assertions.assertTrue(written <= frames && frames <= written + 1, written + " written, " + frames + " frames received");
					return termination.getReason() + " " + termination.getCause().map(cause -> cause.getClass().getName()).orElse("no cause");
				}
			});
		}
	}

	@Test
	void aPeerResetDuringAGroupIsADisconnectNotAWriteFailure() throws Exception {
		for (boolean grouped : new boolean[]{true, false}) {
			try (Fixture fixture = new Fixture(40_000)) {
				fixture.run(() -> {
					Socket client = fixture.connect("/feed", 8_192);
					SseBroadcaster broadcaster = fixture.broadcaster();
					List<SseEvent> burst = new ArrayList<>();
					for (int i = 0; i < 8; i++)
						burst.add(SseEvent.withData("p".repeat(1_900)).build());
					for (int i = 0; i < 600; i++)
						publish(broadcaster, burst, grouped);
					client.setSoLinger(true, 0);
					client.close();
					for (int i = 0; i < 2_000 && fixture.terminations.isEmpty(); i++)
						publish(broadcaster, burst, grouped);
					await(() -> !fixture.terminations.isEmpty());
					Assertions.assertEquals(StreamTerminationReason.CLIENT_DISCONNECTED, fixture.terminations.get(0).getReason(),
							grouped ? "grouped" : "separate");
					return null;
				});
			}
		}
	}

	@Test
	void thePredicateIsEvaluatedOnceForEachConnectionAndSelectsWholeLists() throws Exception {
		try (Fixture fixture = new Fixture(128)) {
			fixture.run(() -> {
				try (Socket selected = fixture.connect("/feed?who=a"); Socket skipped = fixture.connect("/feed?who=b")) {
					List<SseEvent> events = new ArrayList<>();
					for (int i = 0; i < 20; i++)
						events.add(SseEvent.withData("only-a-" + i).build());
					events.add(SseEvent.withData("the end").build());
					AtomicInteger evaluations = new AtomicInteger();
					fixture.broadcaster().broadcastEvents(connection -> {
						evaluations.incrementAndGet();
						return connection.getRequest().getQueryParameter("who").orElse("").equals("a");
					}, events);
					Assertions.assertEquals(2, evaluations.get());

					String wire = readUntilEndsWith(selected, "data: the end\n\n");
					Assertions.assertEquals(21, wire.split("\n\n").length);
					// Everything sent to the skipped connection so far would precede this marker.
					fixture.broadcaster().broadcastEvent(SseEvent.withData("marker").build());
					Assertions.assertEquals("data: marker\n\n", readUntilEndsWith(skipped, "\n\n"));
				}
				return null;
			});
		}
	}

	@Test
	void emptyAndSingletonListsAndNulls() throws Exception {
		try (Fixture fixture = new Fixture(128)) {
			fixture.run(() -> {
				try (Socket client = fixture.connect("/feed")) {
					SseBroadcaster broadcaster = fixture.broadcaster();
					broadcaster.broadcastEvents(List.of());
					broadcaster.broadcastEvents(connection -> true, List.of());
					Assertions.assertEquals(List.of(), fixture.metrics);

					broadcaster.broadcastEvents(List.of(SseEvent.withData("alone").build()));
					Assertions.assertEquals("data: alone\n\n", readUntilEndsWith(client, "\n\n"));
					Assertions.assertEquals(List.of("broadcast attempted=1 enqueued=1 dropped=0"), fixture.metrics);

					Assertions.assertThrows(NullPointerException.class, () -> broadcaster.broadcastEvents(null));
					Assertions.assertThrows(NullPointerException.class, () -> broadcaster.broadcastEvents(null, List.of()));
					List<SseEvent> withNull = new ArrayList<>();
					withNull.add(SseEvent.withData("never sent").build());
					withNull.add(null);
					Assertions.assertThrows(NullPointerException.class, () -> broadcaster.broadcastEvents(withNull));
					// Nothing of a rejected list was queued.
					broadcaster.broadcastEvent(SseEvent.withData("marker").build());
					Assertions.assertEquals("data: marker\n\n", readUntilEndsWith(client, "\n\n"));
				}
				return null;
			});
		}
	}

	@Test
	void transportsWithoutGroupSupportForwardEachEvent() {
		List<String> calls = new ArrayList<>();
		InvocationHandler handler = (proxy, method, arguments) -> {
			if (method.isDefault())
				return InvocationHandler.invokeDefault(proxy, method, arguments);
			if (method.getName().equals("broadcastEvent"))
				calls.add("broadcast " + ((SseEvent) arguments[0]).getData().orElseThrow());
			else if (method.getName().equals("broadcastEventBy"))
				calls.add("broadcastBy");
			else if (method.getName().equals("unicastEvent"))
				calls.add("unicast " + ((SseEvent) arguments[0]).getData().orElseThrow());
			return null;
		};
		SseBroadcaster broadcaster = (SseBroadcaster) Proxy.newProxyInstance(
				SseBroadcaster.class.getClassLoader(), new Class<?>[]{SseBroadcaster.class}, handler);
		SseUnicaster unicaster = (SseUnicaster) Proxy.newProxyInstance(
				SseUnicaster.class.getClassLoader(), new Class<?>[]{SseUnicaster.class}, handler);
		List<SseEvent> events = List.of(SseEvent.withData("one").build(), SseEvent.withData("two").build());

		broadcaster.broadcastEvents(events);
		broadcaster.broadcastEvents(connection -> true, events);
		unicaster.unicastEvents(events);
		Assertions.assertEquals(List.of("broadcast one", "broadcast two", "broadcastBy", "broadcastBy", "unicast one", "unicast two"), calls);
		Assertions.assertThrows(NullPointerException.class, () -> unicaster.unicastEvents(null));
	}

	@Test
	void theSimulatorDeliversGroupsInOrder() {
		SokletConfig config = SokletConfig.withSseServer(SseServer.withPort(0).build())
				.resourceMethodResolver(ResourceMethodResolver.fromClasses(Set.of(Resource.class)))
				.instanceProvider(new InstanceProvider() {
					@Override public <T> T provide(Class<T> type) {
						return type == Resource.class
								? type.cast(new Resource(() -> SseHandshakeResult.Accepted.builder().clientInitializer(unicaster ->
								unicaster.unicastEvents(List.of(SseEvent.withData("history-0").build(), SseEvent.withData("history-1").build()))).build()))
								: InstanceProvider.defaultInstance().provide(type);
					}
				})
				.lifecycleObserver(new LifecycleObserver() { @Override public void didReceiveLogEvent(LogEvent event) {} })
				.build();
		SokletSimulator.run(SimulatorConfig.fromSokletConfig(config), simulator -> {
			SseRequestResult.HandshakeAccepted accepted = Assertions.assertInstanceOf(SseRequestResult.HandshakeAccepted.class,
					simulator.performSseRequest(Request.fromPath(HttpMethod.GET, "/feed")));
			List<String> deliveries = new ArrayList<>();
			accepted.registerEventConsumer(event -> deliveries.add(event.getData().orElseThrow()));
			SseBroadcaster broadcaster = simulator.getSseServer().orElseThrow().acquireBroadcaster(FEED).orElseThrow();
			List<SseEvent> events = new ArrayList<>();
			for (int i = 0; i < 20; i++)
				events.add(SseEvent.withData("live-" + i).build());
			broadcaster.broadcastEvents(events);
			broadcaster.broadcastEvents(connection -> false, events);
			List<String> expected = new ArrayList<>(List.of("history-0", "history-1"));
			for (int i = 0; i < 20; i++)
				expected.add("live-" + i);
			Assertions.assertEquals(expected, deliveries);
			accepted.close();
		});
	}

	@Test
	void aUnitThatOneConnectionTakesAndAnotherRefusesIsReportedAsSeparateBroadcasts() throws Exception {
		List<String> grouped = mixedAudienceScenario(true);
		List<String> separate = mixedAudienceScenario(false);
		Assertions.assertEquals(separate, grouped);
		Assertions.assertEquals(List.of(
				"broadcast attempted=2 enqueued=2 dropped=0",
				"broadcast attempted=2 enqueued=2 dropped=0",
				"drop e2/9/payload-2 QUEUE_FULL bytes=" + "id: e2\ndata: payload-2\n\n".length() + " depth=4",
				"broadcast attempted=2 enqueued=1 dropped=1",
				"broadcast attempted=1 enqueued=1 dropped=0",
				"terminated BACKPRESSURE",
				"taker received gate,payload-0,payload-1,payload-2,payload-3"), grouped);
	}

	private static List<String> mixedAudienceScenario(boolean grouped) throws Exception {
		// Capacity 4 and both writers held on a first event. Two events sent to "b" alone leave it room for two more,
		// so a burst of four fits "a" whole and overflows "b" at its third event.
		try (Fixture fixture = new Fixture(4)) {
			return fixture.run(() -> {
				CountDownLatch writersHeld = new CountDownLatch(2);
				CountDownLatch releaseWriters = new CountDownLatch(1);
				fixture.onWillWrite = event -> {
					if (event.getId().orElse("").equals("gate")) {
						writersHeld.countDown();
						awaitQuietly(releaseWriters);
					}
				};
				try (Socket taker = fixture.connect("/feed?who=a"); Socket refuser = fixture.connect("/feed?who=b")) {
					SseBroadcaster broadcaster = fixture.broadcaster();
					broadcaster.broadcastEvent(SseEvent.withData("gate").id("gate").build());
					Assertions.assertTrue(writersHeld.await(10, TimeUnit.SECONDS));
					for (int i = 0; i < 2; i++)
						broadcaster.broadcastEvent(connection -> connection.getRequest().getQueryParameter("who").orElse("").equals("b"),
								SseEvent.withData("filler-" + i).build());

					int reportedBefore = fixture.metrics.size();
					List<SseEvent> events = new ArrayList<>();
					for (int i = 0; i < 4; i++)
						events.add(SseEvent.withData("payload-" + i).id("e" + i).build());
					publish(broadcaster, events, grouped);
					List<String> outcome = new ArrayList<>(fixture.metrics.subList(reportedBefore, fixture.metrics.size()));

					releaseWriters.countDown();
					await(() -> !fixture.terminations.isEmpty());
					outcome.add("terminated " + fixture.terminations.get(0).getReason());
					String wire = readUntilEndsWith(taker, "data: payload-3\n\n");
					outcome.add("taker received " + wire.replaceAll("id: [a-z0-9]+\n", "").replace("data: ", "").replace("\n\n", ",").replaceAll(",$", ""));
					Assertions.assertEquals(1, fixture.terminations.size());
					if (grouped) {
						// "a" took the four events as one unit: after its held first event they report one write.
						// "b" was terminated before any of its writes succeeded.
						await(() -> fixture.writeDurations.size() == 5);
						for (int i = 2; i <= 4; i++)
							Assertions.assertSame(fixture.writeDurations.get(1), fixture.writeDurations.get(i));
					}
					return outcome;
				} finally {
					releaseWriters.countDown();
				}
			});
		}
	}

	@Test
	void eventsOfAUnitReportTheQueueDepthsOfSeparateEvents() throws Exception {
		List<String> grouped = queueDepthScenario(true);
		List<String> separate = queueDepthScenario(false);
		Assertions.assertEquals(separate, grouped);
		// The held first event has nine events behind it: the eight of the list and one published after them.
		// The first of the eight has eight behind it, and so on.
		List<String> expected = new ArrayList<>(List.of("gate/4/gate depth=9"));
		for (int i = 0; i < 8; i++)
			expected.add("e" + i + "/9/payload-" + i + " depth=" + (8 - i));
		expected.add("tail/4/tail depth=0");
		Assertions.assertEquals(expected, grouped);
	}

	private static List<String> queueDepthScenario(boolean grouped) throws Exception {
		try (Fixture fixture = new Fixture(16)) {
			return fixture.run(() -> {
				CountDownLatch writerHeld = new CountDownLatch(1);
				CountDownLatch releaseWriter = new CountDownLatch(1);
				fixture.onWillWrite = event -> {
					if (event.getId().orElse("").equals("gate")) {
						writerHeld.countDown();
						awaitQuietly(releaseWriter);
					}
				};
				try (Socket client = fixture.connect("/feed")) {
					SseBroadcaster broadcaster = fixture.broadcaster();
					broadcaster.broadcastEvent(SseEvent.withData("gate").id("gate").build());
					Assertions.assertTrue(writerHeld.await(10, TimeUnit.SECONDS));
					List<SseEvent> events = new ArrayList<>();
					for (int i = 0; i < 8; i++)
						events.add(SseEvent.withData("payload-" + i).id("e" + i).build());
					publish(broadcaster, events, grouped);
					broadcaster.broadcastEvent(SseEvent.withData("tail").id("tail").build());
					releaseWriter.countDown();
					await(() -> fixture.writes.size() == 10);
					return new ArrayList<>(fixture.writes);
				} finally {
					releaseWriter.countDown();
				}
			});
		}
	}

	@Test
	void theWillWriteCallbacksOfAUnitRunBeforeItsDidWriteCallbacks() throws Exception {
		List<SseEvent> events = new ArrayList<>();
		for (int i = 0; i < 8; i++)
			events.add(SseEvent.withData("payload-" + i).id("e" + i).build());
		for (boolean grouped : new boolean[]{true, false}) {
			try (Fixture fixture = new Fixture(128)) {
				List<String> observed = fixture.run(() -> {
					try (Socket client = fixture.connect("/feed")) {
						publish(fixture.broadcaster(), events, grouped);
						await(() -> fixture.recorded("did").size() == events.size());
						return new ArrayList<>(fixture.observed);
					}
				});
				List<String> expected = new ArrayList<>();
				if (grouped) {
					expected.addAll(ids(events, "will"));
					expected.addAll(ids(events, "did"));
				} else {
					for (SseEvent event : events) {
						expected.add("will " + label(event));
						expected.add("did " + label(event));
					}
				}
				Assertions.assertEquals(expected, observed, grouped ? "grouped" : "separate");
			}
		}
	}

	@Test
	void aListForAnAbsentAudienceDoesNothing() throws Exception {
		List<SseEvent> events = new ArrayList<>();
		for (int i = 0; i < 20; i++)
			events.add(SseEvent.withData("nobody-" + i).build());
		try (Fixture fixture = new Fixture(128)) {
			fixture.run(() -> {
				SseBroadcaster broadcaster = fixture.broadcaster();
				Assertions.assertEquals(0L, broadcaster.getClientCount());
				broadcaster.broadcastEvents(events);
				broadcaster.broadcastEvents(connection -> true, events);
				publish(broadcaster, events, false);
				Assertions.assertEquals(List.of(), fixture.metrics);
				Assertions.assertEquals(List.of(), fixture.observed);

				// A client that arrives afterwards receives nothing of those lists.
				try (Socket client = fixture.connect("/feed?who=b")) {
					broadcaster.broadcastEvents(connection -> connection.getRequest().getQueryParameter("who").orElse("").equals("a"), events);
					// Broadcast reports are made on the publishing thread, so none can still be on its way.
					Assertions.assertEquals(List.of(), fixture.metrics);
					broadcaster.broadcastEvent(SseEvent.withData("marker").build());
					Assertions.assertEquals("data: marker\n\n", readUntilEndsWith(client, "\n\n"));
				}
				return null;
			});
		}
	}

	@Test
	void aLongListFollowsAnAudienceThatLeavesAndReturnsDuringTheCall() throws Exception {
		try (Fixture fixture = new Fixture(128)) {
			fixture.run(() -> {
				List<SseEvent> events = new ArrayList<>();
				for (int i = 0; i < 24; i++)
					events.add(SseEvent.withData("payload-" + i).id("e" + i).build());
				AtomicReference<Socket> second = new AtomicReference<>();
				AtomicReference<Throwable> failure = new AtomicReference<>();
				AtomicBoolean swapped = new AtomicBoolean();
				try (Socket first = fixture.connect("/feed")) {
					SseBroadcaster broadcaster = fixture.broadcaster();
					// Broadcast totals are reported on the publishing thread once a unit has been queued. At the first
					// report the only client is canceled and another one connects.
					fixture.onBroadcastReported = () -> {
						if (!swapped.compareAndSet(false, true))
							return;
						try {
							fixture.server.terminateConnections(connection -> true);
							await(() -> broadcaster.getClientCount() == 0);
							second.set(fixture.connect("/feed"));
						} catch (Throwable t) {
							failure.set(t);
						}
					};
					broadcaster.broadcastEvents(events);
					Assertions.assertNull(failure.get());
					Socket newcomer = second.get();
					Assertions.assertNotNull(newcomer);
					try (newcomer) {
						// The first unit went to the first client. The newcomer receives the two units that followed.
						String wire = readUntilEndsWith(newcomer, "id: e23\ndata: payload-23\n\n");
						Assertions.assertTrue(wire.startsWith("id: e8\n"), wire);
						Assertions.assertEquals(16, wire.split("\n\n").length, wire);
					}
				}
				return null;
			});
		}
	}

	@Test
	void eventsPassedOverForAnAbsentAudienceAreSkippedOneAtATime() throws Exception {
		// The splitter behind broadcastEvents: next() forms a unit and may read one event ahead for the unit after it;
		// skip() passes over one event, the one read ahead first.
		Class<?> unitsType = Class.forName("com.soklet.DefaultSseServer$SseEventUnits");
		Constructor<?> constructor = unitsType.getDeclaredConstructor(List.class);
		Method next = unitsType.getDeclaredMethod("next");
		Method skip = unitsType.getDeclaredMethod("skip");
		constructor.setAccessible(true);
		next.setAccessible(true);
		skip.setAccessible(true);
		List<SseEvent> events = new ArrayList<>();
		for (int i = 0; i < 20; i++)
			events.add(SseEvent.withData("payload-" + i).id("e" + i).build());

		Object units = constructor.newInstance(events);
		Assertions.assertEquals(eventIds(0, 8), unitIds(next.invoke(units)));
		// e8 was read ahead. Three skips pass over it, e9 and e10.
		for (int i = 0; i < 3; i++)
			Assertions.assertEquals(true, skip.invoke(units));
		Assertions.assertEquals(eventIds(11, 19), unitIds(next.invoke(units)));
		Assertions.assertEquals(eventIds(19, 20), unitIds(next.invoke(units)));
		Assertions.assertNull(next.invoke(units));
		Assertions.assertEquals(false, skip.invoke(units));

		Object skipped = constructor.newInstance(events);
		for (int i = 0; i < 20; i++)
			Assertions.assertEquals(true, skip.invoke(skipped));
		Assertions.assertEquals(false, skip.invoke(skipped));
		Assertions.assertNull(next.invoke(skipped));
	}

	@Test
	void aListInProgressReachesAnAudienceThatArrivesDuringTheCall() throws Exception {
		// While nobody listens, a list is passed over one event at a time, and a client that registers during the call
		// receives the events from that point on. A publisher repeats the list until one call reaches the client. A
		// call that began with the client present starts at e0, so an attempt whose client happened to register
		// between two calls says nothing and is repeated.
		List<SseEvent> built = new ArrayList<>();
		for (int i = 0; i < 4_000; i++)
			built.add(SseEvent.withData("x").id("e" + i).build());
		List<SseEvent> events = List.copyOf(built);
		for (int attempt = 1; firstEventOfAListJoinedInProgress(events) == 0; attempt++)
			Assertions.assertTrue(attempt < 5, "every list reached the newcomer from its first event");
	}

	private static int firstEventOfAListJoinedInProgress(List<SseEvent> events) throws Exception {
		try (Fixture fixture = new Fixture(4096)) {
			return fixture.run(() -> {
				SseBroadcaster broadcaster = fixture.broadcaster();
				AtomicBoolean reached = new AtomicBoolean();
				AtomicReference<Throwable> failure = new AtomicReference<>();
				// The first broadcast report means a call has reached the client; that call is the last one.
				fixture.onBroadcastReported = () -> reached.set(true);
				Thread publisher = new Thread(() -> {
					try {
						while (!reached.get())
							broadcaster.broadcastEvents(events);
					} catch (Throwable t) {
						failure.set(t);
					}
				});
				publisher.start();
				try (Socket client = fixture.connect("/feed")) {
					String wire = readUntilEndsWith(client, "id: e" + (events.size() - 1) + "\ndata: x\n\n");
					publisher.join(20_000);
					Assertions.assertNull(failure.get());
					String[] frames = wire.split("\n\n");
					int first = Integer.parseInt(frames[0].substring("id: e".length(), frames[0].indexOf('\n')));
					// A gapless rest of the list, in order.
					Assertions.assertEquals(events.size() - first, frames.length);
					for (int i = 0; i < frames.length; i++)
						Assertions.assertEquals("id: e" + (first + i) + "\ndata: x", frames[i]);
					return first;
				} finally {
					reached.set(true);
					publisher.join(20_000);
				}
			});
		}
	}

	// ---------------------------------------------------------------------------------------------------------------

	private static List<String> eventIds(int from, int to) {
		List<String> ids = new ArrayList<>();
		for (int i = from; i < to; i++)
			ids.add("e" + i);
		return ids;
	}

	private static List<String> unitIds(Object unit) throws Exception {
		List<String> ids = new ArrayList<>();
		for (Object payload : (Object[]) unit) {
			Field sseEvent = payload.getClass().getDeclaredField("sseEvent");
			sseEvent.setAccessible(true);
			ids.add(((SseEvent) sseEvent.get(payload)).getId().orElseThrow());
		}
		return ids;
	}

	private static void publish(SseBroadcaster broadcaster, List<SseEvent> events, boolean grouped) {
		if (grouped) broadcaster.broadcastEvents(events);
		else for (SseEvent event : events) broadcaster.broadcastEvent(event);
	}

	private static List<String> ids(List<SseEvent> events, String prefix) {
		List<String> ids = new ArrayList<>();
		for (SseEvent event : events)
			ids.add(prefix + " " + label(event));
		return ids;
	}

	private static String label(SseEvent event) {
		String data = event.getData().orElse("");
		return event.getId().orElse(event.getEvent().orElse("")) + "/" + data.length() + "/" + (data.length() > 16 ? data.substring(0, 16) : data);
	}

	private static int expectedBytes(List<SseEvent> events) {
		int bytes = 0;
		for (SseEvent event : events)
			bytes += (event.getId().map(id -> "id: " + id + "\n").orElse("") + "data: " + event.getData().orElseThrow() + "\n\n").length();
		return bytes;
	}

	private static String readUntilEndsWith(Socket socket, String suffix) throws Exception {
		byte[] expected = suffix.getBytes(StandardCharsets.UTF_8);
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		InputStream input = socket.getInputStream();
		byte[] tail = new byte[expected.length];
		int count = 0;
		while (true) {
			int next = input.read();
			if (next < 0)
				throw new AssertionError("Stream ended before " + suffix.trim() + "; read " + bytes.size() + " bytes");
			bytes.write(next);
			System.arraycopy(tail, 1, tail, 0, tail.length - 1);
			tail[tail.length - 1] = (byte) next;
			if (++count >= tail.length && java.util.Arrays.equals(tail, expected))
				return bytes.toString(StandardCharsets.UTF_8);
		}
	}

	private static void await(BooleanSupplier condition) throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
		while (!condition.getAsBoolean()) {
			if (System.nanoTime() > deadline)
				throw new AssertionError("Condition was not met in time");
			Thread.sleep(2);
		}
	}

	private static void awaitQuietly(CountDownLatch latch) {
		try {
			latch.await(20, TimeUnit.SECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	public static final class Resource {
		private final Supplier<SseHandshakeResult> handshake;

		Resource(Supplier<SseHandshakeResult> handshake) {
			this.handshake = handshake;
		}

		@SseEventSource("/feed")
		public SseHandshakeResult feed() {
			return this.handshake.get();
		}
	}

	private interface Scenario<T> {
		T run() throws Exception;
	}

	private static final class Fixture implements AutoCloseable {
		final int port = findFreePort();
		final DefaultSseServer server;
		final SokletConfig config;
		final List<String> observed = new CopyOnWriteArrayList<>();
		final List<String> metrics = new CopyOnWriteArrayList<>();
		final List<Duration> writeDurations = new CopyOnWriteArrayList<>();
		final List<String> writes = new CopyOnWriteArrayList<>();
		final List<String> failedWrites = new CopyOnWriteArrayList<>();
		final List<StreamTermination> terminations = new CopyOnWriteArrayList<>();
		volatile Consumer<SseEvent> onWillWrite = event -> {};
		volatile Runnable onBroadcastReported = () -> {};
		volatile Supplier<SseHandshakeResult> handshake = SseHandshakeResult::accept;

		Fixture(int connectionQueueCapacity) throws Exception {
			this(connectionQueueCapacity, null);
		}

		Fixture(int connectionQueueCapacity, Duration writeTimeout) throws Exception {
			this.server = (DefaultSseServer) SseServer.withPort(this.port).host("127.0.0.1")
					.connectionQueueCapacity(connectionQueueCapacity)
					.writeTimeout(writeTimeout)
					.heartbeatInterval(Duration.ofMinutes(10))
					.verifyConnectionOnceEstablished(false)
					.build();
			this.config = SokletConfig.withSseServer(this.server)
					.resourceMethodResolver(ResourceMethodResolver.fromClasses(Set.of(Resource.class)))
					.instanceProvider(new InstanceProvider() {
						@Override public <T> T provide(Class<T> type) {
							return type == Resource.class ? type.cast(new Resource(() -> handshake.get()))
									: InstanceProvider.defaultInstance().provide(type);
						}
					})
					.lifecyclePolicy(LifecyclePolicy.builder().startupTimeout(Duration.ofSeconds(10))
							.gracefulShutdownTimeout(Duration.ofSeconds(3)).forcedShutdownTimeout(Duration.ofSeconds(2)).build())
					.lifecycleObserver(new LifecycleObserver() {
						@Override public void didReceiveLogEvent(LogEvent event) {}
						@Override public void willWriteSseEvent(SseConnection connection, SseEvent event) {
							observed.add("will " + label(event));
							onWillWrite.accept(event);
						}
						@Override public void didWriteSseEvent(SseConnection connection, SseEvent event, Duration duration) {
							observed.add("did " + label(event));
						}
						@Override public void didFailToWriteSseEvent(SseConnection connection, SseEvent event, Duration duration, Throwable failure) {
							observed.add("fail " + label(event));
						}
						@Override public void didTerminateSseConnection(SseConnection connection, StreamTermination termination) {
							terminations.add(termination);
						}
					})
					.metricsCollector(new MetricsCollector() {
						@Override public void didBroadcastSseEvent(ResourcePathDeclaration route, Integer attempted, Integer enqueued, Integer dropped) {
							metrics.add("broadcast attempted=" + attempted + " enqueued=" + enqueued + " dropped=" + dropped);
							onBroadcastReported.run();
						}
						@Override public void didDropSseEvent(SseConnection connection, SseEvent event, SseEventDropReason reason, Integer payloadBytes, Integer queueDepth) {
							metrics.add("drop " + label(event) + " " + reason + " bytes=" + payloadBytes + " depth=" + queueDepth);
						}
						@Override public void didWriteSseEvent(SseConnection connection, SseEvent event, Duration writeDuration, Duration deliveryLag, Integer payloadBytes, Integer queueDepth) {
							writeDurations.add(writeDuration);
							writes.add(label(event) + " depth=" + queueDepth);
						}
						@Override public void didFailToWriteSseEvent(SseConnection connection, SseEvent event, Duration writeDuration, Throwable failure, Duration deliveryLag, Integer payloadBytes, Integer queueDepth) {
							failedWrites.add(label(event) + " depth=" + queueDepth);
						}
					})
					.build();
		}

		<T> T run(Scenario<T> scenario) throws Exception {
			AtomicReference<T> result = new AtomicReference<>();
			Soklet.run(this.config, () -> result.set(scenario.run()));
			return result.get();
		}

		Socket connect(String pathAndQuery) throws Exception {
			return connect(pathAndQuery, null);
		}

		/** Connects, completes the handshake and waits until the connection is registered with its broadcaster. */
		Socket connect(String pathAndQuery, Integer receiveBufferSize) throws Exception {
			long before = this.server.acquireBroadcaster(FEED).map(SseBroadcaster::getClientCount).orElse(0L);
			Socket socket = new Socket();
			if (receiveBufferSize != null)
				socket.setReceiveBufferSize(receiveBufferSize);
			socket.connect(new InetSocketAddress("127.0.0.1", this.port), 5_000);
			socket.setSoTimeout(20_000);
			socket.getOutputStream().write(("GET " + pathAndQuery + " HTTP/1.1\r\nHost: localhost\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
			String headers = readUntilEndsWith(socket, "\r\n\r\n");
			Assertions.assertTrue(headers.startsWith("HTTP/1.1 200"), headers);
			if (this.handshake.get() instanceof SseHandshakeResult.Accepted accepted && accepted.getClientInitializer().isPresent())
				return socket;
			await(() -> this.server.acquireBroadcaster(FEED).map(SseBroadcaster::getClientCount).orElse(0L) > before);
			return socket;
		}

		SseBroadcaster broadcaster() {
			return this.server.acquireBroadcaster(FEED).orElseThrow();
		}

		List<String> recorded(String prefix) {
			List<String> matching = new ArrayList<>();
			for (String entry : this.observed)
				if (entry.startsWith(prefix + " "))
					matching.add(entry);
			return matching;
		}

		@Override public void close() {}
	}
}
