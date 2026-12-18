package com.keithfell.noted.personal;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** One private, ordered upload. Only a completed, synced file can reach the picker. */
final class ChunkUpload {
    private final File part;
    private final String token;
    private final int limit;
    private int written;

    ChunkUpload(File directory, String token, int limit) throws IOException {
        this.token = token;
        this.limit = limit;
        part = File.createTempFile("noted-", ".part", directory);
    }

    void append(String id, int offset, String text) throws IOException {
        if (!token.equals(id) || offset != written || text == null || text.isEmpty()
                || text.length() > NotebookPayloadReader.CHUNK_BYTES)
            throw new IOException("Invalid chunk");
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > limit - written) throw new IOException("Size limit exceeded");
        try (FileOutputStream out = new FileOutputStream(part, true)) {
            out.write(bytes);
        }
        written += bytes.length;
    }

    File finish(String id, int expected) throws IOException {
        if (!token.equals(id) || written == 0 || written != expected || part.length() != written)
            throw new IOException("Incomplete upload");
        try (FileOutputStream out = new FileOutputStream(part, true)) {
            out.getFD().sync();
        }
        return part;
    }

    void discard() { part.delete(); }
}
