#!/usr/bin/python3
"""Runs inside Layer's Linux. Keeps the forks and does what LinuxServer asks.

Each connection on vsock port 7001 carries one request, a line of JSON, and
then the data that goes with it. Answers to `run` are the command's output as
it comes, then \\x1e and its exit code. Other answers are a line of JSON.

/layers/<name>  read-only trees. "base" is Debian with the usual tools; saving
                a fork adds a layer, so forks made earlier are unaffected.
/forks/<name>   what one fork changed (up), and the layers under it (layers).
/shared         one folder every fork sees.
"""
import hashlib, json, os, re, shutil, signal, socket, subprocess, sys, threading, time

PORT = 7001
HERE, FILES = "/opt/layer", ("agent.py", "provision.sh", "web.js")
LAYERS, FORKS, SHARED = "/layers", "/forks", "/shared"
CURRENT = "/layers/current"  # the stack new forks start on, top first
NAME = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")
ENV = {
    "HOME": "/root", "USER": "root", "SHELL": "/bin/bash", "LANG": "C.UTF-8", "TERM": "dumb",
    "PATH": "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin", "DEBIAN_FRONTEND": "noninteractive",
    "PIP_BREAK_SYSTEM_PACKAGES": "1", "PIP_ROOT_USER_ACTION": "ignore", "NODE_PATH": "/usr/local/lib/node_modules",
}

lock = threading.RLock()
inits = {}  # fork -> (Popen of its namespaces, pid of the process holding them)
runs = {}  # run id -> Popen


def check(name):
    if not NAME.match(name or ""):
        raise ValueError("bad fork name")
    return name


def stack():
    with open(CURRENT) as f:
        return f.read().split()


