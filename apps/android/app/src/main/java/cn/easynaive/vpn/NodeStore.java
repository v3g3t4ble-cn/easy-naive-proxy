package cn.easynaive.vpn;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.List;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

final class NodeStore extends SQLiteOpenHelper {
    static final class Node {
        final long id;
        final String name;
        final String endpoint;
        final boolean quic;
        final long totalDown;
        final long totalUp;

        Node(Cursor row) {
            id = row.getLong(0);
            name = row.getString(1);
            endpoint = row.getString(2);
            quic = row.getInt(3) == 1;
            totalDown = row.getLong(4);
            totalUp = row.getLong(5);
        }
    }

    private static final String ALIAS = "node-urls-v1";
    private static final String CIPHER = "AES/GCM/NoPadding";

    NodeStore(Context context) {
        super(context.getApplicationContext(), "nodes.db", null, 2);
    }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE nodes (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, " +
                "endpoint TEXT NOT NULL, quic INTEGER NOT NULL, iv BLOB NOT NULL, secret BLOB NOT NULL, " +
                "downloaded INTEGER NOT NULL DEFAULT 0, uploaded INTEGER NOT NULL DEFAULT 0)");
    }

    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE nodes ADD COLUMN downloaded INTEGER NOT NULL DEFAULT 0");
            db.execSQL("ALTER TABLE nodes ADD COLUMN uploaded INTEGER NOT NULL DEFAULT 0");
        }
    }

    List<Node> list() {
        List<Node> nodes = new ArrayList<>();
        try (Cursor rows = getReadableDatabase().rawQuery(
                "SELECT id, name, endpoint, quic, downloaded, uploaded FROM nodes ORDER BY id", null)) {
            while (rows.moveToNext()) nodes.add(new Node(rows));
        }
        return nodes;
    }

    TrafficMeter meter(long id) {
        try (Cursor row = getReadableDatabase().rawQuery(
                "SELECT downloaded, uploaded FROM nodes WHERE id=?", new String[]{Long.toString(id)})) {
            if (!row.moveToFirst()) throw new IllegalStateException();
            return new TrafficMeter(row.getLong(0), row.getLong(1));
        }
    }

    void saveTraffic(long id, long downloaded, long uploaded) {
        ContentValues row = new ContentValues();
        row.put("downloaded", downloaded);
        row.put("uploaded", uploaded);
        getWritableDatabase().update("nodes", row, "id=?", new String[]{Long.toString(id)});
    }

    private static synchronized SecretKey key() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        SecretKey key = (SecretKey) store.getKey(ALIAS, null);
        if (key != null) return key;
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build());
        return generator.generateKey();
    }

    String proxy(long id) throws Exception {
        try (Cursor row = getReadableDatabase().rawQuery(
                "SELECT iv, secret, endpoint FROM nodes WHERE id=?", new String[]{Long.toString(id)})) {
            if (!row.moveToFirst()) throw new GeneralSecurityException();
            Cipher cipher = Cipher.getInstance(CIPHER);
            cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, row.getBlob(0)));
            cipher.updateAAD(row.getString(2).getBytes(StandardCharsets.UTF_8));
            return new String(cipher.doFinal(row.getBlob(1)), StandardCharsets.UTF_8);
        }
    }

    // Replacing a node preserves its ID, including the saved selection.
    long save(List<NodeImport.Entry> entries, long replaceId) throws Exception {
        if (entries.isEmpty() || (replaceId != 0 && entries.size() != 1)) {
            throw new IllegalArgumentException();
        }
        SecretKey key = key();
        SQLiteDatabase db = getWritableDatabase();
        long first = 0;
        db.beginTransaction();
        try {
            for (NodeImport.Entry entry : entries) {
                Cipher cipher = Cipher.getInstance(CIPHER);
                cipher.init(Cipher.ENCRYPT_MODE, key);
                cipher.updateAAD(entry.endpoint.getBytes(StandardCharsets.UTF_8));
                ContentValues row = new ContentValues();
                row.put("name", entry.name);
                row.put("endpoint", entry.endpoint);
                row.put("quic", entry.proxy.startsWith("quic://"));
                row.put("iv", cipher.getIV());
                row.put("secret", cipher.doFinal(entry.proxy.getBytes(StandardCharsets.UTF_8)));
                if (replaceId != 0) {
                    if (db.update("nodes", row, "id=?", new String[]{Long.toString(replaceId)}) != 1)
                        throw new IllegalStateException();
                    first = replaceId;
                } else {
                    long id = db.insertOrThrow("nodes", null, row);
                    if (first == 0) first = id;
                }
            }
            db.setTransactionSuccessful();
            return first;
        } finally {
            db.endTransaction();
        }
    }

    void rename(long id, String name) {
        ContentValues row = new ContentValues();
        row.put("name", name);
        getWritableDatabase().update("nodes", row, "id=?", new String[]{Long.toString(id)});
    }

    void delete(long id) {
        getWritableDatabase().delete("nodes", "id=?", new String[]{Long.toString(id)});
    }
}
