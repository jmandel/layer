#!/usr/bin/python3
"""Runs inside Layer's Linux, and does what LinuxServer asks.

Each connection on vsock port 7001 carries one request, a line of JSON, and
then the data that goes with it. Answers to `run` are the command's output as
it comes, then \\x1e and its exit code. Other answers are a line of JSON.

/layers/base  Debian with the usual tools. Never changed.
/machine      what agents work in: the base, and whatever they changed (up).
              Starting over is throwing "up" away, except for the chats' files.
"""
import hashlib, itertools, json, os, re, select, shlex, shutil, signal, socket, stat, subprocess, sys
import tempfile, threading, time, uuid
from contextlib import suppress
from pathlib import Path

PORT = 7001
HERE, FILES = "/opt/layer", ("agent.py", "provision.sh", "web.js")
BASE, MACHINE = "/layers/base", "/machine"
ENV = {
    "HOME": "/root", "USER": "root", "SHELL": "/bin/bash", "LANG": "C.UTF-8", "TERM": "dumb",
    "PATH": "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin", "DEBIAN_FRONTEND": "noninteractive",
    "PIP_BREAK_SYSTEM_PACKAGES": "1", "PIP_ROOT_USER_ACTION": "ignore", "NODE_PATH": "/usr/local/lib/node_modules",
}

TOOLS = " ".join("""
bash-completion build-essential ca-certificates chromium curl ffmpeg file fonts-noto-color-emoji
fonts-noto-core git imagemagick jq less nodejs npm openssh-client pandoc poppler-utils python-is-python3
python3-bs4 python3-dev python3-docx python3-lxml python3-matplotlib python3-numpy python3-openpyxl
python3-pandas python3-pil python3-pip python3-pypdf python3-reportlab python3-requests python3-venv
ripgrep rsync sqlite3 tesseract-ocr unzip wget xz-utils zip
""".split())
TOOLS_HASH = hashlib.sha256(TOOLS.encode()).hexdigest()
VERIFY = f"""
python -c 'import bs4, lxml.etree, PIL.Image, docx, reportlab, openpyxl, pypdf, pandas, matplotlib, requests'
for cmd in chromium web node pandoc pdftotext; do command -v "$cmd" >/dev/null || exit 1; done
echo {TOOLS_HASH} > /etc/layer-tools.hash
"""

if __name__ == "__main__" and sys.argv[1:] in (["tools"], ["verify"]):
    print(TOOLS if sys.argv[1] == "tools" else VERIFY)
    sys.exit()

upgrade_lock = threading.Lock()
checked_pid = None
lock = threading.RLock()
inside_pid = None  # (Popen of the namespaces, pid of the process holding them)
runs_lock = threading.Lock()
runs = {}  # run id -> {Popen: cgroup}
sequence = itertools.count()
WORK = Path("/sys/fs/cgroup/layer-work.slice")
pending = {}  # still-populated group -> run id after the foreground command exited


def boot_id():
    with suppress(OSError):
        if value := Path("/proc/sys/kernel/random/boot_id").read_text().strip():
            return value
    return str(uuid.uuid4())


BOOT_ID = boot_id()


def cgroup_name(value):
    return re.sub(r"[^a-zA-Z0-9_.-]", "_", str(value))[:120]


def workspace_group(folder):
    return WORK / ("chat-" + cgroup_name(folder.strip("/")))


def run_group(folder, rid, task=False):
    """Memory control is optional. Even without it we can still kill a whole run."""
    def setting(path, value):
        with suppress(OSError):
            path.write_text(value)

    root = WORK.parent
    chat = workspace_group(folder)
    group = chat / f"task-{rid}" if task else chat / f"run-{cgroup_name(rid)}-{next(sequence)}"
    try:
        if not (root / "cgroup.controllers").exists():
            return None
        for parent, child in ((root, WORK), (WORK, chat), (chat, group)):
            setting(parent / "cgroup.subtree_control", "+memory")
            child.mkdir(exist_ok=child != group)
        setting(WORK / "memory.high", "2147483648")
        setting(WORK / "memory.max", "2576980377")
        setting(group / "memory.oom.group", "1")
        return group
    except OSError:
        return None


