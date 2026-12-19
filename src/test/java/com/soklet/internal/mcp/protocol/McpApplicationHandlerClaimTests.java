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

package com.soklet.internal.mcp.protocol;

import com.soklet.internal.mcp.protocol.McpApplicationHandlerDispatcher.Admission;
import com.soklet.internal.mcp.protocol.McpApplicationHandlerDispatcher.Ticket;
import com.soklet.internal.mcp.protocol.McpApplicationHandlerDispatcher.TicketState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.annotation.concurrent.NotThreadSafe;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

/** Control executor entry separately from admission and physical worker retirement. */
@NotThreadSafe
@Timeout(30)
public class McpApplicationHandlerClaimTests {
	private final HeldExecutor executor = new HeldExecutor();
	private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
	private final List<Throwable> failures = new CopyOnWriteArrayList<>();
	private final List<Integer> executed = new CopyOnWriteArrayList<>();
	private final List<Integer> interrupted = new CopyOnWriteArrayList<>();
	private final AtomicInteger exits = new AtomicInteger();

	@AfterEach
	public void stopWorkers() throws InterruptedException {
		workers.shutdownNow();
		Assertions.assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
		executor.shutdown();
		// Handler failures are reported to the ticket, not the executor's Future.
		if (!failures.isEmpty())
			Assertions.fail("Unexpected ticket failure", failures.getFirst());
	}

	@Test
	public void onlyBuiltInApplicationHandlersOptIntoClaiming() throws Exception {
		assertClaimPolicy(McpApplicationHandlerExecutorFactory.production(), true);
		assertClaimPolicy(ignored -> executor, false);
	}

	private void assertClaimPolicy(McpApplicationHandlerExecutorFactory factory, boolean enabled)
			throws Exception {
		var execution = new McpApplicationExecution(McpApplicationExecutionConfiguration.productionDefaults(),
				McpApplicationClock.SYSTEM, factory);
		try {
			Object dispatcher = field(execution, "dispatcher");
			Assertions.assertEquals(enabled, field(dispatcher, "unclaimed") != null);
			Assertions.assertNull(field(field(execution, "sessionOwnerPolicyDispatcher"), "unclaimed"));
		} finally {
			execution.stop();
			Assertions.assertTrue(execution.awaitTermination(Duration.ofSeconds(5)));
		}
	}

	@Test
	public void claimingAnotherTicketKeepsTheExecutorLoaderAndInheritsNoRequestValues() throws Exception {
		var dispatcher = new McpApplicationHandlerDispatcher(2, 1, executor,
				McpApplicationExecutionObserver.disabledInstance(), () -> {}, true);
		var marker = new InheritableThreadLocal<Integer>();
		Thread caller = Thread.currentThread();
		ClassLoader original = caller.getContextClassLoader();
		ClassLoader application = new ClassLoader(original) {};
		try {
			caller.setContextClassLoader(application);
			try (var handlers = McpApplicationHandlerExecutorFactory.production().create(2)) {
				caller.setContextClassLoader(original);
				for (int id : List.of(1, 2)) {
					Ticket ticket = dispatcher.newTicket(() -> {
						record(id);
						Assertions.assertNull(marker.get());
						Assertions.assertSame(application, Thread.currentThread().getContextClassLoader());
					}, failures::add, failures::add, exits::incrementAndGet);
					Assertions.assertEquals(Admission.DISPATCHED, dispatcher.admit(ticket));
				}
				// Launch the second worker first. It must run ticket 1 without worker 2's marker.
				marker.set(2);
				handlers.submit(executor.commands.removeLast()).get(5, TimeUnit.SECONDS);
				Assertions.assertEquals(List.of(1), executed);
				marker.set(1);
				handlers.submit(executor.commands.removeFirst()).get(5, TimeUnit.SECONDS);
				Assertions.assertEquals(List.of(1, 2), executed);
				assertDrained(dispatcher, 2);
			}
		} finally {
			marker.remove();
			caller.setContextClassLoader(original);
		}
	}

