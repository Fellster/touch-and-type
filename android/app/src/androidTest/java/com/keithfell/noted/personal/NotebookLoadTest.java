package com.keithfell.noted.personal;

import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;
import java.nio.charset.StandardCharsets;

@RunWith(AndroidJUnit4.class)
public class NotebookLoadTest {
    @Test public void readsExistingLargeSingleRowWithoutChangingIt() throws Exception {
        String payload = "{\"media\":[\"" + "A".repeat(5 * 1024 * 1024) + "👠é日本語\"]}";
        try (SQLiteDatabase db = SQLiteDatabase.create(null)) {
            db.execSQL("CREATE TABLE notebook (id INTEGER PRIMARY KEY, revision INTEGER NOT NULL, payload TEXT NOT NULL)");
            ContentValues row = new ContentValues();
            row.put("id", 1); row.put("revision", 17); row.put("payload", payload);
            assertEquals(1, db.insertOrThrow("notebook", null, row));
            db.beginTransactionNonExclusive();
            try (Cursor cursor = db.rawQuery("SELECT revision, length(CAST(payload AS BLOB)) FROM notebook WHERE id = 1", null)) {
                assertTrue(cursor.moveToFirst());
                assertEquals(17, cursor.getInt(0));
                assertEquals(payload, NotedNotebookPlugin.readPayload(db, cursor.getLong(1)));
            } finally { db.endTransaction(); }
            try (Cursor cursor = db.rawQuery("SELECT revision, length(CAST(payload AS BLOB)) FROM notebook WHERE id = 1", null)) {
                assertTrue(cursor.moveToFirst());
                assertEquals(17, cursor.getInt(0));
                assertEquals(payload.getBytes(StandardCharsets.UTF_8).length, cursor.getLong(1));
            }
        }
    }
}
