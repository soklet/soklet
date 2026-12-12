package com.soklet.internal.microhttp;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * Accumulates byte arrays, coalescing small fragments so chunk framing cannot
 * amplify retained heap into one object and list entry per payload byte.
 */
class ByteMerger {

    private static final int BLOCK_SIZE = 8192;
    private final @NonNull List<byte @NonNull []> arrays = new ArrayList<>();
    private byte @Nullable [] pending;
    private int pendingLength;
    private long size;

    void add(byte @NonNull [] array) {
        if (pending == null && array.length >= BLOCK_SIZE) {
            arrays.add(array);
            size += array.length;
            return;
        }
        add(array, 0, array.length);
    }

    // The source is reusable tokenizer storage. Only retain our own copies.
    void add(byte @NonNull [] array, int offset, int count) {
        size += count;
        while (count > 0) {
            if (pending == null)
                pending = new byte[BLOCK_SIZE];
            int length = Math.min(count, BLOCK_SIZE - pendingLength);
            System.arraycopy(array, offset, pending, pendingLength, length);
            offset += length;
            count -= length;
            pendingLength += length;
            if (pendingLength == BLOCK_SIZE) {
                arrays.add(pending);
                pending = null;
                pendingLength = 0;
            }
        }
    }

    void add(@NonNull ByteBuffer input) {
        size += input.remaining();
        while (input.hasRemaining()) {
            if (pending == null)
                pending = new byte[Math.max(BLOCK_SIZE, input.remaining())];
            int length = Math.min(input.remaining(), pending.length - pendingLength);
            input.get(pending, pendingLength, length);
            pendingLength += length;
            if (pendingLength == pending.length) {
                arrays.add(pending);
                pending = null;
                pendingLength = 0;
            }
        }
    }

    byte @NonNull [] merge() {
        if (size > Integer.MAX_VALUE)
            throw new IllegalStateException("Merged byte array length exceeds maximum supported size.");
        return merge(Integer.MAX_VALUE);
    }

    byte @NonNull [] merge(int maxLength) {
        if (maxLength < 0)
            throw new IllegalArgumentException("Maximum length must be >= 0.");
        if (size > maxLength)
            throw new RequestTooLargeException();
        byte[] result = new byte[Math.toIntExact(size)];
        copyPrefix(result, 0, result.length);
        return result;
    }

    void copyPrefix(byte @NonNull [] destination, int offset, int count) {
        if (count < 0 || count > size)
            throw new IllegalArgumentException("Prefix length is outside the buffered bytes.");
        for (byte[] array : arrays) {
            System.arraycopy(array, 0, destination, offset, Math.min(array.length, count));
            if (count <= array.length)
                return;
            count -= array.length;
            offset += array.length;
        }
        if (count > 0 && pending != null)
            System.arraycopy(pending, 0, destination, offset, count);
    }

    long capacity() {
        return size + (pending == null ? 0 : pending.length - pendingLength);
    }

    long sumOfLengths() {
        return size;
    }
}
