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

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Focused contract tests for the public MCP task-event boundary.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
public class McpTaskEventPublisherTests {
	@Test
	public void inMemoryPublishersBroadcastIndependentlyAndRegistrationsClose()
			throws Exception {
		McpTaskEventPublisher first =
				McpTaskEventPublisher.fromInMemoryDefaults();
		McpTaskEventPublisher second =
				McpTaskEventPublisher.fromInMemoryDefaults();
		List<String> firstEvents = new ArrayList<>();
		List<String> peerEvents = new ArrayList<>();
		List<String> secondEvents = new ArrayList<>();
		McpSubscriptionEventRegistration firstRegistration =
				first.subscribe(firstEvents::add);
		McpSubscriptionEventRegistration peerRegistration =
				first.subscribe(peerEvents::add);
		McpSubscriptionEventRegistration secondRegistration =
				second.subscribe(secondEvents::add);

		first.publishTaskChanged("task-one");
		Assertions.assertEquals(List.of("task-one"), firstEvents);
		Assertions.assertEquals(List.of("task-one"), peerEvents);
		Assertions.assertTrue(secondEvents.isEmpty());

		firstRegistration.close();
		firstRegistration.close();
		first.publishTaskChanged("task-two");
		Assertions.assertEquals(List.of("task-one"), firstEvents);
		Assertions.assertEquals(List.of("task-one", "task-two"), peerEvents);

		peerRegistration.close();
		secondRegistration.close();
	}

	@Test
	public void multipleFailuresAreIsolatedToOnePublication() {
		McpTaskEventPublisher publisher =
				McpTaskEventPublisher.fromInMemoryDefaults();
		RuntimeException firstFailure = new IllegalStateException("first");
		List<String> delivered = new ArrayList<>();
		publisher.subscribe(taskId -> {
			throw firstFailure;
		});
		publisher.subscribe(delivered::add);
		Assertions.assertSame(firstFailure, Assertions.assertThrows(RuntimeException.class,
				() -> publisher.publishTaskChanged("task-one")));
		List<Throwable> laterFailures = new ArrayList<>();
		publisher.subscribe(taskId -> {
			RuntimeException failure = new IllegalArgumentException(taskId);
			laterFailures.add(failure);
			throw failure;
		});
		var first = Assertions.assertThrows(IllegalStateException.class,
				() -> publisher.publishTaskChanged("task-two"));
		var second = Assertions.assertThrows(IllegalStateException.class,
				() -> publisher.publishTaskChanged("task-three"));
		Assertions.assertNotSame(first, second);
		Assertions.assertSame(firstFailure, first.getCause());
		Assertions.assertSame(firstFailure, second.getCause());
		Assertions.assertArrayEquals(new Throwable[]{laterFailures.get(0)}, first.getSuppressed());
		Assertions.assertArrayEquals(new Throwable[]{laterFailures.get(1)}, second.getSuppressed());
		Assertions.assertEquals(0, firstFailure.getSuppressed().length);
		Assertions.assertEquals(List.of("task-one", "task-two", "task-three"), delivered);
	}

	@Test
	public void checkedListenerFailuresPreserveBroadcastAndCommittedWorkerState() {
		McpInMemoryTaskManager manager = McpTaskManager.fromInMemoryDefaults();
		McpTaskEventPublisher tasks = manager.getTaskEventPublisher().orElseThrow();
		InterruptedException interrupted = new InterruptedException();
		List<String> delivered = new ArrayList<>();
		tasks.subscribe(taskId -> throwChecked(interrupted));
		tasks.subscribe(taskId -> {
			// A second listener may consume thread interruptions during its work.
			Thread.interrupted();
			delivered.add(taskId);
		});
		try {
			RuntimeException thrown = Assertions.assertThrows(IllegalStateException.class,
					() -> tasks.publishTaskChanged("changed"));
			Assertions.assertSame(interrupted, thrown.getCause());
			Assertions.assertTrue(Thread.interrupted());
			McpTask task = manager.createTask(McpInMemoryTaskManagerTests.control("/one", "owner", "origin"));
			Assertions.assertTrue(Thread.interrupted());
			McpTaskTransitionResult result = manager.completeTask(task.getTaskId(),
					McpCompleteResult.fromToolText("done"), null);
			Assertions.assertTrue(Thread.interrupted());
			Assertions.assertSame(McpInMemoryTaskManagerTests.assertApplied(result),
					manager.findTask(task.getTaskId()).orElseThrow());
			Assertions.assertEquals(List.of("changed", task.getTaskId(), task.getTaskId()), delivered);
		} finally {
			Thread.interrupted();
		}
	}

	@Test
	public void subscriptionPublisherContinuesAfterCheckedFailureAndPropagatesErrors() {
		McpSubscriptionEventPublisher publisher = McpSubscriptionEventPublisher.fromInMemoryDefaults();
		IOException checked = new IOException();
		List<McpSubscriptionEvent> delivered = new ArrayList<>();
		publisher.subscribe(event -> throwChecked(checked));
		publisher.subscribe(delivered::add);
		McpSubscriptionEvent event = McpSubscriptionEvent.toolsListChanged();
		Assertions.assertSame(checked, Assertions.assertThrows(IllegalStateException.class,
				() -> publisher.publish(event)).getCause());
		Assertions.assertEquals(List.of(event), delivered);
		RuntimeException runtimeFailure = new IllegalStateException();
		publisher.subscribe(ignored -> { throw runtimeFailure; });
		var multiple = Assertions.assertThrows(IllegalStateException.class, () -> publisher.publish(event));
		Assertions.assertSame(checked, multiple.getCause());
		Assertions.assertArrayEquals(new Throwable[]{runtimeFailure}, multiple.getSuppressed());
		Assertions.assertEquals(0, checked.getSuppressed().length);
		LinkageError fatal = new LinkageError();
		publisher.subscribe(ignored -> { throw fatal; });
		Assertions.assertSame(fatal, Assertions.assertThrows(LinkageError.class, () -> publisher.publish(event)));
	}

	@SuppressWarnings("unchecked")
	private static <T extends Throwable> void throwChecked(Throwable failure) throws T {
		throw (T) failure;
	}

	@Test
	public void publicBoundaryValidatesTaskIdsAndDefaultsToPollingOnly()
			throws Exception {
		McpTaskEventPublisher publisher =
				McpTaskEventPublisher.fromInMemoryDefaults();
		Assertions.assertThrows(NullPointerException.class,
				() -> publisher.subscribe(null));
		Assertions.assertThrows(NullPointerException.class,
				() -> publisher.publishTaskChanged(null));
		for (String invalid : List.of("", "   ", "task\ridentifier",
				"task\nidentifier"))
			Assertions.assertThrows(IllegalArgumentException.class,
					() -> publisher.publishTaskChanged(invalid));

		McpTaskManager manager = new McpTaskManager() {
			@Override
			public Optional<McpTask> findTask(McpTaskRequestContext context) {
				return Optional.empty();
			}

			@Override
			public void updateTask(McpTaskUpdateContext context) {
			}

			@Override
			public void requestTaskCancelation(McpTaskRequestContext context) {
			}
		};
		Assertions.assertTrue(manager.getTaskEventPublisher().isEmpty());
	}
}