def retire(group, rid):
    if group is None:
        return
    try:
        group.rmdir()
    except FileNotFoundError:
        pass
    except OSError:
        pending[group] = rid
        return
    pending.pop(group, None)


def workload(args, group=None):
    # Run before nsenter forks, without a preexec_fn in the threaded agent.
    script = "echo 0 > /proc/self/oom_score_adj || exit 1\n"
    if group:
        script += f"echo 0 2>/dev/null > {shlex.quote(str(group))}/cgroup.procs || :\n"
    return ["/bin/sh", "-c", script + 'exec "$@"', "workload", *args]


def ensure():
    """Opens the machine if it isn't open. Returns the pid whose namespaces to enter."""
    global inside_pid
    with lock:
        if inside_pid and inside_pid[0].poll() is None:
            return inside_pid[1]
        for x in ("up", "work", "root"):
            os.makedirs(f"{MACHINE}/{x}", exist_ok=True)
        script = f"""set -e
mount -t overlay overlay -o lowerdir={BASE},upperdir={MACHINE}/up,workdir={MACHINE}/work {MACHINE}/root
cd {MACHINE}/root
mkdir -p proc sys dev run tmp work etc/apt/apt.conf.d
mount -t proc proc proc
mount --rbind /sys sys
mount --rbind /dev dev
mount -t tmpfs -o mode=755 tmpfs run
mount -t tmpfs -o mode=1777 tmpfs tmp
cp -L /etc/resolv.conf etc/resolv.conf 2>/dev/null || true
echo 'DPkg::Lock::Timeout "300";' > etc/apt/apt.conf.d/90wait  # agents share it
hostname linux
# Explicit SIG_IGN survives exec and makes the kernel reap PID 1's adopted children.
trap '' CHLD
echo ready
exec chroot . /bin/sleep infinity"""
        p = subprocess.Popen(
            ["unshare", "--pid", "--uts", "--ipc", "--mount", "--propagation", "private", "--fork", "--kill-child", "bash", "-c", script],
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL, start_new_session=True, env=ENV)
        said = []
        for line in p.stdout:
            said.append(line.decode(errors="replace"))
            if said[-1].strip() == "ready":
                break
        else:
            raise RuntimeError("couldn't open the machine: " + "".join(said)[-400:])
        with open(f"/proc/{p.pid}/task/{p.pid}/children") as f:
            inside_pid = (p, int(f.read().split()[0]))
        return inside_pid[1]


def halt():
    global inside_pid
    with lock:
        if inside_pid:
            inside_pid[0].kill()
            inside_pid[0].wait()
            inside_pid = None


def enter(pid):
    return ["nsenter", "-t", str(pid), "-m", "-p", "-u", "-i", "-r", "-w", "--", "/bin/bash"]


def upgrade(pid):
    """Try once per mounted machine. Other requests (including stop/status) stay available."""
    global checked_pid
    with upgrade_lock:
        if checked_pid == pid:
            return
        checked_pid = pid
        script = f"""
command -v python >/dev/null || ln -s /usr/bin/python3 /usr/local/bin/python || true
[ "$(cat /etc/layer-tools.hash 2>/dev/null)" != "{TOOLS_HASH}" ] || exit 0
apt-get -qq update
apt-get -qq -y install --no-upgrade --no-install-recommends {TOOLS}
{VERIFY}
"""
        try:
            with subprocess.Popen(workload(enter(pid) + ["-ec", script]), env=ENV, start_new_session=True,
                                  stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL) as p:
                try:
                    p.wait(timeout=90)
                except subprocess.TimeoutExpired:
                    kill(p)
        except OSError as e:
            print("tool upgrade skipped:", e, file=sys.stderr)


