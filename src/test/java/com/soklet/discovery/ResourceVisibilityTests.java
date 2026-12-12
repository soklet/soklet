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

package com.soklet.discovery;

import com.soklet.HttpMethod;
import com.soklet.InstanceProvider;
import com.soklet.Request;
import com.soklet.ResourceMethodResolver;
import com.soklet.SimulatorConfig;
import com.soklet.SokletSimulator;
import com.soklet.annotation.GET;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ResourceVisibilityTests {
	static final class Resource {
		@GET("/visibility")
		public String greeting() { return "hello"; }
	}

	@Test
	void explicitResolversCanInvokePublicMethodsOnAnApplicationProvidedHiddenReceiver() throws Exception {
		Method method = Resource.class.getMethod("greeting");
		InstanceProvider provider = new InstanceProvider() {
			@Override public <T> T provide(Class<T> type) { return type.cast(new Resource()); }
		};
		for (var resolver : List.of(ResourceMethodResolver.fromClasses(Set.of(Resource.class)),
				ResourceMethodResolver.fromMethods(Set.of(method)))) {
			SokletSimulator.run(SimulatorConfig.builder().httpServer().resourceMethodResolver(resolver)
					.instanceProvider(provider).build(), simulator -> assertEquals(200, simulator.performHttpRequest(
							Request.withPath(HttpMethod.GET, "/visibility").build()).getMarshaledResponse().getStatusCode()));
		}
	}
}
