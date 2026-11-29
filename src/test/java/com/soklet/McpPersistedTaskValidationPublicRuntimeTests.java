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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.soklet.McpInMemoryTaskManagerTests.assertApplied;
import static com.soklet.McpInMemoryTaskManagerTests.assertInputAccepted;
import static com.soklet.McpTaskCapabilityBoundaryPublicRuntimeTests.post;
import static org.junit.jupiter.api.Assertions.*;

/** Worker and delivery validation of persisted task contracts. */
@Timeout(60)
class McpPersistedTaskValidationPublicRuntimeTests {
	private static final Set<McpProtocolVersion> MODERN = Set.of(McpProtocolVersion.V2026_07_28);
	private static final String CANARY = "private-persisted-task-canary";
	private static final McpInputRequestDeclaration FORM =
			McpInputRequestDeclaration.fromElicitationForm(McpInputRequirement.CONDITIONAL);

	private static void assertInvalid(McpTaskValidationResult.Reason expected, McpTaskValidationResult result) {
		assertEquals(expected, assertInstanceOf(McpTaskValidationResult.Invalid.class, result).getReason());
	}

	@Test
	void invalidCompletedReadsPreserveTerminalStateAndCanRecoverThroughSanitization() throws Exception {
		McpInMemoryTaskManager manager = McpTaskManager.fromInMemoryDefaults();
		AtomicReference<String> taskId = new AtomicReference<>();
		AtomicBoolean repair = new AtomicBoolean();
		AtomicInteger sanitizations = new AtomicInteger();
		McpServer server = server(manager, taskId)
				.toolResultSanitizer((requestContext, toolName, rawArguments, completeResult) -> {
					sanitizations.incrementAndGet();
					return repair.get() ? McpCompleteResult.fromToolOutput(McpToolOutput.fromStructuredContent(
							McpJsonObject.builder().put("answer", "safe").build())) : completeResult;
				}).build();
		Soklet.run(managedConfig(server), () -> {
			int port = server.getDiagnostics().getBoundAddress().orElseThrow().getPort();
			create(port);
			AtomicInteger changes = new AtomicInteger();
			try (McpSubscriptionEventRegistration registration = manager.getTaskEventPublisher().orElseThrow()
					.subscribe(changedTaskId -> changes.incrementAndGet())) {
				// Worker completion checks state shape; delivery validates the typed output.
				McpTask completed = assertApplied(manager.completeTask(taskId.get(), McpCompleteResult.fromToolText(CANARY), null));
				assertEquals(McpTaskStatus.COMPLETED, completed.getTaskStatus());
				assertEquals(1, changes.get());
				for (int attempt = 0; attempt < 2; ++attempt) {
					assertFixedInternalError(get(port, taskId.get()), taskId.get());
					assertSame(completed, manager.findTask(taskId.get()).orElseThrow());
					assertEquals(1, changes.get());
				}
				assertEquals(2, sanitizations.get());
				assertInstanceOf(McpTaskTransitionResult.AlreadyTerminal.class, manager.failTask(taskId.get(),
						McpJsonRpcError.fromApplication(-31901, "Worker failure"), null));
				repair.set(true);
				var recovered = get(port, taskId.get());
				assertEquals(200, recovered.status(), recovered.body());
				assertTrue(recovered.body().contains("\"status\":\"completed\""), recovered.body());
				assertTrue(recovered.body().contains("\"structuredContent\":{\"answer\":\"safe\"}"), recovered.body());
				assertFalse(recovered.body().contains(CANARY), recovered.body());
				assertSame(completed, manager.findTask(taskId.get()).orElseThrow());
				assertEquals(1, changes.get());
				assertEquals(3, sanitizations.get());
			}
		});
	}

