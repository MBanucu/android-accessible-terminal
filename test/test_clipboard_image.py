"""A copied image reaches a terminal program as a file path.

Termux's program cannot read Android's clipboard, and Freebuff and opencode
attach an image when a single-line path to an existing image file arrives. The
view therefore saves an image clip and pastes the path its host's store returns.
These checks keep that split honest without a device: the JVM suite covers the
name and bytes, and this covers the wiring around it.

  * the view recognises an image item, saves it through the store, and pastes
    the returned path rather than the bytes;
  * the text path still exists for a clip that is not an image;
  * the sample installs the shared-storage store and its paste key goes through
    the view, so the program in Termux can open what was written.
"""

from __future__ import annotations

import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
VIEW = (ROOT / "terminal" / "src" / "main" / "java" / "io" / "github" /
        "mbanucu" / "terminal" / "TerminalView.java")
MODEL = (ROOT / "terminal" / "src" / "main" / "java" / "io" / "github" /
         "mbanucu" / "terminal" / "ClipboardImage.java")
SAMPLE = (ROOT / "samples" / "native-terminal" / "src" / "io" / "github" /
          "mbanucu" / "samples" / "nativeterminal")


class ViewClipboardTests(unittest.TestCase):
    """What the view does with one clipboard read."""

    def setUp(self):
        self.text = VIEW.read_text(encoding="utf-8")

    def test_an_image_clip_is_saved_and_its_path_is_pasted(self):
        block = self.text[self.text.index("public boolean pasteFromClipboard"):]
        block = block[:block.index("private String imageMimeType")]
        self.assertIn("ClipboardImage.extension(mimeType)", block)
        self.assertIn("storeImage(item, mimeType)", block)
        self.assertIn("paste(path);", block)
        # The bytes are the file's; binary must not be typed into the pty.
        self.assertNotIn("paste(text.toString())", block.split("return true")[0])

    def test_a_text_clip_still_pastes_as_text(self):
        block = self.text[self.text.index("public boolean pasteFromClipboard"):]
        block = block[:block.index("private String imageMimeType")]
        self.assertIn("coerceToText(getContext())", block)
        self.assertIn("paste(text.toString());", block)

    def test_a_host_can_choose_where_the_image_lands(self):
        self.assertIn("public interface ImageStore", self.text)
        self.assertIn("String store(ClipData.Item item, String mimeType)", self.text)
        self.assertIn("public void setImageStore(ImageStore store)", self.text)
        self.assertIn("return imageStore.store(item, mimeType);", self.text)
        # The default still works for a pty the host application owns.
        self.assertIn("new File(getContext().getCacheDir(), \"pasted-images\")",
                      self.text)
        self.assertIn("ClipboardImage.save(in, directory, mimeType", self.text)

    def test_the_store_is_public_for_hosts(self):
        model = MODEL.read_text(encoding="utf-8")
        self.assertIn("public final class ClipboardImage", model)
        self.assertIn("public static String extension", model)
        self.assertIn("public static File save", model)

    def test_the_ime_can_hand_over_an_image_from_its_clipboard_panel(self):
        # Gboard's clipboard panel does not go through ClipboardManager: tapping
        # an image there commits it through the InputConnection.
        self.assertIn("public boolean commitContent(InputContentInfo info",
                      self.text)
        self.assertIn("out.contentMimeTypes = ClipboardImage.mimeTypes()",
                      self.text)
        self.assertIn("info.requestPermission()", self.text)
        self.assertIn("info.releasePermission()", self.text)
        commit = self.text[self.text.index("public boolean commitContent"):]
        commit = commit[:commit.index("\n            }\n")]
        self.assertIn("storeImage(new ClipData.Item(uri), mimeType)", commit)
        self.assertIn("paste(path);", commit)


class SampleClipboardTests(unittest.TestCase):
    """The sample is the Termux host the image path has to work in."""

    def setUp(self):
        self.activity = (SAMPLE / "MainActivity.java").read_text(encoding="utf-8")
        self.store = (SAMPLE / "PastedImages.java").read_text(encoding="utf-8")

    def test_the_paste_key_reads_the_clipboard_through_the_view(self):
        block = self.activity[self.activity.index("private void pasteClipboard"):]
        block = block[:block.index("}")]
        self.assertIn("terminal.pasteFromClipboard();", block)

    def test_the_sample_installs_the_shared_storage_store(self):
        self.assertIn("terminal.setImageStore(new PastedImages(this))",
                      self.activity)
        self.assertIn("implements TerminalView.ImageStore", self.store)

    def test_the_image_lands_where_termux_can_read_it(self):
        self.assertIn("MediaStore.Downloads.EXTERNAL_CONTENT_URI", self.store)
        self.assertIn('Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER', self.store)
        self.assertIn('Environment.getExternalStoragePublicDirectory', self.store)
        # The path is what freebuff/opencode validate, so it must be absolute.
        self.assertIn(".getAbsolutePath()", self.store)


if __name__ == "__main__":
    unittest.main()
