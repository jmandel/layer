# Linux on the phone

Layer keeps one Debian machine on the phone and lends it to apps the owner allowed. Helm uses it for Python, documents, media, code, and public web pages that need a real browser. It's for headless work; there is no desktop.

## Who does what

- **LinuxServer** (`android/app/.../linux/LinuxServer.java`) holds the machine. It's a process of the shell user, started through Layer's helper, because the shell user may run virtual machines and because a machine ends with the process that started it: updating Layer or Helm ends no work.
- **LinuxService** in Layer decides who may use it. Only Helm, once the owner has approved Helm running the phone.
- **agent.py** runs inside, as do `web.js` (the `web` command) and `provision.sh`. They ship in Layer's assets, and a machine with older ones is given the new ones when it starts.
- **Helm** has the `linux` and `linux_copy` tools, a switch in the tool picker and a guide.
- Agents let in through Remote Agent Access can use it as the shell user:
  `CLASSPATH=$(pm path dev.mandel.layer | head -1 | cut -d: -f2) app_process /system/bin dev.mandel.layer.linux.LinuxServer run <folder> '<script>'` (also `status`, `reset`, `off`).

## How it behaves

- One machine, shared by every chat. Each works in `/work/<chat>`; what one installs, all have. A deleted chat's folder goes with it.
- It starts when first needed (about 7 s) and shuts down after 10 idle minutes, giving its memory back. A background job keeps it up for 3 hours at most. It has 3 GB.
- What agents change is a layer over an untouched base. Starting over drops that layer and keeps `/work`. A machine that can't run bash starts over by itself, and says so to the agent.
- Agents aren't isolated from each other. It protects the phone from them, not one from another.
- The browser is signed in nowhere. What needs the owner's account belongs on Helm's Android screen, where they're signed in.

## Installing the image

`tools/linux-image/build.sh --push` makes it from Debian's cloud image and sends it to the connected phone (400 MB). The first start then installs the tools, which took 11 minutes and needs the network. About 5 GB on disk in all.

## Things learned the hard way

- Use `android.system.virtualmachine`, not the `vm` command, which has no network setting.
- Ask for a display and GPU even though none is wanted. Without them Android starts a cut-down `crosvm` that rejects `--net`.
- Two machines on one disk ruin it. `disk.lock` is held for as long as the server lives.
- Delete the state folder before creating the machine again, or `create` fails.
- The clock starts wrong, which breaks HTTPS; it's set at every start.
- Turn off `systemd-firstboot`, or the first boot waits for someone to type a timezone.
- Android's VM manager is a child of the server and inherits its open sockets, so a socket must be shut down, not just closed.
- Shared folders need a helper Android starts only for its own apps, so files are copied.

Not measured: battery use, and what Android does to the machine when memory is short.
