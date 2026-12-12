package com.soklet.internal.microhttp;

import org.jspecify.annotations.NonNull;
import com.soklet.internal.util.HostHeaderValidator;
import org.jspecify.annotations.Nullable;

import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

class RequestParser {

    private static final byte @NonNull [] CRLF = "\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte @NonNull [] SPACE = " ".getBytes(StandardCharsets.US_ASCII);
    private static final @NonNull String HTTP_VERSION_PREFIX = "HTTP/1.";

    private static final @NonNull String HEADER_CONTENT_LENGTH = "Content-Length";
    private static final @NonNull String HEADER_TRANSFER_ENCODING = "Transfer-Encoding";
    private static final @NonNull String HEADER_HOST = "Host";
    private static final @NonNull String HEADER_EXPECT = "Expect";
    private static final @NonNull String HEADER_ACCEPT = "Accept";
    private static final @NonNull String HEADER_ACCEPT_ENCODING = "Accept-Encoding";
    private static final @NonNull String HEADER_ACCEPT_LANGUAGE = "Accept-Language";
    private static final @NonNull String HEADER_CACHE_CONTROL = "Cache-Control";
    private static final @NonNull String HEADER_CONNECTION = "Connection";
    private static final @NonNull String HEADER_CONTENT_TYPE = "Content-Type";
    private static final @NonNull String HEADER_COOKIE = "Cookie";
    private static final @NonNull String HEADER_ORIGIN = "Origin";
    private static final @NonNull String HEADER_USER_AGENT = "User-Agent";
    private static final @NonNull String CHUNKED = "chunked";
    private static final byte @NonNull [] EMPTY_BODY = new byte[]{};

    private static final int RADIX_HEX = 16;
    private static final int MAXIMUM_METHOD_LENGTH = 64;
    private static final int MAXIMUM_CHUNK_SIZE_LINE_LENGTH = 8192;
    private static final int SEGMENTED_BODY_THRESHOLD = 8 * 1024;

    enum State {
        METHOD,
        URI,
        VERSION,
        HEADER,
        BODY,
        CHUNK_SIZE,
        CHUNK_DATA,
        CHUNK_DATA_END,
        CHUNK_TRAILER,
        DONE
    }

    private final @NonNull ByteTokenizer tokenizer;
    private final @Nullable InetSocketAddress remoteAddress;
    private final int maxRequestSize;
    private final int maxHeaderCount;
    private final int maxHeadersSize;
    private final int maxRequestTargetLength;

    private @NonNull State state = State.METHOD;
    private int contentLength;
    private long completedWireByteCount;
    private boolean contentLengthHeaderPresent;
    private long contentLengthHeader;
    private boolean transferEncodingHeaderPresent;
    @Nullable
    private List<@NonNull String> transferEncodings;
    private int hostHeaderCount;
    @Nullable
    private String hostHeaderValue;
    private boolean continueExpectationRequested;
    private boolean continueExpectationAcknowledged;
    private boolean unsupportedExpectationPresent;
    // Section starts are request-relative, not raw array offsets: adding bytes
    // can compact a preceding pipelined request out of the tokenizer's array.
    private int headersStartPosition;
    private int chunkSize;
    private long chunkBodySize;
    private int chunkTrailersStartPosition;
    private int failureBoundaryExclusive;
    @Nullable
    private ChunkRanges chunks;

    @Nullable
    private String method;
    @Nullable
    private String uri;
    @Nullable
    private String version;
    @Nullable
    private List<@NonNull Header> headers;
    private byte @Nullable [] body;

    RequestParser(@NonNull ByteTokenizer tokenizer) {
        this(tokenizer, null, Integer.MAX_VALUE);
    }

    RequestParser(@NonNull ByteTokenizer tokenizer, @Nullable InetSocketAddress remoteAddress) {
        this(tokenizer, remoteAddress, Integer.MAX_VALUE);
    }

    RequestParser(@NonNull ByteTokenizer tokenizer, @Nullable InetSocketAddress remoteAddress, int maxRequestSize) {
        this(tokenizer, remoteAddress, maxRequestSize, Integer.MAX_VALUE, Integer.MAX_VALUE);
    }