	@Test
	public void laterWorkerTakesOldestReservationAndDrainsInOrder() throws Exception {
		assertReverseStart(true, List.of(0, 1, 2, 4, 5));
	}

	@Test
	public void optedOutWorkersKeepTheirOriginalAssignments() throws Exception {
		assertReverseStart(false, List.of(1, 2, 4, 5, 0));
	}

	private void assertReverseStart(boolean claimOnEntry, List<Integer> expected) throws Exception {
		List<Ticket> tickets = new ArrayList<>();
		AtomicInteger released = new AtomicInteger();
		var dispatcher = new McpApplicationHandlerDispatcher(2, 4, executor,
				McpApplicationExecutionObserver.disabledInstance(), () -> {
					if (released.incrementAndGet() == 1)
						tickets.get(expected.get(1)).requestInterrupt();
				}, claimOnEntry);
		for (int i = 0; i < 6; i++) {
			Ticket ticket = ticket(dispatcher, i);
			tickets.add(ticket);
			Assertions.assertEquals(i < 2 ? Admission.DISPATCHED : Admission.QUEUED, dispatcher.admit(ticket));
		}
		Assertions.assertEquals(Admission.REJECTED, dispatcher.admit(ticket(dispatcher, 6)));
		Assertions.assertEquals(2, dispatcher.snapshot().maximumObservedActiveSlots());
		Assertions.assertEquals(4, dispatcher.snapshot().maximumObservedQueueDepth());
		Assertions.assertTrue(dispatcher.cancelBeforeDispatch(tickets.get(3)));
		dispatcher.beginGracefulDrain();

		Runnable delayed = executor.commands.removeFirst();
		if (claimOnEntry) {
			assertUnclaimed(dispatcher, 2);
			// A delayed launch must not retain the original request or submitter.
			Assertions.assertNull(field(delayed, "pending"));
			Assertions.assertNull(field(delayed, "submittingThread"));
		}
		runWorker(executor.commands.removeLast());
		Assertions.assertEquals(expected.subList(0, 4), executed);
		Assertions.assertEquals(1, dispatcher.snapshot().activeSlots());
		Assertions.assertEquals(0, dispatcher.snapshot().queueDepth());
		if (claimOnEntry)
			assertUnclaimed(dispatcher, 1);
		Assertions.assertEquals(TicketState.DISPATCHED, tickets.get(expected.getLast()).state());
		Assertions.assertEquals(5, exits.get());
		runWorker(delayed);
		Assertions.assertEquals(expected, executed);
		Assertions.assertEquals(List.of(expected.get(1)), interrupted);
		Assertions.assertEquals(5, released.get());
		Assertions.assertFalse(dispatcher.snapshot().accepting());
		assertDrained(dispatcher, 6);
	}

	@Test
	public void unresolvedSubmissionIsSkippedUntilAccepted() throws Exception {
		assertDelayedSubmission(false);
	}

	@Test
	public void failedSubmissionCannotBeClaimedByAnotherWorker() throws Exception {
		assertDelayedSubmission(true);
	}

	private void assertDelayedSubmission(boolean reject) throws Exception {
		var dispatcher = dispatcher(2, () -> {});
		var entered = new CountDownLatch(1);
		var release = new CountDownLatch(1);
		executor.nextSubmission.set(command -> {
			entered.countDown();
			await(release);
			if (reject)
				throw new RejectedExecutionException();
			executor.commands.add(command);
		});
		Ticket first = ticket(dispatcher, 0);
		Future<Admission> admission = workers.submit(() -> dispatcher.admit(first));
		try {
			await(entered);
			Assertions.assertEquals(Admission.DISPATCHED, dispatcher.admit(ticket(dispatcher, 1)));
			Assertions.assertEquals(Admission.QUEUED, dispatcher.admit(ticket(dispatcher, 2)));
			runWorker(executor.commands.removeFirst());
			Assertions.assertEquals(List.of(1, 2), executed);
			Assertions.assertEquals(1, dispatcher.snapshot().activeSlots());
			assertUnclaimed(dispatcher, 1);
			Assertions.assertNull(first.handlerThread());
		} finally {
			release.countDown();
		}
		Assertions.assertEquals(Admission.DISPATCHED, admission.get(5, TimeUnit.SECONDS));
		if (reject) {
			Assertions.assertEquals(TicketState.REJECTED, first.state());
			Assertions.assertInstanceOf(RejectedExecutionException.class, failures.removeFirst());
			Assertions.assertEquals(List.of(1, 2), executed);
		} else {
			runWorker(executor.commands.removeFirst());
			Assertions.assertEquals(TicketState.EXITED, first.state());
			Assertions.assertEquals(List.of(1, 2, 0), executed);
		}
		assertDrained(dispatcher, 3);
	}

