package com.keithfell.noted.personal;

import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/** Reassemble bounded SQLite byte slices without a notebook-sized cursor row. */
final class NotebookPayloadReader {
    static final int CHUNK_BYTES = 128 * 1024;
    static final int MAX_BYTES = 64 * 1024 * 1024;
    interface Source { byte[] read(long offset, int count) throws Exception; }

    static String read(long length, Source source) throws Exception {
        if (length <= 0 || length > MAX_BYTES) throw new IllegalArgumentException("Invalid notebook size");
        byte[] payload = new byte[(int) length];
        for (int offset = 0; offset < payload.length;) {
            int count = Math.min(CHUNK_BYTES, payload.length - offset);
            byte[] chunk = source.read(offset, count);
            if (chunk == null || chunk.length != count) throw new IllegalStateException("Incomplete notebook read");
            System.arraycopy(chunk, 0, payload, offset, count);
            offset += count;
        }
        return StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(payload)).toString();
    }
}
