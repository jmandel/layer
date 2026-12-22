# Linux for Helm: what a test on the Fold showed

Tested 2026-12-22 on a Pixel 11 Pro Fold, Android 17. Not built into Helm yet.

## It works from the shell user

- The shell user holds `USE_CUSTOM_VIRTUAL_MACHINE` and `MANAGE_VIRTUAL_MACHINE`, so HelmServer can run a VM. No root, and no need for Google's Terminal app.
- Debian 13's stock arm64 kernel and image boot unchanged (`nocloud` image; kernel and initrd copied out of `/boot`).
- [Vm.java](Vm.java) is the launcher used, run with `app_process`.

| | |
|---|---|
| Launch to a root shell | 7 s |
| New fork | 0.1 to 0.2 s |
| Headless Chromium, load a page and save a picture | 1.8 s; two at once in two forks 2.0 s |
| Pause / resume | 12 ms / 3 ms, no CPU while paused |
| Clean shutdown | 3 s; forks survive a restart |
| Memory on the phone | up to the VM's full size (2.9 GB for a 3 GB VM), returned at shutdown |
| Disk | 2.5 GB with Chromium, git, ffmpeg, sqlite, Node, Weston |

A fork is an overlay on the read-only base with its own `/tmp` and process list, and a `/shared` folder common to all. Removing Python in one left the other working.

## What to know when building it

- Use the Java interface (`android.system.virtualmachine`), not the `vm` command: `vm` has no network setting.
- Ask for a display and GPU even when none is wanted. Without them the VM didn't get as far as starting: `crosvm` rejected `--net`.
- Never start a second VM on the same disk. Doing so by accident ruined the image. Check for a running one, and hold a lock.
- A VM ends when the process that launched it does. The shell can't signal `crosvm` itself.
- Delete the VM's state folder before creating it again, or `create` fails.
- The clock starts wrong, which breaks HTTPS. Set it from the phone at boot, and after a resume.
- Turn off `systemd-firstboot`, or the first boot waits for someone to type a timezone.

## Not tested

Battery use (the phone was charging), a visible desktop, sharing phone folders, memory handed back while running, and what Android does to the VM when memory is short.