	@Test
	public void rejectionOfOnlyLaunchAlsoReleasesStrandedTickets() throws Exception {
		var dispatcher = dispatcher(1, () -> {});
		var rejection = new RejectedExecutionException();
		// Reenter admission while the only submission is in progress.
		executor.nextSubmission.set(command -> {
			for (int i = 1; i <= 8; i++)
				Assertions.assertEquals(Admission.QUEUED, dispatcher.admit(ticket(dispatcher, i)));
			throw rejection;
		});
		dispatcher.admit(ticket(dispatcher, 0));
		Assertions.assertEquals(Collections.nCopies(9, rejection), failures);
		failures.clear();
		Assertions.assertTrue(executed.isEmpty());
		assertDrained(dispatcher, 9);
	}

	@Test
	public void inlineExecutionAndImmediateRejectionReleaseTheirReservations() throws Exception {
		var dispatcher = dispatcher(1, () -> {});
		executor.nextSubmission.set(Runnable::run);
		Ticket inline = ticket(dispatcher, 0);
		dispatcher.admit(inline);
		Assertions.assertEquals(TicketState.REJECTED, inline.state());
		Assertions.assertInstanceOf(RejectedExecutionException.class, failures.removeFirst());

		var rejection = new RejectedExecutionException();
		executor.nextSubmission.set(command -> { throw rejection; });
		Ticket rejected = ticket(dispatcher, 1);
		dispatcher.admit(rejected);
		Assertions.assertEquals(TicketState.REJECTED, rejected.state());
		Assertions.assertSame(rejection, failures.removeFirst());
		Assertions.assertTrue(executed.isEmpty());
		assertDrained(dispatcher, 2);
	}

	@Test
	public void workerCanFinishBeforeExecuteReturnsWithoutPublishingTwice() throws Exception {
		var dispatcher = dispatcher(1, () -> {});
		executor.nextSubmission.set(this::runWorker);
		Ticket first = ticket(dispatcher, 0);
		dispatcher.admit(first);
		Assertions.assertEquals(TicketState.EXITED, first.state());
		dispatcher.admit(ticket(dispatcher, 1));
		runWorker(executor.commands.removeFirst());
		Assertions.assertEquals(List.of(0, 1), executed);
		assertDrained(dispatcher, 2);
	}

	@Test
	public void stopCancelsQueuedWorkAndInterruptsUnclaimedTicketsOnce() throws Exception {
		var dispatcher = dispatcher(2, () -> {});
		var cancellations = new CopyOnWriteArrayList<Integer>();
		for (int i = 0; i < 4; i++) {
			int id = i;
			dispatcher.admit(dispatcher.newTicket(() -> record(id), failures::add,
					ignored -> cancellations.add(id), exits::incrementAndGet));
		}
		Runnable cancel = dispatcher.stopAcceptingAndReserveCancellation(new CancellationException());
		cancel.run();
		cancel.run();
		Collections.sort(cancellations);
		Assertions.assertEquals(List.of(0, 1, 2, 3), cancellations);
		Assertions.assertEquals(2, exits.get());
		assertUnclaimed(dispatcher, 2);
		runWorker(executor.commands.removeLast());
		runWorker(executor.commands.removeFirst());
		Assertions.assertEquals(List.of(0, 1), executed);
		Assertions.assertEquals(executed, interrupted);
		assertDrained(dispatcher, 4);
	}