    RequestParser(@NonNull ByteTokenizer tokenizer,
                  @Nullable InetSocketAddress remoteAddress,
                  int maxRequestSize,
                  int maxHeaderCount,
                  int maxRequestTargetLength) {
        this(tokenizer, remoteAddress, maxRequestSize, maxHeaderCount, Integer.MAX_VALUE, maxRequestTargetLength);
    }

    RequestParser(@NonNull ByteTokenizer tokenizer,
                  @Nullable InetSocketAddress remoteAddress,
                  int maxRequestSize,
                  int maxHeaderCount,
                  int maxHeadersSize,
                  int maxRequestTargetLength) {
        if (maxRequestSize < 1) {
            throw new IllegalArgumentException("Maximum request size must be > 0");
        }
        if (maxHeaderCount < 1) {
            throw new IllegalArgumentException("Maximum header count must be > 0");
        }
        if (maxHeadersSize < 1) {
            throw new IllegalArgumentException("Maximum headers size must be > 0");
        }
        if (maxRequestTargetLength < 1) {
            throw new IllegalArgumentException("Maximum request target length must be > 0");
        }
        this.tokenizer = tokenizer;
        this.remoteAddress = remoteAddress;
        this.maxRequestSize = maxRequestSize;
        this.maxHeaderCount = maxHeaderCount;
        this.maxHeadersSize = maxHeadersSize;
        this.maxRequestTargetLength = maxRequestTargetLength;
        reset();
    }

    boolean parse(@NonNull ByteBuffer input) {
        // Only fixed-length bodies still incomplete after the previous read can
        // bypass tokenization. Their headers and framing have already been checked.
        if (state == State.BODY && contentLength > SEGMENTED_BODY_THRESHOLD) {
            long wireBytes = (long) tokenizer.position() + contentLength;
            byte[] complete = tokenizer.readBody(contentLength, input);
            if (complete == null)
                return false;
            body = complete;
            // readBody released the raw bytes before retaining any pipeline tail.
            completedWireByteCount = wireBytes;
            state = State.DONE;
            if (input.hasRemaining())
                tokenizer.add(input);
            return true;
        }
        tokenizer.add(input);
        return parse();
    }

    long observedWireByteCount() {
        return completedWireByteCount == 0 ? tokenizer.position() : completedWireByteCount;
    }

    boolean parse() {
        while (state != State.DONE) {
            if (!parseCurrentState()) {
                return false;
            }
        }
        return true;
    }

    @NonNull MicrohttpRequest request() {
        // This can be called after a parse failure to decide whether enough of the
        // request line was read to send an error response. In that case, some fields
        // are intentionally still null.
        return new MicrohttpRequest(method, uri, version, headers, body, false, remoteAddress,
                observedWireByteCount());
    }

    boolean declaredLengthExceedsAggregateLimit(int aggregateLimit) {
        // Position is request-relative and stays at the start of each incomplete
        // parser step. Include the minimum framing still required on the wire.
        long required = switch (state) {
            case BODY -> contentLength;
            case CHUNK_DATA -> (long) chunkSize + "\r\n0\r\n\r\n".length();
            case CHUNK_DATA_END -> "\r\n0\r\n\r\n".length();
            case CHUNK_SIZE -> "0\r\n\r\n".length();
            case CHUNK_TRAILER -> CRLF.length;
            default -> 0;
        };
        return required > 0 && tokenizer.position() + required > aggregateLimit;
    }

    boolean readingBody() {
        return state == State.BODY
                || state == State.CHUNK_SIZE
                || state == State.CHUNK_DATA
                || state == State.CHUNK_DATA_END
                || state == State.CHUNK_TRAILER;
    }

    void reset() {
        state = State.METHOD;
        contentLength = 0;
        completedWireByteCount = 0;
        contentLengthHeaderPresent = false;
        contentLengthHeader = 0L;
        transferEncodingHeaderPresent = false;
        transferEncodings = null;
        hostHeaderCount = 0;
        hostHeaderValue = null;
        continueExpectationRequested = false;
        continueExpectationAcknowledged = false;
        unsupportedExpectationPresent = false;
        headersStartPosition = -1;
        chunkSize = 0;
        chunkBodySize = 0L;
        chunkTrailersStartPosition = -1;
        failureBoundaryExclusive = tokenizer.rawPosition();
        chunks = null;
        method = null;
        uri = null;
        version = null;
        headers = new ArrayList<>();
        body = null;
    }