def run(conn, req):
    with lock:
        pid = ensure()
        if subprocess.run(workload(enter(pid) + ["-c", ":"]), capture_output=True, stdin=subprocess.DEVNULL, env=ENV).returncode != 0:
            op_reset()
            pid = ensure()
            conn.sendall(b"(Linux was too broken to run anything, so it has been started over. Files in /work are still there; installed software isn't.)\n")
    upgrade(pid)
    folder = req["folder"].strip("/")
    path = shlex.quote("/work/" + folder)
    args = enter(pid) + ["-c", f"mkdir -p {path}; cd {path}\n" + req["command"]]
    rid = req.get("run") or str(uuid.uuid4())
    with runs_lock:
        group = run_group(folder, rid)
        try:
            p = subprocess.Popen(workload(args, group), stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                                 stderr=subprocess.STDOUT, start_new_session=True, env=ENV)
        except (OSError, ValueError):
            retire(group, rid)
            raise
        runs.setdefault(rid, {})[p] = group
    late = threading.Event()
    whole = False

    def stop():
        late.set()
        kill(p, group)
    timer = threading.Timer(req.get("seconds", 60), stop)
    timer.start()
    # A background process may hold the output open; the command itself ending is what counts.
    try:
        os.set_blocking(p.stdout.fileno(), False)
        ended = None
        while True:
            try:
                data = os.read(p.stdout.fileno(), 65536)
            except BlockingIOError:
                data = None
            if data:
                conn.sendall(data)
                continue
            if data == b"" or (ended and time.monotonic() - ended > 0.2):
                break
            if p.poll() is not None and ended is None:
                ended = time.monotonic()
            time.sleep(0.01)
        code = p.wait()
        whole = True
        conn.sendall(b"\x1e" + (b"late" if late.is_set() else str(code if code >= 0 else 128 - code).encode()))
    finally:
        timer.cancel()
        if not whole:
            kill(p, group)  # After a normal end, what it left in the background goes on.
            p.wait()
        p.stdout.close()
        with runs_lock:
            del runs[rid][p]
            if not runs[rid]:
                del runs[rid]
            retire(group, rid)


def kill_group(group):
    with suppress(OSError):
        (group / "cgroup.kill").write_text("1")


def kill(p, group=None):
    if group:
        kill_group(group)
    try:
        os.killpg(p.pid, signal.SIGKILL)
    except ProcessLookupError:
        pass


def inside(path):
    """A path in the machine, as seen from out here, with its links followed as they lead in there."""
    root = f"/proc/{ensure()}/root"
    args = workload(["chroot", root, "realpath", "-m", path])
    return root + subprocess.run(args, capture_output=True, text=True, check=True).stdout.strip()


def recvall(conn, n, out):
    while n > 0:
        b = conn.recv(min(n, 1 << 20))
        if not b:
            raise EOFError("cut short")
        out.write(b)
        n -= len(b)


def handle(conn):
    try:
        with conn:
            line = b""
            while not line.endswith(b"\n"):
                c = conn.recv(1)
                if not c:
                    return
                line += c
            req = json.loads(line)
            op = req["op"]
            try:
                if op == "run":
                    return run(conn, req)
                answer = ops[op](conn, req) or {}
                conn.sendall(json.dumps({"ok": True, **answer}).encode() + b"\n")
            except (BrokenPipeError, ConnectionResetError):
                raise
            except Exception as e:
                text = str(e) or type(e).__name__
                conn.sendall(("error: " + text + "\x1e1").encode() if op == "run" else json.dumps({"ok": False, "error": text}).encode() + b"\n")
    except (BrokenPipeError, ConnectionResetError, OSError):
        pass


# Keep a short result cache for commands which exit before the host attaches.
tasks = {}
LOG_LIMIT = 8 << 20


