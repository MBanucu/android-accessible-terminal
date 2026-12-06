package io.github.mbanucu.samples.nativeterminal;

import android.content.ClipData;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

import io.github.mbanucu.terminal.ClipboardImage;
import io.github.mbanucu.terminal.TerminalView;

/**
 * Saves a clipboard image where the Termux session can read it.
 *
 * <p>The view's default store writes into the app's own cache, and Termux is a
 * different uid: its shell - and Freebuff or opencode running in it - cannot
 * open that path. Shared storage is the place both can see, so the image is
 * published to {@code Download/native-terminal/} and the pasted text is the
 * file's absolute path. Both programs treat a pasted path to an existing image
 * as an attachment, which is why a path rather than the image bytes is pasted.
 *
 * <p>Writing through MediaStore on Android 10+ needs no storage permission and
 * shows the file in Downloads, where a user can delete it like any download.
 */
final class PastedImages implements TerminalView.ImageStore {

    /** The subdirectory of Downloads, so a paste is easy to find and clear. */
    private static final String FOLDER = "native-terminal";

    private final Context context;

    PastedImages(Context context) {
        this.context = context.getApplicationContext();
    }

    @Override
    public String store(ClipData.Item item, String mimeType) throws IOException {
        Uri source = item.getUri();
        if (source == null) {
            return null;
        }
        long timestamp = System.currentTimeMillis();
        String plainType = mimeType.split(";", 2)[0].trim();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return toDownloads(ClipboardImage.fileName(mimeType, timestamp),
                    plainType, source);
        }
        // Before Android 10 the app would need WRITE_EXTERNAL_STORAGE for
        // Downloads. It has none, so the image lands in the app's external
        // files, which is still enough for a pty the app itself owns.
        return toAppFiles(mimeType, timestamp, source);
    }

    /** Publishes the image through MediaStore and returns its visible path. */
    private String toDownloads(String name, String mimeType, Uri source) throws IOException {
        ContentResolver resolver = context.getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        values.put(MediaStore.MediaColumns.MIME_TYPE, mimeType);
        values.put(MediaStore.MediaColumns.RELATIVE_PATH,
                Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER);
        Uri target = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (target == null) {
            throw new IOException("no Downloads entry for " + name);
        }
        try (InputStream in = resolver.openInputStream(source)) {
            if (in == null) {
                throw new IOException("cannot read " + source);
            }
            try (OutputStream out = resolver.openOutputStream(target)) {
                if (out == null) {
                    throw new IOException("cannot write " + target);
                }
                copy(in, out);
            }
        } catch (IOException failed) {
            // A half-written download would be a path a program is then told to
            // open; leave nothing behind.
            resolver.delete(target, null, null);
            throw failed;
        }
        return new File(new File(Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS), FOLDER), name).getAbsolutePath();
    }

    /** The pre-Android-10 fallback: the app's external files directory. */
    private String toAppFiles(String mimeType, long timestamp, Uri source) throws IOException {
        File directory = context.getExternalFilesDir("pasted");
        if (directory == null) {
            throw new IOException("no external files directory");
        }
        try (InputStream in = context.getContentResolver().openInputStream(source)) {
            if (in == null) {
                throw new IOException("cannot read " + source);
            }
            return ClipboardImage.save(in, directory, mimeType, timestamp).getAbsolutePath();
        }
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) > 0) {
            out.write(buffer, 0, read);
        }
    }
}
