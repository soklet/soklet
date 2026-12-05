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

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import javax.annotation.concurrent.ThreadSafe;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static java.util.Objects.requireNonNull;

/**
 * Immutable concrete-resource catalog descriptor.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
record McpNormalizedResourceDescriptor(@NonNull String uri,
		@NonNull String name, @NonNull McpJsonObject descriptorFields,
		@NonNull McpJsonObject metadata,
		@NonNull McpResourceCachePolicy readCachePolicy) {
	@NonNull
	private static final Set<@NonNull String> RESERVED_DESCRIPTOR_FIELDS = Set.of(
			"uri", "name", "_meta");

	McpNormalizedResourceDescriptor {
		uri = McpLevelOneUriTemplate.requireValidAbsoluteUri(uri,
				"Resource URI");
		name = McpProtocolSupport.requireNonBlank(name, "Resource name");
		descriptorFields = McpProtocolSupport.requireExtensionFields(
				descriptorFields, RESERVED_DESCRIPTOR_FIELDS);
		metadata = McpProtocolSupport.requireApplicationMetadataFields(
				metadata, Set.of());
		requireNonNull(readCachePolicy);
	}

	@NonNull
	static McpNormalizedResourceDescriptor minimal(@NonNull String uri) {
		return new McpNormalizedResourceDescriptor(uri, uri,
				McpJsonObject.empty(), McpJsonObject.empty(),
				McpResourceCachePolicy.privateNoCache());
	}

	@NonNull
	McpJsonObject toJsonObject() {
		Map<String, McpJsonValue> values = new LinkedHashMap<>();
		values.put("uri", new McpJsonString(uri));
		values.put("name", new McpJsonString(name));
		values.putAll(descriptorFields.members());
		if (!metadata.members().isEmpty())
			values.put("_meta", metadata);
		return new McpJsonObject(values);
	}
}

/**
 * Immutable resource-template catalog descriptor and its parsed URI route.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
record McpNormalizedResourceTemplateDescriptor(@NonNull String uriTemplate,
		@NonNull String name, @NonNull McpJsonObject descriptorFields,
		@NonNull McpJsonObject metadata,
		@NonNull McpResourceCachePolicy readCachePolicy,
		@NonNull McpLevelOneUriTemplate parsedTemplate) {
	@NonNull
	private static final Set<@NonNull String> RESERVED_DESCRIPTOR_FIELDS = Set.of(
			"uriTemplate", "name", "_meta");

	McpNormalizedResourceTemplateDescriptor(@NonNull String uriTemplate,
			@NonNull String name, @NonNull McpJsonObject descriptorFields,
			@NonNull McpJsonObject metadata,
			@NonNull McpResourceCachePolicy readCachePolicy) {
		this(uriTemplate, name, descriptorFields, metadata, readCachePolicy,
				McpLevelOneUriTemplate.parse(uriTemplate));
	}

	McpNormalizedResourceTemplateDescriptor {
		uriTemplate = McpProtocolSupport.requireNonBlank(uriTemplate,
				"Resource URI template");
		name = McpProtocolSupport.requireNonBlank(name, "Resource template name");
		descriptorFields = McpProtocolSupport.requireExtensionFields(
				descriptorFields, RESERVED_DESCRIPTOR_FIELDS);
		metadata = McpProtocolSupport.requireApplicationMetadataFields(
				metadata, Set.of());
		requireNonNull(readCachePolicy);
		requireNonNull(parsedTemplate);
		if (!uriTemplate.equals(parsedTemplate.template()))
			throw new IllegalArgumentException(
					"Parsed resource URI template does not match its descriptor.");
	}

	@NonNull
	static McpNormalizedResourceTemplateDescriptor minimal(
			@NonNull String uriTemplate) {
		return new McpNormalizedResourceTemplateDescriptor(uriTemplate, uriTemplate,
				McpJsonObject.empty(), McpJsonObject.empty(),
				McpResourceCachePolicy.privateNoCache());
	}

	@NonNull
	McpJsonObject toJsonObject() {
		Map<String, McpJsonValue> values = new LinkedHashMap<>();
		values.put("uriTemplate", new McpJsonString(uriTemplate));
		values.put("name", new McpJsonString(name));
		values.putAll(descriptorFields.members());
		if (!metadata.members().isEmpty())
			values.put("_meta", metadata);
		return new McpJsonObject(values);
	}
}

/**
 * Fixed cache ownership for a resource catalog or read registration.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
record McpResourceCachePolicy(long timeToLiveMilliseconds,
		@NonNull McpCacheScope scope) {
	McpResourceCachePolicy {
		if (timeToLiveMilliseconds < 0L)
			throw new IllegalArgumentException("Resource cache TTL must be >= 0.");
		requireNonNull(scope);
	}

	@NonNull
	static McpResourceCachePolicy privateNoCache() {
		return new McpResourceCachePolicy(0L, McpCacheScope.PRIVATE);
	}
}

/**
 * Parsed resource URI template supporting simple, trailing reserved and trailing query expansion. Matching and overlap detection are
 * deliberately implemented without regular expressions so application values
 * never become regex source.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
final class McpLevelOneUriTemplate {
	static final int MAXIMUM_RESOURCE_URI_UTF_8_BYTES = 1_048_576;
	static final int MAXIMUM_TEMPLATE_ROUTED_RESOURCE_URI_UTF_8_BYTES = 65_535;
	static final int MAXIMUM_TEMPLATE_COUNT_PER_ENDPOINT = 256;
	static final int MAXIMUM_TEMPLATE_UTF_8_BYTES = 8_192;
	static final int MAXIMUM_VARIABLE_COUNT = 32;
	static final int MAXIMUM_VARIABLE_NAME_UTF_8_BYTES = 128;
	static final long MAXIMUM_TEMPLATE_MATCH_DYNAMIC_PROGRAMMING_CELLS = 8_388_608L;
	static final int MAXIMUM_OVERLAP_COMPARISON_STATES = 65_536;
	static final int MAXIMUM_ENDPOINT_OVERLAP_COMPARISON_STATES = 1_048_576;

	private sealed interface Part permits LiteralPart, VariablePart, QueryPart {
	}

	private record LiteralPart(@NonNull String value) implements Part {
		private LiteralPart {
			requireNonNull(value);
		}
	}

	private record VariablePart(@NonNull String name, boolean reserved) implements Part {}

	private record QueryPart(@NonNull List<@NonNull String> names) implements Part {
		private QueryPart {
			names = List.copyOf(names);
			if (names.stream().map(McpLevelOneUriTemplate::normalizePercentTripletCase)
					.distinct().count() != names.size())
				throw new IllegalArgumentException("Duplicate URI-template query variable.");
		}

		// All scalar fields are optional and RFC 6570 emits them in declaration order.
		private boolean capture(@NonNull String uri, int start, int @NonNull [] tokens,
				@NonNull Map<@NonNull String, @NonNull String> captures) {
			if (start == uri.length())
				return true;
			int field = start + 1;
			for (String name : names) {
				String wireName = normalizePercentTripletCase(name);
				int equals = field + wireName.length();
				if (equals >= uri.length() || uri.charAt(equals) != '='
						|| !uri.startsWith(wireName, field))
					continue;
				int end = equals + 1;
				while (end < uri.length() && tokens[end] > 0)
					end += tokens[end];
				captures.put(name, strictPercentDecode(uri.substring(equals + 1, end)));
				if (end == uri.length())
					return true;
				if (uri.charAt(end) != '&')
					return false;
				field = end + 1;
			}
			return false;
		}
	}

	// Only the prefix through the authority affects where a reserved expansion may start.
	private enum UriPrefix {
		SCHEME, AFTER_COLON, FIRST_SLASH, EMPTY_AUTHORITY, AUTHORITY, PATH;

		@Nullable
		UriPrefix consume(char token, boolean reservedExpansion) {
			return switch (this) {
				case SCHEME -> token == ':' ? AFTER_COLON : SCHEME;
				case AFTER_COLON -> switch (token) {
					case '/' -> FIRST_SLASH;
					case '#' -> null; // An absolute URI needs a scheme-specific part.
					default -> PATH;
				};
				case FIRST_SLASH -> {
					if (token != '/')
						yield PATH;
					// A terminal reserved expansion cannot supply either slash of "//".
					yield reservedExpansion ? null : EMPTY_AUTHORITY;
				}
				case EMPTY_AUTHORITY, AUTHORITY -> switch (token) {
					case '/', '?', '#' -> PATH;
					default -> reservedExpansion ? null : AUTHORITY;
				};
				case PATH -> PATH;
			};
		}

		boolean canEnd() {
			return this == FIRST_SLASH || this == AUTHORITY || this == PATH;
		}
	}

	private record MatchState(int leftIndex, int rightIndex, @NonNull UriPrefix prefix) {
	}

	static final class OverlapComparisonBudget {
		private int remainingStates;
		private boolean exhausted;

		private OverlapComparisonBudget(int maximumStates) {
			this.remainingStates = maximumStates;
		}

		private boolean chargeState() {
			if (remainingStates == 0) {
				exhausted = true;
				return false;
			}
			--remainingStates;
			return true;
		}

		private void markExhausted() {
			exhausted = true;
		}

		boolean exhausted() {
			return exhausted;
		}
	}

	@ThreadSafe
	static final class NormalizedResourceUri {
		@NonNull
		private final String captureText;
		@NonNull
		private final String value;
		private final boolean serverAuthority;
		private final int pathStart;

		private NormalizedResourceUri(@NonNull String captureText, @NonNull String value, boolean serverAuthority, int pathStart) {
			this.captureText = requireNonNull(captureText);
			this.value = requireNonNull(value);
			this.serverAuthority = serverAuthority;
			this.pathStart = pathStart;
		}
	}

	@ThreadSafe
	static final class PreparedResourceUri {
		@NonNull
		private final NormalizedResourceUri normalized;
		private final int @NonNull [] tokenLengths;

		private PreparedResourceUri(@NonNull NormalizedResourceUri normalized) {
			this.normalized = requireNonNull(normalized);
			this.tokenLengths = levelOneExpansionTokenLengths(normalized.value);
		}
	}

	// A finite graph for bounded pairwise overlap checks. A literal consumes one wire
	// token, a wildcard can consume matching tokens repeatedly, and a branch is empty.
	private enum AtomKind { LITERAL, SIMPLE, RESERVED, BRANCH }

	private record OverlapAtom(@NonNull AtomKind kind, @NonNull String value,
			int next, int alternate, boolean simpleConsumable, boolean reservedConsumable) {
		boolean wildcard() {
			return kind == AtomKind.SIMPLE || kind == AtomKind.RESERVED;
		}

		boolean canConsume(@NonNull OverlapAtom literal) {
			return kind == AtomKind.RESERVED ? literal.reservedConsumable : literal.simpleConsumable;
		}
	}

	@NonNull
	private final String template;
	@NonNull
	private final List<@NonNull Part> parts;
	@NonNull
	private final List<@NonNull OverlapAtom> overlapAtoms;
	private final boolean hasReservedExpansion;
	@NonNull
	private final String leadingLiteral;
	@NonNull
	private final String trailingLiteral;
	private final int minimumWireLength;
	@Nullable
	private final McpLevelOneUriTemplate registryAuthorityVariant;

	private McpLevelOneUriTemplate(@NonNull String template,
			@NonNull List<@NonNull Part> parts,
			@Nullable McpLevelOneUriTemplate registryAuthorityVariant) {
		this.template = requireNonNull(template);
		this.registryAuthorityVariant = registryAuthorityVariant;
		this.parts = List.copyOf(requireNonNull(parts));
		this.overlapAtoms = overlapAtoms(parts);
		this.hasReservedExpansion = parts.getLast() instanceof VariablePart variable && variable.reserved();
		this.leadingLiteral = parts.get(0) instanceof LiteralPart literal
				? literal.value() : "";
		this.trailingLiteral = parts.get(parts.size() - 1)
				instanceof LiteralPart literal ? literal.value() : "";
		this.minimumWireLength = parts.stream()
				.filter(LiteralPart.class::isInstance)
				.map(LiteralPart.class::cast)
				.mapToInt(literal -> literal.value().length())
				.sum();
	}

	@NonNull
	static McpLevelOneUriTemplate parse(@NonNull String template) {
		template = McpProtocolSupport.requireNonBlank(template,
				"Resource URI template");
		requireMaximumUtf8Bytes(template, MAXIMUM_TEMPLATE_UTF_8_BYTES,
				"Resource URI template");
		List<Part> parts = new ArrayList<>();
		Set<String> variableNames = new LinkedHashSet<>();
		StringBuilder expanded = new StringBuilder(template.length());
		BitSet variablePositions = new BitSet();
		int literalStart = 0;
		boolean previousWasVariable = false;

		for (int index = 0; index < template.length();) {
			char character = template.charAt(index);
			if (character == '}')
				throw invalidTemplate();
			if (character != '{') {
				++index;
				continue;
			}

			if (index > literalStart) {
				String literal = normalizeLiteral(
						template.substring(literalStart, index));
				parts.add(new LiteralPart(literal));
				expanded.append(literal);
				previousWasVariable = false;
			}
			int closing = template.indexOf('}', index + 1);
			if (closing < 0 || (template.indexOf('{', index + 1) >= 0
					&& template.indexOf('{', index + 1) < closing))
				throw invalidTemplate();
			String expression = template.substring(index + 1, closing);
			boolean query = expression.startsWith("?");
			boolean reserved = expression.startsWith("+");
			if ((query || reserved) && closing != template.length() - 1)
				throw new IllegalArgumentException("Query and reserved expansions must be terminal.");
			if (previousWasVariable && !query)
				throw new IllegalArgumentException("Adjacent resource URI-template variables are ambiguous.");
			if (query) {
				if (expanded.indexOf("?") >= 0 || expanded.indexOf("#") >= 0)
					throw new IllegalArgumentException("Query expansion must introduce the URI query.");
				List<String> names = List.of(expression.substring(1).split(",", -1));
				for (String name : names)
					addVariable(variableNames, name);
				parts.add(new QueryPart(names));
				expanded.append('?').append(String.join("=x&", names)).append("=x");
			} else {
				String name = reserved ? expression.substring(1) : expression;
				addVariable(variableNames, name);
				parts.add(new VariablePart(name, reserved));
				variablePositions.set(expanded.length());
				expanded.append('x');
			}
			previousWasVariable = true;
			index = closing + 1;
			literalStart = index;
		}

		if (literalStart < template.length()) {
			String literal = normalizeLiteral(template.substring(literalStart));
			parts.add(new LiteralPart(literal));
			expanded.append(literal);
		}
		if (variableNames.isEmpty())
			throw new IllegalArgumentException(
					"A resource URI template must contain at least one variable.");
		requireMaximumUtf8Bytes(expanded.toString(),
				MAXIMUM_TEMPLATE_UTF_8_BYTES,
				"Expanded resource URI template");
		// A digit is valid in IPv6 hextets, embedded IPv4 octets, and ports.
		// Use it there so URI can recognize the host before case folding.
		String expandedUri = requireValidAbsoluteUri(
				withNumericAuthorityPlaceholders(expanded.toString(), variablePositions),
				"Expanded resource URI template");
		if (parts.get(parts.size() - 1) instanceof VariablePart variable && variable.reserved()) {
			URI uri = URI.create(expandedUri);
			// Java calls rootless paths opaque and includes their query in the scheme-specific part.
			if (expandedUri.indexOf('?') >= 0 || uri.getRawFragment() != null
					|| (!uri.isOpaque() && uri.getRawPath().isEmpty()))
				throw new IllegalArgumentException("Reserved expansion must start in the URI path.");
		}
		List<Part> serverParts = syntaxNormalizedParts(parts,
				normalizeRfc3986SyntaxCase(expandedUri));
		List<Part> registryParts = syntaxNormalizedParts(parts,
				normalizeRfc3986SyntaxCase(expandedUri, false));
		McpLevelOneUriTemplate registryVariant = serverParts.equals(registryParts)
				? null : new McpLevelOneUriTemplate(template, registryParts, null);
		return new McpLevelOneUriTemplate(template, serverParts, registryVariant);
	}

	private static void addVariable(@NonNull Set<@NonNull String> names, @NonNull String name) {
		requireMaximumUtf8Bytes(name, MAXIMUM_VARIABLE_NAME_UTF_8_BYTES, "Resource URI-template variable name");
		if (!validVariableName(name))
			throw new IllegalArgumentException("Unsupported RFC 6570 variable expression.");
		if (!names.add(name))
			throw new IllegalArgumentException("Duplicate resource URI-template variable '" + name + "'.");
		if (names.size() > MAXIMUM_VARIABLE_COUNT)
			throw new IllegalArgumentException("A resource URI template may contain at most "
					+ MAXIMUM_VARIABLE_COUNT + " variables.");
	}

	@NonNull
	private static List<@NonNull Part> syntaxNormalizedParts(
			@NonNull List<@NonNull Part> parts, @NonNull String expanded) {
		List<Part> normalized = new ArrayList<>(parts.size());
		int expandedIndex = 0;
		for (Part part : parts) {
			if (part instanceof LiteralPart literal) {
				int literalEnd = expandedIndex + literal.value().length();
				normalized.add(new LiteralPart(expanded.substring(expandedIndex, literalEnd)));
				expandedIndex = literalEnd;
			} else {
				normalized.add(part);
				++expandedIndex;
			}
		}
		return normalized;
	}

	@NonNull
	private static String withNumericAuthorityPlaceholders(@NonNull String expanded,
			@NonNull BitSet variablePositions) {
		int schemeEnd = expanded.indexOf(':');
		if (schemeEnd < 0 || !expanded.startsWith("//", schemeEnd + 1))
			return expanded;
		int authorityStart = schemeEnd + 3;
		int authorityEnd = authorityStart;
		while (authorityEnd < expanded.length()
				&& "/?#".indexOf(expanded.charAt(authorityEnd)) < 0)
			++authorityEnd;
		int hostStart = Math.max(authorityStart,
				expanded.lastIndexOf('@', authorityEnd - 1) + 1);
		int numericStart;
		if (hostStart < authorityEnd && expanded.charAt(hostStart) == '[') {
			numericStart = hostStart + 1;
		} else {
			int portColon = expanded.lastIndexOf(':', authorityEnd - 1);
			if (portColon < hostStart)
				return expanded;
			numericStart = portColon + 1;
		}
		StringBuilder numeric = null;
		for (int index = variablePositions.nextSetBit(numericStart);
				index >= 0 && index < authorityEnd;
				index = variablePositions.nextSetBit(index + 1)) {
			if (numeric == null)
				numeric = new StringBuilder(expanded);
			numeric.setCharAt(index, '0');
		}
		return numeric == null ? expanded : numeric.toString();
	}

	static void requireResourceTemplateCount(int count) {
		if (count > MAXIMUM_TEMPLATE_COUNT_PER_ENDPOINT)
			throw new IllegalArgumentException(
					"An MCP endpoint may contain at most "
							+ MAXIMUM_TEMPLATE_COUNT_PER_ENDPOINT
							+ " resource URI templates.");
	}

	@NonNull
	String template() {
		return template;
	}

	@NonNull
	Set<@NonNull String> variableNames() {
		Set<String> names = new LinkedHashSet<>();
		for (Part part : parts) {
			if (part instanceof VariablePart variable)
				names.add(variable.name());
			else if (part instanceof QueryPart query)
				names.addAll(query.names());
		}
		return Collections.unmodifiableSet(names);
	}

	@NonNull
	List<@NonNull String> queryVariableNames() {
		return parts.get(parts.size() - 1) instanceof QueryPart query ? query.names() : List.of();
	}

	@NonNull
	Optional<@NonNull Map<@NonNull String, @NonNull String>> match(
			@NonNull String uri) {
		NormalizedResourceUri normalized = normalizeResourceUriForTemplateMatching(uri);
		if (!couldMatch(normalized))
			return Optional.empty();
		requireTemplateMatchDynamicProgrammingCellBudget(
				dynamicProgrammingCellCount(normalized));
		return match(new PreparedResourceUri(normalized));
	}

	boolean couldMatch(@NonNull NormalizedResourceUri normalized) {
		requireNonNull(normalized);
		if (!normalized.serverAuthority && registryAuthorityVariant != null)
			return registryAuthorityVariant.couldMatch(normalized);
		String uri = normalized.value;
		return uri.length() >= minimumWireLength
				&& (leadingLiteral.isEmpty() || uri.startsWith(leadingLiteral))
				&& (trailingLiteral.isEmpty() || uri.endsWith(trailingLiteral));
	}

	long dynamicProgrammingCellCount(@NonNull NormalizedResourceUri normalized) {
		requireNonNull(normalized);
		return ((long) parts.size() + 1L) * ((long) normalized.value.length() + 1L);
	}

	@NonNull
	Optional<@NonNull Map<@NonNull String, @NonNull String>> match(
			@NonNull PreparedResourceUri prepared) {
		requireNonNull(prepared);
		if (!prepared.normalized.serverAuthority && registryAuthorityVariant != null)
			return registryAuthorityVariant.match(prepared);
		String uri = prepared.normalized.value;
		if (!couldMatch(prepared.normalized))
			return Optional.empty();
		int[] tokenLengths = prepared.tokenLengths;
		Map<String, String> queryVariables = Map.of();
		int queryStart = uri.length();
		if (parts.get(parts.size() - 1) instanceof QueryPart query) {
			queryVariables = new LinkedHashMap<>();
			int delimiter = uri.indexOf('?');
			if (delimiter >= 0)
				queryStart = delimiter;
			if (!query.capture(uri, queryStart, tokenLengths, queryVariables))
				return Optional.empty();
		}
		BitSet[] canMatchFrom = matchReachability(prepared, queryStart);
		if (!canMatchFrom[0].get(0))
			return Optional.empty();

		Map<String, String> captured = new LinkedHashMap<>();
		int uriIndex = 0;
		for (int partIndex = 0; partIndex < parts.size(); ++partIndex) {
			Part part = parts.get(partIndex);
			if (part instanceof LiteralPart literal) {
				if (!uri.startsWith(literal.value(), uriIndex))
					throw new IllegalStateException(
							"A resource-template match path is incomplete.");
				uriIndex += literal.value().length();
				continue;
			}

			if (part instanceof QueryPart) {
				captured.putAll(queryVariables);
				uriIndex = uri.length();
				continue;
			}
			VariablePart variable = (VariablePart) part;
			BitSet nextPart = canMatchFrom[partIndex + 1];
			int selectedEnd = nextPart.get(uriIndex) ? uriIndex : -1;
			int candidateEnd = uriIndex;
			while (candidateEnd < uri.length()) {
				int length = variableTokenLength(variable, uri, tokenLengths, candidateEnd);
				if (length == 0)
					break;
				candidateEnd += length;
				if (nextPart.get(candidateEnd))
					selectedEnd = candidateEnd;
			}
			if (selectedEnd < 0)
				throw new IllegalStateException(
						"A resource-template match path is incomplete.");
			captured.put(variable.name(), strictPercentDecode(
					prepared.normalized.captureText.substring(uriIndex, selectedEnd)));
			uriIndex = selectedEnd;
		}
		if (uriIndex != uri.length())
			throw new IllegalStateException(
					"A resource-template match path is incomplete.");
		return Optional.of(Collections.unmodifiableMap(captured));
	}

	@NonNull
	static NormalizedResourceUri normalizeResourceUriForTemplateMatching(
			@NonNull String uri) {
		uri = requireValidAbsoluteUri(uri, "Resource URI");
		requireMaximumUtf8Bytes(uri,
				MAXIMUM_TEMPLATE_ROUTED_RESOURCE_URI_UTF_8_BYTES,
				"Template-routed resource URI");
		String percentNormalized = normalizePercentTripletCase(uri);
		URI parsed = URI.create(percentNormalized);
		String host = parsed.getHost();
		String normalized = normalizeRfc3986SyntaxCase(percentNormalized, parsed, true);
		// IPv6 hextets match case-insensitively while captures retain their original hex digits.
		String captureText = host != null && host.startsWith("[")
				? normalizeRfc3986SyntaxCase(percentNormalized, parsed, false)
				: normalized;
		int pathStart = parsed.getScheme().length() + 1;
		if (normalized.startsWith("//", pathStart)) {
			// URI reports a null raw authority for the empty authority in file:///path.
			String authority = parsed.getRawAuthority();
			pathStart += 2 + (authority == null ? 0 : authority.length());
		}
		return new NormalizedResourceUri(captureText, normalized, host != null, pathStart);
	}

	@NonNull
	static PreparedResourceUri prepareResourceUriForTemplateMatching(
			@NonNull NormalizedResourceUri normalized) {
		return new PreparedResourceUri(requireNonNull(normalized));
	}

	static void requireTemplateMatchDynamicProgrammingCellBudget(long cells) {
		if (cells > MAXIMUM_TEMPLATE_MATCH_DYNAMIC_PROGRAMMING_CELLS)
			throw new IllegalArgumentException(
					"Resource URI-template routing may evaluate at most "
							+ MAXIMUM_TEMPLATE_MATCH_DYNAMIC_PROGRAMMING_CELLS
							+ " dynamic-programming cells per request.");
	}

	boolean potentiallyOverlaps(@NonNull McpLevelOneUriTemplate other) {
		return potentiallyOverlaps(other, new OverlapComparisonBudget(
				MAXIMUM_OVERLAP_COMPARISON_STATES));
	}

	boolean potentiallyOverlaps(@NonNull McpLevelOneUriTemplate other,
			@NonNull OverlapComparisonBudget endpointBudget) {
		requireNonNull(other);
		requireNonNull(endpointBudget);
		if (potentiallyOverlapsParts(other, endpointBudget))
			return true;
		if (registryAuthorityVariant == null && other.registryAuthorityVariant == null)
			return false;
		McpLevelOneUriTemplate leftRegistry = registryAuthorityVariant == null ? this : registryAuthorityVariant;
		McpLevelOneUriTemplate rightRegistry = other.registryAuthorityVariant == null ? other : other.registryAuthorityVariant;
		return leftRegistry.potentiallyOverlapsParts(rightRegistry, endpointBudget);
	}

	private boolean potentiallyOverlapsParts(@NonNull McpLevelOneUriTemplate other,
			@NonNull OverlapComparisonBudget endpointBudget) {
		if (!endpointBudget.chargeState())
			return true;
		ArrayDeque<MatchState> pending = new ArrayDeque<>();
		Set<MatchState> discovered = new LinkedHashSet<>();
		UriPrefix initialPrefix = hasReservedExpansion || other.hasReservedExpansion ? UriPrefix.SCHEME : UriPrefix.PATH;
		MatchState initial = new MatchState(overlapAtoms.size() - 1, other.overlapAtoms.size() - 1, initialPrefix);
		discovered.add(initial);
		pending.add(initial);

		while (!pending.isEmpty()) {
			MatchState state = pending.removeFirst();
			int left = state.leftIndex();
			int right = state.rightIndex();
			UriPrefix prefix = state.prefix();
			if (left < 0) {
				if (prefix.canEnd() && acceptsEmpty(other.overlapAtoms, right))
					return true;
				continue;
			}
			if (right < 0) {
				if (prefix.canEnd() && acceptsEmpty(overlapAtoms, left))
					return true;
				continue;
			}

			OverlapAtom a = overlapAtoms.get(left);
			OverlapAtom b = other.overlapAtoms.get(right);
			if (a.kind() == AtomKind.BRANCH) {
				if (!enqueueOverlapState(pending, discovered, endpointBudget, new MatchState(a.next(), right, prefix))
						|| !enqueueOverlapState(pending, discovered, endpointBudget, new MatchState(a.alternate(), right, prefix)))
					return true;
				continue;
			}
			if (b.kind() == AtomKind.BRANCH) {
				if (!enqueueOverlapState(pending, discovered, endpointBudget, new MatchState(left, b.next(), prefix))
						|| !enqueueOverlapState(pending, discovered, endpointBudget, new MatchState(left, b.alternate(), prefix)))
					return true;
				continue;
			}
			if (a.wildcard() && !enqueueOverlapState(pending, discovered, endpointBudget, new MatchState(a.next(), right, prefix)))
				return true;
			if (b.wildcard() && !enqueueOverlapState(pending, discovered, endpointBudget, new MatchState(left, b.next(), prefix)))
				return true;

			char token;
			if (a.wildcard() && b.wildcard()) {
				// Reserved expansions are terminal. Both can finish with a common path
				// suffix, including "/" when the prefix ends at an authority.
				if (a.kind() == AtomKind.RESERVED && b.kind() == AtomKind.RESERVED)
					return true;
				// All tokens a simple wildcard can emit have the same effect on URI structure.
				token = 'x';
			} else if (a.wildcard()) {
				if (!a.canConsume(b)) continue;
				token = b.value().charAt(0);
			} else if (b.wildcard()) {
				if (!b.canConsume(a)) continue;
				token = a.value().charAt(0);
			} else {
				if (!a.value().equals(b.value())) continue;
				token = a.value().charAt(0);
			}
			UriPrefix nextPrefix = prefix.consume(token, a.kind() == AtomKind.RESERVED || b.kind() == AtomKind.RESERVED);
			if (nextPrefix == null || (a.wildcard() && b.wildcard() && nextPrefix == prefix))
				continue;
			MatchState next = new MatchState(a.wildcard() ? left : a.next(), b.wildcard() ? right : b.next(), nextPrefix);
			if (!enqueueOverlapState(pending, discovered, endpointBudget, next))
				return true;
		}

		return false;
	}

	private static boolean enqueueOverlapState(
			@NonNull ArrayDeque<@NonNull MatchState> pending,
			@NonNull Set<@NonNull MatchState> discovered,
			@NonNull OverlapComparisonBudget endpointBudget,
			@NonNull MatchState state) {
		if (discovered.contains(state))
			return true;
		if (discovered.size() >= MAXIMUM_OVERLAP_COMPARISON_STATES) {
			endpointBudget.markExhausted();
			return false;
		}
		if (!endpointBudget.chargeState())
			return false;
		discovered.add(state);
		pending.add(state);
		return true;
	}

	@NonNull
	static OverlapComparisonBudget endpointOverlapComparisonBudget() {
		return new OverlapComparisonBudget(
				MAXIMUM_ENDPOINT_OVERLAP_COMPARISON_STATES);
	}

	@NonNull
	static String requireValidAbsoluteUri(@NonNull String uri,
			@NonNull String description) {
		requireNonNull(uri);
		requireNonNull(description);
		if (uri.isBlank())
			throw new IllegalArgumentException(description + " must not be blank.");
		requireMaximumUtf8Bytes(uri, MAXIMUM_RESOURCE_URI_UTF_8_BYTES,
				description);
		requireAsciiUriWireSyntax(uri, description);
		URI parsed;
		try {
			parsed = McpProtocolSupport.requireAbsoluteUri(URI.create(uri), description);
		} catch (IllegalArgumentException exception) {
			throw new IllegalArgumentException(description + " must be a valid absolute URI.",
					exception);
		}
		if (McpResourceTemplateValidation.hasDotPathSegments(parsed))
			throw new IllegalArgumentException(description + " must be normalized.");
		// Java URI also accepts scoped IPv6 literals. Zone identifiers are not
		// part of RFC 3986 URI syntax and are local to an operating system; treating
		// them as case-insensitive host text would change captured template values.
		String host = parsed.getHost();
		if (host != null && host.startsWith("[") && host.indexOf('%') >= 0)
			throw new IllegalArgumentException(description + " must not contain an IPv6 zone identifier.");
		return uri;
	}

	private static void requireMaximumUtf8Bytes(@NonNull String value,
			int maximumBytes, @NonNull String description) {
		requireNonNull(value);
		requireNonNull(description);
		int bytes = 0;
		for (int index = 0; index < value.length();) {
			int codePoint = value.codePointAt(index);
			bytes += codePoint <= 0x7F ? 1
					: codePoint <= 0x7FF ? 2
					: codePoint <= 0xFFFF ? 3 : 4;
			if (bytes > maximumBytes)
				throw new IllegalArgumentException(description
						+ " may contain at most " + maximumBytes
						+ " UTF-8 bytes.");
			index += Character.charCount(codePoint);
		}
	}

	@NonNull
	static String strictPercentDecode(@NonNull String value) {
		requireNonNull(value);
		StringBuilder decoded = new StringBuilder(value.length());
		for (int index = 0; index < value.length();) {
			char character = value.charAt(index);
			if (character != '%') {
				decoded.append(character);
				++index;
				continue;
			}

			ByteArrayOutputStream bytes = new ByteArrayOutputStream();
			while (index < value.length() && value.charAt(index) == '%') {
				if (index + 2 >= value.length())
					throw new IllegalArgumentException("Malformed URI percent escape.");
				int high = hexadecimal(value.charAt(index + 1));
				int low = hexadecimal(value.charAt(index + 2));
				if (high < 0 || low < 0)
					throw new IllegalArgumentException("Malformed URI percent escape.");
				bytes.write((high << 4) | low);
				index += 3;
			}
			try {
				CharBuffer characters = StandardCharsets.UTF_8.newDecoder()
						.onMalformedInput(CodingErrorAction.REPORT)
						.onUnmappableCharacter(CodingErrorAction.REPORT)
						.decode(ByteBuffer.wrap(bytes.toByteArray()));
				decoded.append(characters);
			} catch (CharacterCodingException exception) {
				throw new IllegalArgumentException(
						"URI percent escapes must contain valid UTF-8.", exception);
			}
		}
		return decoded.toString();
	}

	@NonNull
	private static String normalizeLiteral(@NonNull String literal) {
		StringBuilder normalized = new StringBuilder(literal.length());
		for (int index = 0; index < literal.length();) {
			int codePoint = literal.codePointAt(index);
			if (codePoint == '%') {
				if (index + 2 >= literal.length()
						|| hexadecimal(literal.charAt(index + 1)) < 0
						|| hexadecimal(literal.charAt(index + 2)) < 0)
					throw invalidTemplate();
				normalized.append('%')
						.append(uppercaseHexadecimal(literal.charAt(index + 1)))
						.append(uppercaseHexadecimal(literal.charAt(index + 2)));
				index += 3;
				continue;
			}
			if (codePoint <= 0x7F) {
				if (!allowedAsciiLiteral((char) codePoint))
					throw invalidTemplate();
				normalized.append((char) codePoint);
				++index;
				continue;
			}
			if (!allowedUnicodeLiteral(codePoint))
				throw invalidTemplate();
			byte[] utf8 = new String(Character.toChars(codePoint))
					.getBytes(StandardCharsets.UTF_8);
			for (byte value : utf8) {
				int unsigned = value & 0xFF;
				normalized.append('%');
				normalized.append("0123456789ABCDEF".charAt(unsigned >>> 4));
				normalized.append("0123456789ABCDEF".charAt(unsigned & 0x0F));
			}
			index += Character.charCount(codePoint);
		}
		return normalized.toString();
	}

	private static boolean allowedAsciiLiteral(char character) {
		return character == 0x21
				|| (character >= 0x23 && character <= 0x24)
				|| character == 0x26
				|| (character >= 0x28 && character <= 0x3B)
				|| character == 0x3D
				|| (character >= 0x3F && character <= 0x5B)
				|| character == 0x5D || character == 0x5F
				|| (character >= 0x61 && character <= 0x7A)
				|| character == 0x7E;
	}

	private static boolean allowedUnicodeLiteral(int codePoint) {
		return (codePoint >= 0xA0 && codePoint <= 0xD7FF)
				|| (codePoint >= 0xE000 && codePoint <= 0xF8FF)
				|| (codePoint >= 0xF900 && codePoint <= 0xFDCF)
				|| (codePoint >= 0xFDF0 && codePoint <= 0xFFEF)
				|| (codePoint >= 0x10000 && codePoint <= 0x1FFFD)
				|| (codePoint >= 0x20000 && codePoint <= 0x2FFFD)
				|| (codePoint >= 0x30000 && codePoint <= 0x3FFFD)
				|| (codePoint >= 0x40000 && codePoint <= 0x4FFFD)
				|| (codePoint >= 0x50000 && codePoint <= 0x5FFFD)
				|| (codePoint >= 0x60000 && codePoint <= 0x6FFFD)
				|| (codePoint >= 0x70000 && codePoint <= 0x7FFFD)
				|| (codePoint >= 0x80000 && codePoint <= 0x8FFFD)
				|| (codePoint >= 0x90000 && codePoint <= 0x9FFFD)
				|| (codePoint >= 0xA0000 && codePoint <= 0xAFFFD)
				|| (codePoint >= 0xB0000 && codePoint <= 0xBFFFD)
				|| (codePoint >= 0xC0000 && codePoint <= 0xCFFFD)
				|| (codePoint >= 0xD0000 && codePoint <= 0xDFFFD)
				|| (codePoint >= 0xE1000 && codePoint <= 0xEFFFD)
				|| (codePoint >= 0xF0000 && codePoint <= 0xFFFFD)
				|| (codePoint >= 0x100000 && codePoint <= 0x10FFFD);
	}

	private static void requireAsciiUriWireSyntax(@NonNull String uri,
			@NonNull String description) {
		for (int index = 0; index < uri.length();) {
			char character = uri.charAt(index);
			if (character > 0x7F)
				throw new IllegalArgumentException(
						description + " must use an ASCII URI wire form.");
			if (character != '%') {
				++index;
				continue;
			}
			if (index + 2 >= uri.length()
					|| hexadecimal(uri.charAt(index + 1)) < 0
					|| hexadecimal(uri.charAt(index + 2)) < 0)
				throw new IllegalArgumentException(
						description + " contains a malformed percent escape.");
			index += 3;
		}
	}

	private static boolean validVariableName(@NonNull String name) {
		if (name.isEmpty())
			return false;
		boolean segmentHasCharacter = false;
		for (int index = 0; index < name.length();) {
			char character = name.charAt(index);
			if (character == '.') {
				if (!segmentHasCharacter)
					return false;
				segmentHasCharacter = false;
				++index;
				continue;
			}
			if (asciiLetterOrDigit(character) || character == '_') {
				segmentHasCharacter = true;
				++index;
				continue;
			}
			if (character == '%' && index + 2 < name.length()
					&& hexadecimal(name.charAt(index + 1)) >= 0
					&& hexadecimal(name.charAt(index + 2)) >= 0) {
				segmentHasCharacter = true;
				index += 3;
				continue;
			}
			return false;
		}
		return segmentHasCharacter;
	}

	private static boolean asciiLetterOrDigit(char character) {
		return (character >= 'A' && character <= 'Z')
				|| (character >= 'a' && character <= 'z')
				|| (character >= '0' && character <= '9');
	}

	private static int hexadecimal(char character) {
		if (character >= '0' && character <= '9')
			return character - '0';
		if (character >= 'A' && character <= 'F')
			return character - 'A' + 10;
		if (character >= 'a' && character <= 'f')
			return character - 'a' + 10;
		return -1;
	}

	@NonNull
	private static String normalizePercentTripletCase(@NonNull String value) {
		StringBuilder normalized = null;
		for (int index = 0; index < value.length();) {
			char character = value.charAt(index);
			if (character != '%') {
				if (normalized != null)
					normalized.append(character);
				++index;
				continue;
			}

			char high = uppercaseHexadecimal(value.charAt(index + 1));
			char low = uppercaseHexadecimal(value.charAt(index + 2));
			if (normalized == null && (high != value.charAt(index + 1)
					|| low != value.charAt(index + 2))) {
				normalized = new StringBuilder(value.length());
				normalized.append(value, 0, index);
			}
			if (normalized != null)
				normalized.append('%').append(high).append(low);
			index += 3;
		}
		return normalized == null ? value : normalized.toString();
	}

	/**
	 * Applies the case-insensitive portions of RFC 3986 syntax equivalence while
	 * leaving user info, ports, paths, queries, fragments, and registry-based
	 * authorities byte-exact. The input has already passed the URI validator.
	 */
	@NonNull
	private static String normalizeRfc3986SyntaxCase(@NonNull String value) {
		return normalizeRfc3986SyntaxCase(value, true);
	}

	@NonNull
	private static String normalizeRfc3986SyntaxCase(@NonNull String value, boolean normalizeHost) {
		return normalizeRfc3986SyntaxCase(value, URI.create(value), normalizeHost);
	}

	@NonNull
	private static String normalizeRfc3986SyntaxCase(@NonNull String value,
			@NonNull URI parsed, boolean normalizeHost) {
		requireNonNull(value);
		requireNonNull(parsed);
		char[] characters = null;
		int schemeEnd = value.indexOf(':');
		for (int index = 0; index < schemeEnd; ++index) {
			char character = value.charAt(index);
			if (character >= 'A' && character <= 'Z') {
				if (characters == null)
					characters = value.toCharArray();
				characters[index] = (char) (character + ('a' - 'A'));
			}
		}

		String rawAuthority = parsed.getRawAuthority();
		if (normalizeHost && rawAuthority != null && parsed.getHost() != null) {
			int authorityStart = schemeEnd + 3;
			String rawUserInfo = parsed.getRawUserInfo();
			int hostStart = authorityStart
					+ (rawUserInfo == null ? 0 : rawUserInfo.length() + 1);
			String hostAndPort = rawAuthority.substring(
					rawUserInfo == null ? 0 : rawUserInfo.length() + 1);
			int hostLength;
			if (hostAndPort.startsWith("[")) {
				hostLength = hostAndPort.indexOf(']') + 1;
			} else if (parsed.getPort() >= 0) {
				hostLength = hostAndPort.lastIndexOf(':');
			} else {
				hostLength = hostAndPort.length();
			}
			for (int index = hostStart; index < hostStart + hostLength; ++index) {
				char character = value.charAt(index);
				if (character >= 'A' && character <= 'Z') {
					if (characters == null)
						characters = value.toCharArray();
					characters[index] = (char) (character + ('a' - 'A'));
				}
			}
		}
		return characters == null ? value : new String(characters);
	}

	private static char uppercaseHexadecimal(char character) {
		return character >= 'a' && character <= 'f'
				? (char) (character - ('a' - 'A')) : character;
	}

	private static @NonNull List<@NonNull OverlapAtom> overlapAtoms(
			@NonNull List<@NonNull Part> parts) {
		// Build backwards so both branches of an optional query field share the
		// suffix. Even 32 optional variables need only linear storage.
		List<OverlapAtom> atoms = new ArrayList<>();
		int next = -1;
		for (int index = parts.size() - 1; index >= 0; --index) {
			Part part = parts.get(index);
			if (part instanceof LiteralPart literal) {
				next = prependLiteral(atoms, literal.value(), next);
			} else if (part instanceof VariablePart variable) {
				next = prependWildcard(atoms, variable.reserved(), next);
			} else if (part instanceof QueryPart query) {
				int first = next;
				int remaining = next;
				for (int field = query.names().size() - 1; field >= 0; --field) {
					String name = normalizePercentTripletCase(query.names().get(field));
					int pair = prependLiteral(atoms, name + "=", prependWildcard(atoms, false, remaining));
					remaining = prependBranch(atoms, prependLiteral(atoms, "&", pair), remaining);
					first = prependBranch(atoms, prependLiteral(atoms, "?", pair), first);
				}
				next = first;
			}
		}
		return Collections.unmodifiableList(atoms);
	}

	private static int prependLiteral(@NonNull List<@NonNull OverlapAtom> atoms,
			@NonNull String literal, int next) {
		List<String> tokens = new ArrayList<>();
		for (int index = 0; index < literal.length();) {
			int length = literalWireTokenLength(literal, index);
			tokens.add(literal.substring(index, index + length));
			index += length;
		}
		for (int index = tokens.size() - 1; index >= 0; --index) {
			String token = tokens.get(index);
			int simpleLength = levelOneExpansionTokenLength(token, 0);
			atoms.add(new OverlapAtom(AtomKind.LITERAL, token, next, -1, simpleLength == token.length(),
					reservedTokenLength(token, 0, simpleLength) == token.length()));
			next = atoms.size() - 1;
		}
		return next;
	}

	private static int prependWildcard(@NonNull List<@NonNull OverlapAtom> atoms, boolean reserved, int next) {
		atoms.add(new OverlapAtom(reserved ? AtomKind.RESERVED : AtomKind.SIMPLE, "", next, -1, false, false));
		return atoms.size() - 1;
	}

	private static int prependBranch(@NonNull List<@NonNull OverlapAtom> atoms, int take, int skip) {
		atoms.add(new OverlapAtom(AtomKind.BRANCH, "", take, skip, false, false));
		return atoms.size() - 1;
	}

	private static boolean acceptsEmpty(@NonNull List<@NonNull OverlapAtom> atoms, int index) {
		while (index >= 0) {
			OverlapAtom atom = atoms.get(index);
			if (atom.kind() == AtomKind.LITERAL)
				return false;
			index = atom.kind() == AtomKind.BRANCH ? atom.alternate() : atom.next();
		}
		return true;
	}

	private static int literalWireTokenLength(@NonNull String literal, int index) {
		if (literal.charAt(index) != '%')
			return 1;
		int expansionLength = levelOneExpansionTokenLength(literal, index);
		return expansionLength > 0 ? expansionLength : 3;
	}

	private @NonNull BitSet @NonNull [] matchReachability(@NonNull PreparedResourceUri prepared, int queryStart) {
		String uri = prepared.normalized.value;
		int[] tokenLengths = prepared.tokenLengths;
		BitSet[] rows = new BitSet[parts.size() + 1];
		rows[parts.size()] = new BitSet(uri.length() + 1);
		rows[parts.size()].set(uri.length());
		for (int partIndex = parts.size() - 1; partIndex >= 0; --partIndex) {
			Part part = parts.get(partIndex);
			if (part instanceof LiteralPart literal) {
				rows[partIndex] = literalMatchRow(
						uri, literal.value(), rows[partIndex + 1]);
				continue;
			}

			BitSet row = new BitSet(uri.length() + 1);
			if (part instanceof QueryPart) {
				row.set(queryStart);
			} else {
				VariablePart variable = (VariablePart) part;
				BitSet next = rows[partIndex + 1];
				int minimumStart = variable.reserved() ? prepared.normalized.pathStart : 0;
				for (int uriIndex = uri.length(); uriIndex >= minimumStart; --uriIndex) {
					int length = uriIndex == uri.length() ? 0 :
							variableTokenLength(variable, uri, tokenLengths, uriIndex);
					if (next.get(uriIndex) || (length > 0 && row.get(uriIndex + length)))
						row.set(uriIndex);
				}
			}
			rows[partIndex] = row;
		}
		return rows;
	}

	@NonNull
	private static BitSet literalMatchRow(@NonNull String uri,
			@NonNull String literal, @NonNull BitSet next) {
		BitSet row = new BitSet(uri.length() + 1);
		int[] failure = new int[literal.length()];
		for (int index = 1, matched = 0; index < literal.length(); ++index) {
			while (matched > 0 && literal.charAt(index) != literal.charAt(matched))
				matched = failure[matched - 1];
			if (literal.charAt(index) == literal.charAt(matched))
				++matched;
			failure[index] = matched;
		}

		for (int index = 0, matched = 0; index < uri.length(); ++index) {
			while (matched > 0 && uri.charAt(index) != literal.charAt(matched))
				matched = failure[matched - 1];
			if (uri.charAt(index) == literal.charAt(matched))
				++matched;
			if (matched == literal.length()) {
				int start = index + 1 - literal.length();
				if (next.get(index + 1))
					row.set(start);
				matched = failure[matched - 1];
			}
		}
		return row;
	}

	private static int variableTokenLength(@NonNull VariablePart variable, @NonNull String uri,
			int @NonNull [] simpleLengths, int index) {
		int length = simpleLengths[index];
		return variable.reserved() ? reservedTokenLength(uri, index, length) : length;
	}

	private static int reservedTokenLength(@NonNull String uri, int index, int simpleLength) {
		if (simpleLength != 0)
			return simpleLength;
		char c = uri.charAt(index);
		if (":/?#[]@!$&'()*+,;=".indexOf(c) >= 0)
			return 1;
		// Reserved expansions can preserve an existing percent-encoded triplet,
		// including an encoded unreserved character.
		return c == '%' && isUnreserved((char) encodedByte(uri, index)) ? 3 : 0;
	}

	private static int @NonNull [] levelOneExpansionTokenLengths(
			@NonNull String uri) {
		int[] lengths = new int[uri.length() + 1];
		for (int index = 0; index < uri.length(); ++index)
			lengths[index] = levelOneExpansionTokenLength(uri, index);
		return lengths;
	}

	private static int levelOneExpansionTokenLength(@NonNull String uri,
			int index) {
		if (index >= uri.length())
			return 0;
		char character = uri.charAt(index);
		if (asciiLetterOrDigit(character) || character == '-'
				|| character == '.' || character == '_'
				|| character == '~')
			return 1;
		if (character != '%' || index + 2 >= uri.length())
			return 0;

		int firstByte = encodedByte(uri, index);
		int encodedByteCount;
		if (firstByte >= 0 && firstByte <= 0x7F) {
			if (isUnreserved((char) firstByte))
				return 0;
			encodedByteCount = 1;
		} else if (firstByte >= 0xC2 && firstByte <= 0xDF)
			encodedByteCount = 2;
		else if (firstByte >= 0xE0 && firstByte <= 0xEF)
			encodedByteCount = 3;
		else if (firstByte >= 0xF0 && firstByte <= 0xF4)
			encodedByteCount = 4;
		else
			return 0;

		int encodedLength = encodedByteCount * 3;
		if (index + encodedLength > uri.length())
			return 0;
		for (int offset = 0; offset < encodedLength; offset += 3) {
			if (encodedByte(uri, index + offset) < 0)
				return 0;
		}
		try {
			strictPercentDecode(uri.substring(index, index + encodedLength));
		} catch (IllegalArgumentException exception) {
			return 0;
		}
		return encodedLength;
	}

	private static boolean isUnreserved(char character) {
		return asciiLetterOrDigit(character) || character == '-'
				|| character == '.' || character == '_'
				|| character == '~';
	}

	private static int encodedByte(@NonNull String value, int percentIndex) {
		if (percentIndex + 2 >= value.length()
				|| value.charAt(percentIndex) != '%')
			return -1;
		int high = hexadecimal(value.charAt(percentIndex + 1));
		int low = hexadecimal(value.charAt(percentIndex + 2));
		return high < 0 || low < 0 ? -1 : (high << 4) | low;
	}

	@NonNull
	private static IllegalArgumentException invalidTemplate() {
		return new IllegalArgumentException("Resource URI template is malformed.");
	}
}
