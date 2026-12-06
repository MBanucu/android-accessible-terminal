package io.github.mbanucu.terminal;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * The image formats a clipboard image can be saved as, and the file names it
 * gets.
 *
 * <p>A terminal program cannot read Android's clipboard, so the view writes the
 * image to a file and pastes that file's path. The extension matters: a program
 * that attaches images by path decides from it whether the file is an image, so
 * an unrecognised format is refused rather than saved under a misleading name.
 *
 * <p>Public so a host's {@link TerminalView.ImageStore} can name its files the
 * same way the view's cache store does. The mapping lives here rather than in
 * the view so it is testable on the JVM.
 */
public final class ClipboardImage {

    private ClipboardImage() {
    }

    /**
     * The MIME types the view advertises to an IME.
     *
     * <p>Advertising these is what lets a keyboard's clipboard panel offer an
     * image to this editor and deliver it through
     * {@code InputConnection.commitContent}; every one maps to a file extension
     * in {@link #extension(String)}.
     */
    public static String[] mimeTypes() {
        return new String[] {
                "image/png", "image/jpeg", "image/gif", "image/webp",
                "image/bmp", "image/heic", "image/heif",
        };
    }

    /**
     * The extension a clipboard image of this MIME type is saved with, or null
     * when the type is not an image a terminal program can attach.
     *
     * <p>Parameters and stray whitespace are ignored because clipboard
     * descriptions sometimes carry them.
     */
    public static String extension(String mimeType) {
        if (mimeType == null) {
            return null;
        }
        String type = mimeType.trim().toLowerCase(java.util.Locale.ROOT);
        int parameters = type.indexOf(';');
        if (parameters >= 0) {
            type = type.substring(0, parameters).trim();
        }
        switch (type) {
            case "image/png":
            case "image/x-png":
                return "png";
            case "image/jpeg":
            case "image/jpg":
            case "image/pjpeg":
                return "jpg";
            case "image/gif":
                return "gif";
            case "image/webp":
                return "webp";
            case "image/bmp":
            case "image/x-ms-bmp":
                return "bmp";
            case "image/heic":
            case "image/heif":
                return type.endsWith("heic") ? "heic" : "heif";
            default:
                return null;
        }
    }

    /**
     * A name a saved clipboard image can use: {@code paste-<timestamp>.<ext>}.
     *
     * <p>One directory holds every paste, so the timestamp is what keeps a
     * second screenshot from replacing the first while a program still holds
     * the path to it. The name has no spaces or quotes, which are the parts of
     * a path a program's paste handling gets wrong.
     */
    public static String fileName(String mimeType, long timestamp) {
        return "paste-" + timestamp + "." + extension(mimeType);
    }

    /**
     * Copies one clipboard image into {@code directory} and returns the file.
     *
     * <p>The name is {@link #fileName}, so a timestamp keeps one paste from
     * replacing another. A failed copy deletes what it wrote instead of leaving
     * a truncated image for a program to open.
     */
    public static File save(InputStream in, File directory, String mimeType, long timestamp)
            throws IOException {
        if (!directory.isDirectory() && !directory.mkdirs()) {
            throw new IOException("cannot create " + directory);
        }
        File file = new File(directory, fileName(mimeType, timestamp));
        try (OutputStream out = new FileOutputStream(file)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
        } catch (IOException | RuntimeException failed) {
            file.delete();
            throw failed;
        }
        return file;
    }
}