    private boolean parseCurrentState() {
        switch (state) {
            case METHOD:
                return parseMethod();
            case URI:
                return parseUri();
            case VERSION:
                return parseVersion();
            case HEADER:
                return parseHeader();
            case BODY:
                return parseBody();
            case CHUNK_SIZE:
                return parseChunkSize();
            case CHUNK_DATA:
                return parseChunkData();
            case CHUNK_DATA_END:
                return parseChunkDataEnd();
            case CHUNK_TRAILER:
                return parseChunkTrailer();
            case DONE:
                return true;
            default:
                throw new IllegalStateException("Unsupported parser state: " + state);
        }
    }

    private boolean parseMethod() {
        int start = tokenizer.rawPosition();
        int delimiterStart = tokenizer.indexOf(SPACE);
        int lineEnd = tokenizer.indexOf(CRLF);
        int length = delimiterStart < 0 ? tokenizer.remaining() : delimiterStart - start;
        // A short malformed line ends this request before any separator from
        // a following pipelined request. Preserve that earlier capture boundary.
        if (length > MAXIMUM_METHOD_LENGTH && (lineEnd < 0 || lineEnd - start >= MAXIMUM_METHOD_LENGTH)) {
            failureBoundaryExclusive = start + MAXIMUM_METHOD_LENGTH + 1;
            throw new MalformedRequestException("http method too long");
        }
        markRequestLineTokenFailureBoundary();
        String token = tokenizer.nextAsciiString(SPACE, "method");
        if (token == null) {
            return false;
        }
        method = token;
        state = State.URI;
        return true;
    }

    private boolean parseUri() {
        int start = tokenizer.rawPosition();
        int delimiterStart = tokenizer.indexOf(SPACE);
        int lineEnd = tokenizer.indexOf(CRLF);
        boolean unterminated = delimiterStart < 0 && lineEnd < 0;
        boolean malformedLineEndsBeforeDelimiter = lineEnd >= 0
                && (delimiterStart < 0 || lineEnd < delimiterStart);

        // Enforce the target bound as bytes arrive instead of waiting for a
        // trailing space. Stop exactly at the first over-limit byte so a
        // delimiter in a later pipelined request can never extend the capture.
        if ((unterminated && tokenizer.remaining() > maxRequestTargetLength)
                || (malformedLineEndsBeforeDelimiter
                && lineEnd - start > maxRequestTargetLength)) {
            failureBoundaryExclusive = start + maxRequestTargetLength + 1;
            throw requestTooLarge(RequestTooLargeException.Reason.URI_TOO_LONG);
        }

        markRequestLineTokenFailureBoundary();
        String token = tokenizer.nextAsciiString(SPACE, "uri");
        if (token == null) {
            return false;
        }
        if (token.length() > maxRequestTargetLength) {
            throw requestTooLarge(RequestTooLargeException.Reason.URI_TOO_LONG);
        }
        for (int i = 0; i < token.length(); i++) {
            char character = token.charAt(i);
            if (character < 0x21 || character == 0x7f)
                throw new MalformedRequestException("invalid request target");
        }
        uri = token;
        state = State.VERSION;
        return true;
    }

    private boolean parseVersion() {
        int start = tokenizer.rawPosition();
        int available = tokenizer.remaining();
        int prefixBytesAvailable = Math.min(available, HTTP_VERSION_PREFIX.length());

        for (int i = 0; i < prefixBytesAvailable; i++) {
            failureBoundaryExclusive = start + i + 1;
            if (tokenizer.rawByte(start + i) != HTTP_VERSION_PREFIX.charAt(i))
                throw new MalformedRequestException("unsupported http version");
        }

        if (available <= HTTP_VERSION_PREFIX.length())
            return false;

        failureBoundaryExclusive = start + HTTP_VERSION_PREFIX.length() + 1;
        byte minorVersion = tokenizer.rawByte(
                start + HTTP_VERSION_PREFIX.length());
        if (minorVersion != '0' && minorVersion != '1')
            throw new MalformedRequestException("unsupported http version");

        int versionLength = HTTP_VERSION_PREFIX.length() + 1;
        if (available == versionLength)
            return false;

        failureBoundaryExclusive = start + versionLength + 1;
        if (tokenizer.rawByte(start + versionLength) != '\r')
            throw new MalformedRequestException("unsupported http version");
        if (available == versionLength + 1)
            return false;

        failureBoundaryExclusive = start + versionLength + CRLF.length;
        if (tokenizer.rawByte(start + versionLength + 1) != '\n')
            throw new MalformedRequestException("unsupported http version");

        version = tokenizer.string(start, start + versionLength,
                StandardCharsets.US_ASCII);
        tokenizer.advanceTo(start + versionLength + CRLF.length);
        headersStartPosition = tokenizer.position();
        state = State.HEADER;
        return true;
    }

