package com.keithfell.noted.personal;

import java.io.*;
import java.nio.file.Files;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class ChunkUploadTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();

    @Test public void checksOffsetsTokensAndUtf8SizeBeforeFinalizing() throws Exception {
        ChunkUpload upload = new ChunkUpload(folder.getRoot(), "a", 5);
        upload.append("a", 0, "👠");
        assertThrows(IOException.class, () -> upload.append("b", 4, "x"));
        assertThrows(IOException.class, () -> upload.append("a", 2, "x"));
        assertThrows(IOException.class, () -> upload.append("a", 4, "é"));
        assertThrows(IOException.class, () -> upload.finish("a", 5));
        upload.append("a", 4, "x");
        assertEquals("👠x", new String(Files.readAllBytes(upload.finish("a", 5).toPath()), java.nio.charset.StandardCharsets.UTF_8));
        upload.discard();
    }

    @Test public void verifiesExpandedBackupAndRefusesOversizedSourceBeforeOpeningDestination() throws Exception {
        File file = folder.newFile();
        try (RandomAccessFile data = new RandomAccessFile(file, "rw")) {
            data.setLength(NotebookPayloadReader.MAX_BYTES + 1L);
            assertEquals(file.length(), BackupTransfer.copyAndVerify(file,
                OutputStream::nullOutputStream, () -> new FileInputStream(file)));
            data.setLength(BackupTransfer.MAX_BYTES + 1L);
            assertThrows(IOException.class, () -> BackupTransfer.copyAndVerify(file,
                () -> { throw new AssertionError(); }, () -> new FileInputStream(file)));
        }
    }
}
