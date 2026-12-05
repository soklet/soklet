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

import com.google.testing.compile.Compilation;
import com.google.testing.compile.Compiler;
import com.google.testing.compile.JavaFileObjects;
import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.annotation.concurrent.ThreadSafe;
import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.RoundEnvironment;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.TypeElement;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static com.google.testing.compile.CompilationSubject.assertThat;

/**
 * Focused validation and annotation-processing-round coverage for annotated
 * MCP endpoints.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public class McpAnnotationProcessorValidationTests {
	@Test
	void rejectsEndpointPathsThatWouldRewriteTheDeclaredUrl() {
		for (String path : List.of("/mcp/", "/catalog//mcp", " /mcp", "/mcp ",
				"//mcp", "/catalog/../mcp", "/catalog/./mcp")) {
			Compilation compilation = compileEndpointPath(path);
			assertThat(compilation).failed();
			assertThat(compilation).hadErrorContaining("MCP endpoint path");
		}
		for (String path : List.of("/mcp", "/catalog/mcp", "/caf%C3%A9/mcp", "/catalog%2Fmcp"))
			assertThat(compileEndpointPath(path)).succeeded();
	}

	@Test
	void rejectsLegacyToolFacilitiesAtCompileTimeForBothRevisionsAndMixedEndpoints() {
		for (String legacy : List.of("V2025_06_18", "V2025_11_25")) {
			String versions = "{McpProtocolVersion." + legacy + ", McpProtocolVersion.V2026_07_28}";
			for (String[] invalid : List.of(
					new String[]{"mayRequestInput = @McpMayRequestInput(type = McpInputRequestType.ELICITATION_URL, requirement = McpInputRequirement.CONDITIONAL)", "", "McpOperationResult", "", "input requests or request state"},
					new String[]{"requestStateMode = McpRequestStateMode.APPLICATION_PROTECTED", "", "McpOperationResult", "", "input requests or request state"},
					new String[]{"", "", "Result", "@McpToolArgument @McpHeader(name = \"X-Mcp-Value\") String value", "mirrored headers"},
					new String[]{"", "@McpAppTool(protocolVersions = McpProtocolVersion.V2026_07_28, visibility = McpAppToolMetadata.Visibility.APP)", "Result", "", "App-only tools"},
					new String[]{"", "", "java.util.List<String>", "", "output schema must have object type"})) {
				JavaFileObject source = JavaFileObjects.forSourceString("example.LegacyTool", """
						package example;
						import com.soklet.*;
						import com.soklet.annotation.*;
						@McpServerEndpoint(path = "/mcp", name = "test", version = "1", protocolVersions = %s)
						public final class LegacyTool {
						  @McpTool(name = "work", protocolVersions = %s %s)
						  %s
						  public %s work(%s) { return null; }
						  public record Result(String value) {}
						}
						""".formatted(versions, versions, invalid[0].isEmpty() ? "" : ", " + invalid[0],
								invalid[1], invalid[2], invalid[3]));
				Compilation compilation = Compiler.javac().withProcessors(new SokletProcessor()).compile(source);
				assertThat(compilation).failed();
				assertThat(compilation).hadErrorContaining(invalid[4]).inFile(source);
			}
		}
	}

	@Test
	void modernTypedToolCanStillReturnAnArraySchema() {
		JavaFileObject source = JavaFileObjects.forSourceString("example.ModernArrayTool", """
				package example;
				import com.soklet.*;
				import com.soklet.annotation.*;
				@McpServerEndpoint(path = "/mcp", name = "test", version = "1", protocolVersions = McpProtocolVersion.V2026_07_28)
				public final class ModernArrayTool {
				  @McpTool(name = "work", protocolVersions = McpProtocolVersion.V2026_07_28)
				  public java.util.List<String> work() { return java.util.List.of("ok"); }
				}
				""");
		assertThat(Compiler.javac().withProcessors(new SokletProcessor()).compile(source)).succeeded();
	}

	@Test
	void generatesEndpointWithExplicitDualEraToolAndPromptAndModernFeatureGates() {
		JavaFileObject source = JavaFileObjects.forSourceString(
				"example.VersionedEndpoint", """
						package example;
						import com.soklet.McpProtocolVersion;
						import com.soklet.McpPromptOutput;
						import com.soklet.annotation.McpPrompt;
						import com.soklet.annotation.McpServerEndpoint;
						import com.soklet.annotation.McpTool;
						@McpServerEndpoint(path = "/mcp", name = "test", version = "1",
						    protocolVersions = {McpProtocolVersion.V2025_11_25,
						        McpProtocolVersion.V2026_07_28},
						    taskProtocolVersions = McpProtocolVersion.V2026_07_28,
						    subscriptionProtocolVersions = McpProtocolVersion.V2026_07_28)
						public final class VersionedEndpoint {
						  @McpTool(name = "search",
						      protocolVersions = {McpProtocolVersion.V2025_11_25,
						          McpProtocolVersion.V2026_07_28})
						  public Result search() { return new Result("ok"); }
						  @McpPrompt(name = "suggest",
						      protocolVersions = {McpProtocolVersion.V2025_11_25,
						          McpProtocolVersion.V2026_07_28})
						  public McpPromptOutput suggest() { return null; }
						  public record Result(String value) {}
						}
						""");
		Compilation compilation = Compiler.javac()
				.withProcessors(new SokletProcessor()).compile(source);
		assertThat(compilation).succeeded();
	}

	@Test
	void rejectsModernOnlyFacilitiesOnLegacyAnnotatedPrompts() {
		for (String facility : List.of(
				"mayRequestInput = @McpMayRequestInput(type = McpInputRequestType.ELICITATION_URL, requirement = McpInputRequirement.CONDITIONAL)",
				"requestStateMode = McpRequestStateMode.APPLICATION_PROTECTED")) {
			JavaFileObject source = JavaFileObjects.forSourceString("example.LegacyPrompt", """
					package example;
					import com.soklet.*;
					import com.soklet.annotation.*;
					@McpServerEndpoint(path = "/mcp", name = "test", version = "1",
					    protocolVersions = McpProtocolVersion.V2025_11_25)
					public final class LegacyPrompt {
					  @McpPrompt(name = "suggest", protocolVersions = McpProtocolVersion.V2025_11_25,
					      %s)
					  public McpOperationResult suggest() { return null; }
					}
					""".formatted(facility));
			Compilation compilation = Compiler.javac().withProcessors(new SokletProcessor()).compile(source);
			assertThat(compilation).failed();
			assertThat(compilation).hadErrorContaining(
					"A 2025 @McpPrompt must not declare input requests or request state").inFile(source);
		}
	}

	@Test
	void rejectsModernOnlyFacilitiesOnLegacyAnnotatedResources() {
		for (String facility : List.of(
				"mayRequestInput = @McpMayRequestInput(type = McpInputRequestType.ELICITATION_URL, requirement = McpInputRequirement.CONDITIONAL)",
				"requestStateMode = McpRequestStateMode.APPLICATION_PROTECTED",
				"mimeType = \"text/html;profile=mcp-app\"")) {
			JavaFileObject source = JavaFileObjects.forSourceString("example.LegacyResource", """
					package example;
					import com.soklet.*;
					import com.soklet.annotation.*;
					@McpServerEndpoint(path = "/mcp", name = "test", version = "1",
					    protocolVersions = McpProtocolVersion.V2025_11_25)
					public final class LegacyResource {
					  @McpResource(name = "item", uri = "test://item",
					      protocolVersions = McpProtocolVersion.V2025_11_25, %s)
					  public McpOperationResult item() { return null; }
					}
					""".formatted(facility));
			Compilation compilation = Compiler.javac().withProcessors(new SokletProcessor()).compile(source);
			assertThat(compilation).failed();
			assertThat(compilation).hadErrorContaining(facility.startsWith("mimeType")
					? "MCP Apps requires sessions on 2025-11-25"
					: "A 2025 @McpResource must not declare input requests or request state").inFile(source);
		}
	}

	@Test
	void generatesAppsAssociationWithMatchingResourceRevision() {
		JavaFileObject source = JavaFileObjects.forSourceString(
				"example.VersionedAppsEndpoint", """
						package example;
						import com.soklet.McpProtocolVersion;
						import com.soklet.McpResourceOutput;
						import com.soklet.annotation.McpAppTool;
						import com.soklet.annotation.McpResource;
						import com.soklet.annotation.McpServerEndpoint;
						import com.soklet.annotation.McpTool;
						@McpServerEndpoint(path = "/mcp", name = "test", version = "1",
						    protocolVersions = McpProtocolVersion.V2026_07_28)
						public final class VersionedAppsEndpoint {
						  @McpTool(name = "app",
						      protocolVersions = McpProtocolVersion.V2026_07_28)
						  @McpAppTool(resourceUri = "ui://example/app",
						      protocolVersions = McpProtocolVersion.V2026_07_28)
						  public Result app() { return new Result("ok"); }
						  @McpResource(uri = "ui://example/app", name = "app",
						      mimeType = "text/html;profile=mcp-app",
						      protocolVersions = McpProtocolVersion.V2026_07_28)
						  public McpResourceOutput ui() { return null; }
						  public record Result(String value) {}
						}
						""");
		Compilation compilation = Compiler.javac()
				.withProcessors(new SokletProcessor()).compile(source);
		assertThat(compilation).succeeded();
	}

	@Test
	void rejectsEmptyAndDuplicateEndpointProtocolRevisions() {
		JavaFileObject source = JavaFileObjects.forSourceString(
				"example.InvalidVersions", """
						package example;
						import com.soklet.McpProtocolVersion;
						import com.soklet.annotation.McpServerEndpoint;
						@McpServerEndpoint(path = "/empty", name = "empty", version = "1",
						    protocolVersions = {})
						public final class InvalidVersions {}
						""");
		Compilation compilation = Compiler.javac()
				.withProcessors(new SokletProcessor()).compile(source);
		assertThat(compilation).failed();
		assertThat(compilation).hadErrorContaining(
				"@McpServerEndpoint protocolVersions must name at least one MCP protocol revision")
				.inFile(source);

		JavaFileObject duplicate = JavaFileObjects.forSourceString(
				"example.DuplicateVersions", """
						package example;
						import com.soklet.McpProtocolVersion;
						import com.soklet.annotation.McpServerEndpoint;
						@McpServerEndpoint(path = "/duplicate", name = "duplicate", version = "1",
						    protocolVersions = {McpProtocolVersion.V2026_07_28,
						        McpProtocolVersion.V2026_07_28})
						public final class DuplicateVersions {}
						""");
		Compilation duplicateCompilation = Compiler.javac()
				.withProcessors(new SokletProcessor()).compile(duplicate);
		assertThat(duplicateCompilation).failed();
		assertThat(duplicateCompilation).hadErrorContaining(
				"@McpServerEndpoint protocolVersions must not contain duplicate revisions")
				.inFile(duplicate);
	}

	@Test
	void rejectsToolAndResourceRevisionsOutsideEndpoint() {
		JavaFileObject source = JavaFileObjects.forSourceString(
				"example.VersionSubsetEndpoint", """
						package example;
						import com.soklet.McpProtocolVersion;
						import com.soklet.McpResourceOutput;
						import com.soklet.annotation.McpServerEndpoint;
						import com.soklet.annotation.McpTool;
						import com.soklet.annotation.McpResource;
						@McpServerEndpoint(path = "/mcp", name = "test", version = "1",
						    protocolVersions = McpProtocolVersion.V2026_07_28)
						public final class VersionSubsetEndpoint {
						  @McpTool(name = "legacy",
						      protocolVersions = McpProtocolVersion.V2025_11_25)
						  public Result legacy() { return new Result("ok"); }
						  @McpResource(uri = "test://example", name = "example",
						      protocolVersions = McpProtocolVersion.V2025_11_25)
						  public McpResourceOutput resource() { return null; }
						  public record Result(String value) {}
						}
						""");
		Compilation compilation = Compiler.javac()
				.withProcessors(new SokletProcessor()).compile(source);
		assertThat(compilation).failed();
		assertThat(compilation).hadErrorContaining(
				"@McpTool protocolVersions must be a subset of @McpServerEndpoint protocolVersions")
				.inFile(source);
		assertThat(compilation).hadErrorContaining(
				"@McpResource protocolVersions must be a subset of @McpServerEndpoint protocolVersions")
				.inFile(source);
	}

	@Test
	void rejectsTaskToolWithoutMatchingEndpointGate() {
		JavaFileObject source = JavaFileObjects.forSourceString(
				"example.TaskGateEndpoint", """
						package example;
						import com.soklet.McpProtocolVersion;
						import com.soklet.McpTaskCreatedResult;
						import com.soklet.annotation.McpServerEndpoint;
						import com.soklet.annotation.McpTool;
						@McpServerEndpoint(path = "/mcp", name = "test", version = "1",
						    protocolVersions = McpProtocolVersion.V2026_07_28)
						public final class TaskGateEndpoint {
						  @McpTool(name = "task",
						      protocolVersions = McpProtocolVersion.V2026_07_28)
						  public McpTaskCreatedResult<Result> task() { return null; }
						  public record Result(String value) {}
						}
						""");
		Compilation compilation = Compiler.javac()
				.withProcessors(new SokletProcessor()).compile(source);
		assertThat(compilation).failed();
		assertThat(compilation).hadErrorContaining(
				"task-only @McpTool protocolVersions must be a subset")
				.inFile(source);
	}

	@Test
	void rejectsAppsAssociationWithoutMatchingUiResource() {
		JavaFileObject source = JavaFileObjects.forSourceString(
				"example.AppsVersionsEndpoint", """
						package example;
						import com.soklet.McpProtocolVersion;
						import com.soklet.McpResourceOutput;
						import com.soklet.annotation.McpAppTool;
						import com.soklet.annotation.McpResource;
						import com.soklet.annotation.McpServerEndpoint;
						import com.soklet.annotation.McpTool;
						@McpServerEndpoint(path = "/mcp", name = "test", version = "1",
						    protocolVersions = McpProtocolVersion.V2026_07_28)
						public final class AppsVersionsEndpoint {
						  @McpTool(name = "app",
						      protocolVersions = McpProtocolVersion.V2026_07_28)
						  @McpAppTool(resourceUri = "ui://example/app",
						      protocolVersions = McpProtocolVersion.V2026_07_28)
						  public Result app() { return new Result("ok"); }
						  @McpResource(uri = "ui://example/other", name = "app",
						      mimeType = "text/html;profile=mcp-app",
						      protocolVersions = McpProtocolVersion.V2026_07_28)
						  public McpResourceOutput ui() { return null; }
						  public record Result(String value) {}
						}
						""");
		Compilation compilation = Compiler.javac()
				.withProcessors(new SokletProcessor()).compile(source);
		assertThat(compilation).failed();
		assertThat(compilation).hadErrorContaining(
				"@McpAppTool resourceUri requires an exact @McpResource")
				.inFile(source);
	}

	@Test
	void rejectsAppsRevisionOutsideOwningTool() {
		JavaFileObject source = JavaFileObjects.forSourceString(
				"example.AppsToolSubsetEndpoint", """
						package example;
						import com.soklet.McpProtocolVersion;
						import com.soklet.annotation.McpAppTool;
						import com.soklet.annotation.McpServerEndpoint;
						import com.soklet.annotation.McpTool;
						@McpServerEndpoint(path = "/mcp", name = "test", version = "1",
						    protocolVersions = {McpProtocolVersion.V2025_11_25,
						        McpProtocolVersion.V2026_07_28})
						public final class AppsToolSubsetEndpoint {
						  @McpTool(name = "legacy",
						      protocolVersions = McpProtocolVersion.V2025_11_25)
						  @McpAppTool(protocolVersions = McpProtocolVersion.V2026_07_28)
						  public Result legacy() { return new Result("ok"); }
						  public record Result(String value) {}
						}
						""");
		Compilation compilation = Compiler.javac()
				.withProcessors(new SokletProcessor()).compile(source);
		assertThat(compilation).failed();
		assertThat(compilation).hadErrorContaining(
				"@McpAppTool protocolVersions must be a subset of @McpTool protocolVersions")
				.inFile(source);
	}

	@Test
	void rejectsUnsupportedOldRevisionAtEndpoint() {
		JavaFileObject source = JavaFileObjects.forSourceString(
				"example.OldRevisionEndpoint", """
						package example;
						import com.soklet.McpProtocolVersion;
						import com.soklet.annotation.McpServerEndpoint;
						@McpServerEndpoint(path = "/mcp", name = "test", version = "1",
						    protocolVersions = McpProtocolVersion.V2025_03_26)
						public final class OldRevisionEndpoint {}
						""");
		Compilation compilation = Compiler.javac()
				.withProcessors(new SokletProcessor()).compile(source);
		assertThat(compilation).failed();
		assertThat(compilation).hadErrorContaining(
				"@McpServerEndpoint protocol revision 2025-03-26 is not supported")
				.inFile(source);
	}
	@Test
	void rejectsInheritedClasspathMcpOperationsOnTheEndpointElement(
			@TempDir Path temporaryDirectory) throws IOException {
		Path baseSource = temporaryDirectory.resolve(
				"base-src/example/BaseOperations.java");
		Path intermediateSource = temporaryDirectory.resolve(
				"base-src/example/IntermediateOperations.java");
		Path baseClasses = temporaryDirectory.resolve("base-classes");
		Path endpointSource = temporaryDirectory.resolve(
				"endpoint-src/example/InheritedEndpoint.java");
		Path endpointClasses = temporaryDirectory.resolve("endpoint-classes");
		Path generated = temporaryDirectory.resolve("generated");
		Files.createDirectories(baseSource.getParent());
		Files.createDirectories(baseClasses);
		Files.createDirectories(endpointSource.getParent());
		Files.createDirectories(endpointClasses);
		Files.createDirectories(generated);
		Files.writeString(baseSource, """
				package example;
				import com.soklet.McpPromptOutput;
				import com.soklet.McpResourceOutput;
				import com.soklet.McpResourcePage;
				import com.soklet.annotation.McpPrompt;
				import com.soklet.annotation.McpResource;
				import com.soklet.annotation.McpResourceList;
				import com.soklet.annotation.McpTool;
				public class BaseOperations {
				  @McpTool(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, name = "tool") public Result tool() { return null; }
				  @McpPrompt(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, name = "prompt") public McpPromptOutput prompt() { return null; }
				  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "test://resource", name = "resource")
				  public McpResourceOutput resource() { return null; }
				  @McpResourceList(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28) public McpResourcePage resources() { return null; }
				  public record Result(String value) {}
				}
				""", StandardCharsets.UTF_8);
		Files.writeString(intermediateSource, """
				package example;
				public class IntermediateOperations extends BaseOperations {
				  @Override public BaseOperations.Result tool() { return null; }
				}
				""", StandardCharsets.UTF_8);
		Files.writeString(endpointSource, """
				package example;
				import com.soklet.annotation.McpServerEndpoint;
				@McpServerEndpoint(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, path = "/mcp", name = "test", version = "1")
				public final class InheritedEndpoint extends IntermediateOperations {
				  @Override public BaseOperations.PromptResult prompt() { return null; }
				}
				""", StandardCharsets.UTF_8);

		JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
		Assertions.assertNotNull(compiler);
		try (StandardJavaFileManager fileManager =
					compiler.getStandardFileManager(null, null,
							StandardCharsets.UTF_8)) {
			JavaCompiler.CompilationTask baseTask = compiler.getTask(null,
					fileManager, null, List.of("--release", "21", "-proc:none",
							"-classpath", System.getProperty("java.class.path"),
							"-d", baseClasses.toString()), null,
					fileManager.getJavaFileObjects(baseSource, intermediateSource));
			Assertions.assertTrue(Boolean.TRUE.equals(baseTask.call()));
		}

		DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
		try (StandardJavaFileManager fileManager =
					compiler.getStandardFileManager(diagnostics, null,
							StandardCharsets.UTF_8)) {
			String classpath = baseClasses + System.getProperty("path.separator")
					+ System.getProperty("java.class.path");
			JavaCompiler.CompilationTask endpointTask = compiler.getTask(null,
					fileManager, diagnostics, List.of("--release", "21",
							"-Asoklet.cacheMode=none", "-classpath", classpath,
							"-d", endpointClasses.toString(), "-s",
							generated.toString()), null,
					fileManager.getJavaFileObjects(endpointSource));
			endpointTask.setProcessors(List.of(new SokletProcessor()));
			Assertions.assertFalse(Boolean.TRUE.equals(endpointTask.call()));
		}

		List<Diagnostic<? extends JavaFileObject>> inherited = diagnostics
				.getDiagnostics().stream()
				.filter(diagnostic -> diagnostic.getKind() == Diagnostic.Kind.ERROR)
				.filter(diagnostic -> diagnostic.getMessage(Locale.ROOT).contains(
						"Inherited MCP operation"))
				.toList();
		Assertions.assertEquals(4, inherited.size(), inherited.toString());
		for (String operation : List.of("@McpTool method tool",
				"@McpPrompt method prompt", "@McpResource method resource",
				"@McpResourceList method resources"))
			Assertions.assertTrue(inherited.stream().anyMatch(diagnostic ->
					diagnostic.getMessage(Locale.ROOT).contains(operation)
							&& diagnostic.getMessage(Locale.ROOT).contains(
							"supertype example.BaseOperations")
							&& endpointSource.toUri().equals(
							diagnostic.getSource().toUri())
							&& diagnostic.getLineNumber() > 0),
					operation + ": " + inherited);
		Assertions.assertTrue(inherited.stream().anyMatch(diagnostic ->
				diagnostic.getMessage(Locale.ROOT).contains(
						"method example.IntermediateOperations.tool without redeclaring @McpTool")),
				inherited.toString());
		Assertions.assertTrue(inherited.stream().anyMatch(diagnostic ->
				diagnostic.getMessage(Locale.ROOT).contains(
						"method example.InheritedEndpoint.prompt without redeclaring @McpPrompt")),
				inherited.toString());
	}

	@Test
	void rejectsSignatureTypesInaccessibleToGeneratedProvider() {
		JavaFileObject source = JavaFileObjects.forSourceString(
				"example.InaccessibleEndpoint", """
						package example;

						import com.soklet.annotation.McpServerEndpoint;
						import com.soklet.annotation.McpTool;
						import com.soklet.annotation.McpToolArgument;

						@McpServerEndpoint(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, path = "/mcp", name = "test", version = "1")
						public final class InaccessibleEndpoint {
						  @McpTool(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, name = "hidden")
						  public Hidden hidden(@McpToolArgument Hidden input) {
						    return input;
						  }

						  private record Hidden(String value) {}
						}
						""");

		Compilation compilation = Compiler.javac()
				.withProcessors(new SokletProcessor())
				.compile(source);

		assertThat(compilation).failed();
		assertThat(compilation).hadErrorContaining(
				"@McpTool return type must be accessible to the generated MCP endpoint provider")
				.inFile(source);
		assertThat(compilation).hadErrorContaining(
				"@McpTool argument type must be accessible to the generated MCP endpoint provider")
				.inFile(source);
	}

	@Test
	void rejectsThrownTypesOutsideGeneratedHandlerContract() {
		JavaFileObject source = JavaFileObjects.forSourceString(
				"example.ThrowableEndpoint", """
						package example;

						import com.soklet.annotation.McpServerEndpoint;
						import com.soklet.annotation.McpTool;

						@McpServerEndpoint(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, path = "/mcp", name = "test", version = "1")
						public final class ThrowableEndpoint {
						  @McpTool(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, name = "invalid")
						  public Result invalid() throws Throwable {
						    return new Result("value");
						  }

						  public record Result(String value) {}
						}
						""");

		Compilation compilation = Compiler.javac()
				.withProcessors(new SokletProcessor())
				.compile(source);

		assertThat(compilation).failed();
		assertThat(compilation).hadErrorContaining(
				"@McpTool method throws types must extend Exception or Error")
				.inFile(source);
	}

	@Test
	void annotatedToolsRequireSupportedNonVoidReturns() {
		JavaFileObject source = JavaFileObjects.forSourceString(
				"example.VoidToolEndpoint", """
						package example;

						import com.soklet.annotation.McpServerEndpoint;
						import com.soklet.annotation.McpTool;

						@McpServerEndpoint(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, path = "/mcp", name = "test", version = "1")
						public final class VoidToolEndpoint {
						  @McpTool(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, name = "task-like")
						  public void taskLike() {}
						}
						""");

		Compilation compilation = Compiler.javac()
				.withProcessors(new SokletProcessor())
				.compile(source);

		assertThat(compilation).failed();
		assertThat(compilation).hadErrorContaining(
				"@McpTool method must declare a supported non-void return type")
				.inFile(source);
	}

	@Test
	void annotatedToolsAcceptDirectOperationResultReturns() throws IOException {
		JavaFileObject source = JavaFileObjects.forSourceString(
				"example.OperationResultToolEndpoint", """
						package example;

						import com.soklet.McpOperationResult;
						import com.soklet.annotation.McpServerEndpoint;
						import com.soklet.annotation.McpTool;

						@McpServerEndpoint(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, path = "/mcp", name = "test", version = "1")
						public final class OperationResultToolEndpoint {
						  @McpTool(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, name = "task-like")
						  public McpOperationResult taskLike() { return null; }
						}
						""");

		Compilation compilation = Compiler.javac()
				.withProcessors(new SokletProcessor())
				.compile(source);

		assertThat(compilation).succeededWithoutWarnings();
		String generatedSource = compilation.generatedSourceFiles().stream()
				.filter(file -> file.getName().contains(
						"SokletMcpEndpointProvider_"))
				.findFirst().orElseThrow().getCharContent(false).toString();
		Assertions.assertTrue(generatedSource.contains(
				".argumentType(Tool0Arguments.class)"), generatedSource);
		Assertions.assertTrue(generatedSource.contains("NO_OUTPUT_SCHEMA"),
				generatedSource);
	}

	@Test
	void rejectsRecordConstructorParameterOnlyToolArgumentAnnotation() {
		JavaFileObject source = JavaFileObjects.forSourceString(
				"example.ParameterOnlyRecord", """
						package example;

						import com.soklet.annotation.McpToolArgument;

						public record ParameterOnlyRecord(String value) {
						  public ParameterOnlyRecord(@McpToolArgument String value) {
						    this.value = value;
						  }
						}
						""");

		Compilation compilation = Compiler.javac()
				.withProcessors(new SokletProcessor())
				.compile(source);

		assertThat(compilation).failed();
		assertThat(compilation).hadErrorContaining(
				"@McpToolArgument parameters must belong to an @McpTool method")
				.inFile(source);
	}

	@Test
	void rejectsMcpHeaderParameterWithoutToolArgument() {
		JavaFileObject source = JavaFileObjects.forSourceString(
				"example.MisplacedHeaderEndpoint", """
						package example;

						import com.soklet.annotation.McpHeader;
						import com.soklet.annotation.McpServerEndpoint;
						import com.soklet.annotation.McpTool;

						@McpServerEndpoint(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, path = "/mcp", name = "test", version = "1")
						public final class MisplacedHeaderEndpoint {
						  @McpTool(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, name = "invalid")
						  public Result invalid(@McpHeader(name = "Tenant") String tenant) {
						    return new Result(tenant);
						  }

						  public record Result(String value) {}
						}
						""");

		Compilation compilation = Compiler.javac()
				.withProcessors(new SokletProcessor())
				.compile(source);

		assertThat(compilation).failed();
		assertThat(compilation).hadErrorContaining(
				"@McpHeader parameters must also declare @McpToolArgument")
				.inFile(source);
	}

	@Test
	void rejectsInvalidMirroredHeaderSchemas() {
		JavaFileObject source = JavaFileObjects.forSourceString(
				"example.InvalidMirroredHeadersEndpoint", """
						package example;

						import com.soklet.annotation.McpHeader;
						import com.soklet.annotation.McpServerEndpoint;
						import com.soklet.annotation.McpTool;
						import com.soklet.annotation.McpToolArgument;

						@McpServerEndpoint(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, path = "/mcp", name = "test", version = "1")
						public final class InvalidMirroredHeadersEndpoint {
						  @McpTool(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, name = "invalid-token")
						  public Result invalidToken(
						      @McpToolArgument @McpHeader(name = "bad name") String value) {
						    return new Result(value);
						  }

						  @McpTool(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, name = "duplicate-headers")
						  public Result duplicateHeaders(
						      @McpToolArgument @McpHeader(name = "Tenant") String first,
						      @McpToolArgument @McpHeader(name = "tenant") boolean second) {
						    return new Result(first + second);
						  }

						  @McpTool(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, name = "invalid-scalar")
						  public Result invalidScalar(
						      @McpToolArgument @McpHeader(name = "Ratio") double ratio) {
						    return new Result(Double.toString(ratio));
						  }

						  @McpTool(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, name = "output-placement")
						  public InvalidOutput outputPlacement(
						      @McpToolArgument String value) {
						    return new InvalidOutput(value);
						  }

						  public record Result(String value) {}
						  public record InvalidOutput(
						      @McpHeader(name = "Output") String value) {}
						}
						""");

		Compilation compilation = Compiler.javac()
				.withProcessors(new SokletProcessor())
				.compile(source);

		assertThat(compilation).failed();
		for (String expected : List.of(
				"MCP tool 'invalid-token' input schema is unsupported at $/properties/value (INVALID_MIRRORED_HEADER_NAME)",
				"MCP tool 'duplicate-headers' input schema is unsupported at $/properties/second (DUPLICATE_MIRRORED_HEADER)",
				"MCP tool 'invalid-scalar' input schema is unsupported at $/properties/ratio (INVALID_MIRRORED_HEADER_TYPE)",
				"MCP tool 'output-placement' output schema is unsupported at $/properties/value (MISPLACED_MIRRORED_HEADER)"))
			assertThat(compilation).hadErrorContaining(expected).inFile(source);
		Assertions.assertFalse(compilation.errors().toString().contains(
				"Unable to derive deterministic typed schemas"),
				compilation.errors().toString());
	}

	@Test
	void duplicateArgumentDiagnosticDoesNotRenderUnsafePublishedName() {
		String bidiEscape = String.format("\\u%04X", 0x202E);
		String unsafeLiteral = "\"duplicate\\n\\t" + bidiEscape + "\"";
		JavaFileObject source = JavaFileObjects.forSourceString(
				"example.DuplicateArgumentsEndpoint", """
						package example;

						import com.soklet.annotation.McpServerEndpoint;
						import com.soklet.annotation.McpTool;
						import com.soklet.annotation.McpToolArgument;

						@McpServerEndpoint(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, path = "/mcp", name = "test", version = "1")
						public final class DuplicateArgumentsEndpoint {
						  @McpTool(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, name = "duplicate")
						  public Result duplicate(
						      @McpToolArgument(name = %s) String first,
						      @McpToolArgument(name = %s) String second) {
						    return new Result(first + second);
						  }

						  public record Result(String value) {}
						}
						""".formatted(unsafeLiteral, unsafeLiteral));

		Compilation compilation = Compiler.javac()
				.withProcessors(new SokletProcessor())
				.compile(source);

		assertThat(compilation).failed();
		assertThat(compilation).hadErrorContaining(
				"Duplicate MCP tool argument name").inFile(source);
		String diagnostics = compilation.errors().toString();
		Assertions.assertFalse(diagnostics.contains("\n\t"), diagnostics);
		Assertions.assertFalse(diagnostics.contains("\u202E"), diagnostics);
	}

	@Test
	void deeplyNestedRecordGraphProducesBoundedSchemaDiagnostic() {
		StringBuilder records = new StringBuilder();
		for (int index = 0; index < 200; ++index) {
			String componentType = index == 199 ? "String"
					: "Node" + (index + 1);
			records.append("  public record Node").append(index)
					.append('(').append(componentType)
					.append(" value) {}\n");
		}
		JavaFileObject source = JavaFileObjects.forSourceString(
				"example.DeepEndpoint", """
						package example;

						import com.soklet.annotation.McpServerEndpoint;
						import com.soklet.annotation.McpTool;

						@McpServerEndpoint(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, path = "/mcp", name = "test", version = "1")
						public final class DeepEndpoint {
						  @McpTool(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, name = "deep")
						  public Node0 deep() { return null; }
						%s
						}
						""".formatted(records));

		Compilation compilation = Compiler.javac()
				.withProcessors(new SokletProcessor())
				.compile(source);

		assertThat(compilation).failed();
		assertThat(compilation).hadErrorContaining("LIMIT_EXCEEDED")
				.inFile(source);
	}

	@Test
	void rejectsInvalidPromptSignaturesAndArgumentBindings() {
		JavaFileObject source = JavaFileObjects.forSourceString(
				"example.InvalidPromptEndpoint", """
						package example;

						import com.soklet.McpRequestContext;
						import com.soklet.annotation.McpPrompt;
						import com.soklet.annotation.McpPromptArgument;
						import com.soklet.annotation.McpServerEndpoint;
						import java.util.Optional;

						@McpServerEndpoint(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, path = "/mcp", name = "test", version = "1")
						public final class InvalidPromptEndpoint {
						  @McpPrompt(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, name = "invalid")
						  public String invalid(
						      @McpPromptArgument Integer wrongType,
						      String missingAnnotation,
						      @McpPromptArgument McpRequestContext annotatedContext,
						      McpRequestContext duplicateContext) {
						    return "invalid";
						  }

						  public void stray(@McpPromptArgument Optional<String> value) {}
						}
						""");

		Compilation compilation = Compiler.javac()
				.withProcessors(new SokletProcessor())
				.compile(source);

		assertThat(compilation).failed();
		assertThat(compilation).hadErrorContaining(
				"@McpPrompt method return type must be McpPromptOutput or a subtype of McpOperationResult")
				.inFile(source);
		assertThat(compilation).hadErrorContaining(
				"@McpPromptArgument parameters must be String or Optional<String>")
				.inFile(source);
		assertThat(compilation).hadErrorContaining(
				"Every non-context @McpPrompt parameter must be annotated")
				.inFile(source);
		assertThat(compilation).hadErrorContaining(
				"Injectable MCP context parameters must not also be annotated with @McpPromptArgument")
				.inFile(source);
		assertThat(compilation).hadErrorContaining(
				"McpRequestContext at most once").inFile(source);
		assertThat(compilation).hadErrorContaining(
				"@McpPromptArgument parameters must belong to an @McpPrompt method")
				.inFile(source);
	}

	@Test
	void acceptsDirectInvocationFeatureInjectionAcrossAnnotatedHandlers() {
		JavaFileObject source = JavaFileObjects.forSourceString(
				"example.InvocationFeatureEndpoint", """
						package example;

						import com.soklet.CancelationToken;
						import com.soklet.McpInvocationFeatures;
						import com.soklet.McpProgressReporter;
						import com.soklet.McpPromptOutput;
						import com.soklet.McpRequestContext;
						import com.soklet.McpResourceListContext;
						import com.soklet.McpResourceOutput;
						import com.soklet.McpResourcePage;
						import com.soklet.McpResourceReadContext;
						import com.soklet.annotation.McpResourceList;
						import com.soklet.annotation.McpPrompt;
						import com.soklet.annotation.McpResource;
						import com.soklet.annotation.McpServerEndpoint;
						import com.soklet.annotation.McpTool;
						import com.soklet.annotation.McpToolArgument;
						import java.util.Optional;

						@McpServerEndpoint(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, path = "/mcp", name = "test", version = "1")
						public final class InvocationFeatureEndpoint {
						  @McpTool(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, name = "tool")
						  public Result tool(
						      McpRequestContext request,
						      CancelationToken cancelationToken,
						      @McpToolArgument String value,
						      Optional<McpProgressReporter> progressReporter,
						      McpInvocationFeatures features) {
						    return new Result(value);
						  }

						  @McpPrompt(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, name = "prompt")
						  public McpPromptOutput prompt(
						      McpInvocationFeatures features,
						      Optional<McpProgressReporter> progressReporter,
						      CancelationToken cancelationToken,
						      McpRequestContext request) {
						    return McpPromptOutput.fromMessages();
						  }

						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "test://resource", name = "resource")
						  public McpResourceOutput resource(
						      McpResourceReadContext resource,
						      CancelationToken cancelationToken,
						      McpRequestContext request,
						      Optional<McpProgressReporter> progressReporter,
						      McpInvocationFeatures features) {
						    return null;
						  }

						  @McpResourceList(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28)
						  public McpResourcePage resources(
						      CancelationToken cancelationToken,
						      McpResourceListContext list,
						      Optional<McpProgressReporter> progressReporter,
						      McpInvocationFeatures features,
						      McpRequestContext request) {
						    return null;
						  }

						  public record Result(String value) {}
						}
						""");

		Compilation compilation = Compiler.javac()
				.withProcessors(new SokletProcessor())
				.compile(source);

		assertThat(compilation).succeededWithoutWarnings();
	}

	@Test
	void rejectsInvalidDirectInvocationFeatureInjectionSignatures() {
		JavaFileObject source = JavaFileObjects.forSourceString(
				"example.InvalidInvocationFeatureEndpoint", """
						package example;

						import com.soklet.CancelationToken;
						import com.soklet.McpProgressReporter;
						import com.soklet.McpPromptOutput;
						import com.soklet.McpResourceListContext;
						import com.soklet.McpResourceOutput;
						import com.soklet.McpResourcePage;
						import com.soklet.annotation.McpResourceList;
						import com.soklet.annotation.McpPrompt;
						import com.soklet.annotation.McpPromptArgument;
						import com.soklet.annotation.McpResource;
						import com.soklet.annotation.McpResourceUriParameter;
						import com.soklet.annotation.McpServerEndpoint;
						import com.soklet.annotation.McpTool;
						import com.soklet.annotation.McpToolArgument;
						import java.util.Optional;

						@McpServerEndpoint(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, path = "/mcp", name = "test", version = "1")
						public final class InvalidInvocationFeatureEndpoint {
						  @McpTool(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, name = "tool")
						  public Result tool(
						      CancelationToken firstCancelation,
						      CancelationToken secondCancelation,
						      Optional<McpProgressReporter> firstProgress,
						      @McpToolArgument Optional<McpProgressReporter> secondProgress,
						      McpProgressReporter bareProgress,
						      Optional<? extends McpProgressReporter> wildcardProgress) {
						    return new Result("tool");
						  }

						  @McpPrompt(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, name = "prompt")
						  public McpPromptOutput prompt(
						      CancelationToken firstCancelation,
						      CancelationToken secondCancelation,
						      Optional<McpProgressReporter> firstProgress,
						      @McpPromptArgument Optional<McpProgressReporter> secondProgress,
						      McpProgressReporter bareProgress,
						      Optional rawProgress) {
						    return McpPromptOutput.fromMessages();
						  }

						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "test://resource", name = "resource")
						  public McpResourceOutput resource(
						      CancelationToken firstCancelation,
						      CancelationToken secondCancelation,
						      Optional<McpProgressReporter> firstProgress,
						      @McpResourceUriParameter Optional<McpProgressReporter> secondProgress,
						      McpProgressReporter bareProgress,
						      Optional<CancelationToken> wrongProgress) {
						    return null;
						  }

						  @McpResourceList(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28)
						  public McpResourcePage resources(
						      McpResourceListContext list,
						      CancelationToken firstCancelation,
						      CancelationToken secondCancelation,
						      Optional<McpProgressReporter> firstProgress,
						      Optional<McpProgressReporter> secondProgress,
						      McpProgressReporter bareProgress,
						      Optional<String> wrongProgress) {
						    return null;
						  }

						  public record Result(String value) {}
						}
						""");

		Compilation compilation = Compiler.javac()
				.withProcessors(new SokletProcessor())
				.compile(source);

		assertThat(compilation).failed();
		for (String operation : List.of("@McpTool", "@McpPrompt",
				"@McpResource", "@McpResourceList")) {
			assertThat(compilation).hadErrorContaining(operation
					+ " method may inject CancelationToken at most once")
					.inFile(source);
			assertThat(compilation).hadErrorContaining(operation
					+ " method may inject Optional<McpProgressReporter> at most once")
					.inFile(source);
		}
		assertThat(compilation).hadErrorContaining(
				"McpProgressReporter must be injected as Optional<McpProgressReporter>")
				.inFile(source);
		assertThat(compilation).hadErrorContaining(
				"Injectable MCP feature parameters must not also be annotated with @McpToolArgument")
				.inFile(source);
		assertThat(compilation).hadErrorContaining(
				"Injectable MCP feature parameters must not also be annotated with @McpPromptArgument")
				.inFile(source);
		assertThat(compilation).hadErrorContaining(
				"Injectable MCP feature parameters must not also be annotated with @McpResourceUriParameter")
				.inFile(source);
		assertThat(compilation).hadErrorContaining(
				"Every non-context @McpTool parameter must be annotated")
				.inFile(source);
		assertThat(compilation).hadErrorContaining(
				"Every non-context @McpPrompt parameter must be annotated")
				.inFile(source);
		assertThat(compilation).hadErrorContaining(
				"Every non-context @McpResource parameter must be annotated")
				.inFile(source);
		assertThat(compilation).hadErrorContaining(
				"@McpResourceList parameters must be McpRequestContext")
				.inFile(source);
	}

	@Test
	void rejectsDuplicatePromptContractsAndDualAnnotatedMethods() {
		JavaFileObject source = JavaFileObjects.forSourceString(
				"example.DuplicatePromptEndpoint", """
						package example;

						import com.soklet.McpPromptOutput;
						import com.soklet.annotation.McpPrompt;
						import com.soklet.annotation.McpPromptArgument;
						import com.soklet.annotation.McpServerEndpoint;
						import com.soklet.annotation.McpTool;

						@McpServerEndpoint(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, path = "/mcp", name = "test", version = "1")
						public final class DuplicatePromptEndpoint {
						  @McpPrompt(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, name = "same")
						  public McpPromptOutput first(
						      @McpPromptArgument String value) {
						    return McpPromptOutput.fromMessages();
						  }

						  @McpPrompt(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, name = "same")
						  public McpPromptOutput second() {
						    return McpPromptOutput.fromMessages();
						  }

						  @McpPrompt(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, name = "duplicate-arguments")
						  public McpPromptOutput duplicateArguments(
						      @McpPromptArgument(name = "duplicate") String first,
						      @McpPromptArgument(name = "duplicate") String second) {
						    return McpPromptOutput.fromMessages();
						  }

						  @McpPrompt(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, name = "both")
						  @McpTool(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, name = "both")
						  public McpPromptOutput both() {
						    return McpPromptOutput.fromMessages();
						  }
						}
						""");

		Compilation compilation = Compiler.javac()
				.withProcessors(new SokletProcessor())
				.compile(source);

		assertThat(compilation).failed();
		assertThat(compilation).hadErrorContaining(
				"Duplicate MCP prompt argument name").inFile(source);
		assertThat(compilation).hadErrorContaining(
				"Duplicate MCP prompt name 'same'").inFile(source);
		assertThat(compilation).hadErrorContaining(
				"must not declare both @McpTool and @McpPrompt").inFile(source);
	}

	@Test
	void rejectsInvalidResourceSignaturesAndUriVariableBindings() {
		JavaFileObject source = JavaFileObjects.forSourceString(
				"example.InvalidResourceEndpoint", """
						package example;

						import com.soklet.McpInvocationFeatures;
						import com.soklet.McpResourceReadContext;
						import com.soklet.annotation.McpResource;
						import com.soklet.annotation.McpResourceUriParameter;
						import com.soklet.annotation.McpServerEndpoint;

						@McpServerEndpoint(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, path = "/mcp", name = "test", version = "1")
						public final class InvalidResourceEndpoint {
						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28,
						      uri = "test://items/{identifier}",
						      name = "invalid",
						      sizeInBytes = 1,
						      cacheTimeToLiveInMilliseconds = -1)
						  public String invalid(
						      @McpResourceUriParameter Integer identifier,
						      String missingAnnotation,
						      @McpResourceUriParameter McpResourceReadContext annotatedContext,
						      McpResourceReadContext duplicateContext,
						      McpInvocationFeatures features) {
						    return "invalid";
						  }

						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "test://exact", name = "exact")
						  public com.soklet.McpResourceOutput exact(
						      @McpResourceUriParameter String undeclared) {
						    return null;
						  }

						  public void stray(@McpResourceUriParameter String value) {}
						}
						""");

		Compilation compilation = Compiler.javac()
				.withProcessors(new SokletProcessor())
				.compile(source);

		assertThat(compilation).failed();
		assertThat(compilation).hadErrorContaining(
				"@McpResource method return type must be McpResourceOutput or a subtype of McpOperationResult")
				.inFile(source);
		assertThat(compilation).hadErrorContaining(
				"URI template must not declare size").inFile(source);
		assertThat(compilation).hadErrorContaining(
				"@McpResource cacheTimeToLiveInMilliseconds must not be negative")
				.inFile(source);
		assertThat(compilation).hadErrorContaining(
				"@McpResourceUriParameter parameters must be String")
				.inFile(source);
		assertThat(compilation).hadErrorContaining(
				"Every non-context @McpResource parameter must be annotated")
				.inFile(source);
		assertThat(compilation).hadErrorContaining(
				"Injectable MCP context parameters must not also be annotated with @McpResourceUriParameter")
				.inFile(source);
		assertThat(compilation).hadErrorContaining(
				"McpResourceReadContext at most once").inFile(source);
		assertThat(compilation).hadErrorContaining(
				"Every URI-template variable must be bound exactly once")
				.inFile(source);
		assertThat(compilation).hadErrorContaining(
				"exact @McpResource method must not declare URI-template parameters")
				.inFile(source);
		assertThat(compilation).hadErrorContaining(
				"@McpResourceUriParameter parameters must belong to an @McpResource method")
				.inFile(source);
	}

	@Test
	void diagnosticsUseCurrentAnnotationPropertyNames() {
		JavaFileObject source = JavaFileObjects.forSourceString(
				"example.InvalidAnnotationProperties", """
						package example;

						import com.soklet.McpResourceOutput;
						import com.soklet.annotation.McpResource;
						import com.soklet.annotation.McpServerEndpoint;
						import com.soklet.annotation.McpTool;

						@McpServerEndpoint(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28,
						    path = "/mcp",
						    name = "test",
						    version = "1",
						    toolRateLimiterName = " ",
						    resourceListCacheTimeToLiveInMilliseconds = -1,
						    resourceTemplateListCacheTimeToLiveInMilliseconds = -1)
						public final class InvalidAnnotationProperties {
						  @McpTool(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, name = "tool", rateLimiterName = " ")
						  public String tool() { return "tool"; }

						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28,
						      uri = "test://resource",
						      name = "resource",
						      cacheTimeToLiveInMilliseconds = -1)
						  public McpResourceOutput resource() { return null; }
						}
						""");

		Compilation compilation = Compiler.javac()
				.withProcessors(new SokletProcessor())
				.compile(source);

		assertThat(compilation).failed();
		assertThat(compilation).hadErrorContaining(
				"@McpServerEndpoint toolRateLimiterName must not be blank")
				.inFile(source);
		assertThat(compilation).hadErrorContaining(
				"@McpServerEndpoint resourceListCacheTimeToLiveInMilliseconds must not be negative")
				.inFile(source);
		assertThat(compilation).hadErrorContaining(
				"@McpServerEndpoint resourceTemplateListCacheTimeToLiveInMilliseconds must not be negative")
				.inFile(source);
		assertThat(compilation).hadErrorContaining(
				"@McpTool rateLimiterName must not be blank")
				.inFile(source);
		assertThat(compilation).hadErrorContaining(
				"@McpResource cacheTimeToLiveInMilliseconds must not be negative")
				.inFile(source);
	}

	@Test
	void rejectsInvalidResourceAddressesListHandlersAndOperationConflicts() {
		JavaFileObject source = JavaFileObjects.forSourceString(
				"example.InvalidResourceContractsEndpoint", """
						package example;

						import com.soklet.McpResourceListContext;
						import com.soklet.McpResourceOutput;
						import com.soklet.McpResourcePage;
						import com.soklet.annotation.McpResourceList;
						import com.soklet.annotation.McpResource;
						import com.soklet.annotation.McpServerEndpoint;
						import com.soklet.annotation.McpTool;

						@McpServerEndpoint(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, path = "/mcp", name = "test", version = "1")
						public final class InvalidResourceContractsEndpoint {
						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "relative", name = "relative")
						  public McpResourceOutput relative() { return null; }

						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "test://items/{first}{second}", name = "adjacent")
						  public McpResourceOutput adjacent() { return null; }

						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "test://duplicate", name = "first")
						  public McpResourceOutput first() { return null; }

						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "test://duplicate", name = "second")
						  public McpResourceOutput second() { return null; }

						  @McpResourceList(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28)
						  public McpResourcePage firstList(McpResourceListContext list) {
						    return null;
						  }

						  @McpResourceList(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28)
						  public McpResourcePage secondList(McpResourceListContext list) {
						    return null;
						  }

						  @McpResourceList(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28)
						  public String invalidList() { return "invalid"; }

						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "test://both", name = "both")
						  @McpTool(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, name = "both")
						  public McpResourceOutput both() { return null; }
						}
						""");

		Compilation compilation = Compiler.javac()
				.withProcessors(new SokletProcessor())
				.compile(source);

		assertThat(compilation).failed();
		assertThat(compilation).hadErrorContaining(
				"@McpResource uri must be an absolute normalized URI")
				.inFile(source);
		assertThat(compilation).hadErrorContaining(
				"supported absolute RFC 6570 URI template").inFile(source);
		assertThat(compilation).hadErrorContaining(
				"Duplicate MCP resource address").inFile(source);
		assertThat(compilation).hadErrorContaining(
				"at most one @McpResourceList method").inFile(source);
		assertThat(compilation).hadErrorContaining(
				"@McpResourceList method return type must be exactly McpResourcePage")
				.inFile(source);
		assertThat(compilation).hadErrorContaining(
				"must inject McpResourceListContext exactly once")
				.inFile(source);
		assertThat(compilation).hadErrorContaining(
				"must declare exactly one operation annotation").inFile(source);
	}

	@Test
	void exactResourceUrisRequireAsciiRfc3986WireForm() {
		JavaFileObject source = JavaFileObjects.forSourceString(
				"example.ExactResourceUriEndpoint", """
						package example;

						import com.soklet.McpResourceOutput;
						import com.soklet.annotation.McpResource;
						import com.soklet.annotation.McpServerEndpoint;

						@McpServerEndpoint(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, path = "/mcp", name = "test", version = "1")
						public final class ExactResourceUriEndpoint {
						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "test://items/%FF", name = "opaque-octet")
						  public McpResourceOutput opaqueOctet() { return null; }

						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "test://items//double", name = "repeated-slash")
						  public McpResourceOutput repeatedSlash() { return null; }

						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "test://items/café", name = "unicode")
						  public McpResourceOutput unicode() { return null; }

						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "test://items/%GG", name = "bad-percent")
						  public McpResourceOutput badPercent() { return null; }

						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "test://items/a/../b", name = "not-normalized")
						  public McpResourceOutput notNormalized() { return null; }
						}
						""");

		Compilation compilation = Compiler.javac()
				.withProcessors(new SokletProcessor())
				.compile(source);

		assertThat(compilation).failed();
		Assertions.assertEquals(3, compilation.errors().stream()
				.filter(diagnostic -> diagnostic.getMessage(Locale.ROOT).contains(
						"absolute normalized URI in ASCII RFC 3986 wire form"))
				.count());
	}

	@Test
	void acceptsReservedExpansionsInRootlessPaths() {
		assertThat(compileResourceTemplate("classpath:templates/{+entry}", "entry"))
				.succeededWithoutWarnings();
	}

	@Test
	void acceptsIpv6ResourceTemplateAddressVariables() {
		assertThat(compileResourceTemplate("http://[2001:DB8::AB{node}]/resource", "node"))
				.succeededWithoutWarnings();
	}

	@Test
	void scopedIpv6ResourceUrisAndTemplatesAreRejectedAtCompileTime() {
		JavaFileObject source = JavaFileObjects.forSourceString("example.ScopedIpv6Resources", """
				package example;
				import com.soklet.*;
				import com.soklet.annotation.*;
				@McpServerEndpoint(path = "/mcp", name = "test", version = "1", protocolVersions = McpProtocolVersion.V2026_07_28)
				public final class ScopedIpv6Resources {
				  @McpResource(uri = "http://[fe80::1%25ETH0]/resource", name = "scoped-exact", protocolVersions = McpProtocolVersion.V2026_07_28)
				  public McpResourceOutput exact() { return null; }
				  @McpResource(uri = "http://[fe80::1%25ETH0]/{name}", name = "scoped-literal", protocolVersions = McpProtocolVersion.V2026_07_28)
				  public McpResourceOutput literal(@McpResourceUriParameter("name") String name) { return null; }
				  @McpResource(uri = "http://[fe80::1%25{scope}]/resource", name = "scoped-variable", protocolVersions = McpProtocolVersion.V2026_07_28)
				  public McpResourceOutput variable(@McpResourceUriParameter("scope") String scope) { return null; }
				}
				""");
		Compilation compilation = Compiler.javac().withProcessors(new SokletProcessor()).compile(source);
		assertThat(compilation).failed();
		assertThat(compilation).hadErrorContaining("absolute normalized URI in ASCII RFC 3986 wire form").inFile(source);
		Assertions.assertEquals(2, compilation.errors().stream()
				.filter(diagnostic -> diagnostic.getMessage(Locale.ROOT)
						.contains("supported absolute RFC 6570 URI template")).count());
	}

	@Test
	void rejectsSyntaxEquivalentExactResourceUrisAndTemplates() {
		JavaFileObject duplicateExact = JavaFileObjects.forSourceString(
				"example.EquivalentExactResourceUriEndpoint", """
						package example;

						import com.soklet.McpResourceOutput;
						import com.soklet.annotation.McpResource;
						import com.soklet.annotation.McpServerEndpoint;

						@McpServerEndpoint(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, path = "/mcp", name = "test", version = "1")
						public final class EquivalentExactResourceUriEndpoint {
						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "CATALOG://ITEMS/a%2Fb", name = "first")
						  public McpResourceOutput first() { return null; }

						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "catalog://items/a%2fb", name = "second")
						  public McpResourceOutput second() { return null; }
						}
						""");

		Compilation duplicateCompilation = Compiler.javac()
				.withProcessors(new SokletProcessor())
				.compile(duplicateExact);

		assertThat(duplicateCompilation).failed();
		assertThat(duplicateCompilation).hadErrorContaining(
				"Duplicate MCP resource address").inFile(duplicateExact);

		JavaFileObject distinctTemplates = JavaFileObjects.forSourceString(
				"example.CaseDistinctResourceTemplateEndpoint", """
						package example;

						import com.soklet.McpResourceOutput;
						import com.soklet.annotation.McpResource;
						import com.soklet.annotation.McpResourceUriParameter;
						import com.soklet.annotation.McpServerEndpoint;

						@McpServerEndpoint(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, path = "/mcp", name = "test", version = "1")
						public final class CaseDistinctResourceTemplateEndpoint {
						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "CATALOG://ITEMS/{id}", name = "upper")
						  public McpResourceOutput upper(
						      @McpResourceUriParameter String id) { return null; }

						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "catalog://items/{slug}", name = "lower")
						  public McpResourceOutput lower(
						      @McpResourceUriParameter String slug) { return null; }
						}
						""");

		Compilation templateCompilation = Compiler.javac()
				.withProcessors(new SokletProcessor())
				.compile(distinctTemplates);

		assertThat(templateCompilation).failed();
		assertThat(templateCompilation).hadErrorContaining(
				"Potentially overlapping MCP resource URI templates");
	}

	@Test
	void acceptsUnicodeTemplateLiteralsAndCanonicalizesThemForOverlap() {
		JavaFileObject accepted = JavaFileObjects.forSourceString(
				"example.UnicodeResourceTemplateEndpoint", """
						package example;

						import com.soklet.McpResourceOutput;
						import com.soklet.annotation.McpResource;
						import com.soklet.annotation.McpResourceUriParameter;
						import com.soklet.annotation.McpServerEndpoint;

						@McpServerEndpoint(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, path = "/mcp", name = "test", version = "1")
						public final class UnicodeResourceTemplateEndpoint {
						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "test://items/café/{id}", name = "unicode")
						  public McpResourceOutput unicode(
						      @McpResourceUriParameter String id) { return null; }
						}
						""");

		Compilation acceptedCompilation = Compiler.javac()
				.withProcessors(new SokletProcessor())
				.compile(accepted);

		assertThat(acceptedCompilation).succeededWithoutWarnings();
		String excludedPlaneFourteen = new String(Character.toChars(0xE0FFF));
		Compilation excludedCompilation = compileResourceTemplate(
				"test://items/" + excludedPlaneFourteen + "/{id}", "id");
		assertThat(excludedCompilation).failed();
		assertThat(excludedCompilation).hadErrorContaining(
				"supported absolute RFC 6570 URI template");
		String includedPlaneFourteen = new String(Character.toChars(0xE1000));
		assertThat(compileResourceTemplate(
				"test://items/" + includedPlaneFourteen + "/{id}", "id"))
				.succeededWithoutWarnings();

		JavaFileObject overlapping = JavaFileObjects.forSourceString(
				"example.CanonicalUnicodeResourceTemplateEndpoint", """
						package example;

						import com.soklet.McpResourceOutput;
						import com.soklet.annotation.McpResource;
						import com.soklet.annotation.McpResourceUriParameter;
						import com.soklet.annotation.McpServerEndpoint;

						@McpServerEndpoint(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, path = "/mcp", name = "test", version = "1")
						public final class CanonicalUnicodeResourceTemplateEndpoint {
						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "test://items/café/{id}", name = "raw")
						  public McpResourceOutput raw(
						      @McpResourceUriParameter String id) { return null; }

						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "test://items/caf%c3%a9/{slug}", name = "encoded")
						  public McpResourceOutput encoded(
						      @McpResourceUriParameter String slug) { return null; }
						}
						""");

		Compilation overlappingCompilation = Compiler.javac()
				.withProcessors(new SokletProcessor())
				.compile(overlapping);

		assertThat(overlappingCompilation).failed();
		assertThat(overlappingCompilation).hadErrorContaining(
				"Potentially overlapping MCP resource URI templates")
				.inFile(overlapping);
	}

	@Test
	void rejectsCharactersExcludedFromRfc6570TemplateLiterals() {
		JavaFileObject source = JavaFileObjects.forSourceString(
				"example.InvalidResourceTemplateLiteralsEndpoint", """
						package example;

						import com.soklet.McpResourceOutput;
						import com.soklet.annotation.McpResource;
						import com.soklet.annotation.McpResourceUriParameter;
						import com.soklet.annotation.McpServerEndpoint;

						@McpServerEndpoint(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, path = "/mcp", name = "test", version = "1")
						public final class InvalidResourceTemplateLiteralsEndpoint {
						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "test://h/bad'/{value}", name = "apostrophe")
						  public McpResourceOutput apostrophe(@McpResourceUriParameter String value) { return null; }

						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "test://h/bad path/{value}", name = "space")
						  public McpResourceOutput space(@McpResourceUriParameter String value) { return null; }

						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "test://h/bad" + '"' + "/{value}", name = "quote")
						  public McpResourceOutput quote(@McpResourceUriParameter String value) { return null; }

						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "test://h/bad</{value}", name = "left-angle")
						  public McpResourceOutput leftAngle(@McpResourceUriParameter String value) { return null; }

						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "test://h/bad>/{value}", name = "right-angle")
						  public McpResourceOutput rightAngle(@McpResourceUriParameter String value) { return null; }

						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "test://h/bad" + (char) 92 + "/{value}", name = "backslash")
						  public McpResourceOutput backslash(@McpResourceUriParameter String value) { return null; }

						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "test://h/bad^/{value}", name = "caret")
						  public McpResourceOutput caret(@McpResourceUriParameter String value) { return null; }

						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "test://h/bad`/{value}", name = "grave")
						  public McpResourceOutput grave(@McpResourceUriParameter String value) { return null; }

						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "test://h/bad|/{value}", name = "pipe")
						  public McpResourceOutput pipe(@McpResourceUriParameter String value) { return null; }

						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "test://h/bad" + (char) 9 + "/{value}", name = "control")
						  public McpResourceOutput control(@McpResourceUriParameter String value) { return null; }
						}
						""");

		Compilation compilation = Compiler.javac()
				.withProcessors(new SokletProcessor())
				.compile(source);

		assertThat(compilation).failed();
		Assertions.assertEquals(10, compilation.errors().stream()
				.filter(diagnostic -> diagnostic.getMessage(Locale.ROOT).contains(
						"supported absolute RFC 6570 URI template"))
				.count());
	}

	@Test
	void resourceTemplateOverlapRespectsLevelOneExpansionTokens() {
		JavaFileObject disjoint = JavaFileObjects.forSourceString(
				"example.DisjointResourceTemplateEndpoint", """
						package example;

						import com.soklet.McpResourceOutput;
						import com.soklet.annotation.McpResource;
						import com.soklet.annotation.McpResourceUriParameter;
						import com.soklet.annotation.McpServerEndpoint;

						@McpServerEndpoint(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, path = "/mcp", name = "test", version = "1")
						public final class DisjointResourceTemplateEndpoint {
						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "test://h/{value}", name = "parent")
						  public McpResourceOutput parent(
						      @McpResourceUriParameter String value) { return null; }

						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "test://h/{child}/details", name = "child")
						  public McpResourceOutput child(
						      @McpResourceUriParameter String child) { return null; }
						}
						""");

		Compilation disjointCompilation = Compiler.javac()
				.withProcessors(new SokletProcessor())
				.compile(disjoint);

		assertThat(disjointCompilation).succeededWithoutWarnings();

		JavaFileObject overlapping = JavaFileObjects.forSourceString(
				"example.EncodedDelimiterResourceTemplateEndpoint", """
						package example;

						import com.soklet.McpResourceOutput;
						import com.soklet.annotation.McpResource;
						import com.soklet.annotation.McpResourceUriParameter;
						import com.soklet.annotation.McpServerEndpoint;

						@McpServerEndpoint(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, path = "/mcp", name = "test", version = "1")
						public final class EncodedDelimiterResourceTemplateEndpoint {
						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "test://h/{value}", name = "all")
						  public McpResourceOutput all(
						      @McpResourceUriParameter String value) { return null; }

						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "test://h/{prefix}%2fdetails", name = "encoded")
						  public McpResourceOutput encoded(
						      @McpResourceUriParameter String prefix) { return null; }
						}
						""");

		Compilation overlappingCompilation = Compiler.javac()
				.withProcessors(new SokletProcessor())
				.compile(overlapping);

		assertThat(overlappingCompilation).failed();
		assertThat(overlappingCompilation).hadErrorContaining(
				"Potentially overlapping MCP resource URI templates")
				.inFile(overlapping);
	}

	@Test
	void annotatedQueryFieldsDistinguishMissingAndEmptyValues() {
		String endpoint = """
				package example;
				import com.soklet.*;
				import com.soklet.annotation.*;
				import java.util.Optional;
				@McpServerEndpoint(path="/mcp", name="search", version="1", protocolVersions=McpProtocolVersion.V2026_07_28)
				public class Search {
				  @McpResource(uri="catalog://items/{category}{?q,limit}", name="items", protocolVersions=McpProtocolVersion.V2026_07_28)
				  public McpResourceOutput search(@McpResourceUriParameter String category,
				      @McpResourceUriParameter Optional<String> q, @McpResourceUriParameter Optional<String> limit) { return null; }
				}
				""";
		Compilation accepted = Compiler.javac().withProcessors(new SokletProcessor())
				.compile(JavaFileObjects.forSourceString("example.Search", endpoint));
		assertThat(accepted).succeededWithoutWarnings();
		Compilation rejected = Compiler.javac().withProcessors(new SokletProcessor())
				.compile(JavaFileObjects.forSourceString("example.Search", endpoint.replace("Optional<String> q", "String q")));
		assertThat(rejected).hadErrorContaining("query variables must be bound as Optional<String>");
	}

	@Test
	void resourceTemplatesPermitAtMostThirtyTwoVariableExpressions() {
		Compilation accepted = compileResourceTemplateWithVariableCount(32);
		assertThat(accepted).succeededWithoutWarnings();

		Compilation rejected = compileResourceTemplateWithVariableCount(33);
		assertThat(rejected).failed();
		assertThat(rejected).hadErrorContaining(
				"resource URI template may contain at most 32 variables");
	}

	@Test
	void reservedPathOverlapRespectsTheAuthorityDelimiter() {
		assertThat(compileResourceTemplatePair("archive:{+path}", "path", "archive://main/{+entry}", "entry"))
				.succeededWithoutWarnings();
		Compilation ambiguous = compileResourceTemplatePair("archive:{+path}", "path", "archive:/{+entry}", "entry");
		assertThat(ambiguous).failed();
		assertThat(ambiguous).hadErrorContaining("Potentially overlapping MCP resource URI templates");

		String mixedEndpoint = """
				package example;
				import com.soklet.*;
				import com.soklet.annotation.*;
				@McpServerEndpoint(path="/mcp", name="archive", version="1", protocolVersions=McpProtocolVersion.V2026_07_28)
				public class Archive {
				  @McpResource(uri="archive:{segment}//{+path}", name="mixed", protocolVersions=McpProtocolVersion.V2026_07_28)
				  public McpResourceOutput mixed(@McpResourceUriParameter String segment,
				      @McpResourceUriParameter String path) { return null; }
				  @McpResource(uri="%s", name="tree", protocolVersions=McpProtocolVersion.V2026_07_28)
				  public McpResourceOutput tree(@McpResourceUriParameter String path) { return null; }
				}
				""";
		Compilation named = Compiler.javac().withProcessors(new SokletProcessor()).compile(
				JavaFileObjects.forSourceString("example.Archive", mixedEndpoint.formatted("archive://main/{+path}")));
		assertThat(named).succeededWithoutWarnings();
		Compilation local = Compiler.javac().withProcessors(new SokletProcessor()).compile(
				JavaFileObjects.forSourceString("example.Archive", mixedEndpoint.formatted("archive:///{+path}")));
		assertThat(local).failed();
		assertThat(local).hadErrorContaining("Potentially overlapping MCP resource URI templates");
	}

	@Test
	void resourceTemplateOverlapSearchAcceptsExactStateBudgetAndFailsClosedOneOver() {
		String left = "x:{left}" + "a".repeat(252) + "X";
		String exact = "x:{right}" + "a".repeat(256) + "Y";
		assertThat(compileResourceTemplatePair(left, "left", exact, "right"))
				.succeededWithoutWarnings();

		String oneOver = "x:{right}" + "a".repeat(257) + "Y";
		Compilation failedClosed = compileResourceTemplatePair(
				left, "left", oneOver, "right");
		assertThat(failedClosed).failed();
		assertThat(failedClosed).hadErrorContaining(
				"MCP resource URI template overlap validation exceeded its comparison budget");

		int[] exactEndpoint = {186, 201, 228, 233, 233, 235, 235};
		assertThat(compileResourceTemplateOverlapSet(exactEndpoint))
				.succeededWithoutWarnings();
		Compilation endpointOneOver = compileResourceTemplateOverlapSet(
				new int[]{186, 201, 228, 233, 233, 235, 235, 1});
		assertThat(endpointOneOver).failed();
		assertThat(endpointOneOver).hadErrorContaining(
				"MCP resource URI template overlap validation exceeded its comparison budget");
	}

	@Test
	void resourceTemplatesEnforceFiniteWireAndVariableNameBounds() {
		String prefix = "test:///";
		String expression = "{value}";
		String boundaryTemplate = prefix + "a".repeat(
				8_192 - prefix.length() - expression.length()) + expression;
		assertThat(compileResourceTemplate(boundaryTemplate, "value"))
				.succeededWithoutWarnings();

		Compilation oversizedTemplate = compileResourceTemplate(
				boundaryTemplate + "a", "value");
		assertThat(oversizedTemplate).failed();
		assertThat(oversizedTemplate).hadErrorContaining(
				"resource URI template may contain at most 8192 UTF-8 bytes");
		Assertions.assertEquals(1, oversizedTemplate.errors().size(),
				oversizedTemplate.errors().toString());

		Compilation oversizedExpandedWire = compileResourceTemplate(
				"test:///" + "é".repeat(1_400) + "{value}", "value");
		assertThat(oversizedExpandedWire).failed();
		assertThat(oversizedExpandedWire).hadErrorContaining(
				"Expanded resource URI template may contain at most 8192 UTF-8 bytes");
		Assertions.assertEquals(1, oversizedExpandedWire.errors().size(),
				oversizedExpandedWire.errors().toString());

		String boundaryVariable = "v".repeat(128);
		assertThat(compileResourceTemplate(
				"test:///{" + boundaryVariable + "}", boundaryVariable))
				.succeededWithoutWarnings();
		Compilation oversizedVariable = compileResourceTemplate(
				"test:///{" + boundaryVariable + "v}", boundaryVariable + "v");
		assertThat(oversizedVariable).failed();
		assertThat(oversizedVariable).hadErrorContaining(
				"variable name may contain at most 128 UTF-8 bytes");
		Assertions.assertEquals(1, oversizedVariable.errors().size(),
				oversizedVariable.errors().toString());
	}

	@Test
	void annotatedEndpointsPermitAtMostTwoHundredFiftySixResourceTemplates() {
		assertThat(compileResourceTemplateCount(256)).succeededWithoutWarnings();

		Compilation oversized = compileResourceTemplateCount(257);
		assertThat(oversized).failed();
		assertThat(oversized).hadErrorContaining(
				"annotated MCP endpoint may declare at most 256 resource URI templates");
		Assertions.assertEquals(1, oversized.errors().size(),
				oversized.errors().toString());
	}

	@Test
	void annotatedExactResourceUrisStopAtTheClassFileStringBoundaryWithoutCascades() {
		String prefix = "test:///";
		String boundaryUri = prefix + "a".repeat(65_534 - prefix.length());
		assertThat(compileExactResource(boundaryUri)).succeededWithoutWarnings();

		Compilation oversized = compileExactResource(boundaryUri + "a", 0);
		assertThat(oversized).failed();
		assertThat(oversized).hadErrorContaining(
				"exact-resource URI may contain at most 65534 UTF-8 bytes");
		Assertions.assertEquals(1, oversized.errors().size(),
				oversized.errors().toString());
		Assertions.assertFalse(oversized.errors().toString().contains(
				"resource URI template must not declare size"),
				oversized.errors().toString());
	}

	@Test
	void annotatedEndpointPathsUseTheListenerWireFormAndByteBound() {
		String asciiBoundary = "/" + "a".repeat(8_191);
		String percentEncodedBoundary = "/" + "%C3%A9".repeat(1_365) + "a";

		assertThat(compileEndpointPath(asciiBoundary)).succeededWithoutWarnings();
		assertThat(compileEndpointPath(percentEncodedBoundary))
				.succeededWithoutWarnings();
		assertThat(compileEndpointPath("/caf%C3%A9")).succeededWithoutWarnings();

		Compilation rawUnicode = compileEndpointPath("/café");
		assertThat(rawUnicode).failed();
		assertThat(rawUnicode).hadErrorContaining(
				"MCP endpoint path must be a normalized ASCII raw URI path");
		assertThat(compileEndpointPath("/mcp/")).hadErrorContaining("a trailing slash is not allowed");
		assertThat(compileEndpointPath("/catalog//mcp")).hadErrorContaining("empty path segments are not allowed");
		assertThat(compileEndpointPath("/catalog/../mcp")).hadErrorContaining("dot path segments are not allowed");
		assertThat(compileEndpointPath("/mcp ")).hadErrorContaining("whitespace and control characters are not allowed");

		Compilation oversizedAscii = compileEndpointPath(asciiBoundary + "a");
		assertThat(oversizedAscii).failed();
		assertThat(oversizedAscii).hadErrorContaining(
				"MCP endpoint path must not exceed 8192 ASCII request-target bytes");

		Compilation oversizedEncoded = compileEndpointPath(
				percentEncodedBoundary + "a");
		assertThat(oversizedEncoded).failed();
		assertThat(oversizedEncoded).hadErrorContaining(
				"MCP endpoint path must not exceed 8192 ASCII request-target bytes");
	}

	@Test
	void rejectsPotentiallyOverlappingResourceTemplatesButAllowsExactRoute() {
		JavaFileObject source = JavaFileObjects.forSourceString(
				"example.OverlappingResourceEndpoint", """
						package example;

						import com.soklet.McpResourceOutput;
						import com.soklet.annotation.McpResource;
						import com.soklet.annotation.McpResourceUriParameter;
						import com.soklet.annotation.McpServerEndpoint;

						@McpServerEndpoint(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, path = "/mcp", name = "test", version = "1")
						public final class OverlappingResourceEndpoint {
						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "test://items/{id}", name = "by-id")
						  public McpResourceOutput byId(
						      @McpResourceUriParameter String id) { return null; }

						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "test://items/{slug}", name = "by-slug")
						  public McpResourceOutput bySlug(
						      @McpResourceUriParameter String slug) { return null; }

						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "test://items/fixed", name = "fixed")
						  public McpResourceOutput fixed() { return null; }
						}
						""");

		Compilation compilation = Compiler.javac()
				.withProcessors(new SokletProcessor())
				.compile(source);

		assertThat(compilation).failed();
		assertThat(compilation).hadErrorContaining(
				"Potentially overlapping MCP resource URI templates")
				.inFile(source);
		Assertions.assertEquals(1, compilation.errors().stream()
				.filter(diagnostic -> diagnostic.getMessage(Locale.ROOT).contains(
						"Potentially overlapping MCP resource URI templates"))
				.count());
	}

	@Test
	void acceptsPercentEncodedLevelOneResourceVariableNames() {
		JavaFileObject source = JavaFileObjects.forSourceString(
				"example.PercentEncodedResourceEndpoint", """
						package example;

						import com.soklet.McpResourceOutput;
						import com.soklet.annotation.McpResource;
						import com.soklet.annotation.McpResourceUriParameter;
						import com.soklet.annotation.McpServerEndpoint;

						@McpServerEndpoint(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, path = "/mcp", name = "test", version = "1")
						public final class PercentEncodedResourceEndpoint {
						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "test://items/{%6Eame.part}", name = "encoded")
						  public McpResourceOutput read(
						      @McpResourceUriParameter(name = "%6Eame.part") String value) {
						    return null;
						  }
						}
						""");

		Compilation compilation = Compiler.javac()
				.withProcessors(new SokletProcessor())
				.compile(source);

		assertThat(compilation).succeededWithoutWarnings();
	}

	@Test
	void defersResourceEndpointUntilGeneratedThrownTypeResolves() {
		JavaFileObject source = JavaFileObjects.forSourceString(
				"example.GeneratedResourceEndpoint", """
						package example;

						import com.soklet.McpResourceOutput;
						import com.soklet.annotation.McpResource;
						import com.soklet.annotation.McpServerEndpoint;

						@McpServerEndpoint(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, path = "/resource", name = "test", version = "1")
						public final class GeneratedResourceEndpoint {
						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "test://generated", name = "generated")
						  public McpResourceOutput read() throws GeneratedException {
						    return null;
						  }
						}
						""");

		Compilation compilation = Compiler.javac()
				.withProcessors(new SokletProcessor(), new GeneratedDtoProcessor())
				.compile(source);

		assertThat(compilation).succeededWithoutWarnings();
		Assertions.assertTrue(compilation.generatedSourceFiles().stream()
				.map(JavaFileObject::getName)
				.anyMatch(name -> name.contains("SokletMcpEndpointProvider_")),
				compilation.generatedSourceFiles().toString());
	}

	@Test
	void defersEndpointUntilGeneratedDtoGraphResolves(
			@TempDir Path temporaryDirectory) throws IOException {
		Path sourceDirectory = temporaryDirectory.resolve("src/example");
		Path classDirectory = temporaryDirectory.resolve("classes");
		Path generatedDirectory = temporaryDirectory.resolve("generated");
		Files.createDirectories(sourceDirectory);
		Files.createDirectories(classDirectory);
		Files.createDirectories(generatedDirectory);
		Path endpointSource = sourceDirectory.resolve("GeneratedEndpoint.java");
		Files.writeString(endpointSource, """
				package example;

				import com.soklet.annotation.McpServerEndpoint;
				import com.soklet.annotation.McpTool;
				import com.soklet.annotation.McpToolArgument;

				@McpServerEndpoint(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, path = "/generated", name = "test", version = "1")
				public final class GeneratedEndpoint {
				  @McpTool(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, name = "generated")
				  public Envelope generated(
				      @McpToolArgument GeneratedDto input)
				      throws GeneratedException {
				    return new Envelope(input);
				  }

				  public record Envelope(GeneratedDto value) {}
				}
				""", StandardCharsets.UTF_8);

		JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
		Assertions.assertNotNull(compiler);
		DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
		try (StandardJavaFileManager fileManager = compiler.getStandardFileManager(
				diagnostics, null, StandardCharsets.UTF_8)) {
			JavaCompiler.CompilationTask task = compiler.getTask(null, fileManager,
					diagnostics, List.of("--release", "21", "-parameters",
						"-Asoklet.cacheMode=none", "-classpath",
						System.getProperty("java.class.path"), "-d",
						classDirectory.toString(), "-s",
						generatedDirectory.toString()), null,
					fileManager.getJavaFileObjects(endpointSource));
			task.setProcessors(List.of(new SokletProcessor(),
					new GeneratedDtoProcessor()));
			Assertions.assertTrue(Boolean.TRUE.equals(task.call()),
					diagnostics.getDiagnostics().toString());
		}

		Path index = classDirectory.resolve(
				"META-INF/soklet/mcp-endpoint-descriptor-providers");
		Assertions.assertTrue(Files.isRegularFile(index));
		Assertions.assertEquals(1,
				Files.readAllLines(index, StandardCharsets.UTF_8).size());
		try (var paths = Files.walk(generatedDirectory)) {
			Assertions.assertTrue(paths.anyMatch(path -> path.getFileName()
					.toString().startsWith("SokletMcpEndpointProvider_")));
		}
	}

	private static Compilation compileResourceTemplateWithVariableCount(
			int variableCount) {
		StringBuilder template = new StringBuilder("test://items");
		StringBuilder parameters = new StringBuilder();
		for (int index = 0; index < variableCount; ++index) {
			template.append("/{variable").append(index).append('}');
			if (index > 0)
				parameters.append(",\n      ");
			parameters.append("@McpResourceUriParameter String variable")
					.append(index);
		}

		JavaFileObject source = JavaFileObjects.forSourceString(
				"example.ResourceTemplateVariableCountEndpoint", """
						package example;

						import com.soklet.McpResourceOutput;
						import com.soklet.annotation.McpResource;
						import com.soklet.annotation.McpResourceUriParameter;
						import com.soklet.annotation.McpServerEndpoint;

						@McpServerEndpoint(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, path = "/mcp", name = "test", version = "1")
						public final class ResourceTemplateVariableCountEndpoint {
						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "%s", name = "many")
						  public McpResourceOutput many(
						      %s) { return null; }
						}
						""".formatted(template, parameters));
		return Compiler.javac().withProcessors(new SokletProcessor())
				.compile(source);
	}

	private static Compilation compileEndpointPath(@NonNull String path) {
		JavaFileObject source = JavaFileObjects.forSourceString(
				"example.EndpointPathBoundEndpoint", """
						package example;

						import com.soklet.annotation.McpServerEndpoint;

						@McpServerEndpoint(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, path = "%s", name = "test", version = "1")
						public final class EndpointPathBoundEndpoint {}
						""".formatted(path));
		return Compiler.javac().withProcessors(new SokletProcessor())
				.compile(source);
	}

	private static Compilation compileResourceTemplate(@NonNull String template,
			@NonNull String variableName) {
		JavaFileObject source = JavaFileObjects.forSourceString(
				"example.ResourceTemplateBoundEndpoint", """
						package example;

						import com.soklet.McpResourceOutput;
						import com.soklet.annotation.McpResource;
						import com.soklet.annotation.McpResourceUriParameter;
						import com.soklet.annotation.McpServerEndpoint;

						@McpServerEndpoint(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, path = "/mcp", name = "test", version = "1")
						public final class ResourceTemplateBoundEndpoint {
						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "%s", name = "bounded")
						  public McpResourceOutput read(
						      @McpResourceUriParameter(name = "%s") String value) {
						    return null;
						  }
						}
						""".formatted(template, variableName));
		return Compiler.javac().withProcessors(new SokletProcessor())
				.compile(source);
	}

	private static Compilation compileExactResource(@NonNull String uri) {
		return compileExactResource(uri, -1);
	}

	private static Compilation compileExactResource(@NonNull String uri,
			long size) {
		String sizeDeclaration = size < 0 ? "" : ", sizeInBytes = " + size;
		JavaFileObject source = JavaFileObjects.forSourceString(
				"example.ExactResourceBoundEndpoint", """
						package example;

						import com.soklet.McpResourceOutput;
						import com.soklet.annotation.McpResource;
						import com.soklet.annotation.McpServerEndpoint;

						@McpServerEndpoint(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, path = "/mcp", name = "test", version = "1")
						public final class ExactResourceBoundEndpoint {
						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "%s", name = "bounded"%s)
						  public McpResourceOutput read() { return null; }
						}
						""".formatted(uri, sizeDeclaration));
		return Compiler.javac().withProcessors(new SokletProcessor())
				.compile(source);
	}

	private static Compilation compileResourceTemplateCount(int count) {
		StringBuilder methods = new StringBuilder();
		for (int index = 0; index < count; ++index) {
			String variable = "value" + index;
			methods.append("""

					  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "test:///route-%d/{%s}", name = "resource-%d")
					  public McpResourceOutput resource%d(
					      @McpResourceUriParameter(name = "%s") String value) {
					    return null;
					  }
					""".formatted(index, variable, index, index, variable));
		}
		JavaFileObject source = JavaFileObjects.forSourceString(
				"example.ResourceTemplateCountEndpoint", """
						package example;

						import com.soklet.McpResourceOutput;
						import com.soklet.annotation.McpResource;
						import com.soklet.annotation.McpResourceUriParameter;
						import com.soklet.annotation.McpServerEndpoint;

						@McpServerEndpoint(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, path = "/mcp", name = "test", version = "1")
						public final class ResourceTemplateCountEndpoint {
						%s
						}
						""".formatted(methods));
		return Compiler.javac().withProcessors(new SokletProcessor())
				.compile(source);
	}

	private static Compilation compileResourceTemplatePair(
			@NonNull String leftTemplate, @NonNull String leftVariable,
			@NonNull String rightTemplate, @NonNull String rightVariable) {
		JavaFileObject source = JavaFileObjects.forSourceString(
				"example.ResourceTemplateOverlapBoundEndpoint", """
						package example;

						import com.soklet.McpResourceOutput;
						import com.soklet.annotation.McpResource;
						import com.soklet.annotation.McpResourceUriParameter;
						import com.soklet.annotation.McpServerEndpoint;

						@McpServerEndpoint(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, path = "/mcp", name = "test", version = "1")
						public final class ResourceTemplateOverlapBoundEndpoint {
						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "%s", name = "left")
						  public McpResourceOutput left(
						      @McpResourceUriParameter(name = "%s") String value) {
						    return null;
						  }

						  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "%s", name = "right")
						  public McpResourceOutput right(
						      @McpResourceUriParameter(name = "%s") String value) {
						    return null;
						  }
						}
						""".formatted(leftTemplate, leftVariable,
						rightTemplate, rightVariable));
		return Compiler.javac().withProcessors(new SokletProcessor())
				.compile(source);
	}

	private static Compilation compileResourceTemplateOverlapSet(
			int @NonNull [] literalLengths) {
		StringBuilder methods = new StringBuilder();
		for (int index = 0; index < literalLengths.length; ++index) {
			String variable = "value" + index;
			String template = "x:{" + variable + "}"
					+ "a".repeat(literalLengths[index])
					+ (char) ('A' + index);
			methods.append("""

					  @McpResource(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, uri = "%s", name = "resource-%d")
					  public McpResourceOutput resource%d(
					      @McpResourceUriParameter(name = "%s") String value) {
					    return null;
					  }
					""".formatted(template, index, index, variable));
		}
		JavaFileObject source = JavaFileObjects.forSourceString(
				"example.ResourceTemplateOverlapSetEndpoint", """
						package example;

						import com.soklet.McpResourceOutput;
						import com.soklet.annotation.McpResource;
						import com.soklet.annotation.McpResourceUriParameter;
						import com.soklet.annotation.McpServerEndpoint;

						@McpServerEndpoint(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28, path = "/mcp", name = "test", version = "1")
						public final class ResourceTemplateOverlapSetEndpoint {
						%s
						}
						""".formatted(methods));
		return Compiler.javac().withProcessors(new SokletProcessor())
				.compile(source);
	}

	private static final class GeneratedDtoProcessor extends AbstractProcessor {
		private boolean generated;

		@Override
		public Set<String> getSupportedAnnotationTypes() {
			return Set.of("*");
		}

		@Override
		public SourceVersion getSupportedSourceVersion() {
			return SourceVersion.latestSupported();
		}

		@Override
		public boolean process(Set<? extends TypeElement> annotations,
				@NonNull RoundEnvironment roundEnvironment) {
			if (generated || roundEnvironment.processingOver())
				return false;
			generated = true;
			try {
				try (Writer writer = processingEnv.getFiler()
						.createSourceFile("example.GeneratedDto").openWriter()) {
					writer.write("package example; public record GeneratedDto(String value) {}\n");
				}
				try (Writer writer = processingEnv.getFiler()
						.createSourceFile("example.GeneratedException")
						.openWriter()) {
					writer.write("package example; public final class GeneratedException extends Exception {}\n");
				}
			} catch (IOException exception) {
				throw new IllegalStateException(exception);
			}
			return false;
		}
	}
}
