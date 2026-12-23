package dev.carbridge;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Pure Java provider in androidTest APK (separate UID/process, no kotlin-stdlib dependency). */
public final class TestDocumentProvider extends ContentProvider {
    private static final Map<String, byte[]> FILES = new ConcurrentHashMap<>();

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Cursor query(Uri u, String[] p, String s, String[] a, String o) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        String name = uri.getLastPathSegment();
        return (name != null && name.endsWith(".apk"))
            ? "application/vnd.android.package-archive"
            : "application/octet-stream";
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        String name = uri.getLastPathSegment();
        byte[] data = values != null ? values.getAsByteArray("bytes") : null;
        if (name != null && data != null) {
            FILES.put(name, data);
        }
        return uri;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        FILES.clear();
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String s, String[] a) {
        return 0;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        String name = uri.getLastPathSegment();
        final byte[] payload = name != null ? FILES.get(name) : null;
        if (payload == null) {
            throw new FileNotFoundException(String.valueOf(uri));
        }
        try {
            final ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            new Thread(() -> {
                try (OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                    out.write(payload);
                } catch (IOException ignored) {
                }
            }, "TestDoc-" + name).start();
            return pipe[0];
        } catch (IOException e) {
            throw new FileNotFoundException(e.getMessage());
        }
    }
}
