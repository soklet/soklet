package com.soklet.internal.microhttp;

import com.soklet.StreamTerminationReason;
import com.soklet.MarshaledResponseBody;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.SeekableByteChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static java.nio.file.StandardOpenOption.READ;
import static java.util.Objects.requireNonNull;

public final class MicrohttpResponse {
    private final int status;
    private final @NonNull String reason;
    private final @NonNull List<@NonNull Header> headers;
    private final long bodyLength;
    private final @NonNull BodySourceFactory bodySourceFactory;
    private final byte @Nullable [] body;
    private final boolean streaming;
    private final @Nullable BodyTerminationState bodyTerminationState;

    public MicrohttpResponse(int status, @NonNull String reason, @NonNull List<@NonNull Header> headers, byte @NonNull [] body) {
        this(status, reason, headers, requireNonNull(body).length, () -> new ByteBufferWritableSource(ByteBuffer.wrap(body)), body, false);
    }

    private MicrohttpResponse(int status, @NonNull String reason, @NonNull List<@NonNull Header> headers, long bodyLength,
                              @NonNull BodySourceFactory bodySourceFactory, byte @Nullable [] body, boolean streaming) {
        this(status, reason, headers, bodyLength, bodySourceFactory, body, streaming, null);
    }

    private MicrohttpResponse(int status, @NonNull String reason, @NonNull List<@NonNull Header> headers, long bodyLength,
                              @NonNull BodySourceFactory bodySourceFactory, byte @Nullable [] body, boolean streaming,
                              @Nullable BodyTerminationState bodyTerminationState) {
        this.status = status;
        this.reason = requireNonNull(reason);
        this.headers = requireNonNull(headers);
        this.bodyLength = bodyLength;
        this.bodySourceFactory = requireNonNull(bodySourceFactory);
        this.body = body;
        this.streaming = streaming;
        this.bodyTerminationState = bodyTerminationState;
    }

    public static @NonNull MicrohttpResponse withFileBody(int status, @NonNull String reason, @NonNull List<@NonNull Header> headers,
                                                 @NonNull Path path, @NonNull Long offset, @NonNull Long count) {
        requireNonNull(path);
        requireNonNull(offset);
        requireNonNull(count);
        validateFileRegion(offset, count);

        return new MicrohttpResponse(status, reason, headers, count,
                () -> new FileChannelWritableSource(FileChannel.open(path, READ), offset, count, true),
                null,
                false);
    }

    public static @NonNull MicrohttpResponse withFileChannelBody(int status, @NonNull String reason, @NonNull List<@NonNull Header> headers,
                                                        @NonNull FileChannel fileChannel, @NonNull Long offset, @NonNull Long count,
                                                        @NonNull Boolean closeOnComplete) {
        requireNonNull(fileChannel);
        requireNonNull(offset);
        requireNonNull(count);
        requireNonNull(closeOnComplete);
        validateFileRegion(offset, count);

        return new MicrohttpResponse(status, reason, headers, count,
                () -> new FileChannelWritableSource(fileChannel, offset, count, closeOnComplete),
                null,
                false);
    }

    public static @NonNull MicrohttpResponse withSecureFileBody(int status, @NonNull String reason, @NonNull List<@NonNull Header> headers,
                                                        MarshaledResponseBody.@NonNull SecureFile file) {
        requireNonNull(file);
        long offset = file.getOffset();
        long count = file.getCount();
        validateFileRegion(offset, count);
        return new MicrohttpResponse(status, reason, headers, count, () -> {
            SeekableByteChannel channel = file.openChannel();
            try {
                if (channel instanceof FileChannel fileChannel)
                    return new FileChannelWritableSource(fileChannel, offset, count, true);
                return new SeekableChannelWritableSource(channel, offset, count);
            } catch (IOException | RuntimeException failure) {
                try {
                    channel.close();
                } catch (IOException closeFailure) {
                    failure.addSuppressed(closeFailure);
                }
                throw failure;
            }
        }, null, false);
    }

    private static void validateFileRegion(long offset, long count) {
        // Reject metadata before a lazy source can open a file or accept channel ownership.
        if (offset < 0)
            throw new IllegalArgumentException("Offset must be >= 0.");
        if (count < 0)
            throw new IllegalArgumentException("Count must be >= 0.");
        if (Long.MAX_VALUE - offset < count)
            throw new IllegalArgumentException("Offset plus count exceeds maximum supported file position.");
    }

