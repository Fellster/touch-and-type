package com.keithfell.noted.personal;

import org.junit.Test;
import static org.junit.Assert.*;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

public class NotebookPayloadReaderTest {
    @Test public void reopensLargeMediaNotebookThroughBoundedRows() throws Exception {
        String original = "{\"photo\":\"" + "A".repeat(5 * 1024 * 1024) + "\"}";
        byte[] bytes = original.getBytes(StandardCharsets.UTF_8);
        int[] calls = {0};
        assertEquals(original, NotebookPayloadReader.read(bytes.length, (offset, count) -> {
            assertTrue(count <= 128 * 1024);
            calls[0]++;
            return Arrays.copyOfRange(bytes, (int) offset, (int) offset + count);
        }));
        assertTrue(calls[0] > 40);
    }
    @Test public void preservesUnicodeSplitAcrossByteBoundaries() throws Exception {
        String text = "x".repeat(NotebookPayloadReader.CHUNK_BYTES - 1) + "👠é日本語";
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        assertEquals(text, NotebookPayloadReader.read(bytes.length,
            (offset, count) -> Arrays.copyOfRange(bytes, (int) offset, (int) offset + count)));
    }
    @Test public void rejectsMissingTruncatedAndOversizedReads() throws Exception {
        for (long size : new long[]{0, -1, NotebookPayloadReader.MAX_BYTES + 1L}) {
            try { NotebookPayloadReader.read(size, (offset, count) -> { fail("Must not read invalid size"); return null; }); fail(); }
            catch (IllegalArgumentException expected) {}
        }
        for (byte[] chunk : new byte[][]{null, new byte[9], new byte[11]}) {
            try { NotebookPayloadReader.read(10, (offset, count) -> chunk); fail(); }
            catch (IllegalStateException expected) {}
        }
    }
    @Test public void rejectsMalformedUtf8RatherThanReplacingData() throws Exception {
        try { NotebookPayloadReader.read(1, (offset, count) -> new byte[]{(byte) 0xc3}); fail(); }
        catch (java.nio.charset.CharacterCodingException expected) {}
    }
}