	@Test
	void workerCanCheckRestoredOriginBeforeCommittingCompletion() throws Exception {
		McpInMemoryTaskManager manager = McpTaskManager.fromInMemoryDefaults();
		AtomicReference<String> taskId = new AtomicReference<>();
		McpServer server = server(manager, taskId).build();
		Soklet.run(managedConfig(server), () -> create(
				server.getDiagnostics().getBoundAddress().orElseThrow().getPort()));

		McpTask working = manager.findTask(taskId.get()).orElseThrow();
		McpTaskOrigin origin = McpTaskOrigin.fromPersistedString(working.getTaskOrigin().toPersistedString());
		assertThrows(IllegalArgumentException.class, () -> origin.resolve("/elsewhere"));
		McpTaskOrigin.Resolved contract = origin.resolve(null);
		assertSame(contract, origin.resolve("/mcp"));
		assertThrows(IllegalArgumentException.class, () -> origin.resolve("/elsewhere"));
		McpJsonObject wrong = McpJsonObject.builder().put("answer", 42).build();
		assertInvalid(McpTaskValidationResult.Reason.MISSING_STRUCTURED_CONTENT,
				origin.checkCompletedResult(McpCompleteResult.fromToolText(CANARY)));
		assertInvalid(McpTaskValidationResult.Reason.OUTPUT_SCHEMA_MISMATCH,
				origin.checkCompletedResult(McpCompleteResult.fromToolStructuredContent(wrong)));
		assertInvalid(McpTaskValidationResult.Reason.OUTPUT_SCHEMA_MISMATCH, origin.checkCompletedResult(
				McpCompleteResult.fromToolOutput(McpToolOutput.builder().error(true).structuredContent(wrong).build())));
		assertInvalid(McpTaskValidationResult.Reason.EXPECTED_TOOL_OUTPUT, origin.checkCompletedResult(
				McpCompleteResult.fromPromptOutput(McpPromptOutput.fromMessages())));
		assertThrows(IllegalArgumentException.class, () -> origin.validateCompletedResult(McpCompleteResult.fromToolText(CANARY)));
		assertInstanceOf(McpTaskValidationResult.Valid.class, origin.checkCompletedResult(McpCompleteResult.fromToolErrorText("Unavailable")));
		assertInvalid(McpTaskValidationResult.Reason.INVALID_ORIGIN, McpTaskOrigin.fromPersistedState(
				McpJsonObject.emptyInstance()).checkCompletedResult(McpCompleteResult.fromToolText(CANARY)));
		assertSame(working, manager.findTask(taskId.get()).orElseThrow());

		McpCompleteResult result = McpCompleteResult.fromToolStructuredContent(
				McpJsonObject.builder().put("answer", "valid").build());
		assertInstanceOf(McpTaskValidationResult.Valid.class, origin.checkCompletedResult(result));
		McpTask completed = assertApplied(manager.completeTask(taskId.get(), result, null));
		assertEquals(McpTaskStatus.COMPLETED, completed.getTaskStatus());
		assertEquals(result, completed.getCompletedResult().orElseThrow());
	}

	@Test
	void workerCanValidateInputBeforeStoringItOnARestoredTask() throws Exception {
		McpInMemoryTaskManager manager = McpTaskManager.fromInMemoryDefaults();
		AtomicReference<String> taskId = new AtomicReference<>();
		McpServer server = server(manager, taskId).build();
		Soklet.run(managedConfig(server), () -> create(
				server.getDiagnostics().getBoundAddress().orElseThrow().getPort()));

		McpTask working = manager.findTask(taskId.get()).orElseThrow();
		McpTaskOrigin origin = McpTaskOrigin.fromPersistedString(working.getTaskOrigin().toPersistedString());
		McpInputRequest form = McpInputRequest.fromDeclaration(FORM, McpJsonObject.builder()
				.put("mode", "form").put("message", "Choose an option")
				.put("requestedSchema", McpJsonObject.builder().put("type", "object")
						.put("properties", McpJsonObject.emptyInstance()).build()).build());
		McpInputRequest undeclared = McpInputRequest.fromDeclaration(
				McpInputRequestDeclaration.fromElicitationUrl(McpInputRequirement.CONDITIONAL),
				McpJsonObject.builder().put("mode", "url").put("message", "Visit")
						.put("url", "https://example.com/authorize").build());
		assertInvalid(McpTaskValidationResult.Reason.EMPTY_INPUT_REQUESTS, origin.checkInputRequests(Map.of()));
		assertInvalid(McpTaskValidationResult.Reason.UNDECLARED_INPUT_REQUEST,
				origin.checkInputRequests(Map.of("form", form, "url", undeclared)));
		assertInvalid(McpTaskValidationResult.Reason.INVALID_INPUT_PARAMS, origin.checkInputRequests(
				Map.of("form", McpInputRequest.fromDeclaration(FORM, McpJsonObject.emptyInstance()))));
		assertInvalid(McpTaskValidationResult.Reason.INVALID_INPUT_KEY,
				origin.checkInputRequests(Map.of(String.valueOf((char) 0xD800), form)));
		assertThrows(IllegalArgumentException.class, () -> origin.validateInputRequests(Map.of()));
		assertThrows(NullPointerException.class, () -> origin.checkInputRequests(null));
		assertInvalid(McpTaskValidationResult.Reason.INVALID_ORIGIN, McpTaskOrigin.fromPersistedState(
				McpJsonObject.emptyInstance()).checkInputRequests(Map.of("choose", form)));
		assertSame(working, manager.findTask(taskId.get()).orElseThrow());
		Map<String, McpInputRequest> requests = Map.of("choose", form);
		assertInstanceOf(McpTaskValidationResult.Valid.class, origin.checkInputRequests(requests));
		assertEquals(requests, assertInputAccepted(manager.requestTaskInput(taskId.get(), requests, null)).getInputRequests());
	}