    private boolean parseHeader() {
        int start = tokenizer.rawPosition();
        int end = tokenizer.indexOf(CRLF);
        if (end < 0) {
            this.failureBoundaryExclusive = start + tokenizer.remaining();
            rejectHeadersTooLarge(start + tokenizer.remaining());
            return false;
        }

        this.failureBoundaryExclusive = end + CRLF.length;

        rejectHeadersTooLarge(end + CRLF.length);

        if (end == start) { // CR-LF on own line, end of headers
            tokenizer.advanceTo(end + CRLF.length);
            validateHostHeaderIfRequired();
            rejectUnsupportedExpectationIfPresent();

            if (transferEncodingHeaderPresent && (transferEncodings == null || transferEncodings.isEmpty())) {
                throw new MalformedRequestException("invalid transfer-encoding header value");
            }

            if (contentLengthHeaderPresent && transferEncodingHeaderPresent) {
                throw new MalformedRequestException("multiple message lengths");
            }

            if (transferEncodingHeaderPresent && "HTTP/1.0".equalsIgnoreCase(version)) {
                throw new MalformedRequestException("transfer-encoding requires http/1.1");
            }

            if (!contentLengthHeaderPresent) {
                if (transferEncodingHeaderPresent) {
                    if (!hasOnlyChunkedEncoding(transferEncodings)) {
                        throw new MalformedRequestException("unsupported transfer-encoding");
                    }
                    state = State.CHUNK_SIZE;
                } else {
                    body = EMPTY_BODY;
                    state = State.DONE;
                }
            } else {
                if (contentLengthHeader > maxRequestSize) {
                    throw requestTooLarge(RequestTooLargeException.Reason.CONTENT);
                }
                this.contentLength = Math.toIntExact(contentLengthHeader);
                state = State.BODY;
            }
        } else {
            if (isObsFoldLine(start, end)) {
                throw new MalformedRequestException("header folding is not supported");
            }
            List<Header> parsedHeaders = headers == null ? new ArrayList<>() : headers;
            headers = parsedHeaders;

            if (parsedHeaders.size() >= maxHeaderCount) {
                throw requestTooLarge(RequestTooLargeException.Reason.HEADERS);
            }
            Header header = parseHeaderLine(start, end);
            tokenizer.advanceTo(end + CRLF.length);
            parsedHeaders.add(header);
            observeHeader(header);
        }

        return true;
    }

    private void rejectHeadersTooLarge(int endExclusive) {
        int endPosition = tokenizer.position() + (endExclusive - tokenizer.rawPosition());
        if (headersStartPosition >= 0 && endPosition - headersStartPosition > maxHeadersSize) {
            throw requestTooLarge(RequestTooLargeException.Reason.HEADERS);
        }
    }

    private @NonNull RequestTooLargeException requestTooLarge(RequestTooLargeException.@NonNull Reason reason) {
        return new RequestTooLargeException(reason);
    }

    private @NonNull Header parseHeaderLine(int start, int end) {
        int colonIndex = indexOfColon(start, end);
        if (colonIndex <= start) {
            throw new MalformedRequestException("malformed header line");
        }
        for (int i = start; i < colonIndex; i++) {
            int b = tokenizer.rawByte(i) & 0xFF;
            if (b > 0x7F) {
                throw new MalformedRequestException("non-ascii header name");
            }
            if (!isTchar(b)) {
                throw new MalformedRequestException("invalid header name");
            }
        }
        int spaceIndex = colonIndex + 1;
        while (spaceIndex < end && (tokenizer.rawByte(spaceIndex) == ' ' || tokenizer.rawByte(spaceIndex) == '\t')) { // advance beyond variable-length space prefix
            spaceIndex++;
        }
        for (int i = spaceIndex; i < end; i++) {
            int b = tokenizer.rawByte(i) & 0xFF;
            if ((b < 0x20 && b != '\t') || b == 0x7F) {
                throw new MalformedRequestException("invalid header value");
            }
        }
        return new Header(
                parseHeaderName(start, colonIndex),
                tokenizer.string(spaceIndex, end, StandardCharsets.ISO_8859_1));
    }

