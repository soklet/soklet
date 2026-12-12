package com.soklet.internal.microhttp;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * ByteTokenizer is an expandable, first-in first-out byte array that supports tokenization.
 * Bytes are added at the tail and tokenization occurs at the head.
 */
class ByteTokenizer {
    private static final int MAX_IDLE_CAPACITY = 8 * 1024;
    private byte @NonNull [] array = new byte[0];
    private int base;
    private int position;
    private int size;
    private long totalBytesAdded;
    // Only used for a partially read fixed-length body. At this point all delimiters
    // have already been parsed, so the body tail need not share the tokenizer array.
    private @Nullable ByteMerger bodyTail;
    // The HTTP parser alternates between SPACE and CRLF at the same position.
    // Remember both searches so fragmented tokens only scan newly added bytes.
    private final @NonNull List<@NonNull DelimiterSearch> delimiterSearches = new ArrayList<>(2);

    int size() {
        return size - base + tailLength();
    }

    /**
     * Monotonic count of all bytes ever added to this tokenizer, unaffected by tokenization or
     * compaction. Lets callers detect whether NEW bytes arrived during a window by comparing
     * against an earlier snapshot of this value.
     */
    long totalBytesAdded() {
        return totalBytesAdded;
    }

    int capacity() {
        return Math.toIntExact(array.length + (bodyTail == null ? 0L : bodyTail.capacity()));
    }

    int remaining() {
        return size - position + tailLength();
    }

    int position() {
        return position - base;
    }

    void compact() {
        delimiterSearches.clear();
        if (position == size) {
            // A large request must not pin its peak buffer for the lifetime of a
            // keep-alive connection. Only discard storage when no pipelined bytes remain.
            if (array.length > MAX_IDLE_CAPACITY)
                array = new byte[0];
            base = 0;
            position = 0;
            size = 0;
            return;
        }

        int unread = size - position;
        if (array.length > MAX_IDLE_CAPACITY && unread < array.length / 2) {
            byte[] reduced = new byte[Math.max(MAX_IDLE_CAPACITY, unread)];
            System.arraycopy(array, position, reduced, 0, unread);
            array = reduced;
            base = 0;
            position = 0;
            size = unread;
            return;
        }

        base = position;

        if (base > array.length / 2) {
            compactInPlace();
        }
    }

    void add(@NonNull ByteBuffer buffer) {
        if (bodyTail != null)
            throw new IllegalStateException("Continue the pending fixed-length body through readBody.");
        int bufferLen = buffer.remaining();
        if (array.length - size < bufferLen) {
            compactInPlace();
        }
        if (array.length - size < bufferLen) {
            array = Arrays.copyOf(array, expandedCapacity(array.length, size, bufferLen));
        }
        buffer.get(array, size, bufferLen);
        size += bufferLen;
        totalBytesAdded += bufferLen;
    }

    private int tailLength() {
        return bodyTail == null ? 0 : Math.toIntExact(bodyTail.sumOfLengths());
    }

    private void copyBuffered(int start, byte @NonNull [] destination, int count) {
        int prefix = Math.min(size - start, count);
        System.arraycopy(array, start, destination, 0, prefix);
        if (count > prefix && bodyTail != null)
            bodyTail.copyPrefix(destination, prefix, count - prefix);
    }

    // Allocate the final array only once every byte has arrived. Until then, avoid
    // repeated growth copies and keep the raw request available for timeout capture.
    byte @Nullable [] readBody(int length, @NonNull ByteBuffer input) {
        int buffered = remaining();
        int needed = length - buffered;
        if (needed > input.remaining()) {
            // add() can reclaim a consumed predecessor before growing the buffer.
            int retained = size - base;
            if (bodyTail == null && (input.remaining() <= array.length - retained
                    || input.remaining() <= MAX_IDLE_CAPACITY - retained)) {
                add(input);
            } else if (input.hasRemaining()) {
                if (bodyTail == null) {
                    compactInPlace();
                    bodyTail = new ByteMerger();
                }
                totalBytesAdded += input.remaining();
                bodyTail.add(input);
            }
            return null;
        }

        byte[] body = new byte[length];
        copyBuffered(position, body, buffered);
        bodyTail = null;
        input.get(body, buffered, needed);
        totalBytesAdded += needed;
        position = size;
        compact();
        return body;
    }

    @NonNull CapturedPrefix capturePrefixAndRelease(int endExclusive, int maximumBytes) {
        if (endExclusive < base || endExclusive > size + tailLength()) {
            throw new IllegalArgumentException("Capture boundary is outside the buffered request.");
        }
        if (maximumBytes < 0) {
            throw new IllegalArgumentException("Maximum capture size must not be negative.");
        }

        int observedByteCount = endExclusive - base;
        int capturedByteCount = Math.min(observedByteCount, maximumBytes);
        byte[] capturedBytes = new byte[capturedByteCount];
        copyBuffered(base, capturedBytes, capturedByteCount);

        clear();

        return new CapturedPrefix(capturedBytes, observedByteCount,
                capturedByteCount < observedByteCount);
    }