    public static @NonNull MicrohttpResponse withByteBufferBody(int status, @NonNull String reason, @NonNull List<@NonNull Header> headers,
                                                       @NonNull ByteBuffer byteBuffer) {
        requireNonNull(byteBuffer);
        ByteBuffer responseBuffer = byteBuffer.asReadOnlyBuffer();

        return new MicrohttpResponse(status, reason, headers, responseBuffer.remaining(),
                new BufferBody(responseBuffer),
                null,
                false);
    }

    static @NonNull MicrohttpResponse withStreamingBody(int status, @NonNull String reason, @NonNull List<@NonNull Header> headers,
                                               @NonNull BodySourceFactory bodySourceFactory) {
        requireNonNull(bodySourceFactory);
        return new MicrohttpResponse(status, reason, headers, 0L, bodySourceFactory, null, true);
    }

    static @NonNull MicrohttpResponse withWritableSourceBody(int status, @NonNull String reason, @NonNull List<@NonNull Header> headers,
                                                    long bodyLength, @NonNull BodySourceFactory bodySourceFactory) {
        requireNonNull(bodySourceFactory);
        return new MicrohttpResponse(status, reason, headers, bodyLength, bodySourceFactory, null, false);
    }

    public int status() {
        return status;
    }

    public @NonNull String reason() {
        return reason;
    }

    public @NonNull List<@NonNull Header> headers() {
        return headers;
    }

    public long bodyLength() {
        return bodyLength;
    }

    public byte @NonNull [] body() {
        if (body == null) {
            throw new IllegalStateException("Response body is not byte-array-backed.");
        }
        return body;
    }

    public @NonNull MicrohttpResponse withHeaders(@NonNull List<@NonNull Header> headers) {
        return new MicrohttpResponse(status, reason, headers, bodyLength, bodySourceFactory, body, streaming,
                bodyTerminationState);
    }

    /**
     * Returns a copy that reports the terminal delivery of this non-streaming response body.
     *
     * <p>The listener is invoked at most once. {@link StreamTerminationReason#COMPLETED} means the complete
     * serialized response was written to the socket; every other reason means delivery failed or the body was
     * discarded. The callback is delivered only after the transport has released its active response state.</p>
     *
     * <p>This is an internal transport hook. Streaming responses have their own termination mechanism.</p>
     *
     * @throws IllegalStateException if this response is streaming or already has a termination listener
     */
    public @NonNull MicrohttpResponse withBodyTerminationListener(@NonNull BodyTerminationListener listener) {
        requireNonNull(listener);

        if (streaming)
            throw new IllegalStateException("Streaming responses use the streaming termination listener.");

        if (bodyTerminationState != null)
            throw new IllegalStateException("Response already has a body termination listener.");

        return new MicrohttpResponse(status, reason, headers, bodyLength, bodySourceFactory, body, false,
                new BodyTerminationState(listener));
    }

    @NonNull MicrohttpResponse withoutBodyOrFramingHeaders() {
        byte[] emptyBody = new byte[0];
        return new MicrohttpResponse(status, reason, headers.stream()
                .filter(header -> !header.name().equalsIgnoreCase("Content-Length"))
                .filter(header -> !header.name().equalsIgnoreCase("Transfer-Encoding"))
                .toList(), 0L, () -> new ByteBufferWritableSource(ByteBuffer.wrap(emptyBody)), emptyBody, false,
                bodyTerminationState);
    }

    // RFC 9110 §9.3.2: a response to HEAD carries no content, but SHOULD send the header fields a
    // GET would have produced. Omit the body bytes while preserving (or synthesizing) the
    // hypothetical Content-Length. Only meaningful for non-streaming responses.
    @NonNull MicrohttpResponse withBodyOmittedForHead() {
        // A non-byte body source may own resources (e.g. a pre-opened FileChannel with
        // closeOnComplete): create and close it so nothing leaks when the body goes unwritten
        if (body == null) {
            try (WritableSource unwrittenBodySource = bodySourceFactory.create()) {
                // Resource release only; nothing is written
            } catch (Exception ignored) {
                // Best effort
            }
        }

        List<Header> headResponseHeaders = headers;

        if (!hasHeader("Content-Length")) {
            headResponseHeaders = new ArrayList<>(headers);
            headResponseHeaders.add(new Header("Content-Length", Long.toString(bodyLength())));
        }

        byte[] emptyBody = new byte[0];
        return new MicrohttpResponse(status, reason, headResponseHeaders, 0L,
                () -> new ByteBufferWritableSource(ByteBuffer.wrap(emptyBody)), emptyBody, false,
                bodyTerminationState);
    }

