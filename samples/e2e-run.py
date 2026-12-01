#!/usr/bin/env python3
"""The run directory samples/e2e.sh writes.

One run is one directory: the MP4 screenstream recorded, its frame sidecar,
the UI recording's index/events/actions, this file's ``run.json`` and a
``checks.csv`` map from a check to the recorded frames around it.  Every name
in that map is a ``ui_marker`` or a pixel pass, so the device time is the
control reply's ``device_ns`` rather than a second clock on this side.

    python3 samples/e2e-run.py manifest --dir samples/out/run --version 0.6.1
    python3 samples/e2e-run.py show --dir samples/out/run
    python3 samples/e2e-run.py frame --dir samples/out/run --check tui-blink

``manifest`` is what the suite calls at the end of the recording.  ``show``
prints the map and ``frame`` extracts one picture with ffmpeg, by check name or
by an explicit device_ns; a failed check's picture is extracted by ``manifest``
itself into ``frames/<check>.png``.
"""

from __future__ import annotations

import argparse
import csv
import json
import os
import shutil
import subprocess
import sys
from datetime import datetime, timezone
from pathlib import Path

SIDECAR = "screen.frames.csv"


def _now() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="seconds").replace("+00:00", "Z")


def read_marks(path: Path) -> list[tuple[str, int]]:
    """The (name, device_ns) rows the shell appended during the run."""
    marks: list[tuple[str, int]] = []
    if not path.exists():
        return marks
    for line in path.read_text(encoding="utf-8", errors="replace").splitlines():
        name, sep, raw = line.partition("\t")
        if not sep or not name.strip():
            continue
        try:
            marks.append((name.strip(), int(raw.strip())))
        except ValueError:
            continue
    return marks


def read_timeline(path: Path) -> list[tuple[int, int, int]]:
    """(number, pts_ms, device_ns) from the sidecar screenstream wrote."""
    points: list[tuple[int, int, int]] = []
    if not path.exists():
        return points
    for line in path.read_text(encoding="utf-8", errors="replace").splitlines():
        line = line.strip()
        if not line or line.startswith("#") or line.startswith("number,"):
            continue
        parts = line.split(",")
        if len(parts) < 3:
            continue
        try:
            points.append((int(parts[0]), int(parts[1]), int(parts[2])))
        except ValueError:
            continue
    points.sort(key=lambda point: point[2])
    return points


def timeline_base(path: Path) -> int | None:
    """The ``recording_from_ns`` the sidecar's comment carries."""
    if not path.exists():
        return None
    for line in path.read_text(encoding="utf-8", errors="replace").splitlines():
        if line.startswith("# recording_from_ns="):
            try:
                return int(line.split("=", 1)[1].strip())
            except ValueError:
                return None
    return None


def nearest(points: list[tuple[int, int, int]], device_ns: int) -> tuple[int, int, int] | None:
    if not points:
        return None
    return min(points, key=lambda point: abs(point[2] - device_ns))


def extract(video: Path, out: Path, pts_ms: int) -> bool:
    ffmpeg = shutil.which("ffmpeg")
    if not ffmpeg:
        return False
    out.parent.mkdir(parents=True, exist_ok=True)
    done = subprocess.run(
        [ffmpeg, "-v", "error", "-y", "-i", str(video),
         "-ss", "%.3f" % (pts_ms / 1000.0), "-frames:v", "1", str(out)],
        capture_output=True, text=True)
    if done.returncode != 0:
        print("ffmpeg: " + (done.stderr or done.stdout).strip(), file=sys.stderr)
        return False
    return out.is_file()


def check_rows(marks: list[tuple[str, int]], points: list[tuple[int, int, int]], frames: Path):
    starts: dict[str, int] = {}
    ends: dict[str, int] = {}
    failed: set[str] = set()
    for name, device_ns in marks:
        if not name.startswith("check:"):
            continue
        if name.endswith(":start"):
            starts[name[len("check:"):-len(":start")]] = device_ns
        elif name.endswith(":end"):
            ends[name[len("check:"):-len(":end")]] = device_ns
        elif name.endswith(":failed"):
            failed.add(name[len("check:"):-len(":failed")])

    rows = []
    for name in starts:
        start = starts[name]
        end = ends.get(name)
        start_point = nearest(points, start)
        end_point = nearest(points, end) if end is not None else None
        picture = ""
        if name in failed and end_point is not None:
            target = frames / (name + ".png")
            if extract(frames.parent / "screen.mp4", target, end_point[1]):
                picture = "frames/" + target.name
        rows.append({
            "check": name,
            "start_ns": start,
            "end_ns": end,
            "start_frame": None if start_point is None else start_point[0],
            "end_frame": None if end_point is None else end_point[0],
            "outcome": "failed" if name in failed else "passed",
            "frame_png": picture,
        })
    return rows