    void clear() {
        array = new byte[0];
        bodyTail = null;
        base = 0;
        position = 0;
        size = 0;
        delimiterSearches.clear();
    }

    byte @Nullable [] next(int length) {
        if (size - position < length) {
            return null;
        }
        byte[] result = Arrays.copyOfRange(array, position, position + length);
        position += length;
        return result;
    }

    byte @Nullable [] next(byte @NonNull [] delimiter) {
        int index = indexOf(delimiter);
        if (index < 0) {
            return null;
        }
        byte[] result = Arrays.copyOfRange(array, position, index);
        position = index + delimiter.length;
        return result;
    }

    @Nullable
    String nextAsciiString(byte @NonNull [] delimiter, @NonNull String field) {
        int index = indexOf(delimiter);
        if (index < 0) {
            return null;
        }

        for (int i = position; i < index; i++) {
            if ((array[i] & 0x80) != 0) {
                throw new MalformedRequestException("non-ascii " + field);
            }
        }

        String result = string(position, index, StandardCharsets.US_ASCII);
        position = index + delimiter.length;
        return result;
    }

    int nextLength(byte @NonNull [] delimiter) {
        int index = indexOf(delimiter);
        if (index < 0) {
            return -1;
        }

        int result = index - position;
        position = index + delimiter.length;
        return result;
    }

    int rawPosition() {
        return position;
    }

    byte rawByte(int index) {
        return array[index];
    }

    void copyTo(int requestOffset, byte @NonNull [] destination, int offset, int count) {
        System.arraycopy(array, base + requestOffset, destination, offset, count);
    }

    void appendTo(@NonNull ByteMerger merger, int count) {
        merger.add(array, position, count);
    }

    @NonNull String string(int startInclusive, int endExclusive, @NonNull Charset charset) {
        return new String(array, startInclusive, endExclusive - startInclusive, charset);
    }

    boolean asciiEquals(int startInclusive, int endExclusive, @NonNull String value) {
        int length = endExclusive - startInclusive;
        if (value.length() != length) {
            return false;
        }

        for (int i = 0; i < length; i++) {
            if ((array[startInclusive + i] & 0xFF) != value.charAt(i)) {
                return false;
            }
        }

        return true;
    }

    void advanceTo(int index) {
        position = index;
    }

    int indexOf(byte @NonNull [] delimiter) {
        if (delimiter.length == 0)
            return position;

        DelimiterSearch search = null;
        for (DelimiterSearch candidate : delimiterSearches) {
            if (Arrays.equals(candidate.delimiter, delimiter)) {
                search = candidate;
                break;
            }
        }
        // Other tokenizer callers may use arbitrary delimiters; keep the cache bounded.
        if (search == null && delimiterSearches.size() < 2) {
            search = new DelimiterSearch(delimiter);
            delimiterSearches.add(search);
        }

        int searchStart = position;
        if (search != null && search.position == position) {
            if (search.foundIndex >= 0)
                return search.foundIndex;
            searchStart = search.nextSearchPosition;
        }

        for (int i = searchStart; i <= size - delimiter.length; i++) {
            if (Arrays.equals(delimiter, 0, delimiter.length, array, i, i + delimiter.length)) {
                if (search != null) {
                    search.position = position;
                    search.foundIndex = i;
                }
                return i;
            }
        }
        if (search != null) {
            search.position = position;
            search.foundIndex = -1;
            // A delimiter may straddle the next read: keep its incomplete suffix.
            search.nextSearchPosition = Math.max(position, size - delimiter.length + 1);
        }
        return -1;
    }

    private static final class DelimiterSearch {
        private final byte @NonNull [] delimiter;
        private int position = -1;
        private int nextSearchPosition;
        private int foundIndex = -1;

        private DelimiterSearch(byte @NonNull [] delimiter) {
            this.delimiter = delimiter.clone();
        }
    }

    private void compactInPlace() {
        if (base == 0) {
            return;
        }

        delimiterSearches.clear();

        int newSize = size - base;
        int newPosition = position - base;
        System.arraycopy(array, base, array, 0, newSize);
        base = 0;
        position = newPosition;
        size = newSize;
    }

    static int expandedCapacity(int currentCapacity, int currentSize, int additionalBytes) {
        if (currentCapacity < 0 || currentSize < 0 || additionalBytes < 0) {
            throw new IllegalArgumentException("Capacity, size, and additional bytes must be >= 0.");
        }

        long requiredCapacity = (long) currentSize + additionalBytes;
        if (requiredCapacity > Integer.MAX_VALUE) {
            throw new RequestTooLargeException();
        }

        int doubledCapacity = currentCapacity <= Integer.MAX_VALUE / 2
                ? currentCapacity * 2
                : Integer.MAX_VALUE;
        return Math.max((int) requiredCapacity, doubledCapacity);
    }

    record CapturedPrefix(byte @NonNull [] bytes, long observedByteCount, boolean truncated) {
    }

}