	@Test
	public void promotionWaitsForRetirementCallbacksWhileOtherWorkersProgress() throws Exception {
		var retiring = new CountDownLatch(1);
		var release = new CountDownLatch(1);
		var releases = new AtomicInteger();
		var dispatcher = dispatcher(2, () -> {
			if (releases.incrementAndGet() == 1) {
				retiring.countDown();
				try {
					await(release);
				} catch (AssertionError failure) {
					// The dispatcher isolates failures from slot-release callbacks.
					failures.add(failure);
				}
			}
		});
		List<Ticket> tickets = new ArrayList<>();
		for (int i = 0; i < 5; i++) {
			tickets.add(ticket(dispatcher, i));
			dispatcher.admit(tickets.get(i));
		}
		Future<?> worker = workers.submit(executor.commands.removeLast());
		try {
			await(retiring);
			// Ticket 2 owns a slot but the callback for ticket 0 is still running.
			runWorker(executor.commands.removeFirst());
			Assertions.assertEquals(List.of(0, 1, 3, 4), executed);
			Assertions.assertEquals(TicketState.DISPATCHED, tickets.get(2).state());
			Assertions.assertNull(tickets.get(2).handlerThread());
			Assertions.assertEquals(3, exits.get());
			Assertions.assertEquals(1, dispatcher.snapshot().activeSlots());
			Assertions.assertEquals(0, dispatcher.snapshot().queueDepth());
			assertUnclaimed(dispatcher, 1);
		} finally {
			release.countDown();
		}
		worker.get(5, TimeUnit.SECONDS);
		Assertions.assertEquals(List.of(0, 1, 3, 4, 2), executed);
		Assertions.assertEquals(5, releases.get());
		assertDrained(dispatcher, 5);
	}

	@Test
	public void liveAndPendingInterruptsFollowTicketsAcrossWorkerReassignment() throws Exception {
		var dispatcher = dispatcher(2, () -> {});
		var entered = new CountDownLatch(1);
		var blocked = new CountDownLatch(1);
		var actual = new AtomicReference<Thread>();
		Ticket first = dispatcher.newTicket(() -> {
			actual.set(Thread.currentThread());
			entered.countDown();
			try {
				blocked.await();
				Assertions.fail("First handler was not interrupted");
			} catch (InterruptedException expected) {
				interrupted.add(0);
			}
		}, failures::add, failures::add, exits::incrementAndGet);
		Ticket second = ticket(dispatcher, 1);
		dispatcher.admit(first);
		dispatcher.admit(second);
		dispatcher.admit(ticket(dispatcher, 2));
		Future<?> worker = workers.submit(executor.commands.removeLast());
		try {
			await(entered);
			Assertions.assertSame(actual.get(), first.handlerThread());
			Assertions.assertNull(second.handlerThread());
			second.requestInterrupt();
			first.requestInterrupt();
			worker.get(5, TimeUnit.SECONDS);
		} finally {
			blocked.countDown();
		}
		Assertions.assertNull(first.handlerThread());
		Assertions.assertNull(second.handlerThread());
		runWorker(executor.commands.removeFirst());
		Assertions.assertEquals(List.of(0, 1), interrupted);
		Assertions.assertEquals(List.of(1, 2), executed);
		assertDrained(dispatcher, 3);
	}

	@RepeatedTest(10)
	public void concurrentClaimsAndPromotionsExecuteEveryTicketExactlyOnce() throws Exception {
		var releases = new AtomicInteger();
		var dispatcher = dispatcher(16, releases::incrementAndGet);
		var running = new AtomicInteger();
		var full = new CountDownLatch(16);
		for (int i = 0; i < 80; i++) {
			int id = i;
			Ticket ticket = dispatcher.newTicket(() -> {
				int active = running.incrementAndGet();
				try {
					Assertions.assertTrue(active <= 16);
					// Hold the first 16 handlers until every slot is occupied, then
					// let them race to promote and claim the queued tickets.
					full.countDown();
					await(full);
					record(id);
				} finally {
					running.decrementAndGet();
				}
			}, failures::add, failures::add, exits::incrementAndGet);
			Assertions.assertEquals(i < 16 ? Admission.DISPATCHED : Admission.QUEUED,
					dispatcher.admit(ticket));
		}
		Assertions.assertEquals(16, executor.commands.size());
		assertUnclaimed(dispatcher, 16);
		dispatcher.beginGracefulDrain();
		List<Future<?>> results = new ArrayList<>();
		while (!executor.commands.isEmpty())
			results.add(workers.submit(executor.commands.removeLast()));
		for (Future<?> result : results)
			result.get(5, TimeUnit.SECONDS);
		Assertions.assertEquals(IntStream.range(0, 80).boxed().toList(), executed.stream().sorted().toList());
		Assertions.assertEquals(16, dispatcher.snapshot().maximumObservedActiveSlots());
		Assertions.assertEquals(80, releases.get());
		assertDrained(dispatcher, 80);
	}

