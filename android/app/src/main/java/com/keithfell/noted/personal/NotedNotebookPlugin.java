package com.keithfell.noted.personal;

import android.app.Activity;
import android.util.Base64;
import android.util.JsonReader;
import android.util.JsonToken;
import android.content.Intent;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import java.io.File;
import android.provider.DocumentsContract;
import androidx.activity.result.ActivityResult;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.io.DataInputStream;
import java.io.FileInputStream;
import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.io.IOException;
import java.util.UUID;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;

/** App-private, transactional SQLite; file transfers only through Android's user-selected document picker. */
@CapacitorPlugin(name = "NotedNotebook")
public class NotedNotebookPlugin extends Plugin {
    private static final int MAX_BYTES = NotebookPayloadReader.MAX_BYTES;
    private ChunkUpload backupUpload, notebookUpload;
    private String readToken;
    private InputStream incoming;
    private int position, readLimit, readRevision;

    private void endRead() {
        if (incoming != null) try { incoming.close(); } catch (IOException ignored) {}
        incoming = null;
        readToken = null;
    }

    private String beginRead(InputStream stream, int limit, int revision) {
        endRead();
        incoming = stream;
        readLimit = limit;
        readRevision = revision;
        position = 0;
        readToken = UUID.randomUUID().toString();
        return readToken;
    }

    @PluginMethod public synchronized void closeRead(PluginCall call) {
        if (readToken != null && readToken.equals(call.getString("token"))) endRead();
        call.resolve();
    }

    // Read provider bytes on the bridge thread. For SQLite each slice must
    // belong to the same revision, without holding a transaction across calls.
    @PluginMethod public synchronized void readChunk(PluginCall call) {
        if (readToken == null || !readToken.equals(call.getString("token"))) {
            call.reject("Transfer expired. Try again."); return;
        }
        try {
            byte[] block;
            int count;
            boolean done;
            if (incoming != null) {
                block = new byte[NotebookPayloadReader.CHUNK_BYTES];
                count = incoming.read(block);
                done = count == -1;
                if (done) count = 0;
                if (position + count > readLimit) throw new IOException();
            } else {
                count = Math.min(NotebookPayloadReader.CHUNK_BYTES, readLimit - position);
                try (Cursor row = database().rawQuery(
                        "SELECT substr(CAST(payload AS BLOB), ?, ?) FROM notebook WHERE id=1 AND revision=?",
                        new String[]{String.valueOf(position + 1), String.valueOf(count), String.valueOf(readRevision)})) {
                    if (!row.moveToFirst()) throw new IOException();
                    block = row.getBlob(0);
                    if (block.length != count) throw new IOException();
                }
                done = position + count == readLimit;
            }
            position += count;
            JSObject result = new JSObject();
            result.put("data", Base64.encodeToString(block, 0, count, Base64.NO_WRAP));
            result.put("done", done);
            if (done) endRead();
            call.resolve(result);
        } catch (Exception e) {
            endRead();
            call.reject("Could not read the complete file. Your notebook is unchanged.");
        }
    }

