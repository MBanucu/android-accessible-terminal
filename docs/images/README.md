# Images

The pictures the README shows, where they came from and how to make them again.
House rules: [MBanucu/phone-link-proxy#141](https://github.com/MBanucu/phone-link-proxy/issues/141).

| file | alt text | provenance |
|---|---|---|
| `terminal-focus.png` | The sample app's terminal on a phone: the row reading "pty open, 570 chars" inside a green focus rectangle, shell rows below it, and an empty `$` prompt with the cursor at the bottom | `adb exec-out screencap` of the sample (`io.github.mbanucu.samples.nativeterminal`) on a Blackview XPLORE 2, Android 15 (DokeOS 4.2), 2026-11-30, with TalkBack on (`settings put secure accessibility_enabled 1`), the prompt focused, and the soft keyboard up. Cropped to the grid above the keyboard (`y=140..1120` of the 1440x3200 screen, full width) and scaled to 720 px; nothing painted. 720x490, 97 KB. |
| `uiautomator-rows.png` | A host terminal running `nodes.py` over a real `uiautomator dump`: five `TextView` rows with their bounds and text, then the `EditText` prompt node | Host terminal still of the same phone session: `adb shell uiautomator dump /sdcard/ui.xml`, then `adb shell cat /sdcard/ui.xml \| python3 nodes.py`, first five rows and the `EditText` line. 720x230, 10 KB. |

## How the pictures were made

The hero is the frame TalkBack is actually looking at: the accessibility focus
sits on the status row (`pty open, 570 chars`) and the view draws the focus
rectangle around it, with the grid rows and the empty prompt below. The soft
keyboard was up, so the grid was in its shorter 45-row layout and the prompt fell
just under the last row — the crop keeps the grid and drops the keyboard.

The second picture is the scaffolding behind the first: the same screen dumped
with `uiautomator` shows one `TextView` per row with real bounds, and the prompt
as a single `EditText` node.

```console
$ adb shell uiautomator dump /sdcard/ui.xml
UI hierchary dumped to: /sdcard/ui.xml
$ adb shell cat /sdcard/ui.xml | python3 nodes.py | head -6
[32,176][1408,235] TextView pty open, 570 chars
...
$ adb shell cat /sdcard/ui.xml | python3 nodes.py | grep EditText
[32,1709][1408,1742] EditText
```

`nodes.py` is four lines and was run from the host:

```python
import sys, xml.etree.ElementTree as ET
for n in ET.parse(sys.stdin.buffer).iter("node"):
    c = n.get("class", "").rsplit(".", 1)[-1]
    if c in ("TextView", "EditText"):
        print(n.get("bounds"), c, n.get("text"))
```

The device state was restored afterwards: TalkBack off
(`enabled_accessibility_services` back to `null`), the sample app closed.

## Not pictured

The read-only log pane with a selection and the sample's menu are the issue's
remaining supporting pictures and are left for a follow-up; both need the sample
in a different mode and would repeat the same two claims.
