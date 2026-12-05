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

import com.soklet.annotation.DELETE;
import com.soklet.annotation.DELETEs;
import com.soklet.annotation.GET;
import com.soklet.annotation.GETs;
import com.soklet.annotation.HEAD;
import com.soklet.annotation.HEADs;
import com.soklet.annotation.OPTIONS;
import com.soklet.annotation.OPTIONSes;
import com.soklet.annotation.PATCH;
import com.soklet.annotation.PATCHes;
import com.soklet.annotation.POST;
import com.soklet.annotation.POSTs;
import com.soklet.annotation.PUT;
import com.soklet.annotation.PUTs;
import com.soklet.annotation.SseEventSource;
import com.soklet.annotation.SseEventSources;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import javax.annotation.concurrent.ThreadSafe;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static com.soklet.internal.ObjectIdentity.sameInstance;
import static java.lang.String.format;
import static java.util.Objects.requireNonNull;

/**
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
final class DefaultResourceMethodResolver implements ResourceMethodResolver {
	@NonNull
	private static final Map<@NonNull String, @NonNull Class<?>> PRIMITIVE_TYPES_BY_NAME;
	@NonNull
	private static final DefaultResourceMethodResolver DEFAULT_INSTANCE;

	static {
		PRIMITIVE_TYPES_BY_NAME = Map.of(
				"boolean", boolean.class,
				"byte", byte.class,
				"short", short.class,
				"char", char.class,
				"int", int.class,
				"long", long.class,
				"float", float.class,
				"double", double.class,
				"void", void.class
		);

		DEFAULT_INSTANCE = new DefaultResourceMethodResolver(
				DefaultResourceMethodResolver::fromClasspathIntrospection);
	}

	@NonNull
	public static DefaultResourceMethodResolver fromClasspathIntrospection() {
		return DEFAULT_INSTANCE;
	}

	@NonNull
	public static DefaultResourceMethodResolver fromClasses(@NonNull Set<@NonNull Class<?>> resourceClasses) {
		requireNonNull(resourceClasses);
		return new DefaultResourceMethodResolver(discoverReceivers(resourceClasses));
	}

	@NonNull
	public static DefaultResourceMethodResolver fromMethods(@NonNull Set<@NonNull Method> methods) {
		requireNonNull(methods);
		Map<Method, Class<?>> receivers = new HashMap<>();
		for (Method method : methods)
			receivers.put(method, method.getDeclaringClass());
		return new DefaultResourceMethodResolver(receivers);
	}

	@NonNull
	static DefaultResourceMethodResolver fromResourceMethods(@NonNull Set<@NonNull ResourceMethod> resourceMethods) {
		requireNonNull(resourceMethods);
		return new DefaultResourceMethodResolver(resourceMethods);
	}

	@NonNull
	static DefaultResourceMethodResolver lazyClasspathResolverForTesting(
			@NonNull ClasspathResolverLoader loader) {
		return new DefaultResourceMethodResolver(requireNonNull(loader));
	}

	@FunctionalInterface
	interface ClasspathResolverLoader {
		@NonNull
		DefaultResourceMethodResolver load(@Nullable ClassLoader classLoader);
	}

	@NonNull
	private final Set<@NonNull Method> methods;
	@NonNull
	private final Map<@NonNull HttpMethod, @NonNull Set<@NonNull Method>> methodsByHttpMethod;
	@NonNull
	private final Map<@NonNull Method, @NonNull Set<@NonNull HttpMethodResourcePathDeclaration>> httpMethodResourcePathDeclarationsByMethod;
	@NonNull
	private final Set<@NonNull ResourceMethod> resourceMethods;
	@NonNull
	private final RouteIndex routeIndex;
	@Nullable
	private final LazyClasspathResolution lazyClasspathResolution;

	private DefaultResourceMethodResolver(@NonNull ClasspathResolverLoader loader) {
		this.methods = Set.of();
		this.methodsByHttpMethod = Map.of();
		this.httpMethodResourcePathDeclarationsByMethod = Map.of();
		this.resourceMethods = Set.of();
		this.routeIndex = RouteIndex.fromResourceMethods(Set.of());
		this.lazyClasspathResolution = new LazyClasspathResolution(
				requireNonNull(loader));
	}

	private static @NonNull DefaultResourceMethodResolver fromClasspathIntrospection(
			@Nullable ClassLoader classLoader) {
		// Read declarations from SokletProcessor's compile-time lookup table
		List<ResourceMethodDeclaration> resourceMethodDeclarations =
				ResourceMethodDeclarationLoader.loadAll(classLoader);

		// Resolve Methods once
		Set<Method> allMethods = new HashSet<>();
		Map<Method, Set<HttpMethodResourcePathDeclaration>> byMethod = new HashMap<>();
		Map<HttpMethod, Set<Method>> byHttp = new HashMap<>();
		Set<ResourceMethod> resourceMethods = new HashSet<>();

		for (ResourceMethodDeclaration resourceMethodDeclaration : resourceMethodDeclarations) {
			Method method = resolveMethod(resourceMethodDeclaration.className(),
					resourceMethodDeclaration.methodName(),
					resourceMethodDeclaration.parameterTypes(), classLoader);
			validateHandlerModifiers(method);
			allMethods.add(method);

			// Declarations for this method
			var decls = byMethod.computeIfAbsent(method, __ -> new HashSet<>());
			ResourcePathDeclaration rpd;
			try {
				rpd = ResourcePathDeclaration.fromPath(resourceMethodDeclaration.path());
			} catch (IllegalArgumentException failure) {
				throw invalidResourcePathDeclaration(method, resourceMethodDeclaration.sseEventSource()
						? "SseEventSource" : resourceMethodDeclaration.httpMethod().name(), failure);
			}
			boolean sse = resourceMethodDeclaration.sseEventSource();
			decls.add(new HttpMethodResourcePathDeclaration(resourceMethodDeclaration.httpMethod(), rpd, sse));

			// Index by http method
			byHttp.computeIfAbsent(resourceMethodDeclaration.httpMethod(), __ -> new HashSet<>()).add(method);
			resourceMethods.add(ResourceMethod.fromComponents(resourceMethodDeclaration.httpMethod(), rpd, method, sse));
		}

		return new DefaultResourceMethodResolver(allMethods, byHttp, byMethod,
				resourceMethods);
	}

	private DefaultResourceMethodResolver(@NonNull Set<@NonNull Method> methods,
			@NonNull Map<@NonNull HttpMethod, @NonNull Set<@NonNull Method>> methodsByHttpMethod,
			@NonNull Map<@NonNull Method, @NonNull Set<@NonNull HttpMethodResourcePathDeclaration>> httpMethodResourcePathDeclarationsByMethod,
			@NonNull Set<@NonNull ResourceMethod> resourceMethods) {
		this.methods = Collections.unmodifiableSet(new HashSet<>(
				requireNonNull(methods)));
		this.methodsByHttpMethod = immutableSetMap(
				requireNonNull(methodsByHttpMethod));
		this.httpMethodResourcePathDeclarationsByMethod = immutableSetMap(
				requireNonNull(httpMethodResourcePathDeclarationsByMethod));
		this.resourceMethods = Collections.unmodifiableSet(new HashSet<>(
				requireNonNull(resourceMethods)));
		validateNoAmbiguousResourceMethods(this.resourceMethods);
		this.routeIndex = RouteIndex.fromResourceMethods(this.resourceMethods);
		this.lazyClasspathResolution = null;
	}

	private DefaultResourceMethodResolver(@NonNull Set<@NonNull ResourceMethod> resourceMethods) {
		requireNonNull(resourceMethods);

		Set<Method> methods = new HashSet<>();
		Map<HttpMethod, Set<Method>> methodsByHttpMethod = new HashMap<>();
		Map<Method, Set<HttpMethodResourcePathDeclaration>> httpMethodResourcePathDeclarationsByMethod = new HashMap<>();
		Set<ResourceMethod> resourceMethodsCopy = new HashSet<>();

		for (ResourceMethod resourceMethod : resourceMethods) {
			requireNonNull(resourceMethod);

			HttpMethod httpMethod = resourceMethod.getHttpMethod();
			Method method = resourceMethod.getMethod();
			ResourcePathDeclaration resourcePathDeclaration = resourceMethod.getResourcePathDeclaration();
			Boolean sseEventSource = resourceMethod.isSseEventSource();

			if (sseEventSource && !SseHandshakeResult.class.isAssignableFrom(method.getReturnType()))
				throw new IllegalStateException(format("Resource Methods annotated with @%s must be declared to return an instance of %s (e.g. %s.accept()). Incorrect Resource Method was %s",
						SseEventSource.class.getSimpleName(), SseHandshakeResult.class.getSimpleName(), SseHandshakeResult.class.getSimpleName(), method));

			methods.add(method);
			methodsByHttpMethod.computeIfAbsent(httpMethod, ignored -> new HashSet<>()).add(method);
			httpMethodResourcePathDeclarationsByMethod.computeIfAbsent(method, ignored -> new HashSet<>())
					.add(new HttpMethodResourcePathDeclaration(httpMethod, resourcePathDeclaration, sseEventSource));
			resourceMethodsCopy.add(resourceMethod);
		}

		this.methods = Collections.unmodifiableSet(methods);
		this.methodsByHttpMethod = Collections.unmodifiableMap(methodsByHttpMethod);
		this.httpMethodResourcePathDeclarationsByMethod = Collections.unmodifiableMap(httpMethodResourcePathDeclarationsByMethod);
		this.resourceMethods = Collections.unmodifiableSet(resourceMethodsCopy);
		validateNoAmbiguousResourceMethods(this.resourceMethods);
		this.routeIndex = RouteIndex.fromResourceMethods(this.resourceMethods);
		this.lazyClasspathResolution = null;
	}

	@NonNull
	private static <K, V> Map<K, @NonNull Set<V>> immutableSetMap(
			@NonNull Map<K, @NonNull Set<V>> source) {
		requireNonNull(source);

		Map<K, Set<V>> copy = new HashMap<>(source.size());

		for (Entry<K, Set<V>> entry : source.entrySet()) {
			K key = requireNonNull(entry.getKey());
			Set<V> values = requireNonNull(entry.getValue());
			copy.put(key, Collections.unmodifiableSet(new HashSet<>(values)));
		}

		return Collections.unmodifiableMap(copy);
	}

	@NonNull
	private DefaultResourceMethodResolver resolvedForPublicUse() {
		LazyClasspathResolution resolution = this.lazyClasspathResolution;
		return resolution == null ? this : resolution.resolveForPublicUse();
	}

	@NonNull
	Set<@NonNull ResourceMethod> getResourceMethodsForLifecycle(
			@NonNull StartupContext startupContext,
			@NonNull DeadlineWaiter deadlineWaiter) {
		requireNonNull(startupContext);
		requireNonNull(deadlineWaiter);

		LazyClasspathResolution resolution = this.lazyClasspathResolution;
		if (resolution == null)
			return this.resourceMethods;

		return resolution.resolveForStartup(startupContext, deadlineWaiter)
				.resourceMethods;
	}

	static final class StartupWaitCanceledException extends RuntimeException {
		private static final long serialVersionUID = 1L;

		StartupWaitCanceledException() {
			super("Default Resource Method Resolver startup wait was canceled",
					null, false, false);
		}
	}

	@ThreadSafe
	private static final class LazyClasspathResolution {
		private enum State {
			UNINITIALIZED,
			LOADING,
			SUCCEEDED,
			FAILED
		}

		@NonNull
		private final ClasspathResolverLoader loader;
		@NonNull
		private final Object monitor;
		@NonNull
		private final IdentityHashMap<@NonNull DeadlineWaiter, @NonNull Integer> lifecycleWaiters;
		@NonNull
		private State state;
		@Nullable
		private Thread ownerThread;
		@Nullable
		private ClassLoader capturedClassLoader;
		@Nullable
		private DefaultResourceMethodResolver resolved;
		@Nullable
		private Throwable failure;

		private LazyClasspathResolution(@NonNull ClasspathResolverLoader loader) {
			this.loader = requireNonNull(loader);
			this.monitor = new Object();
			this.lifecycleWaiters = new IdentityHashMap<>();
			this.state = State.UNINITIALIZED;
		}

		@NonNull
		private DefaultResourceMethodResolver resolveForPublicUse() {
			boolean owner = false;

			synchronized (this.monitor) {
				switch (this.state) {
					case UNINITIALIZED -> {
						claimOwnership();
						owner = true;
					}
					case LOADING -> rejectRecursiveOwnerCall();
					case SUCCEEDED -> {
						return requireNonNull(this.resolved);
					}
					case FAILED -> throwTerminalFailure();
				}
			}

			if (owner)
				return loadAndPublish();

			boolean interrupted = false;
			try {
				synchronized (this.monitor) {
					while (this.state == State.LOADING) {
						try {
							this.monitor.wait();
						} catch (InterruptedException exception) {
							interrupted = true;
						}
					}

					if (this.state == State.SUCCEEDED)
						return requireNonNull(this.resolved);

					throwTerminalFailure();
					throw new AssertionError("Unreachable resolver state");
				}
			} finally {
				if (interrupted)
					Thread.currentThread().interrupt();
			}
		}

		@NonNull
		private DefaultResourceMethodResolver resolveForStartup(
				@NonNull StartupContext startupContext,
				@NonNull DeadlineWaiter deadlineWaiter) {
			requireNonNull(startupContext);
			requireNonNull(deadlineWaiter);

			boolean owner = false;

			synchronized (this.monitor) {
				switch (this.state) {
					case UNINITIALIZED -> {
						claimOwnership();
						owner = true;
					}
					case LOADING -> {
						rejectRecursiveOwnerCall();
						registerLifecycleWaiter(deadlineWaiter);
					}
					case SUCCEEDED -> {
						return requireNonNull(this.resolved);
					}
					case FAILED -> throwTerminalFailure();
				}
			}

			if (owner)
				return loadAndPublish();

			try {
				long deadlineNanos = startupContext.activeDeadlineNanos();
				deadlineWaiter.await(deadlineNanos,
						() -> terminalStatePublished()
								|| startupContext.isCancelationRequested());

				synchronized (this.monitor) {
					if (this.state == State.SUCCEEDED)
						return requireNonNull(this.resolved);
					if (this.state == State.FAILED)
						throwTerminalFailure();
				}

				throw new StartupWaitCanceledException();
			} catch (InterruptedException exception) {
				Thread.currentThread().interrupt();
				throw new StartupWaitCanceledException();
			} finally {
				synchronized (this.monitor) {
					unregisterLifecycleWaiter(deadlineWaiter);
				}
			}
		}

		private void claimOwnership() {
			this.state = State.LOADING;
			this.ownerThread = Thread.currentThread();
		}

		private void rejectRecursiveOwnerCall() {
			if (sameInstance(this.ownerThread, Thread.currentThread()))
				throw new IllegalStateException(
						"Default Resource Method Resolver loading cannot recursively resolve itself");
		}

		private void registerLifecycleWaiter(
				@NonNull DeadlineWaiter deadlineWaiter) {
			Integer count = this.lifecycleWaiters.get(deadlineWaiter);
			this.lifecycleWaiters.put(deadlineWaiter,
					count == null ? 1 : count + 1);
		}

		private void unregisterLifecycleWaiter(
				@NonNull DeadlineWaiter deadlineWaiter) {
			Integer count = this.lifecycleWaiters.get(deadlineWaiter);
			if (count == null)
				return;
			if (count == 1) {
				this.lifecycleWaiters.remove(deadlineWaiter);
			} else {
				this.lifecycleWaiters.put(deadlineWaiter, count - 1);
			}
		}

		private boolean terminalStatePublished() {
			synchronized (this.monitor) {
				return this.state == State.SUCCEEDED || this.state == State.FAILED;
			}
		}

		@NonNull
		private DefaultResourceMethodResolver loadAndPublish() {
			DefaultResourceMethodResolver loaded = null;
			Throwable terminalFailure = null;

			try {
				// Context-loader access can invoke a Thread override or fail a security
				// check. Keep it outside the monitor but inside terminal publication.
				this.capturedClassLoader = Thread.currentThread().getContextClassLoader();
				loaded = requireNonNull(this.loader.load(this.capturedClassLoader),
						"Classpath resolver loader returned null");
				if (loaded.lazyClasspathResolution != null)
					throw new IllegalStateException(
							"Classpath resolver loader must return a complete resolver snapshot");
			} catch (Throwable failure) {
				// Normalize a callback's unexpected checked escape once, so every
				// reader observes the same cached terminal failure and original cause.
				terminalFailure = failure instanceof RuntimeException || failure instanceof Error
						? failure : new AssertionError("Unexpected checked resolver failure", failure);
			}

			List<DeadlineWaiter> waitersToSignal;
			synchronized (this.monitor) {
				if (terminalFailure == null) {
					this.resolved = requireNonNull(loaded);
					this.state = State.SUCCEEDED;
				} else {
					this.failure = terminalFailure;
					this.state = State.FAILED;
				}

				this.ownerThread = null;
				this.capturedClassLoader = null;
				waitersToSignal = new ArrayList<>(this.lifecycleWaiters.keySet());
				this.lifecycleWaiters.clear();
				this.monitor.notifyAll();
			}

			for (DeadlineWaiter waiter : waitersToSignal)
				waiter.signal();

			if (terminalFailure != null)
				throwFailure(terminalFailure);

			return requireNonNull(loaded);
		}

		private void throwTerminalFailure() {
			throwFailure(requireNonNull(this.failure));
		}

		private static void throwFailure(@NonNull Throwable failure) {
			if (failure instanceof RuntimeException runtimeException)
				throw runtimeException;
			if (failure instanceof Error error)
				throw error;
			throw new AssertionError("Unexpected checked resolver failure", failure);
		}
	}

	@ThreadSafe
	static final class ResourceMethodDeclarationLoader {
		private ResourceMethodDeclarationLoader() {}

		@SuppressWarnings("unchecked")
		static @NonNull List<@NonNull ResourceMethodDeclaration> loadAll(@Nullable ClassLoader cl) {
			List<ResourceMethodDeclaration> out = new ArrayList<>();
			Enumeration<URL> resources = null;

			try {
				// Read in Resource Method cache generated by SokletProcessor
				resources = requireNonNull(cl, "context ClassLoader")
						.getResources(SokletProcessor.RESOURCE_METHOD_LOOKUP_TABLE_PATH);
			} catch (Exception e) {
				throw new RuntimeException(format("Unable to access Soklet's Resource Method lookup table. Is '%s' on the classpath and well-formed? Did you supply javac with the following options? '-parameters -processor %s'?", SokletProcessor.RESOURCE_METHOD_LOOKUP_TABLE_PATH, SokletProcessor.class.getName()), e);
			}

			try {
				while (resources.hasMoreElements()) {
					URL url = resources.nextElement();
					var connection = url.openConnection();
					connection.setUseCaches(false);
					try (var in = connection.getInputStream();
							 var br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
						int lineNumber = 0;
						for (String line; (line = br.readLine()) != null; ) {
							lineNumber++;
							line = line.trim();
							if (line.isBlank() || line.startsWith("#")) continue;
							try {
								out.add(parseLine(line));
							} catch (RuntimeException exception) {
								throw new IllegalStateException("Malformed Soklet Resource Method lookup table at "
										+ url + ":" + lineNumber, exception);
							}
						}
					}
				}
			} catch (Exception e) {
				throw new RuntimeException(format("Unable to process Soklet's Resource Method lookup table. Is '%s' on the classpath and well-formed? Did you supply javac with the following options? '-parameters -processor %s'?", SokletProcessor.RESOURCE_METHOD_LOOKUP_TABLE_PATH, SokletProcessor.class.getName()), e);
			}

			// In the future, might enable a "strict" mode that won't start up without resource methods
			// if (resourcesCount == 0)
			//	throw new RuntimeException(format("Unable to access Soklet's Resource Method lookup table. Did you supply javac with the following options? '-parameters -processor %s'?", SokletProcessor.class.getName()));

			return dedupeAndOrder(out);
		}

		// Line format written by SokletProcessor:
		// METHOD|b64(path)|b64(class)|b64(method)|b64(param1;param2;...)|sseEventSource
		@NonNull
		private static ResourceMethodDeclaration parseLine(@NonNull String line) {
			requireNonNull(line);

			String[] parts = line.split("\\|", -1);

			if (parts.length != 6)
				throw new IllegalArgumentException("Expected six route-index fields.");
			if (!parts[5].equals("true") && !parts[5].equals("false"))
				throw new IllegalArgumentException("Invalid SSE flag in route index.");

			HttpMethod http = HttpMethod.valueOf(parts[0]);

			String path = new String(Base64.getDecoder().decode(parts[1]), StandardCharsets.UTF_8);
			String className = new String(Base64.getDecoder().decode(parts[2]), StandardCharsets.UTF_8);
			String methodName = new String(Base64.getDecoder().decode(parts[3]), StandardCharsets.UTF_8);
			String params = new String(Base64.getDecoder().decode(parts[4]), StandardCharsets.UTF_8);
			String[] paramTypes = ResourceMethodDeclaration.parameterTypesFromIndex(params);

			boolean sse = Boolean.parseBoolean(parts[5]);

			return new ResourceMethodDeclaration(http, path, className, methodName, paramTypes, sse);
		}

		@NonNull
		private static List<@NonNull ResourceMethodDeclaration> dedupeAndOrder(@NonNull List<@NonNull ResourceMethodDeclaration> in) {
			requireNonNull(in);

			Map<String, ResourceMethodDeclaration> byKey = new LinkedHashMap<>();

			for (ResourceMethodDeclaration r : in) {
				String key = r.httpMethod().name() + "|" + r.path() + "|" + r.className() + "|" +
						r.methodName() + "|" + String.join(";", r.parameterTypes()) + "|" +
						r.sseEventSource();
				byKey.putIfAbsent(key, r);
			}

			List<ResourceMethodDeclaration> out = new ArrayList<>(byKey.values());

			out.sort(Comparator
					.comparing((ResourceMethodDeclaration r) -> r.httpMethod().name())
					.thenComparing(ResourceMethodDeclaration::path)
					.thenComparing(ResourceMethodDeclaration::className)
					.thenComparing(ResourceMethodDeclaration::methodName));

			return out;
		}
	}

	@NonNull
	private static Method resolveMethod(@NonNull String className,
														 @NonNull String methodName,
														 @NonNull String @NonNull [] paramTypeNames,
														 @Nullable ClassLoader classLoader) {
		requireNonNull(className);
		requireNonNull(methodName);
		requireNonNull(paramTypeNames);

		try {
			Class<?> owner = Class.forName(className, true, classLoader);
			Class<?>[] paramTypes = new Class<?>[paramTypeNames.length];
			for (int i = 0; i < paramTypeNames.length; i++)
				paramTypes[i] = resolveParamType(paramTypeNames[i], classLoader);
			Method m = owner.getMethod(methodName, paramTypes);
			m.setAccessible(true);
			return m;
		} catch (Exception e) {
			throw new IllegalStateException(format("Unable to resolve Soklet Resource Method %s#%s(%s).", className, methodName, String.join(",", paramTypeNames)), e);
		}
	}

	@NonNull
	private static Class<?> resolveParamType(@NonNull String paramTypeName,
			@Nullable ClassLoader classLoader) throws ClassNotFoundException {
		requireNonNull(paramTypeName);

		Class<?> primitiveType = PRIMITIVE_TYPES_BY_NAME.get(paramTypeName);

		if (primitiveType != null)
			return primitiveType;

		return Class.forName(paramTypeName, true, classLoader);
	}

	private DefaultResourceMethodResolver(@NonNull Map<@NonNull Method, @NonNull Class<?>> receivers) {
		this.methods = Set.copyOf(receivers.keySet());
		this.methodsByHttpMethod = Collections.unmodifiableMap(createMethodsByHttpMethod(getMethods()));
		this.httpMethodResourcePathDeclarationsByMethod = Collections.unmodifiableMap(createHttpMethodResourcePathDeclarationsByMethod(getMethods()));

		// Collect up all resource methods into a single set for easy access
		Set<ResourceMethod> resourceMethods = new HashSet<>();

		for (Entry<HttpMethod, Set<Method>> entry : this.methodsByHttpMethod.entrySet()) {
			HttpMethod httpMethod = entry.getKey();
			Set<Method> currentMethods = entry.getValue();

			if (currentMethods == null)
				continue;

			for (Method method : currentMethods) {
				Set<HttpMethodResourcePathDeclaration> httpMethodResourcePathDeclarations = this.httpMethodResourcePathDeclarationsByMethod.get(method);

				if (httpMethodResourcePathDeclarations == null)
					continue;

				for (HttpMethodResourcePathDeclaration httpMethodResourcePathDeclaration : httpMethodResourcePathDeclarations) {
					if (httpMethodResourcePathDeclaration.getHttpMethod() != httpMethod)
						continue;
					ResourcePathDeclaration resourcePathDeclaration = httpMethodResourcePathDeclaration.getResourcePathDeclaration();
					Boolean sseEventSource = httpMethodResourcePathDeclaration.isSseEventSource();

					// Enforce that @SseEventSource methods have a return type of SseHandshakeResult
					if (sseEventSource && !SseHandshakeResult.class.isAssignableFrom(method.getReturnType()))
						throw new IllegalStateException(format("Resource Methods annotated with @%s must be declared to return an instance of %s (e.g. %s.accept()). Incorrect Resource Method was %s",
								SseEventSource.class.getSimpleName(), SseHandshakeResult.class.getSimpleName(), SseHandshakeResult.class.getSimpleName(), method));

					ResourceMethod resourceMethod = new ResourceMethod(httpMethod, resourcePathDeclaration, method,
							sseEventSource, requireNonNull(receivers.get(method)));
					resourceMethods.add(resourceMethod);
				}
			}
		}

		this.resourceMethods = Collections.unmodifiableSet(resourceMethods);
		validateNoAmbiguousResourceMethods(this.resourceMethods);
		this.routeIndex = RouteIndex.fromResourceMethods(this.resourceMethods);
		this.lazyClasspathResolution = null;
	}

	@NonNull
	@Override
	public Optional<@NonNull ResourceMethod> resourceMethodForRequest(@NonNull Request request,
																			 @NonNull ServerType serverType) {
		requireNonNull(request);
		requireNonNull(serverType);

		return resourceMethodFor(request.getHttpMethod(), request, serverType);
	}

	// Resolves as if the request used httpMethod. Only the request's resource path is read, so callers can
	// probe other methods without building request copies.
	@NonNull
	Optional<@NonNull ResourceMethod> resourceMethodFor(@NonNull HttpMethod httpMethod,
																											@NonNull Request request,
																											@NonNull ServerType serverType) {
		requireNonNull(httpMethod);
		requireNonNull(request);
		requireNonNull(serverType);

		DefaultResourceMethodResolver resolved = resolvedForPublicUse();
		if (resolved != this)
			return resolved.resourceMethodFor(httpMethod, request, serverType);

		ResourcePath resourcePath = request.getResourcePath();
		Set<ResourceMethod> matchingResourceMethods = this.routeIndex.matchingResourceMethods(httpMethod, serverType, resourcePath);

		// Simple case - if exactly one resource method remains, use it.
		if (matchingResourceMethods.size() == 1)
			return Optional.of(matchingResourceMethods.iterator().next());

		// Multiple matches: narrow by specificity.
		if (matchingResourceMethods.size() > 1) {
			Set<ResourceMethod> mostSpecific = mostSpecificResourceMethods(request, matchingResourceMethods);

			if (mostSpecific.size() == 1)
				return mostSpecific.stream().findFirst();

			throw new RuntimeException(format("Multiple routes match '%s %s'. Ambiguous matches were:\n%s",
					httpMethod.name(),
					request.getResourcePath().getPath(),
					matchingResourceMethods.stream()
							.map(m -> m.getMethod().toString())
							.collect(Collectors.joining("\n"))));
		}

		return Optional.empty();
	}

	@NonNull
	protected Map<@NonNull Method, @NonNull Set<@NonNull HttpMethodResourcePathDeclaration>> createHttpMethodResourcePathDeclarationsByMethod(@NonNull Set<@NonNull Method> methods) {
		requireNonNull(methods);

		Map<Method, Set<HttpMethodResourcePathDeclaration>> httpMethodResourcePathDeclarationsByMethod = new HashMap<>();

		for (Method method : methods) {
			Set<HttpMethodResourcePathDeclaration> matchedHttpMethodResourcePathDeclarations = new HashSet<>();

			for (Annotation annotation : method.getAnnotations()) {
				try {
					if (annotation instanceof GET) {
						matchedHttpMethodResourcePathDeclarations.add(new HttpMethodResourcePathDeclaration(HttpMethod.GET, ResourcePathDeclaration.fromPath
								(((GET) annotation).value())));
					} else if (annotation instanceof POST) {
						matchedHttpMethodResourcePathDeclarations.add(new HttpMethodResourcePathDeclaration(HttpMethod.POST, ResourcePathDeclaration.fromPath
								(((POST) annotation).value())));
					} else if (annotation instanceof PUT) {
						matchedHttpMethodResourcePathDeclarations.add(new HttpMethodResourcePathDeclaration(HttpMethod.PUT, ResourcePathDeclaration.fromPath
								(((PUT) annotation).value())));
					} else if (annotation instanceof PATCH) {
						matchedHttpMethodResourcePathDeclarations.add(new HttpMethodResourcePathDeclaration(HttpMethod.PATCH, ResourcePathDeclaration.fromPath
								(((PATCH) annotation).value())));
					} else if (annotation instanceof DELETE) {
						matchedHttpMethodResourcePathDeclarations.add(new HttpMethodResourcePathDeclaration(HttpMethod.DELETE, ResourcePathDeclaration.fromPath
								(((DELETE) annotation).value())));
					} else if (annotation instanceof OPTIONS) {
						matchedHttpMethodResourcePathDeclarations.add(new HttpMethodResourcePathDeclaration(HttpMethod.OPTIONS, ResourcePathDeclaration.fromPath
								(((OPTIONS) annotation).value())));
					} else if (annotation instanceof HEAD) {
						matchedHttpMethodResourcePathDeclarations.add(new HttpMethodResourcePathDeclaration(HttpMethod.HEAD, ResourcePathDeclaration.fromPath
								(((HEAD) annotation).value())));
					} else if (annotation instanceof SseEventSource) {
						matchedHttpMethodResourcePathDeclarations.add(new HttpMethodResourcePathDeclaration(HttpMethod.GET, ResourcePathDeclaration.fromPath
								(((SseEventSource) annotation).value()), true));
					} else if (annotation instanceof GETs) {
						for (GET get : ((GETs) annotation).value())
							matchedHttpMethodResourcePathDeclarations.add(new HttpMethodResourcePathDeclaration(HttpMethod.GET, ResourcePathDeclaration.fromPath
									(get.value())));
					} else if (annotation instanceof POSTs) {
						for (POST post : ((POSTs) annotation).value())
							matchedHttpMethodResourcePathDeclarations.add(new HttpMethodResourcePathDeclaration(HttpMethod.POST, ResourcePathDeclaration.fromPath
									(post.value())));
					} else if (annotation instanceof PUTs) {
						for (PUT put : ((PUTs) annotation).value())
							matchedHttpMethodResourcePathDeclarations.add(new HttpMethodResourcePathDeclaration(HttpMethod.PUT, ResourcePathDeclaration.fromPath
									(put.value())));
					} else if (annotation instanceof PATCHes) {
						for (PATCH patch : ((PATCHes) annotation).value())
							matchedHttpMethodResourcePathDeclarations.add(new HttpMethodResourcePathDeclaration(HttpMethod.PATCH, ResourcePathDeclaration.fromPath
									(patch.value())));
					} else if (annotation instanceof DELETEs) {
						for (DELETE delete : ((DELETEs) annotation).value())
							matchedHttpMethodResourcePathDeclarations.add(new HttpMethodResourcePathDeclaration(HttpMethod.DELETE, ResourcePathDeclaration.fromPath
									(delete.value())));
					} else if (annotation instanceof OPTIONSes) {
						for (OPTIONS options : ((OPTIONSes) annotation).value())
							matchedHttpMethodResourcePathDeclarations.add(new HttpMethodResourcePathDeclaration(HttpMethod.OPTIONS, ResourcePathDeclaration.fromPath
									(options.value())));
					} else if (annotation instanceof HEADs) {
						for (HEAD head : ((HEADs) annotation).value())
							matchedHttpMethodResourcePathDeclarations.add(new HttpMethodResourcePathDeclaration(HttpMethod.HEAD, ResourcePathDeclaration.fromPath
									(head.value())));
					} else if (annotation instanceof SseEventSources) {
						for (SseEventSource sseEventSource : ((SseEventSources) annotation).value())
							matchedHttpMethodResourcePathDeclarations.add(new HttpMethodResourcePathDeclaration(HttpMethod.GET, ResourcePathDeclaration.fromPath
									(sseEventSource.value()), true));
					}
				} catch (IllegalArgumentException failure) {
					throw invalidResourcePathDeclaration(method, annotation.annotationType().getSimpleName(), failure);
				}

				Set<HttpMethodResourcePathDeclaration> httpMethodResourcePathDeclarations =
						httpMethodResourcePathDeclarationsByMethod.computeIfAbsent(method, k -> new HashSet<>());
				httpMethodResourcePathDeclarations.addAll(matchedHttpMethodResourcePathDeclarations);
			}
		}

		return httpMethodResourcePathDeclarationsByMethod;
	}

	@NonNull
	private static IllegalArgumentException invalidResourcePathDeclaration(@NonNull Method method,
			@NonNull String annotationName, @NonNull IllegalArgumentException failure) {
		return new IllegalArgumentException(format("Resource method %s#%s has an invalid @%s declaration: %s",
				method.getDeclaringClass().getName(), method.getName(), annotationName, failure.getMessage()));
	}

	@NonNull
	protected Set<@NonNull ResourceMethod> mostSpecificResourceMethods(@NonNull Request request,
																																		 @NonNull Set<@NonNull ResourceMethod> resourceMethods) {
		requireNonNull(request);
		requireNonNull(resourceMethods);

		// The same key governs compile-time/runtime ambiguity and route selection.
		Map<ResourceMethod, ResourcePathSpecificity> specificities = new HashMap<>();
		for (ResourceMethod resourceMethod : resourceMethods)
			specificities.put(resourceMethod, ResourcePathSpecificity.from(resourceMethod.getResourcePathDeclaration()));
		Comparator<ResourceMethod> specificityComparator = Comparator
				.comparing(resourceMethod -> requireNonNull(specificities.get(resourceMethod)));

		ResourceMethod mostSpecific = resourceMethods.stream()
				.min(specificityComparator)
				.orElse(null);

		if (mostSpecific == null)
			return Collections.emptySet();

		return resourceMethods.stream()
				.filter(resourceMethod -> specificityComparator.compare(resourceMethod, mostSpecific) == 0)
				.collect(Collectors.toSet());
	}

	private static void validateNoAmbiguousResourceMethods(@NonNull Set<@NonNull ResourceMethod> resourceMethods) {
		requireNonNull(resourceMethods);

		if (resourceMethods.size() < 2)
			return;

		Map<SpecificityKey, List<ResourceMethod>> groups = new HashMap<>();

		for (ResourceMethod resourceMethod : resourceMethods) {
			ResourcePathDeclaration declaration = resourceMethod.getResourcePathDeclaration();
			SpecificityKey key = new SpecificityKey(
					resourceMethod.getHttpMethod(),
					resourceMethod.isSseEventSource(),
					ResourcePathSpecificity.from(declaration));

			groups.computeIfAbsent(key, ignored -> new ArrayList<>()).add(resourceMethod);
		}

		List<String> ambiguousPairs = new ArrayList<>();

		for (List<ResourceMethod> group : groups.values()) {
			if (group.size() < 2)
				continue;

			for (int i = 0; i < group.size(); i++) {
				ResourceMethod first = group.get(i);
				for (int j = i + 1; j < group.size(); j++) {
					ResourceMethod second = group.get(j);
					if (resourcePathDeclarationsOverlap(first.getResourcePathDeclaration(),
							second.getResourcePathDeclaration())) {
						ambiguousPairs.add(format("%s vs %s",
								describeResourceMethod(first),
								describeResourceMethod(second)));
					}
				}
			}
		}

		if (!ambiguousPairs.isEmpty()) {
			throw new IllegalStateException(format(
					"Ambiguous resource method declarations detected. These routes are equally specific and overlap:\n%s",
					String.join("\n", ambiguousPairs)));
		}
	}

	private static @NonNull String describeResourceMethod(@NonNull ResourceMethod resourceMethod) {
		requireNonNull(resourceMethod);

		String serverType = resourceMethod.isSseEventSource() ? "SSE" : "HTTP";
		return format("%s %s %s -> %s",
				serverType,
				resourceMethod.getHttpMethod().name(),
				resourceMethod.getResourcePathDeclaration().getPath(),
				resourceMethod.getMethod().toString());
	}

	private static boolean resourcePathDeclarationsOverlap(@NonNull ResourcePathDeclaration first,
																												 @NonNull ResourcePathDeclaration second) {
		requireNonNull(first);
		requireNonNull(second);

		List<ResourcePathDeclaration.Component> firstComponents = first.getComponents();
		List<ResourcePathDeclaration.Component> secondComponents = second.getComponents();

		boolean firstHasVarargs = first.getVarargsComponent().isPresent();
		boolean secondHasVarargs = second.getVarargsComponent().isPresent();

		int firstPrefixLength = firstComponents.size() - (firstHasVarargs ? 1 : 0);
		int secondPrefixLength = secondComponents.size() - (secondHasVarargs ? 1 : 0);

		if (!firstHasVarargs && !secondHasVarargs) {
			if (firstComponents.size() != secondComponents.size())
				return false;

			for (int i = 0; i < firstComponents.size(); i++)
				if (!componentsCompatible(firstComponents.get(i), secondComponents.get(i)))
					return false;

			return true;
		}

		if (firstHasVarargs && !secondHasVarargs) {
			if (secondComponents.size() < firstPrefixLength)
				return false;

			for (int i = 0; i < firstPrefixLength; i++)
				if (!componentsCompatible(firstComponents.get(i), secondComponents.get(i)))
					return false;

			return true;
		}

		if (!firstHasVarargs) {
			if (firstComponents.size() < secondPrefixLength)
				return false;

			for (int i = 0; i < secondPrefixLength; i++)
				if (!componentsCompatible(firstComponents.get(i), secondComponents.get(i)))
					return false;

			return true;
		}

		int minPrefixLength = Math.min(firstPrefixLength, secondPrefixLength);

		for (int i = 0; i < minPrefixLength; i++)
			if (!componentsCompatible(firstComponents.get(i), secondComponents.get(i)))
				return false;

		return true;
	}

	private static boolean componentsCompatible(ResourcePathDeclaration.@NonNull Component first,
																							ResourcePathDeclaration.@NonNull Component second) {
		requireNonNull(first);
		requireNonNull(second);

		if (first.getType() == ResourcePathDeclaration.ComponentType.LITERAL
				&& second.getType() == ResourcePathDeclaration.ComponentType.LITERAL)
			return first.getValue().equals(second.getValue());

		return true;
	}

	private static final class RouteIndex {
		@NonNull
		private final Map<@NonNull RouteIndexKey, @NonNull RouteNode> roots;

		private RouteIndex(@NonNull Map<@NonNull RouteIndexKey, @NonNull RouteNode> roots) {
			requireNonNull(roots);
			this.roots = roots;
		}

		@NonNull
		private static RouteIndex fromResourceMethods(@NonNull Set<@NonNull ResourceMethod> resourceMethods) {
			requireNonNull(resourceMethods);

			Map<RouteIndexKey, RouteNode> roots = new HashMap<>();

			for (ResourceMethod resourceMethod : resourceMethods) {
				RouteIndexKey key = new RouteIndexKey(resourceMethod.getHttpMethod(), resourceMethod.isSseEventSource());
				RouteNode root = roots.computeIfAbsent(key, ignored -> new RouteNode());
				root.add(resourceMethod);
			}

			return new RouteIndex(Collections.unmodifiableMap(roots));
		}

		@NonNull
		private Set<@NonNull ResourceMethod> matchingResourceMethods(@NonNull HttpMethod httpMethod,
																																 @NonNull ServerType serverType,
																																 @NonNull ResourcePath resourcePath) {
			requireNonNull(httpMethod);
			requireNonNull(serverType);
			requireNonNull(resourcePath);

			if (isOptionsSplat(resourcePath))
				return Collections.emptySet();

			RouteNode root = this.roots.get(new RouteIndexKey(httpMethod, serverType == ServerType.SSE));

			if (root == null)
				return Collections.emptySet();

			Set<ResourceMethod> matches = new HashSet<>(4);
			List<RouteNode> activeNodes = List.of(root);
			root.addVarargsMatches(matches);

			for (String component : resourcePath.getComponents()) {
				List<RouteNode> nextNodes = new ArrayList<>(activeNodes.size() * 2);

				for (RouteNode activeNode : activeNodes) {
					RouteNode literalChild = activeNode.literalChildren.get(component);

					if (literalChild != null) {
						nextNodes.add(literalChild);
						literalChild.addVarargsMatches(matches);
					}

					RouteNode placeholderChild = activeNode.placeholderChild;

					if (placeholderChild != null) {
						nextNodes.add(placeholderChild);
						placeholderChild.addVarargsMatches(matches);
					}
				}

				if (nextNodes.isEmpty()) {
					removeFalsePositives(matches, resourcePath);
					return matches.isEmpty() ? Collections.emptySet() : matches;
				}

				activeNodes = nextNodes;
			}

			for (RouteNode activeNode : activeNodes)
				activeNode.addTerminalMatches(matches);

			removeFalsePositives(matches, resourcePath);
			return matches.isEmpty() ? Collections.emptySet() : matches;
		}

		@SuppressWarnings("ReferenceEquality")
		private @NonNull Boolean isOptionsSplat(@NonNull ResourcePath resourcePath) {
			requireNonNull(resourcePath);
			return resourcePath == ResourcePath.OPTIONS_SPLAT_RESOURCE_PATH;
		}

		private void removeFalsePositives(@NonNull Set<@NonNull ResourceMethod> matches,
																			@NonNull ResourcePath resourcePath) {
			requireNonNull(matches);
			requireNonNull(resourcePath);
			matches.removeIf(resourceMethod -> !resourcePath.matches(resourceMethod.getResourcePathDeclaration()));
		}
	}

	private static final class RouteNode {
		@NonNull
		private final Map<@NonNull String, @NonNull RouteNode> literalChildren;
		@Nullable
		private RouteNode placeholderChild;
		@NonNull
		private final List<@NonNull ResourceMethod> terminalResourceMethods;
		@NonNull
		private final List<@NonNull ResourceMethod> varargsResourceMethods;

		private RouteNode() {
			this.literalChildren = new HashMap<>();
			this.terminalResourceMethods = new ArrayList<>(1);
			this.varargsResourceMethods = new ArrayList<>(1);
		}

		private void add(@NonNull ResourceMethod resourceMethod) {
			requireNonNull(resourceMethod);

			List<ResourcePathDeclaration.Component> components = resourceMethod.getResourcePathDeclaration().getComponents();
			boolean varargs = resourceMethod.getResourcePathDeclaration().getVarargsComponent().isPresent();
			int fixedComponentCount = components.size() - (varargs ? 1 : 0);
			RouteNode node = this;

			for (int i = 0; i < fixedComponentCount; i++) {
				ResourcePathDeclaration.Component component = components.get(i);

				if (component.getType() == ResourcePathDeclaration.ComponentType.LITERAL) {
					node = node.literalChildren.computeIfAbsent(component.getValue(), ignored -> new RouteNode());
				} else {
					if (node.placeholderChild == null)
						node.placeholderChild = new RouteNode();

					node = node.placeholderChild;
				}
			}

			if (varargs) {
				node.varargsResourceMethods.add(resourceMethod);
			} else {
				node.terminalResourceMethods.add(resourceMethod);
			}
		}

		private void addTerminalMatches(@NonNull Set<@NonNull ResourceMethod> matches) {
			requireNonNull(matches);
			matches.addAll(this.terminalResourceMethods);
		}

		private void addVarargsMatches(@NonNull Set<@NonNull ResourceMethod> matches) {
			requireNonNull(matches);
			matches.addAll(this.varargsResourceMethods);
		}
	}

	private record RouteIndexKey(@NonNull HttpMethod httpMethod,
															 @NonNull Boolean sseEventSource) {
		private RouteIndexKey {
			requireNonNull(httpMethod);
			requireNonNull(sseEventSource);
		}
	}

	private record SpecificityKey(@NonNull HttpMethod httpMethod,
															 @NonNull Boolean sseEventSource,
			@NonNull ResourcePathSpecificity specificity) {
		private SpecificityKey {
			requireNonNull(httpMethod);
			requireNonNull(sseEventSource);
			requireNonNull(specificity);
		}
	}

	@NonNull
	protected Map<@NonNull HttpMethod, @NonNull Set<@NonNull Method>> createMethodsByHttpMethod(@NonNull Set<@NonNull Method> methods) {
		requireNonNull(methods);

		Map<HttpMethod, Set<Method>> methodsByMethod = new HashMap<>();

		for (Method method : methods) {
			for (Annotation annotation : method.getAnnotations()) {
				HttpMethod httpMethod = httpMethodForAnnotation(annotation);
				if (httpMethod == null)
					continue;
				validateHandlerModifiers(method);

				Set<Method> httpMethodMethods = methodsByMethod.computeIfAbsent(httpMethod, k -> new HashSet<>());
				httpMethodMethods.add(method);
			}
		}

		return methodsByMethod;
	}

	@NonNull
	private static Map<@NonNull Method, @NonNull Class<?>> discoverReceivers(@NonNull Set<@NonNull Class<?>> resourceClasses) {
		requireNonNull(resourceClasses);

		Map<Method, Class<?>> receivers = new HashMap<>();

		for (Class<?> resourceClass : resourceClasses) {
			// getMethods() omits non-public handlers, including inherited ones.
			for (Class<?> type = resourceClass; type != null && type != Object.class; type = type.getSuperclass())
				for (Method method : type.getDeclaredMethods())
					if (!Modifier.isPublic(method.getModifiers()) && hasRouteAnnotation(method)
							&& isDeclaredOrInheritedBy(method, resourceClass))
						validateHandlerModifiers(method);

			for (Method method : resourceClass.getMethods()) {
				if (!hasRouteAnnotation(method) || ResourceMethod.isTypeAdaptationBridge(method))
					continue;
				Class<?> previous = receivers.putIfAbsent(method, resourceClass);
				if (previous != null)
					throw new IllegalStateException(format("Ambiguous resource method %s inherited or declared by both registered classes %s and %s",
							method, previous.getName(), resourceClass.getName()));
			}
		}

		return receivers;
	}

	private static boolean isDeclaredOrInheritedBy(@NonNull Method method, @NonNull Class<?> resourceClass) {
		Class<?> declaringClass = method.getDeclaringClass();
		int modifiers = method.getModifiers();
		for (Class<?> type = resourceClass; type != declaringClass; type = type.getSuperclass()) {
			if (Modifier.isPrivate(modifiers) || (!Modifier.isProtected(modifiers)
					&& !sameInstance(type.getPackage(), declaringClass.getPackage())))
				return false;
			for (Method declared : type.getDeclaredMethods())
				if (declared.getName().equals(method.getName())
						&& Arrays.equals(declared.getParameterTypes(), method.getParameterTypes()))
					return false;
		}
		return true;
	}

	private static boolean hasRouteAnnotation(@NonNull Method method) {
		for (Annotation annotation : method.getAnnotations())
			if (httpMethodForAnnotation(annotation) != null)
				return true;
		return false;
	}

	private static @Nullable HttpMethod httpMethodForAnnotation(@NonNull Annotation annotation) {
		if (annotation instanceof GET || annotation instanceof GETs
				|| annotation instanceof SseEventSource || annotation instanceof SseEventSources)
			return HttpMethod.GET;
		if (annotation instanceof POST || annotation instanceof POSTs) return HttpMethod.POST;
		if (annotation instanceof PUT || annotation instanceof PUTs) return HttpMethod.PUT;
		if (annotation instanceof PATCH || annotation instanceof PATCHes) return HttpMethod.PATCH;
		if (annotation instanceof DELETE || annotation instanceof DELETEs) return HttpMethod.DELETE;
		if (annotation instanceof OPTIONS || annotation instanceof OPTIONSes) return HttpMethod.OPTIONS;
		if (annotation instanceof HEAD || annotation instanceof HEADs) return HttpMethod.HEAD;
		return null;
	}

	private static void validateHandlerModifiers(@NonNull Method method) {
		if (!Modifier.isPublic(method.getModifiers()) || Modifier.isStatic(method.getModifiers()))
			throw new IllegalArgumentException(format("Annotated Resource Method must be a public instance method: %s", method));
	}

	@NonNull
	@Override
	public Set<@NonNull ResourceMethod> getResourceMethods() {
		return resolvedForPublicUse().resourceMethods;
	}

	@NonNull
	public Set<@NonNull Method> getMethods() {
		return resolvedForPublicUse().methods;
	}

	@NonNull
	public Map<@NonNull Method, @NonNull Set<@NonNull HttpMethodResourcePathDeclaration>> getHttpMethodResourcePathDeclarationsByMethod() {
		return resolvedForPublicUse()
				.httpMethodResourcePathDeclarationsByMethod;
	}

	@NonNull
	protected Map<@NonNull HttpMethod, @NonNull Set<@NonNull Method>> getMethodsByHttpMethod() {
		return resolvedForPublicUse().methodsByHttpMethod;
	}

	@ThreadSafe
	protected static class HttpMethodResourcePathDeclaration {
		@NonNull
		private final HttpMethod httpMethod;
		@NonNull
		private final ResourcePathDeclaration resourcePathDeclaration;
		@NonNull
		private final Boolean sseEventSource;

		public HttpMethodResourcePathDeclaration(@NonNull HttpMethod httpMethod,
																						 @NonNull ResourcePathDeclaration resourcePathDeclaration) {
			this(httpMethod, resourcePathDeclaration, false);
		}

		public HttpMethodResourcePathDeclaration(@NonNull HttpMethod httpMethod,
																						 @NonNull ResourcePathDeclaration resourcePathDeclaration,
																						 @NonNull Boolean sseEventSource) {
			requireNonNull(httpMethod);
			requireNonNull(resourcePathDeclaration);
			requireNonNull(sseEventSource);

			this.httpMethod = httpMethod;
			this.resourcePathDeclaration = resourcePathDeclaration;
			this.sseEventSource = sseEventSource;
		}

		@Override
		public @NonNull String toString() {
			return format("%s{httpMethod=%s, resourcePathDeclaration=%s, sseEventSource=%s}", getClass().getSimpleName(),
					getHttpMethod(), getResourcePathDeclaration(), isSseEventSource());
		}

		@Override
		public boolean equals(@Nullable Object object) {
			if (this == object)
				return true;

			if (!(object instanceof HttpMethodResourcePathDeclaration httpMethodResourcePathDeclaration))
				return false;

			return Objects.equals(getHttpMethod(), httpMethodResourcePathDeclaration.getHttpMethod())
					&& Objects.equals(getResourcePathDeclaration(), httpMethodResourcePathDeclaration.getResourcePathDeclaration())
					&& Objects.equals(isSseEventSource(), httpMethodResourcePathDeclaration.isSseEventSource());
		}

		@Override
		public int hashCode() {
			return Objects.hash(getHttpMethod(), getResourcePathDeclaration(), isSseEventSource());
		}

		@NonNull
		public HttpMethod getHttpMethod() {
			return this.httpMethod;
		}

		@NonNull
		public ResourcePathDeclaration getResourcePathDeclaration() {
			return this.resourcePathDeclaration;
		}

		@NonNull
		public Boolean isSseEventSource() {
			return this.sseEventSource;
		}
	}
}