    @PluginMethod public synchronized void append(PluginCall call) {
        boolean backup = Boolean.TRUE.equals(call.getBoolean("backup"));
        int offset = call.getInt("offset", -1);
        String token = call.getString("token");
        ChunkUpload upload = backup ? backupUpload : notebookUpload;
        try {
            if (offset == 0) {
                if (upload != null) upload.discard();
                upload = new ChunkUpload(getContext().getCacheDir(), token,
                        backup ? BackupTransfer.MAX_BYTES : MAX_BYTES);
                if (backup) backupUpload = upload;
                else notebookUpload = upload;
            }
            if (upload == null) throw new IOException();
            upload.append(token, offset, call.getString("text"));
            call.resolve();
        } catch (Exception e) {
            if (upload != null) upload.discard();
            call.reject("Incomplete transfer. Check phone storage. No records were changed.");
        }
    }
    private SQLiteDatabase db;
    private volatile boolean exportInProgress;
    private File stagedBackup() { return new File(getContext().getFilesDir(), "pending-noted-backup.json"); }
    @Override protected Bundle saveInstanceState() {
        if (!exportInProgress) return super.saveInstanceState();
        Bundle state = new Bundle(); state.putBoolean("backupPending", true); return state;
    }
    @Override protected void restoreState(Bundle state) {
        exportInProgress = state != null && state.getBoolean("backupPending", false);
    }
    private synchronized SQLiteDatabase database() {
        if (db == null) {
            db = getContext().openOrCreateDatabase("noted-personal.db", 0, null);
            db.execSQL("CREATE TABLE IF NOT EXISTS notebook (id INTEGER PRIMARY KEY CHECK(id = 1), revision INTEGER NOT NULL, payload TEXT NOT NULL)");
        }
        return db;
    }
    @PluginMethod public synchronized void load(PluginCall call) {
        SQLiteDatabase sql = null;
        boolean reading = false;
        try {
            sql = database();
            sql.beginTransactionNonExclusive(); reading = true;
            JSObject result = new JSObject();
            try (Cursor cursor = sql.rawQuery("SELECT revision, length(CAST(payload AS BLOB)) FROM notebook WHERE id = 1", null)) {
                if (cursor.moveToFirst()) {
                    result.put("revision", cursor.getInt(0));
                    long size = cursor.getLong(1);
                    if (size <= 0 || size > MAX_BYTES) throw new IOException();
                    if (size <= NotebookPayloadReader.CHUNK_BYTES)
                        result.put("payload", readPayload(sql, size));
                    else result.put("token", beginRead(null, (int) size, cursor.getInt(0)));
                } else { result.put("revision", 0); result.put("payload", JSONObject.NULL); }
            }
            sql.endTransaction(); reading = false;
            call.resolve(result);
        } catch (Exception e) { call.reject("Could not open your notebook. Do not uninstall Noted or clear its storage; your saved notebook may still be recoverable."); }
        finally { if (reading && sql != null) sql.endTransaction(); }
    }
    // Never return the full media-bearing TEXT through CursorWindow. Existing rows
    // stay untouched; byte slices also preserve UTF-8 characters across boundaries.
    static String readPayload(SQLiteDatabase sql, long bytes) throws Exception {
        return NotebookPayloadReader.read(bytes, (offset, count) -> {
            try (Cursor part = sql.rawQuery(
                "SELECT substr(CAST(payload AS BLOB), ?, ?) FROM notebook WHERE id = 1",
                new String[]{Long.toString(offset + 1), Integer.toString(count)})) {
                if (!part.moveToFirst()) throw new IllegalStateException("Missing notebook");
                return part.getBlob(0);
            }
        });
    }
    @PluginMethod public synchronized void save(PluginCall call) {
        String payload = call.getString("payload");
        Integer expected = call.getInt("revision");
        SQLiteDatabase sql = null;
        boolean transaction = false;
        try {
            if (expected == null) throw new IOException();
            byte[] bytes;
            if (payload != null) bytes = payload.getBytes(StandardCharsets.UTF_8);
            else {
                File part = notebookUpload.finish(call.getString("token"), call.getInt("bytes", -1));
                bytes = new byte[(int) part.length()];
                try (DataInputStream in = new DataInputStream(new FileInputStream(part))) {
                    in.readFully(bytes);
                } finally { notebookUpload.discard(); }
            }
            if (bytes.length > MAX_BYTES) throw new IOException();
            // The web layer validates the schema. Check the required structure
            // without materializing a second native object graph of all media.
            try (JsonReader reader = new JsonReader(new InputStreamReader(
                    new ByteArrayInputStream(bytes), StandardCharsets.UTF_8))) {
                int fields = 0;
                reader.beginObject();
                while (reader.hasNext()) {
                    String key = reader.nextName();
                    if (reader.peek() == JsonToken.BEGIN_ARRAY) {
                        if ("customers".equals(key)) fields |= 1;
                        if ("todos".equals(key)) fields |= 2;
                        if ("media".equals(key)) fields |= 4;
                    } else if ("settings".equals(key) && reader.peek() == JsonToken.BEGIN_OBJECT) fields |= 8;
                    reader.skipValue();
                }
                reader.endObject();
                if (fields != 15 || reader.peek() != JsonToken.END_DOCUMENT) throw new IOException();
            }
            sql = database(); sql.beginTransaction(); transaction = true;
            int revision = 0;
            try (Cursor cursor = sql.rawQuery("SELECT revision FROM notebook WHERE id = 1", null)) {
                if (cursor.moveToFirst()) revision = cursor.getInt(0);
            }
            if (revision != expected) throw new IllegalStateException("Another copy changed this notebook. Reopen it before saving.");
            sql.execSQL("INSERT OR REPLACE INTO notebook(id, revision, payload) VALUES(1, ?, CAST(? AS TEXT))",
                    new Object[]{revision + 1, bytes});
            sql.setTransactionSuccessful();
            // Commit before reporting success to the UI.
            sql.endTransaction(); transaction = false;
            JSObject result = new JSObject(); result.put("revision", revision + 1); call.resolve(result);
        } catch (Exception e) {
            call.reject(e instanceof IllegalStateException ? e.getMessage() : "Could not save. Check available phone storage. Your previous notebook is preserved.");
        } finally { if (transaction && sql != null) sql.endTransaction(); }
    }
    @PluginMethod public synchronized void exportFile(PluginCall call) {
        if (exportInProgress) { call.reject("Finish the current backup first."); return; }
        String text = call.getString("text");
        try {
            if (text == null) {
                File part = backupUpload.finish(call.getString("token"), call.getInt("bytes", -1));
                if (!part.renameTo(stagedBackup())) throw new IOException();
                backupUpload = null;
            } else {
                JSONObject backup = new JSONObject(text);
                if (!"noted-personal".equals(backup.getString("format"))
                        || backup.getInt("version") != 1 || backup.getString("payload").isEmpty()) throw new IOException();
                BackupTransfer.stage(stagedBackup(), text);
            }
        } catch (Exception e) { call.reject("Could not prepare a complete backup. Your notebook is unchanged."); return; }
        // Keep large media/data out of Android's saved Activity state. The staged file survives recreation.
        call.getData().remove("text");
        exportInProgress = true;
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE); intent.setType("application/json");
        intent.putExtra(Intent.EXTRA_TITLE, call.getString("name", "Noted-Personal.json"));
        if ("drive".equals(call.getString("destination", "phone"))) {
            String authority = "com.google.android.apps.docs.storage";
            if (getContext().getPackageManager().resolveContentProvider(authority, 0) == null) {
                stagedBackup().delete(); exportInProgress = false;
                call.reject("Install Google Drive and sign in, then try again. Phone backup is also available."); return;
            }
            if (Build.VERSION.SDK_INT >= 26) {
                try (Cursor roots = getContext().getContentResolver().query(DocumentsContract.buildRootsUri(authority), new String[]{DocumentsContract.Root.COLUMN_ROOT_ID, DocumentsContract.Root.COLUMN_FLAGS}, null, null, null)) {
                    if (roots != null) while (roots.moveToNext()) {
                        if ((roots.getInt(1) & DocumentsContract.Root.FLAG_SUPPORTS_CREATE) != 0) {
                            intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, DocumentsContract.buildRootUri(authority, roots.getString(0))); break;
                        }
                    }
                } catch (Exception ignored) { /* The picker still lets the user select Drive. */ }
            }
        } else {
            intent.putExtra(Intent.EXTRA_LOCAL_ONLY, true);
            if (Build.VERSION.SDK_INT >= 26) intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Download"));
        }
        try { startActivityForResult(call, intent, "exportResult"); }
        catch (Exception e) { stagedBackup().delete(); exportInProgress = false; call.reject("Could not open the backup location picker."); }
    }
    @ActivityCallback private void exportResult(PluginCall call, ActivityResult result) {
        final Uri uri = result.getData() == null ? null : result.getData().getData();
        if (result.getResultCode() != Activity.RESULT_OK || uri == null) {
            stagedBackup().delete(); exportInProgress = false; if (call != null) call.reject("Canceled"); return;
        }
        getBridge().execute(() -> {
            try {
                long bytes = BackupTransfer.copyAndVerify(stagedBackup(),
                    () -> getContext().getContentResolver().openOutputStream(uri, "w"),
                    () -> getContext().getContentResolver().openInputStream(uri));
                JSObject data = new JSObject(); data.put("bytes", bytes); data.put("verified", true);
                if (call != null) call.resolve(data);
            } catch (Exception e) {
                // ACTION_CREATE_DOCUMENT creates a new file: remove our failed/empty placeholder.
                try { DocumentsContract.deleteDocument(getContext().getContentResolver(), uri); } catch (Exception ignored) {}
                if (call != null) call.reject("Backup could not be written and verified. Your notebook is unchanged. Try a new backup in Downloads.");
            } finally { stagedBackup().delete(); exportInProgress = false; }
        });
    }
    @PluginMethod public void importFile(PluginCall call) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE); intent.setType("*/*");
        startActivityForResult(call, intent, "importResult");
    }
    @ActivityCallback private void importResult(PluginCall call, ActivityResult result) {
        if (call == null) return;
        Uri uri = result.getData() == null ? null : result.getData().getData();
        if (result.getResultCode() != Activity.RESULT_OK || uri == null) { call.reject("Canceled"); return; }
        getBridge().execute(() -> {
            try {
                InputStream stream = getContext().getContentResolver().openInputStream(uri);
                if (stream == null) throw new IOException();
                JSObject data = new JSObject();
                synchronized (this) { data.put("token", beginRead(stream, BackupTransfer.MAX_BYTES, 0)); }
                call.resolve(data);
            } catch (Exception e) {
                call.reject("Could not read backup. The file may be inaccessible. Your notebook is unchanged.");
            }
        });
    }
    @Override protected synchronized void handleOnDestroy() {
        endRead();
        if (backupUpload != null) backupUpload.discard();
        if (notebookUpload != null) notebookUpload.discard();
        if (db != null) { db.close(); db = null; }
        super.handleOnDestroy();
    }
}