def write_manifest(args: argparse.Namespace) -> int:
    directory = Path(args.dir)
    directory.mkdir(parents=True, exist_ok=True)
    # The directory may be reused (the emulator job names one path); a picture
    # from an earlier run must not sit beside this run's checks.
    shutil.rmtree(directory / "frames", ignore_errors=True)
    sidecar = directory / SIDECAR
    marks = read_marks(directory / "marks.tsv")
    points = read_timeline(sidecar)
    video = directory / "screen.mp4"
    exists = video.is_file() and video.stat().st_size > 0
    if not exists:
        print("run: %s has no playable MP4" % video, file=sys.stderr)
    if not points:
        print("run: %s has no frame timeline" % sidecar, file=sys.stderr)

    rows = check_rows(marks, points, directory / "frames")
    mark_rows = []
    for name, device_ns in marks:
        point = nearest(points, device_ns)
        mark_rows.append({
            "name": name,
            "device_ns": device_ns,
            "frame": None if point is None else point[0],
            "pts_ms": None if point is None else point[1],
        })
    outcome = {
        "source": "screenstream",
        "version": args.version,
        "sha256": args.sha256 or "",
        "package": args.package,
        "serial": args.serial,
        "started": args.started,
        "finished": _now(),
        "recording": {
            "file": "screen.mp4" if exists else None,
            "from_ns": timeline_base(sidecar),
            "frames": len(points),
            "first_frame_ns": points[0][2] if points else None,
            "last_frame_ns": points[-1][2] if points else None,
        },
        "ui": {
            "index": "ui/index.csv" if (directory / "ui" / "index.csv").is_file() else None,
            "events": "ui/events.ndjson"
            if (directory / "ui" / "events.ndjson").is_file() else None,
            "actions": "ui/actions.jsonl"
            if (directory / "ui" / "actions.jsonl").is_file() else None,
        },
        "checks": rows,
        "marks": mark_rows,
        "restore": args.restore or "",
    }
    (directory / "run.json").write_text(
        json.dumps(outcome, indent=2) + "\n", encoding="utf-8")

    with (directory / "checks.csv").open("w", newline="", encoding="utf-8") as handle:
        writer = csv.DictWriter(handle, fieldnames=[
            "check", "start_ns", "end_ns", "start_frame", "end_frame",
            "outcome", "frame_png"])
        writer.writeheader()
        writer.writerows(rows)

    # A pixel pass names a stream frame the recording should contain.  A file
    # that ends before that frame is the one failure this mapping exists to
    # catch; the encoder can still be a frame or two behind the last mark.
    if points:
        passes = [device_ns for name, device_ns in marks if name.startswith("pixel:")]
        late = [device_ns for device_ns in passes if device_ns > points[-1][2]]
        if late:
            print("run: the recording ends at %d ns, before a pixel pass at %d ns"
                  % (points[-1][2], max(late)), file=sys.stderr)
            return 1

    if not exists or not points:
        return 1
    print("run: %d checks, %d frames, %s"
          % (len(rows), len(points), directory / "run.json"))
    return 0


def show(args: argparse.Namespace) -> int:
    directory = Path(args.dir)
    path = directory / "run.json"
    if not path.is_file():
        print("run: no %s" % path, file=sys.stderr)
        return 1
    outcome = json.loads(path.read_text(encoding="utf-8"))
    print("source=%s version=%s frames=%s"
          % (outcome.get("source"), outcome.get("version"),
             outcome.get("recording", {}).get("frames")))
    print("%-22s %-8s %-10s %s" % ("check", "outcome", "frame", "frame_png"))
    for row in outcome.get("checks", []):
        print("%-22s %-8s %-10s %s"
              % (row["check"], row["outcome"], row["end_frame"], row["frame_png"]))
    return 0


def frame(args: argparse.Namespace) -> int:
    directory = Path(args.dir)
    sidecar = directory / SIDECAR
    points = read_timeline(sidecar)
    if not points:
        print("run: no frame timeline in %s" % directory, file=sys.stderr)
        return 1
    device_ns = args.at
    if args.check:
        path = directory / "run.json"
        if not path.is_file():
            print("run: no %s" % path, file=sys.stderr)
            return 1
        outcome = json.loads(path.read_text(encoding="utf-8"))
        match = [row for row in outcome.get("checks", []) if row["check"] == args.check]
        if not match or match[0].get("end_ns") is None:
            print("run: no check named %s with an end mark" % args.check, file=sys.stderr)
            return 1
        device_ns = match[0]["end_ns"]
    point = nearest(points, device_ns)
    if point is None:
        return 1
    out = Path(args.out) if args.out else directory / "frames" / ("%d.png" % point[0])
    if not extract(directory / "screen.mp4", out, point[1]):
        print("run: no ffmpeg to extract %s" % out, file=sys.stderr)
        return 1
    print("%s (frame %d, %.3f s)" % (out, point[0], point[1] / 1000.0))
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    sub = parser.add_subparsers(dest="command", required=True)

    manifest = sub.add_parser("manifest", help="write run.json and checks.csv")
    manifest.add_argument("--dir", required=True)
    manifest.add_argument("--version", required=True)
    manifest.add_argument("--sha256", default="")
    manifest.add_argument("--package", default="io.github.mbanucu.a11yprobe")
    manifest.add_argument("--serial", default="")
    manifest.add_argument("--started", default="")
    manifest.add_argument("--restore", default="")
    manifest.set_defaults(func=write_manifest)

    listing = sub.add_parser("show", help="print the check-to-frame map")
    listing.add_argument("--dir", required=True)
    listing.set_defaults(func=show)

    picture = sub.add_parser("frame", help="extract one recorded picture")
    picture.add_argument("--dir", required=True)
    picture.add_argument("--check", default="")
    picture.add_argument("--at", type=int, default=0)
    picture.add_argument("--out", default="")
    picture.set_defaults(func=frame)

    args = parser.parse_args(argv)
    return args.func(args)


if __name__ == "__main__":
    sys.exit(main())