    public boolean streaming() {
        return streaming;
    }

    public boolean hasHeader(@NonNull String name) {
        for (Header header : headers) {
            if (header.name().equalsIgnoreCase(name)) {
                return true;
            }
        }
        return false;
    }

    static final byte @NonNull [] COLON_SPACE = ": ".getBytes(StandardCharsets.US_ASCII);
    static final byte @NonNull [] SPACE = " ".getBytes(StandardCharsets.US_ASCII);
    static final byte @NonNull [] CRLF = "\r\n".getBytes(StandardCharsets.US_ASCII);
    static final byte @NonNull [] CACHE_CONTROL_HEADER_NAME = "Cache-Control".getBytes(StandardCharsets.US_ASCII);
    static final byte @NonNull [] CONNECTION_HEADER_NAME = "Connection".getBytes(StandardCharsets.US_ASCII);
    static final byte @NonNull [] CONTENT_LENGTH_HEADER_NAME = "Content-Length".getBytes(StandardCharsets.US_ASCII);
    static final byte @NonNull [] CONTENT_TYPE_HEADER_NAME = "Content-Type".getBytes(StandardCharsets.US_ASCII);
    static final byte @NonNull [] DATE_HEADER_NAME = "Date".getBytes(StandardCharsets.US_ASCII);
    static final byte @NonNull [] ETAG_HEADER_NAME = "ETag".getBytes(StandardCharsets.US_ASCII);
    static final byte @NonNull [] LAST_MODIFIED_HEADER_NAME = "Last-Modified".getBytes(StandardCharsets.US_ASCII);
    static final byte @NonNull [] LOCATION_HEADER_NAME = "Location".getBytes(StandardCharsets.US_ASCII);
    static final byte @NonNull [] SERVER_HEADER_NAME = "Server".getBytes(StandardCharsets.US_ASCII);
    static final byte @NonNull [] SET_COOKIE_HEADER_NAME = "Set-Cookie".getBytes(StandardCharsets.US_ASCII);
    static final byte @NonNull [] VARY_HEADER_NAME = "Vary".getBytes(StandardCharsets.US_ASCII);

    public byte @NonNull [] serialize(@NonNull String version, @NonNull List<@NonNull Header> headers) {
        return serialize(version, headers, Integer.MAX_VALUE);
    }

    public byte @NonNull [] serialize(@NonNull String version, @NonNull List<@NonNull Header> headers,
                            int maximumSizeInBytes) {
        if (maximumSizeInBytes < 1)
            throw new IllegalArgumentException("Maximum serialized response size must be positive.");
        if (body == null)
            throw new IllegalStateException("Response body is not byte-array-backed.");
        if (body.length > maximumSizeInBytes)
            throw new IllegalArgumentException("Serialized response exceeds its configured size limit.");

        byte[] head = serializeHead(version, headers,
                maximumSizeInBytes - body.length);
        byte[] responseBody = body();
        byte[] result = Arrays.copyOf(head, head.length + responseBody.length);
        System.arraycopy(responseBody, 0, result, head.length, responseBody.length);
        return result;
    }

    byte @NonNull [] serializeHead(@NonNull String version, @NonNull List<@NonNull Header> headers) {
        return serializeHead(version, headers, Integer.MAX_VALUE);
    }

    private byte @NonNull [] serializeHead(@NonNull String version, @NonNull List<@NonNull Header> headers,
                                 int maximumSizeInBytes) {
        return prepareHead(version, headers, maximumSizeInBytes).toByteArray();
    }

    @NonNull HeadWriter prepareHead(@NonNull String version, @NonNull List<@NonNull Header> headers,
                                    int maximumSizeInBytes) {
        HeadWriter writer = new HeadWriter(
                initialHeadCapacity((long) headers.size() + this.headers.size()),
                maximumSizeInBytes);
        appendHead(version, headers, writer);
        return writer;
    }

    @NonNull WritableSource writableSource(byte @NonNull [] serializedHead) throws IOException {
        return writableSource(serializedHead, serializedHead.length, false);
    }

    @NonNull WritableSource writableSource(@NonNull HeadWriter head) throws IOException {
        return writableSource(head.bytes, head.size(), true);
    }