def drain_task(pipe, path, tail):
    size = 0
    out = path.open("xb", buffering=0)
    try:
        while data := os.read(pipe.fileno(), 65536):
            tail.extend(data)
            del tail[:-2048]
            while data:
                if size == LOG_LIMIT:
                    out.close()
                    path.replace(str(path) + ".1")
                    out = path.open("xb", buffering=0)
                    size = 0
                n = out.write(data[:LOG_LIMIT - size])
                size += n
                data = data[n:]
    finally:
        out.close()


def supervise_task(p, group, tid, seconds, path, result, finished):
    start = time.monotonic()
    tail = bytearray()
    failed = threading.Event()

    def drain():
        try:
            drain_task(p.stdout, path, tail)
        except OSError:
            failed.set()
            kill(p, group)

    reader = threading.Thread(target=drain, daemon=True)
    reader.start()
    try:
        try:
            code = p.wait(timeout=seconds)
            state = "done" if code == 0 and not failed.is_set() else "failed"
        except subprocess.TimeoutExpired:
            state = "timed_out"
            kill(p, group)
            code = p.wait()
    finally:
        # Descendants can inherit the pipe, so terminate them before joining.
        kill_group(group)
        reader.join()
        p.stdout.close()
        with runs_lock:
            runs.pop(tid, None)
            with suppress(OSError, ValueError):
                events = dict(line.split() for line in (group / "memory.events").read_text().splitlines())
                if int(events.get("oom_kill", 0)):
                    state = "oom"
            retire(group, tid)
    result.update(state=state, exitCode=code if code >= 0 else 128 - code,
                  elapsedMs=int((time.monotonic() - start) * 1000), tail=tail.decode(errors="replace"))
    finished.set()


def op_start(conn, req):
    folder, tid = req["folder"], req["taskId"]
    seconds = req.get("seconds", 3600)
    if not all(re.fullmatch(r"[a-zA-Z0-9_-]{1,100}", x) for x in (folder, tid)):
        raise ValueError("invalid workspace or task id")
    if type(seconds) is not int or not 1 <= seconds <= 21600:
        raise ValueError("invalid task duration")
    pid = ensure()
    cwd = "/work/" + folder
    directory = Path(inside(cwd + "/.tasks"))
    directory.mkdir(parents=True, exist_ok=True)
    log = f".tasks/{tid}.log"
    args = enter(pid) + ["-c", f"cd {cwd} || exit 1\n" + req["command"]]
    with runs_lock:
        if tid in tasks or tid in runs:
            raise ValueError("duplicate task")
        group = run_group(folder, tid, task=True)
        if not group or not (group / "cgroup.kill").exists():
            retire(group, tid)
            raise RuntimeError("tasks require cgroup v2 with cgroup.kill")
        p = None
        try:
            # Gate exec until the parent has successfully moved the child. No
            # preexec_fn, and no fallback to an unscoped process on failure.
            gate = ["/bin/sh", "-c", 'read ready || exit 1; exec "$@"', "task"]
            p = subprocess.Popen(gate + workload(args), stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                 stderr=subprocess.STDOUT, start_new_session=True, env=ENV)
            (group / "cgroup.procs").write_text(str(p.pid))
            p.stdin.write(b"go\n")
            p.stdin.close()
            result, finished = {"log": log}, threading.Event()
            runs[tid] = {p: group}
            tasks[tid] = result, finished
            threading.Thread(target=supervise_task, daemon=True, args=(
                p, group, tid, seconds, directory / (tid + ".log"), result, finished)).start()
        except Exception:
            if p:
                kill(p, group)
                p.wait()
                p.stdin.close()
                p.stdout.close()
            runs.pop(tid, None)
            tasks.pop(tid, None)
            retire(group, tid)
            raise
        for key in [k for k, (_, event) in tasks.items() if event.is_set()][:-32]:
            del tasks[key]
    return {"state": "running", "log": log}


def op_wait(conn, req):
    tid = req["taskId"]
    with runs_lock:
        result, finished = tasks[tid]
    finished.wait()
    with runs_lock:
        tasks.pop(tid, None)
    return result