    private boolean isObsFoldLine(int start, int end) {
        return start < end && (tokenizer.rawByte(start) == ' ' || tokenizer.rawByte(start) == '\t');
    }

    private @NonNull String parseHeaderName(int start, int end) {
        switch (end - start) {
            case 4:
                if (tokenizer.asciiEquals(start, end, HEADER_HOST)) return HEADER_HOST;
                break;
            case 6:
                if (tokenizer.asciiEquals(start, end, HEADER_ACCEPT)) return HEADER_ACCEPT;
                if (tokenizer.asciiEquals(start, end, HEADER_COOKIE)) return HEADER_COOKIE;
                if (tokenizer.asciiEquals(start, end, HEADER_EXPECT)) return HEADER_EXPECT;
                if (tokenizer.asciiEquals(start, end, HEADER_ORIGIN)) return HEADER_ORIGIN;
                break;
            case 10:
                if (tokenizer.asciiEquals(start, end, HEADER_CONNECTION)) return HEADER_CONNECTION;
                if (tokenizer.asciiEquals(start, end, HEADER_USER_AGENT)) return HEADER_USER_AGENT;
                break;
            case 12:
                if (tokenizer.asciiEquals(start, end, HEADER_CONTENT_TYPE)) return HEADER_CONTENT_TYPE;
                break;
            case 13:
                if (tokenizer.asciiEquals(start, end, HEADER_CACHE_CONTROL)) return HEADER_CACHE_CONTROL;
                break;
            case 14:
                if (tokenizer.asciiEquals(start, end, HEADER_CONTENT_LENGTH)) return HEADER_CONTENT_LENGTH;
                break;
            case 15:
                if (tokenizer.asciiEquals(start, end, HEADER_ACCEPT_ENCODING)) return HEADER_ACCEPT_ENCODING;
                if (tokenizer.asciiEquals(start, end, HEADER_ACCEPT_LANGUAGE)) return HEADER_ACCEPT_LANGUAGE;
                break;
            case 17:
                if (tokenizer.asciiEquals(start, end, HEADER_TRANSFER_ENCODING)) return HEADER_TRANSFER_ENCODING;
                break;
            default:
                break;
        }

        return tokenizer.string(start, end, StandardCharsets.US_ASCII);
    }

    private int indexOfColon(int start, int end) {
        for (int i = start; i < end; i++) {
            if (tokenizer.rawByte(i) == ':') {
                return i;
            }
        }
        return -1;
    }

    private void validateHostHeaderIfRequired() {
        if (hostHeaderCount == 0) {
            if (version != null && version.equalsIgnoreCase("HTTP/1.1")) {
                throw new MalformedRequestException("missing host header");
            }
            return;
        }

        // HTTP/1.0 does not require Host, but a supplied authority must still be
        // unambiguous and valid before application code or origin resolution uses it.
        if (hostHeaderCount > 1) {
            throw new MalformedRequestException("multiple host headers");
        }

        if (!HostHeaderValidator.isValidHostHeaderValue(hostHeaderValue)) {
            throw new MalformedRequestException("invalid host header value");
        }
    }

    boolean consumeContinueExpectation() {
        if (version == null || !version.equalsIgnoreCase("HTTP/1.1")) {
            return false;
        }

        if (!continueExpectationRequested || continueExpectationAcknowledged || !readingBody()) {
            return false;
        }

        continueExpectationAcknowledged = true;
        return true;
    }

    private void rejectUnsupportedExpectationIfPresent() {
        if (unsupportedExpectationPresent) {
            throw new ExpectationFailedException("unsupported expect header");
        }
    }