    private @NonNull WritableSource writableSource(byte @NonNull [] headBytes, int headSize,
                                                    boolean ownsHeadBytes) throws IOException {
        if ((body != null || bodySourceFactory instanceof BufferBody) && !streaming
                && bodyLength <= 32 * 1024 - headSize) {
            if (ownsHeadBytes && body != null && body.length >= 8 * 1024) {
                // Send the owned head and the stable body together without copying the entire payload.
                WritableSource pair = new HeadAndBodySource(ByteBuffer.wrap(headBytes, 0, headSize), ByteBuffer.wrap(body));
                return bodyTerminationState == null ? pair : new BodyTerminationWritableSource(pair, bodyTerminationState);
            }
            int length = headSize + (int) bodyLength;
            byte[] combined = ownsHeadBytes && headBytes.length >= length
                    ? headBytes : Arrays.copyOf(headBytes, length);
            if (body != null) {
                System.arraycopy(body, 0, combined, headSize, body.length);
            } else {
                ByteBuffer buffer = ((BufferBody) bodySourceFactory).buffer();
                // Absolute reads leave the original view available for another write.
                buffer.get(buffer.position(), combined, headSize, buffer.remaining());
            }
            WritableSource single = new ByteBufferWritableSource(ByteBuffer.wrap(combined, 0, length));
            return bodyTerminationState == null ? single : new BodyTerminationWritableSource(single, bodyTerminationState);
        }
        // A long-lived stream or file response should retain only the exact head.
        byte[] serializedHead = headSize == headBytes.length ? headBytes : Arrays.copyOf(headBytes, headSize);
        return new CompositeWritableSource(List.of(
                new ByteBufferWritableSource(ByteBuffer.wrap(serializedHead)),
                newBodySource()));
    }

    private static final class HeadAndBodySource implements WritableSource {
        private final @NonNull ByteBuffer @NonNull [] buffers;

        HeadAndBodySource(@NonNull ByteBuffer head, @NonNull ByteBuffer body) {
            buffers = new ByteBuffer[]{head, body};
        }

        @Override
        public long writeTo(@NonNull SocketChannel channel, long maxBytes) throws IOException {
            if (maxBytes <= 0 || !hasRemaining()) return 0;
            int headBytes = buffers[0].remaining();
            boolean gather = headBytes > 0 && maxBytes > headBytes;
            ByteBuffer last = maxBytes <= headBytes ? buffers[0] : buffers[1];
            long budget = gather ? maxBytes - headBytes : maxBytes;
            int limit = last.limit();
            last.limit(last.position() + (int) Math.min(budget, last.remaining()));
            try {
                return gather ? SocketChannelIo.writeGathering(channel, buffers, 0, 2)
                        : SocketChannelIo.write(channel, last);
            } finally {
                last.limit(limit);
            }
        }

        @Override
        public boolean hasRemaining() {
            return buffers[0].hasRemaining() || buffers[1].hasRemaining();
        }

        @Override
        public void close() {}
    }

    void closeStreamingBody(@NonNull StreamTerminationReason cancelationReason, @Nullable Throwable cause) throws IOException {
        if (!streaming) {
            return;
        }

        closeBody(cancelationReason, cause);
    }

    void closeBody(@NonNull StreamTerminationReason cancelationReason, @Nullable Throwable cause) throws IOException {
        WritableSource source = newBodySource();
        source.close(cancelationReason, cause);
    }

    void reserveBodyTermination(@NonNull StreamTerminationReason reason, @Nullable Throwable cause) {
        if (bodyTerminationState != null)
            bodyTerminationState.reserve(reason, cause);
    }

    void deliverBodyTermination() {
        if (bodyTerminationState != null)
            bodyTerminationState.deliver();
    }

    private @NonNull WritableSource newBodySource() throws IOException {
        WritableSource source = bodySourceFactory.create();
        return bodyTerminationState == null ? source : new BodyTerminationWritableSource(source, bodyTerminationState);
    }

    private void appendHead(@NonNull String version, @NonNull List<@NonNull Header> headers, @NonNull HeadWriter writer) {
        writer.writeAscii(version);
        writer.write(SPACE);
        writer.writeAscii(Integer.toString(status));
        writer.write(SPACE);
        writer.writeLatin1(reason);
        writer.write(CRLF);
        appendHeaders(writer, headers);
        appendHeaders(writer, this.headers);
        writer.write(CRLF);
    }

