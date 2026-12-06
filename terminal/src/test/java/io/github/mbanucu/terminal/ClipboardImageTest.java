package io.github.mbanucu.terminal;

import static io.github.mbanucu.terminal.TestSupport.check;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/**
 * The clipboard image contract: which MIME types become a file, with what
 * extension, and what the file is called.
 *
 * <p>A program that attaches an image pasted as a path trusts the extension, so
 * a type this class refuses must not be saved under another format's name. These
 * checks pin the mapping the view uses and the shape of the name it pastes.
 */
public final class ClipboardImageTest {

    public static void main(String[] args) throws IOException {
        mapsTheFormatsAProgramAttaches();
        advertisesOnlyFormatsItCanSave();
        refusesUnsupportedTypes();
        ignoresParametersAndCase();
        namesTheFileAfterThePaste();
        namesAvoidShellMetacharacters();
        savesTheImageBytes();
        keepsAnEarlierPaste();
        leavesNoHalfWrittenFile();

        TestSupport.report("clipboard image checks");
    }

    private static void mapsTheFormatsAProgramAttaches() {
        check("png", "png", ClipboardImage.extension("image/png"));
        check("jpeg", "jpg", ClipboardImage.extension("image/jpeg"));
        check("gif", "gif", ClipboardImage.extension("image/gif"));
        check("webp", "webp", ClipboardImage.extension("image/webp"));
        check("bmp", "bmp", ClipboardImage.extension("image/bmp"));
        check("heic", "heic", ClipboardImage.extension("image/heic"));
        check("heif", "heif", ClipboardImage.extension("image/heif"));
    }

    private static void advertisesOnlyFormatsItCanSave() {
        String[] advertised = ClipboardImage.mimeTypes();
        check("the IME is offered every format the view can save", "true",
                String.valueOf(advertised.length > 0));
        for (String mimeType : advertised) {
            check("advertised " + mimeType + " has a file extension", "saved",
                    ClipboardImage.extension(mimeType) == null ? "refused" : "saved");
        }
    }

    private static void refusesUnsupportedTypes() {
        check("text is not an image", "null",
                String.valueOf(ClipboardImage.extension("text/plain")));
        check("an unknown image format is refused", "null",
                String.valueOf(ClipboardImage.extension("image/tiff")));
        check("no type is no extension", "null",
                String.valueOf(ClipboardImage.extension(null)));
    }

    private static void ignoresParametersAndCase() {
        check("a MIME parameter does not hide the format", "png",
                ClipboardImage.extension("IMAGE/PNG; charset=binary"));
        check("a stray space is tolerated", "jpg",
                ClipboardImage.extension(" image/jpeg "));
        check("the jpeg alias maps once", "jpg",
                ClipboardImage.extension("image/jpg"));
    }

    private static void namesTheFileAfterThePaste() {
        check("the name carries the timestamp and extension", "paste-1700000000000.png",
                ClipboardImage.fileName("image/png", 1700000000000L));
        check("two pastes get different names",
                "false", String.valueOf(
                        ClipboardImage.fileName("image/png", 1L)
                                .equals(ClipboardImage.fileName("image/png", 2L))));
    }

    private static void namesAvoidShellMetacharacters() {
        String name = ClipboardImage.fileName("IMAGE/JPEG; charset=binary", 7L);
        check("the name is plain", "paste-7.jpg", name);
        check("no space survives", "false", String.valueOf(name.contains(" ")));
        check("no quote survives", "false",
                String.valueOf(name.contains("'") || name.contains("\"")));
    }

    private static void savesTheImageBytes() throws IOException {
        File directory = Files.createTempDirectory("clipboard-image").toFile();
        byte[] image = {(byte) 0x89, 'P', 'N', 'G', 0, 1, 2, (byte) 0xff};
        File saved = ClipboardImage.save(new ByteArrayInputStream(image), directory,
                "image/png", 1700000000000L);
        check("the image is saved beside the other pastes", directory.getAbsolutePath(),
                saved.getParentFile().getAbsolutePath());
        check("the saved name keeps the extension", "paste-1700000000000.png",
                saved.getName());
        check("every byte reached the file", "true",
                String.valueOf(Arrays.equals(image, Files.readAllBytes(saved.toPath()))));
        check("the directory was created", "true",
                String.valueOf(saved.isFile()));
    }

    private static void keepsAnEarlierPaste() throws IOException {
        File directory = Files.createTempDirectory("clipboard-image").toFile();
        File first = ClipboardImage.save(new ByteArrayInputStream(new byte[] {1}),
                directory, "image/png", 1L);
        File second = ClipboardImage.save(new ByteArrayInputStream(new byte[] {2}),
                directory, "image/png", 2L);
        check("a second paste does not reuse the first name", "false",
                String.valueOf(first.getName().equals(second.getName())));
        check("the first paste is still there", "1",
                String.valueOf(first.length()));
    }

    private static void leavesNoHalfWrittenFile() {
        Path parent = null;
        try {
            parent = Files.createTempDirectory("clipboard-image");
            File directory = parent.toFile();
            ByteArrayInputStream broken = new ByteArrayInputStream(new byte[] {1}) {
                @Override
                public synchronized int read(byte[] b, int off, int len) {
                    throw new IllegalStateException("the clipboard went away");
                }
            };
            try {
                ClipboardImage.save(broken, directory, "image/png", 9L);
                check("a failed read is reported", "exception", "no exception");
            } catch (IOException | RuntimeException expected) {
                check("a failed read is reported", "exception", "exception");
            }
            check("no truncated image is left behind", "0",
                    String.valueOf(directory.list().length));
        } catch (IOException failed) {
            check("the temp directory could be made", "made", String.valueOf(failed));
        }
    }
}
