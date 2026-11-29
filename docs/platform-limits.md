# Platform limits the terminal has to design around

Two pieces of Android/Termux behaviour decide whether a session survives, and
neither is a defect in this repository. They are recorded here because the
design compensates for them and a future change must not undo that.

## Android trims an app's phantom processes at 32

Android's `PhantomProcessList` counts every child process an app spawns. On the
XPLORE 2 the limit is 32:

```bash
adb shell device_config list activity_manager   # max_phantom_processes=32
```

When the count crosses it, ActivityManager kills *all* of the app's phantom
processes at once. Observed on 2026-11-22 at 12:00:57, while an e2e run was in
progress:

```
am_kill : [0,14068,ld.so,0,Trimming phantom processes,363680]
ActivityManager: Killing PhantomProcessRecord {8e6a577 14068:7073:ld.so/u0a514}: Trimming phantom processes
ActivityManager: Process PhantomProcessRecord {939980 20367:7073:ld-linux-aarch64.so.1/u0a514} died
```

The sweep took sshd, adb, five `gpg-agent`s, `dirmngr`, `keyboxd`, several shells
and the process running the agent itself (`ld.so`, Freebuff). There was nothing
in the kernel log: no OOM, no tombstone, 6.6 GB of memory available and disk at
8%.

**What this repository does about it.** A sample session used to leak five
processes (see below); a run that left eight sessions behind added 40 phantom
processes. Sessions now end with the app (the wrapper hangs up the pty when its
control socket closes) and `samples/e2e.sh` reaps leftovers after every check, so
a full run peaks around 14 processes.

**What stays external.** The limit can only be changed over adb:

```bash
adb shell settings put global settings_enable_monitor_phantom_procs false
adb shell device_config put activity_manager max_phantom_processes 256
```

Any tool that spawns many children under Termux — builds, test harnesses,
background agents — can still be trimmed as collateral.

## `am force-stop` does not end a `RUN_COMMAND` session's children

A sample session started through Termux's `RUN_COMMAND` service runs as a
`bash -lc` wrapper that opens a pty with `script` and pipes it over a loopback
socket to the app. When the app is force-stopped, the socket closes but the
wrapper keeps running: nothing closes the pty (`script` puts its shell in a new
session), so it falls outside the app's process group and `am force-stop` cannot
reach it. Four such trees were found alive at once, five processes each:

```
bash -lc '... exec 3<>/dev/tcp/127.0.0.1/43577 ... script -q -f -e -c "tty > ~/.native-terminal/pty; ... bash -i" /dev/null'
  └─ script -q -f -e -c tty > ~/.native-terminal/pty ...
     └─ bash -i
        └─ python3 -c ... (the page program, still drawing into a pty nobody reads)
```

These accumulate across checks until the 32-process trim above kills the whole
Termux tree.

**What this repository does about it.** The wrapper watches its control socket
and, when it closes, hangs the pty up (`pkill -HUP -t <pts>`, then `SIGKILL`
after a second) — what closing a terminal window does. `samples/e2e.sh` also
reaps leftover trees after each check, including page programs orphaned by a
launch that never connected.

**What stays external.** Android gives no signal to a `RUN_COMMAND` session when
the requesting app dies, and Termux has no API to end one from the app side. A
wrapper that supervises its own pty is the only mechanism found.

## Where the code lives

| limit | mitigation |
|---|---|
| phantom-process trim | session lifetime tied to the app's control socket; per-check reaping in `samples/e2e.sh` |
| force-stop orphans | pty hang-up in the session wrapper (`SIGHUP`, then `SIGKILL`) |

If either mitigation is removed, the corresponding section here has to change
with it; the numbers above are the reason it exists.