    private static boolean isTchar(int b) {
        char c = (char) b;
        return c == '!' || c == '#' || c == '$' || c == '%' || c == '&' || c == '\'' || c == '*' || c == '+' ||
                c == '-' || c == '.' || c == '^' || c == '_' || c == '`' || c == '|' || c == '~' ||
                (c >= '0' && c <= '9') ||
                (c >= 'A' && c <= 'Z') ||
                (c >= 'a' && c <= 'z');
    }

    private boolean parseChunkSize() {
        int start = tokenizer.rawPosition();
        int end = tokenizer.indexOf(CRLF);
        int lineLength = end < 0 ? tokenizer.remaining() : end - start;
        boolean pendingLineTerminator = end < 0
                && lineLength == MAXIMUM_CHUNK_SIZE_LINE_LENGTH + 1
                && tokenizer.rawByte(start + lineLength - 1) == '\r';
        if (lineLength > MAXIMUM_CHUNK_SIZE_LINE_LENGTH && !pendingLineTerminator) {
            failureBoundaryExclusive = start + MAXIMUM_CHUNK_SIZE_LINE_LENGTH + 1;
            throw new MalformedRequestException("chunk size line too long");
        }
        if (end < 0) {
            return false;
        }
        this.failureBoundaryExclusive = end + CRLF.length;

        int sizeEnd = start;
        while (sizeEnd < end && isHexDigit(tokenizer.rawByte(sizeEnd) & 0xFF))
            sizeEnd++;
        validateChunkExtensions(sizeEnd, end);
        // Reject an oversized declaration before reading or inviting any more payload.
        String sizeToken = tokenizer.string(start, sizeEnd, StandardCharsets.US_ASCII);
        chunkSize = parseChunkSizeToken(sizeToken, maxRequestSize - chunkBodySize);
        tokenizer.advanceTo(end + CRLF.length);
        if (chunkSize == 0) {
            chunkTrailersStartPosition = tokenizer.position();
            state = State.CHUNK_TRAILER;
        } else {
            state = State.CHUNK_DATA;
        }
        return true;
    }

    private static boolean isHexDigit(int value) {
        return (value >= '0' && value <= '9') || (value >= 'a' && value <= 'f')
                || (value >= 'A' && value <= 'F');
    }

    private void validateChunkExtensions(int start, int end) {
        int position = start;
        while (position < end) {
            position = skipChunkWhitespace(position, end);
            if (position == end || tokenizer.rawByte(position++) != ';')
                throw new MalformedRequestException("invalid chunk extension");
            position = skipChunkWhitespace(position, end);
            int nameStart = position;
            while (position < end && isTchar(tokenizer.rawByte(position) & 0xFF))
                position++;
            if (position == nameStart)
                throw new MalformedRequestException("invalid chunk extension");

            int afterName = position;
            position = skipChunkWhitespace(position, end);
            if (position < end && tokenizer.rawByte(position) == '=') {
                position = skipChunkWhitespace(position + 1, end);
                if (position < end && tokenizer.rawByte(position) == '"') {
                    position = parseChunkQuotedString(position + 1, end);
                } else {
                    int valueStart = position;
                    while (position < end && isTchar(tokenizer.rawByte(position) & 0xFF))
                        position++;
                    if (position == valueStart)
                        throw new MalformedRequestException("invalid chunk extension");
                }
            } else {
                // Whitespace after a name belongs to the next semicolon production.
                position = afterName;
            }
        }
    }

    private int skipChunkWhitespace(int start, int end) {
        int position = start;
        while (position < end && (tokenizer.rawByte(position) == ' ' || tokenizer.rawByte(position) == '\t'))
            position++;
        return position;
    }

    private int parseChunkQuotedString(int start, int end) {
        int position = start;
        while (position < end) {
            int value = tokenizer.rawByte(position++) & 0xFF;
            if (value == '"')
                return position;
            if (value == '\\') {
                if (position == end)
                    throw new MalformedRequestException("invalid chunk extension");
                value = tokenizer.rawByte(position++) & 0xFF;
                if (value == '\t' || value == ' ' || (value >= 0x21 && value != 0x7F))
                    continue;
            } else if (value == '\t' || value == ' ' || value == 0x21
                    || (value >= 0x23 && value <= 0x5B) || (value >= 0x5D && value != 0x7F)) {
                continue;
            }
            throw new MalformedRequestException("invalid chunk extension");
        }
        throw new MalformedRequestException("invalid chunk extension");
    }