def ensure(name):
    """Makes the fork if it's new, and starts its namespaces if they aren't up. Returns the pid to enter."""
    d = f"{FORKS}/{check(name)}"
    with lock:
        if name in inits and inits[name][0].poll() is None:
            return inits[name][1]
        if not os.path.exists(d + "/layers"):
            for x in ("up", "work", "root"):
                os.makedirs(f"{d}/{x}", exist_ok=True)
            with open(d + "/layers.new", "w") as f:
                f.write(" ".join(stack()))
            os.rename(d + "/layers.new", d + "/layers")
        with open(d + "/layers") as f:
            lower = ":".join(f"{LAYERS}/{x}" for x in f.read().split())
        script = f"""set -e
mount -t overlay overlay -o lowerdir={lower},upperdir={d}/up,workdir={d}/work {d}/root
cd {d}/root
mkdir -p proc sys dev run tmp shared work
mount -t proc proc proc
mount --rbind /sys sys
mount --rbind /dev dev
mount -t tmpfs -o mode=755 tmpfs run
mount -t tmpfs -o mode=1777 tmpfs tmp
mount --bind {SHARED} shared
cp -L /etc/resolv.conf etc/resolv.conf 2>/dev/null || true
hostname {name[:20]}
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
            raise RuntimeError("couldn't start the fork: " + "".join(said)[-400:])
        with open(f"/proc/{p.pid}/task/{p.pid}/children") as f:
            inits[name] = (p, int(f.read().split()[0]))
        return inits[name][1]


def halt(name):
    with lock:
        if name in inits:
            p = inits.pop(name)[0]
            p.kill()
            p.wait()


def run(conn, req):
    pid = ensure(req["fork"])
    p = subprocess.Popen(
        ["nsenter", "-t", str(pid), "-m", "-p", "-u", "-i", "-r", "-w", "--", "/bin/bash", "-c", "cd /work\n" + req["command"]],
        stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, start_new_session=True, env=ENV)
    rid = req.get("run") or str(id(p))
    runs.setdefault(rid, set()).add(p)
    late = threading.Event()
    whole = False

    def stop():
        late.set()
        kill(p)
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
            kill(p)  # nobody's listening. After a normal end, what it left in the background goes on.
        runs.get(rid, set()).discard(p)


def kill(p):
    try:
        os.killpg(p.pid, signal.SIGKILL)
    except ProcessLookupError:
        pass


def inside(name, path):
    """A path in a fork, as seen from out here. Follows no links out of it."""
    root = f"/proc/{ensure(name)}/root"
    full = os.path.normpath(os.path.join("/work", path))
    real = subprocess.run(["chroot", root, "realpath", "-m", full], capture_output=True, text=True, check=True).stdout.strip()
    return root + real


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


def op_stop(conn, req):
    for p in list(runs.get(req["run"], ())):
        kill(p)


def op_put(conn, req):
    path = inside(req["fork"], req["path"])
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path + ".part", "wb") as f:
        recvall(conn, req["size"], f)
    os.rename(path + ".part", path)


def op_get(conn, req):
    path = inside(req["fork"], req["path"])
    with open(path, "rb") as f:
        size = os.fstat(f.fileno()).st_size
        conn.sendall(json.dumps({"ok": True, "size": size}).encode() + b"\n")
        while b := f.read(1 << 20):
            conn.sendall(b)
    raise BrokenPipeError  # answered already


def op_copy(conn, req):
    """A new fork that starts where another is now."""
    a, b = f"{FORKS}/{check(req['fork'])}", f"{FORKS}/{check(req['to'])}"
    if not os.path.exists(a + "/layers") or os.path.exists(b):
        return
    subprocess.run(["sync"])
    for x in ("work", "root"):
        os.makedirs(f"{b}/{x}")
    subprocess.run(["cp", "-a", "--reflink=auto", a + "/up", b + "/up"], check=True)
    shutil.copy(a + "/layers", b + "/layers")


def op_drop(conn, req):
    halt(check(req["fork"]))
    shutil.rmtree(f"{FORKS}/{req['fork']}", ignore_errors=True)
    tidy()


def op_save(conn, req):
    """Makes what a fork changed part of what new forks start with."""
    name = check(req["fork"])
    d = f"{FORKS}/{name}"
    halt(name)
    layer = time.strftime("%Y%m%d-%H%M%S-") + name[:20]
    subprocess.run(["cp", "-a", d + "/up", f"{LAYERS}/{layer}.new"], check=True)
    for x in ("work", "in", "root/.cache", "var/cache/apt/archives"):  # one chat's own things
        shutil.rmtree(f"{LAYERS}/{layer}.new/{x}", ignore_errors=True)
    os.rename(f"{LAYERS}/{layer}.new", f"{LAYERS}/{layer}")
    with open(d + "/layers") as f:
        now = [layer] + f.read().split()
    with lock:
        with open(CURRENT + ".new", "w") as f:
            f.write(" ".join(now))
        os.rename(CURRENT + ".new", CURRENT)
    return {"layers": now}


def op_reset(conn, req):
    """New forks start from plain Debian again."""
    with lock, open(CURRENT, "w") as f:
        f.write("base")
    tidy()


def tidy():
    """Removes layers nothing stands on."""
    used = {"base", *stack()}
    for f in os.listdir(FORKS):
        try:
            with open(f"{FORKS}/{f}/layers") as h:
                used |= set(h.read().split())
        except OSError:
            pass
    for x in os.listdir(LAYERS):
        if x != "current" and x not in used:
            shutil.rmtree(f"{LAYERS}/{x}", ignore_errors=True)


def jobs():
    """Processes going on in forks, beside the one that holds each open."""
    n = 0
    with lock:
        spaces = {os.readlink(f"/proc/{pid}/ns/pid"): pid for p, pid in inits.values() if p.poll() is None}
    for d in os.listdir("/proc"):
        try:
            holder = spaces.get(os.readlink(f"/proc/{d}/ns/pid")) if d.isdigit() else None
            n += holder is not None and int(d) != holder
        except OSError:
            pass
    return n


def op_status(conn, req):
    s = os.statvfs("/")
    return {"forks": sorted(os.listdir(FORKS)), "layers": stack(), "running": sum(len(x) for x in runs.values()), "jobs": jobs(),
            "ready": os.path.exists(LAYERS + "/base/.ready"), "used": (s.f_blocks - s.f_bfree) * s.f_frsize, "size": s.f_blocks * s.f_frsize}


def op_debug(conn, req):
    """For working on the agent itself: a command outside every fork."""
    r = subprocess.run(["bash", "-c", req["fork"]], capture_output=True, text=True, timeout=30)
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
    if os.path.exists(LAYERS + "/base/.ready"):
        shutil.copy(HERE + "/web.js", LAYERS + "/base/usr/local/bin/web")
    threading.Timer(0.1, os._exit, [0]).start()  # systemd starts the new one; no fork is up yet


def op_off(conn, req):
    subprocess.Popen(["systemctl", "poweroff"])


ops = {k[3:]: v for k, v in list(globals().items()) if k.startswith("op_")}


VERSION = version()  # of the code that's running, whatever the files say by now


def main():
    subprocess.run(["resize2fs", "/dev/vda"], capture_output=True)  # the image is small; its disk isn't
    for d in (LAYERS, FORKS, SHARED):
        os.makedirs(d, exist_ok=True)
    if not os.path.exists(CURRENT):
        with open(CURRENT, "w") as f:
            f.write("base")
    s = socket.socket(socket.AF_VSOCK, socket.SOCK_STREAM)
    s.bind((socket.VMADDR_CID_ANY, PORT))
    s.listen(64)
    print("agent ready", flush=True)
    while True:
        conn, _ = s.accept()
        threading.Thread(target=handle, args=(conn,), daemon=True).start()


if __name__ == "__main__":
    main()