	private McpApplicationHandlerDispatcher dispatcher(int slots, Runnable onRelease) {
		return new McpApplicationHandlerDispatcher(slots, 64, executor,
				McpApplicationExecutionObserver.disabledInstance(), onRelease, true);
	}

	private Ticket ticket(McpApplicationHandlerDispatcher dispatcher, int id) {
		var owner = new AtomicReference<Ticket>();
		Ticket ticket = dispatcher.newTicket(() -> {
			Assertions.assertSame(Thread.currentThread(), owner.get().handlerThread());
			record(id);
		}, failures::add, failures::add, exits::incrementAndGet);
		owner.set(ticket);
		return ticket;
	}

	private void record(int id) {
		executed.add(id);
		if (Thread.interrupted())
			interrupted.add(id);
	}

	private void assertDrained(McpApplicationHandlerDispatcher dispatcher, int expectedExits)
			throws ReflectiveOperationException {
		Assertions.assertEquals(expectedExits, exits.get());
		Assertions.assertTrue(executor.commands.isEmpty());
		Assertions.assertEquals(0, dispatcher.snapshot().activeSlots());
		Assertions.assertEquals(0, dispatcher.snapshot().queueDepth());
		// The snapshot does not expose stale entries that would retain completed requests.
		if (field(dispatcher, "unclaimed") != null)
			assertUnclaimed(dispatcher, 0);
	}

	private static void assertUnclaimed(McpApplicationHandlerDispatcher dispatcher, int count)
			throws ReflectiveOperationException {
		Deque<?> reservations = Assertions.assertInstanceOf(Deque.class, field(dispatcher, "unclaimed"));
		Assertions.assertEquals(count, reservations.size());
	}

	private static Object field(Object target, String name) throws ReflectiveOperationException {
		Field field = target.getClass().getDeclaredField(name);
		field.setAccessible(true);
		return field.get(target);
	}

	private void runWorker(Runnable command) {
		Future<?> result = workers.submit(command);
		Assertions.assertDoesNotThrow(() -> result.get(5, TimeUnit.SECONDS));
	}

	private static void await(CountDownLatch latch) {
		Assertions.assertTrue(Assertions.assertDoesNotThrow(() -> latch.await(5, TimeUnit.SECONDS)));
	}

	private static final class HeldExecutor extends AbstractExecutorService {
		private final Deque<Runnable> commands = new ConcurrentLinkedDeque<>();
		private final AtomicReference<Executor> nextSubmission = new AtomicReference<>();
		private volatile boolean shutdown;

		@Override
		public void execute(Runnable command) {
			if (shutdown)
				throw new RejectedExecutionException();
			Executor override = nextSubmission.getAndSet(null);
			if (override == null)
				commands.addLast(command);
			else
				override.execute(command);
		}

		@Override public void shutdown() { shutdown = true; }
		@Override public boolean isShutdown() { return shutdown; }
		@Override public boolean isTerminated() { return shutdown && commands.isEmpty(); }
		@Override public boolean awaitTermination(long timeout, TimeUnit unit) { return isTerminated(); }

		@Override
		public List<Runnable> shutdownNow() {
			shutdown();
			List<Runnable> pending = List.copyOf(commands);
			commands.clear();
			return pending;
		}
	}
}