    static int parseChunkSizeToken(@NonNull String sizeToken, long maxRequestSize) {
        if (sizeToken.isEmpty()) {
            throw new MalformedRequestException("invalid chunk size");
        }
        if (sizeToken.charAt(0) == '+' || sizeToken.charAt(0) == '-') {
            throw new MalformedRequestException("invalid chunk size");
        }

        try {
            long parsedChunkSize = Long.parseLong(sizeToken, RADIX_HEX);
            if (parsedChunkSize > maxRequestSize) {
                throw new RequestTooLargeException(RequestTooLargeException.Reason.CONTENT);
            }
            return Math.toIntExact(parsedChunkSize);
        } catch (NumberFormatException | ArithmeticException e) {
            throw new MalformedRequestException("invalid chunk size", e);
        }
    }

    private boolean parseChunkData() {
        if (tokenizer.remaining() < chunkSize)
            return false;
        if (chunks == null)
            chunks = new ChunkRanges();
        chunks.add(tokenizer, chunkSize);
        chunkBodySize += chunkSize;
        tokenizer.advanceTo(tokenizer.rawPosition() + chunkSize);
        state = State.CHUNK_DATA_END;
        return true;
    }

    // The tokenizer already retains the wire bytes for failure capture. Keep request-relative
    // ranges across compaction and copy the payload once, after validating the trailers.
    private static final class ChunkRanges {
        // Bound metadata even for a request comprising millions of one-byte chunks.
        private static final int MAX_INTS = 8192 / Integer.BYTES;
        private int @NonNull [] ranges = new int[16];
        private int used;
        private @Nullable ByteMerger overflow;

        private void add(@NonNull ByteTokenizer tokenizer, int length) {
            if (used == MAX_INTS) {
                if (overflow == null)
                    overflow = new ByteMerger();
                tokenizer.appendTo(overflow, length);
                return;
            }
            if (used == ranges.length)
                ranges = Arrays.copyOf(ranges, used * 2);
            ranges[used++] = tokenizer.position();
            ranges[used++] = length;
        }

        private byte @NonNull [] merge(@NonNull ByteTokenizer tokenizer, int length) {
            byte[] result = new byte[length];
            int offset = 0;
            for (int i = 0; i < used; i += 2) {
                int count = ranges[i + 1];
                tokenizer.copyTo(ranges[i], result, offset, count);
                offset += count;
            }
            if (overflow != null)
                overflow.copyPrefix(result, offset, length - offset);
            return result;
        }
    }

    private boolean parseChunkDataEnd() {
        int start = tokenizer.rawPosition();
        int available = tokenizer.remaining();
        if (available == 0)
            return false;

        failureBoundaryExclusive = start + 1;
        if (tokenizer.rawByte(start) != '\r')
            throw new MalformedRequestException("invalid chunk data terminator");
        if (available == 1)
            return false;

        failureBoundaryExclusive = start + CRLF.length;
        if (tokenizer.rawByte(start + 1) != '\n')
            throw new MalformedRequestException("invalid chunk data terminator");

        tokenizer.advanceTo(start + CRLF.length);
        state = State.CHUNK_SIZE;
        return true;
    }

    private boolean parseChunkTrailer() {
        int start = tokenizer.rawPosition();
        int end = tokenizer.indexOf(CRLF);
        if (end < 0) {
            this.failureBoundaryExclusive = start + tokenizer.remaining();
            rejectChunkTrailersTooLarge(start + tokenizer.remaining());
            return false;
        }
        this.failureBoundaryExclusive = end + CRLF.length;
        rejectChunkTrailersTooLarge(end + CRLF.length);
        if (end == start) { // blank line indicates end of trailers
            tokenizer.advanceTo(end + CRLF.length);
            body = chunks == null ? EMPTY_BODY : chunks.merge(tokenizer, Math.toIntExact(chunkBodySize));
            state = State.DONE;
        } else {
            if (isObsFoldLine(start, end)) {
                throw new MalformedRequestException("header folding is not supported");
            }
            parseHeaderLine(start, end);
            tokenizer.advanceTo(end + CRLF.length);
            state = State.CHUNK_TRAILER;
        }
        return true;
    }