	@Test
	void undeclaredStoredInputFailsReadsUntilWorkerSupersedesIt() throws Exception {
		McpInMemoryTaskManager manager = McpTaskManager.fromInMemoryDefaults();
		AtomicReference<String> taskId = new AtomicReference<>();
		McpServer server = server(manager, taskId).build();
		Soklet.run(managedConfig(server), () -> {
			int port = server.getDiagnostics().getBoundAddress().orElseThrow().getPort();
			create(port);
			McpInputRequest request = McpInputRequest.fromDeclaration(
					McpInputRequestDeclaration.fromElicitationUrl(McpInputRequirement.CONDITIONAL),
					McpJsonObject.builder().put("mode", "url").put("message", CANARY)
							.put("url", "https://example.com/authorize").build());
			McpTask waiting = assertInputAccepted(manager.requestTaskInput(taskId.get(), Map.of("undeclared", request), null));
			for (int attempt = 0; attempt < 2; ++attempt) {
				assertFixedInternalError(get(port, taskId.get()), taskId.get());
				assertSame(waiting, manager.findTask(taskId.get()).orElseThrow());
			}
			McpTask resumed = assertApplied(manager.markTaskWorking(taskId.get(), null));
			var recovered = get(port, taskId.get());
			assertEquals(200, recovered.status(), recovered.body());
			assertTrue(recovered.body().contains("\"status\":\"working\""), recovered.body());
			assertTrue(resumed.getInputRequests().isEmpty());
			assertSame(resumed, manager.findTask(taskId.get()).orElseThrow());
		});
	}

	private static McpServer.Builder server(McpInMemoryTaskManager manager, AtomicReference<String> taskId) {
		McpToolRegistration<Arguments> tool = McpToolRegistration.withName("create", MODERN)
				.argumentAndOutputTypes(Arguments.class, Answer.class)
				.operationHandler((requestContext, arguments, invocationFeatures) -> {
					McpTask task = manager.createTask(invocationFeatures.getTaskCreationContext().orElseThrow());
					taskId.set(task.getTaskId());
					return McpTaskCreatedResult.<Answer>fromTaskId(task.getTaskId());
				}).inputRequestDeclarations(List.of(FORM)).build();
		McpEndpoint endpoint = McpEndpoint.withPath("/mcp",
				McpImplementation.withNameAndVersion("persisted-task-test", "1").build(), MODERN)
				.taskProtocolVersions(MODERN).toolRegistrations(List.of(tool)).build();
		return McpServer.withPort(0).host("127.0.0.1").allowedHosts(Set.of("127.0.0.1"))
				.endpointRegistry(McpEndpointRegistry.fromEndpoints(List.of(endpoint))).taskManager(manager)
				.toolRateLimiter(rateLimitContext -> McpRateLimitDecision.allowed());
	}

	private static SokletConfig managedConfig(McpServer server) {
		return SokletConfig.withMcpServer(server)
				.resourceMethodResolver(ResourceMethodResolver.fromMethods(Set.of())).build();
	}

	private static void create(int port) throws Exception {
		var response = post(port, "/mcp", McpProtocolVersion.V2026_07_28,
				"tools/call", "create", "\"name\":\"create\",\"arguments\":{}", true);
		assertEquals(200, response.status(), response.body());
		assertTrue(response.body().contains("\"resultType\":\"task\""), response.body());
	}

	private static McpTaskCapabilityBoundaryPublicRuntimeTests.Response get(int port, String taskId) throws Exception {
		return post(port, "/mcp", McpProtocolVersion.V2026_07_28,
				"tasks/get", taskId, "\"taskId\":\"" + taskId + "\"", true);
	}

	private static void assertFixedInternalError(McpTaskCapabilityBoundaryPublicRuntimeTests.Response response,
			String taskId) {
		assertEquals(200, response.status(), response.body());
		assertEquals("{\"jsonrpc\":\"2.0\",\"id\":\"task-boundary\","
				+ "\"error\":{\"code\":-32603,\"message\":\"Internal error\"}}", response.body());
		assertFalse(response.body().contains(CANARY), response.body());
		assertFalse(response.body().contains(taskId), response.body());
	}

	private record Arguments() {}
	private record Answer(String answer) {}
}