def op_stop(conn, req):
    target = req["run"]
    if target.startswith("workspace:"):
        chat = workspace_group(target[len("workspace:"):])
        with runs_lock:
            kill_group(chat)
            for entries in runs.values():
                for p, group in entries.items():
                    if group and group.parent == chat:
                        kill(p, group)
            for group in list(pending):
                if group.parent == chat:
                    kill_group(group)
        return
    with runs_lock:
        for p, group in runs.get(target, {}).items():
            kill(p, group)
        for group, rid in pending.items():
            if rid == target:
                kill_group(group)


def op_put(conn, req):
    path = inside(req["path"])
    directory = os.path.dirname(path)
    os.makedirs(directory, exist_ok=True)
    fd, temp = tempfile.mkstemp(dir=directory)
    try:
        with os.fdopen(fd, "wb") as f:
            recvall(conn, req["size"], f)
            f.flush()
            mode = 0o644
            with suppress(FileNotFoundError):
                mode = stat.S_IMODE(os.stat(path).st_mode)
            os.fchmod(fd, mode)
        os.replace(temp, path)
    except BaseException:
        with suppress(FileNotFoundError):
            os.unlink(temp)
        raise


def op_get(conn, req):
    path = inside(req["path"])
    with open(path, "rb") as f:
        size = os.fstat(f.fileno()).st_size
        conn.sendall(json.dumps({"ok": True, "size": size}).encode() + b"\n")
        while b := f.read(1 << 20):
            conn.sendall(b)
    raise BrokenPipeError  # answered already


def op_connect(conn, req):
    port = req.get("port")
    if type(port) is not int or not 1 <= port <= 65535:
        raise ValueError("invalid port")
    ensure()
    with socket.create_connection(("127.0.0.1", port), timeout=5.0) as sock:
        sock.settimeout(None)
        conn.sendall(json.dumps({"ok": True}).encode() + b"\n")

        def shutdown(stream, how):
            try:
                stream.shutdown(how)
            except OSError:
                pass

        def pump(src, dst):
            try:
                while data := src.recv(65536):
                    dst.sendall(data)
                # Preserve a write half-close, but on hangup also wake a
                # blocked read from an otherwise silent event stream.
                poll = select.poll()
                poll.register(src, select.POLLHUP)
                shutdown(dst, socket.SHUT_RDWR if poll.poll(0) else socket.SHUT_WR)
            except OSError:
                shutdown(src, socket.SHUT_RDWR)
                shutdown(dst, socket.SHUT_RDWR)

        threads = [threading.Thread(target=pump, args=pair, daemon=True)
                   for pair in ((conn, sock), (sock, conn))]
        try:
            for thread in threads:
                thread.start()
            for thread in threads:
                thread.join()
        except RuntimeError as error:
            shutdown(sock, socket.SHUT_RDWR)
            shutdown(conn, socket.SHUT_RDWR)
            raise BrokenPipeError from error
    raise BrokenPipeError  # no JSON after the handshake


def op_reset(conn=None, req=None):
    """Back to plain Debian, but for the chats' files."""
    with lock:
        halt()
        old = MACHINE + ".old"
        shutil.rmtree(old, ignore_errors=True)
        if os.path.exists(MACHINE):
            os.rename(MACHINE, old)
        if os.path.isdir(old + "/up/work"):
            os.makedirs(MACHINE + "/up")
            os.rename(old + "/up/work", MACHINE + "/up/work")
        shutil.rmtree(old, ignore_errors=True)