    private void rejectChunkTrailersTooLarge(int endExclusive) {
        int endPosition = tokenizer.position() + (endExclusive - tokenizer.rawPosition());
        if (chunkTrailersStartPosition >= 0 && endPosition - chunkTrailersStartPosition > maxHeadersSize) {
            throw requestTooLarge(RequestTooLargeException.Reason.HEADERS);
        }
    }

    private boolean parseBody() {
        byte[] token = tokenizer.next(contentLength);
        if (token == null) {
            return false;
        }
        body = token;
        state = State.DONE;
        return true;
    }

    private void observeHeader(@NonNull Header header) {
        if (header.name().equalsIgnoreCase(HEADER_CONTENT_LENGTH)) {
            observeContentLengthHeader(header);
        } else if (header.name().equalsIgnoreCase(HEADER_TRANSFER_ENCODING)) {
            observeTransferEncodingHeader(header);
        } else if (header.name().equalsIgnoreCase(HEADER_HOST)) {
            hostHeaderCount++;
            if (hostHeaderCount == 1) {
                hostHeaderValue = header.value();
            }
        } else if (header.name().equalsIgnoreCase(HEADER_EXPECT)) {
            observeExpectHeader(header);
        }
    }

    private void observeExpectHeader(@NonNull Header header) {
        String value = header.value();
        for (String part : value.split(",", -1)) {
            String expectation = part.trim();
            if (expectation.isEmpty()) {
                unsupportedExpectationPresent = true;
            } else if ("100-continue".equalsIgnoreCase(expectation)) {
                continueExpectationRequested = true;
            } else {
                unsupportedExpectationPresent = true;
            }
        }
    }

    private void observeContentLengthHeader(@NonNull Header header) {
        try {
            if (contentLengthHeaderPresent) {
                throw new MalformedRequestException("multiple content-length headers");
            }

            String value = header.value().trim();
            if (value.isEmpty()) {
                throw new MalformedRequestException("invalid content-length header value");
            }
            for (int i = 0; i < value.length(); i++) {
                char digit = value.charAt(i);
                if (digit < '0' || digit > '9') {
                    throw new MalformedRequestException("invalid content-length header value");
                }
            }
            long parsed = Long.parseLong(value);
            contentLengthHeader = parsed;
            contentLengthHeaderPresent = true;
        } catch (NumberFormatException e) {
            throw new MalformedRequestException("invalid content-length header value");
        }
    }

    private void observeTransferEncodingHeader(@NonNull Header header) {
        transferEncodingHeaderPresent = true;

        String value = header.value();
        for (String part : value.split(",", -1)) {
            String normalized = normalizeTransferEncoding(part);
            if (normalized != null) {
                if (transferEncodings == null) {
                    transferEncodings = new ArrayList<>(2);
                }
                transferEncodings.add(normalized);
            }
        }
    }

    @Nullable
    private static String normalizeTransferEncoding(@Nullable String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        // The only supported transfer coding is chunked, which defines no
        // parameters (RFC 9112 section 7.1). Do not discard a suffix that can
        // make malformed or unsupported coding syntax look like chunked.
        if (trimmed.indexOf(';') >= 0) {
            throw new MalformedRequestException("transfer coding parameters are not supported");
        }
        return trimmed.toLowerCase(Locale.ROOT);
    }

    private boolean hasOnlyChunkedEncoding(@Nullable List<@NonNull String> transferEncodings) {
        return transferEncodings != null && transferEncodings.size() == 1 && CHUNKED.equals(transferEncodings.get(0));
    }

    int failureBoundaryExclusive() {
        return this.failureBoundaryExclusive;
    }

    private void markRequestLineTokenFailureBoundary() {
        int delimiterStart = tokenizer.indexOf(SPACE);
        int lineEnd = tokenizer.indexOf(CRLF);

        // A missing request-line separator must not borrow a space from a
        // later pipelined request. The completed malformed line is the only
        // parser-proven failure boundary in that case.
        if (lineEnd >= 0 && (delimiterStart < 0 || lineEnd < delimiterStart)) {
            this.failureBoundaryExclusive = lineEnd + CRLF.length;
            throw new MalformedRequestException("malformed request line");
        }

        if (delimiterStart >= 0)
            this.failureBoundaryExclusive = delimiterStart + SPACE.length;
    }

}