    private static void appendHeaders(@NonNull HeadWriter writer, @NonNull List<@NonNull Header> headers) {
        for (Header header : headers) {
            validateHeaderForSerialization(header);
            writeHeaderName(writer, header.name());
            writer.write(COLON_SPACE);
            writer.writeLatin1(header.value());
            writer.write(CRLF);
        }
    }

    private static void validateHeaderForSerialization(@NonNull Header header) {
        requireNonNull(header);
        String name = requireNonNull(header.name());
        String value = requireNonNull(header.value());

        if (name.isEmpty())
            throw new IllegalArgumentException("Response header name must not be empty.");
        for (int index = 0; index < name.length(); index++) {
            if (!isHeaderNameCharacter(name.charAt(index)))
                throw new IllegalArgumentException(
                    "Response header name contains an illegal character.");
        }
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            // RFC 9110 permits obs-text (0x80-0xFF) in field values.  Reject
            // C0 controls other than HTAB, DEL, and characters that cannot be
            // represented by the Latin-1 wire writer.
            if (character > 0xFF || character == 0x7F
                || (character < 0x20 && character != '\t'))
                throw new IllegalArgumentException(
                    "Response header value contains an illegal control character.");
        }
    }

    private static boolean isHeaderNameCharacter(char character) {
        if ((character >= 'A' && character <= 'Z')
            || (character >= 'a' && character <= 'z')
            || (character >= '0' && character <= '9'))
            return true;

        return switch (character) {
            case '!', '#', '$', '%', '&', '\'', '*', '+', '-', '.', '^', '_', '`', '|', '~' -> true;
            default -> false;
        };
    }

    private static void writeHeaderName(@NonNull HeadWriter writer, @NonNull String name) {
        switch (name) {
            case "Cache-Control" -> writer.write(CACHE_CONTROL_HEADER_NAME);
            case "Connection" -> writer.write(CONNECTION_HEADER_NAME);
            case "Content-Length" -> writer.write(CONTENT_LENGTH_HEADER_NAME);
            case "Content-Type" -> writer.write(CONTENT_TYPE_HEADER_NAME);
            case "Date" -> writer.write(DATE_HEADER_NAME);
            case "ETag" -> writer.write(ETAG_HEADER_NAME);
            case "Last-Modified" -> writer.write(LAST_MODIFIED_HEADER_NAME);
            case "Location" -> writer.write(LOCATION_HEADER_NAME);
            case "Server" -> writer.write(SERVER_HEADER_NAME);
            case "Set-Cookie" -> writer.write(SET_COOKIE_HEADER_NAME);
            case "Vary" -> writer.write(VARY_HEADER_NAME);
            default -> writer.writeAscii(name);
        }
    }

    private static int initialHeadCapacity(long headerCount) {
        return (int) Math.min(8192L, 96L + (Math.max(0L, headerCount) * 32L));
    }

    static final class HeadWriter {
        private byte @NonNull [] bytes;
        private int size;
        private final int maximumSize;

        private HeadWriter(int initialCapacity, int maximumSize) {
            if (maximumSize < 0)
                throw new IllegalArgumentException("Maximum response-head size must not be negative.");
            this.maximumSize = maximumSize;
            this.bytes = new byte[Math.min(maximumSize,
                    Math.max(64, initialCapacity))];
        }

        private void write(byte @NonNull [] bytes) {
            ensureCapacity(bytes.length);
            writeUnchecked(bytes);
        }

        private void writeUnchecked(byte @NonNull [] bytes) {
            System.arraycopy(bytes, 0, this.bytes, this.size, bytes.length);
            this.size += bytes.length;
        }

        private void writeAscii(@NonNull String value) {
            for (int i = 0; i < value.length(); i++) {
                if (value.charAt(i) > 0x7F) {
                    write(value.getBytes(StandardCharsets.US_ASCII));
                    return;
                }
            }

            ensureCapacity(value.length());
            writeLowBytesUnchecked(value);
        }

        private void writeLatin1(@NonNull String value) {
            for (int i = 0; i < value.length(); i++) {
                if (value.charAt(i) > 0xFF) {
                    write(value.getBytes(StandardCharsets.ISO_8859_1));
                    return;
                }
            }

            ensureCapacity(value.length());
            writeLowBytesUnchecked(value);
        }

        @SuppressWarnings("deprecation")
        private void writeLowBytesUnchecked(@NonNull String value) {
            value.getBytes(0, value.length(), this.bytes, this.size);
            this.size += value.length();
        }

        private void ensureCapacity(int additionalBytes) {
            long requiredCapacity = (long) this.size + additionalBytes;

            if (requiredCapacity > this.maximumSize)
                throw new IllegalArgumentException("Serialized response exceeds its configured size limit.");

            if (requiredCapacity <= this.bytes.length)
                return;

            int newCapacity = this.bytes.length;

            while ((long) newCapacity < requiredCapacity) {
                int doubled = newCapacity <= Integer.MAX_VALUE / 2
                        ? newCapacity * 2 : Integer.MAX_VALUE;
                newCapacity = Math.min(this.maximumSize,
                        Math.max((int) requiredCapacity, doubled));
            }

            this.bytes = Arrays.copyOf(this.bytes, newCapacity);
        }

        int size() {
            return size;
        }

        private byte @NonNull [] toByteArray() {
            return Arrays.copyOf(this.bytes, this.size);
        }
    }

    private record BufferBody(@NonNull ByteBuffer buffer) implements BodySourceFactory {
        @Override
        public @NonNull WritableSource create() {
            return new ByteBufferWritableSource(buffer);
        }
    }

    @FunctionalInterface
    interface BodySourceFactory {
        @NonNull WritableSource create() throws IOException;
    }

    /**
     * Receives the exactly-once terminal outcome of a non-streaming response body.
     */
    @FunctionalInterface
    public interface BodyTerminationListener {
        void didTerminate(@NonNull StreamTerminationReason reason, @Nullable Throwable cause);
    }

    private record BodyTermination(@NonNull StreamTerminationReason reason, @Nullable Throwable cause) {
        private BodyTermination {
            requireNonNull(reason);
        }
    }

    private static final class BodyTerminationState {
        private final @NonNull BodyTerminationListener listener;
        private final @NonNull AtomicReference<@Nullable BodyTermination> termination;
        private final @NonNull AtomicBoolean delivered;

        private BodyTerminationState(@NonNull BodyTerminationListener listener) {
            this.listener = requireNonNull(listener);
            this.termination = new AtomicReference<>();
            this.delivered = new AtomicBoolean();
        }

        private void reserve(@NonNull StreamTerminationReason reason, @Nullable Throwable cause) {
            termination.compareAndSet(null, new BodyTermination(reason, cause));
        }

        private void deliver() {
            BodyTermination termination = this.termination.get();

            if (termination != null && delivered.compareAndSet(false, true))
                listener.didTerminate(termination.reason(), termination.cause());
        }
    }

    private static final class BodyTerminationWritableSource implements WritableSource {
        private final @NonNull WritableSource delegate;
        private final @NonNull BodyTerminationState terminationState;
        private final @NonNull AtomicBoolean closed;

        private BodyTerminationWritableSource(@NonNull WritableSource delegate,
                                               @NonNull BodyTerminationState terminationState) {
            this.delegate = requireNonNull(delegate);
            this.terminationState = requireNonNull(terminationState);
            this.closed = new AtomicBoolean();
        }

        @Override
        public void start() throws IOException {
            delegate.start();
        }

        @Override
        public void writeReadyCallback(@NonNull Runnable callback) {
            delegate.writeReadyCallback(callback);
        }

        @Override
        public long writeTo(@NonNull SocketChannel socketChannel, long maxBytes) throws IOException {
            return delegate.writeTo(socketChannel, maxBytes);
        }

        @Override
        public boolean hasRemaining() {
            return delegate.hasRemaining();
        }

        @Override
        public boolean isReadyToWrite() {
            return delegate.isReadyToWrite();
        }

        @Override
        public void close() throws IOException {
            if (!closed.compareAndSet(false, true))
                return;

            try {
                delegate.close();
            } catch (IOException | RuntimeException | Error throwable) {
                terminationState.reserve(StreamTerminationReason.WRITE_FAILED, throwable);
                throw throwable;
            }
        }

        @Override
        public void close(@Nullable StreamTerminationReason reason, @Nullable Throwable cause) throws IOException {
            if (reason == null) {
                close();
                return;
            }

            if (!closed.compareAndSet(false, true))
                return;

            Throwable closeFailure = null;

            try {
                delegate.close(reason, cause);
            } catch (IOException | RuntimeException | Error throwable) {
                closeFailure = throwable;
                throw throwable;
            } finally {
                terminationState.reserve(reason, cause == null ? closeFailure : cause);
            }
        }
    }
}