def jobs():
    """Count live and zombie processes, excluding the namespace init."""
    # The slice aggregates all descendants, including nested PID namespaces.
    populated = 0
    with suppress(OSError):
        populated = int("populated 1" in (WORK / "cgroup.events").read_text().splitlines())
    machine = inside_pid
    if not machine or machine[0].poll() is not None:
        return populated, 0
    live = zombies = 0
    try:
        space = os.readlink(f"/proc/{machine[1]}/ns/pid")
    except OSError:
        return populated, 0
    for d in os.listdir("/proc"):
        if not d.isdigit() or int(d) == machine[1]:
            continue
        try:
            if os.readlink(f"/proc/{d}/ns/pid") != space:
                continue
            # comm can contain spaces and closing parentheses.
            state = Path(f"/proc/{d}/stat").read_bytes().rsplit(b") ", 1)[1][:1]
            zombies += state == b"Z"
            live += state not in (b"Z", b"X")
        except OSError:
            pass
    return max(live, populated), zombies


def op_status(conn, req):
    s = os.statvfs("/")
    with runs_lock:
        for group, rid in pending.copy().items():
            retire(group, rid)
        running = sum(map(len, runs.values()))
    live, zombies = jobs()
    return {"running": running, "jobs": live, "zombies": zombies, "bootId": BOOT_ID,
            "ready": os.path.exists(BASE + "/.ready"), "used": (s.f_blocks - s.f_bfree) * s.f_frsize, "size": s.f_blocks * s.f_frsize}


def op_debug(conn, req):
    """For working on the agent itself: a command outside the machine."""
    r = subprocess.run(workload(["bash", "-c", req["command"]]), capture_output=True, text=True, timeout=30)
    raise RuntimeError(r.stdout + r.stderr)


def op_clock(conn, req):
    time.clock_settime(time.CLOCK_REALTIME, req["ms"] / 1000)


def version():
    """What Layer compares with its own copy of these files, to send newer ones."""
    h = hashlib.sha256()
    for f in FILES:
        with open(HERE + "/" + f, "rb") as x:
            h.update(x.read())
    return h.hexdigest()


def op_version(conn, req):
    return {"version": VERSION}


def op_update(conn, req):
    for f in FILES:
        with open(f"{HERE}/{f}.new", "w") as x:
            x.write(req["files"][f])
        os.chmod(f"{HERE}/{f}.new", 0o755)
    for f in FILES:
        os.rename(f"{HERE}/{f}.new", f"{HERE}/{f}")
    if os.path.exists(BASE + "/.ready"):
        shutil.copy(HERE + "/web.js", BASE + "/usr/local/bin/web")
    threading.Timer(0.1, os._exit, [0]).start()  # systemd starts the new one; the machine isn't open yet


def op_off(conn, req):
    subprocess.Popen(["systemctl", "poweroff"])


ops = {k[3:]: v for k, v in list(globals().items()) if k.startswith("op_")}


def ensure_oom_policy():
    drop = Path("/etc/systemd/system/layer-agent.service.d/10-oom.conf")
    policy = "[Service]\nOOMPolicy=continue\n"
    try:
        if drop.exists() and drop.read_text() == policy:
            return
        drop.parent.mkdir(exist_ok=True)
        drop.write_text(policy)
        subprocess.run(["systemctl", "daemon-reload"], check=True, timeout=10)
    except (OSError, subprocess.SubprocessError) as e:
        print("OOM policy:", e, file=sys.stderr)


def grow_disk():
    with suppress(OSError, ValueError):
        size = int(Path("/sys/block/vda/size").read_text()) * 512
        fs = os.statvfs("/")
        # statvfs excludes ext4 metadata, even on a fully grown disk.
        if fs.f_blocks * fs.f_frsize < size * 0.9:
            subprocess.run(["resize2fs", "/dev/vda"], capture_output=True)


def main():
    global VERSION
    VERSION = version()
    ensure_oom_policy()
    grow_disk()
    s = socket.socket(socket.AF_VSOCK, socket.SOCK_STREAM)
    s.bind((socket.VMADDR_CID_ANY, PORT))
    s.listen(64)
    print("agent ready", flush=True)
    while True:
        conn, _ = s.accept()
        threading.Thread(target=handle, args=(conn,), daemon=True).start()


if __name__ == "__main__":
    main()
