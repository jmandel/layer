"""Shell commands on the phone or the emulator, putting the emulator back to a known state, and Helm's guides there."""
import base64, json, re, shlex, subprocess, time

HELM = "dev.mandel.layer.helm"
# The connection failing, as opposed to Helm failing.
GONE = re.compile(r"adb: (device offline|error: closed|no devices)|error: (device offline|closed|no devices)|device '[^']*' not found|no phones? connected|phone \"[^\"]*\" is not connected|agent-door\.sock", re.I)

CALENDAR = ("content insert --uri 'content://com.android.calendar/calendars?caller_is_syncadapter=true&account_name=local&account_type=LOCAL'"
            " --bind account_name:s:local --bind account_type:s:LOCAL --bind name:s:local --bind calendar_displayName:s:Personal"
            " --bind calendar_access_level:i:700 --bind visible:i:1 --bind sync_events:i:1 --bind ownerAccount:s:local"
            " --bind calendar_timezone:s:\"$(getprop persist.sys.timezone)\"")
# What an app needs after its data is cleared, besides permission to notify.
AFTER_CLEAR = {
    "com.android.chrome": ["pm grant com.android.chrome android.permission.ACCESS_LOCAL_NETWORK",
                           "am set-debug-app --persistent com.android.chrome",
                           "echo 'chrome --disable-fre --no-default-browser-check --no-first-run' > /data/local/tmp/chrome-command-line"],
    "com.android.providers.calendar": [CALENDAR],
}


class Gone(Exception):
    """The device can't be reached, or couldn't be got ready: nobody's failure."""


class Device:
    def __init__(self, on):
        if on != "layer" and not re.fullmatch(r"emulator-\d+", on):
            raise SystemExit(f"--emulator must be an emulator's serial, since its apps get cleared: {on}")
        self.on, self.real = on, on == "layer"

    def run(self, cmd, timeout=90):
        """Output and exit code."""
        c = ["layer", "phone", "shell", cmd] if self.real else ["adb", "-s", self.on, "shell", cmd]
        try:
            r = subprocess.run(c, capture_output=True, stdin=subprocess.DEVNULL, timeout=timeout)
        except subprocess.TimeoutExpired:
            raise Gone(f"no answer in {timeout} s to: {cmd[:80]}")
        out, err = r.stdout.decode(errors="replace"), r.stderr.decode(errors="replace")
        if r.returncode and GONE.search(err):
            raise Gone(err.strip()[:200])
        return out + (err if r.returncode else ""), r.returncode

    def ok(self, cmd):
        out, code = self.run(cmd)
        if code:
            raise Gone(f"setup failed ({code}): {cmd[:120]}: {out.strip()[:200]}")
        return out

    def there(self):
        try:
            return self.run("echo here", 20)[0].strip() == "here"
        except Gone:
            return False

    def wait(self, seconds):
        end = time.time() + seconds
        while not self.there():
            if time.time() > end:
                return False
            time.sleep(10)
        return True

    def has(self, app):
        return self.run(f"pm path {app}")[1] == 0

    def apk(self):
        """Which build of Helm is really installed."""
        out, _ = self.run(f"sha256sum $(pm path {HELM} | head -1 | cut -d: -f2)")
        m = re.match(r"[0-9a-f]{64}", out)
        return m[0][:12] if m else None

    # The rest is for the emulator.

    def emulator(self):
        if self.real or self.run("getprop ro.boot.qemu; getprop ro.kernel.qemu")[0].split()[:1] != ["1"]:
            raise SystemExit(f"{self.on} isn't an emulator; nothing there gets cleared or set up")

    def reset(self, task):
        """Before a run: the task's apps as if new, then its setup. Returns the settings to put back."""
        self.emulator()
        self.ok("input keyevent WAKEUP; wm dismiss-keyguard")
        for a in task["apps"]:
            if a != "*":
                self.ok(f"pm clear {a}")
                self.run(f"pm grant {a} android.permission.POST_NOTIFICATIONS")
                for c in AFTER_CLEAR.get(a, []):
                    self.ok(c)
        old = {k: self.ok(f"settings get {k}").strip() for k in task.get("restore", [])}
        for c in task.get("setup", []):
            self.ok(c)
        return old

    def tidy(self, task, old):
        for c in task.get("teardown", []):
            self.run(c)
        for k, v in old.items():
            self.run(f"settings delete {k}" if v == "null" else f"settings put {k} {shlex.quote(v)}")
        for a in task["apps"]:
            if a not in ("*", "com.android.settings"):
                self.run(f"pm clear {a}")

    def screen(self, intent):
        """The words on a screen. Helm's server may hold the only automation connection; then Helm reads it for us."""
        self.run(f"am start -W -a {intent}")
        time.sleep(3)
        f = "/data/local/tmp/helm-eval.xml"
        out, _ = self.run(f"rm -f {f}; uiautomator dump {f} >/dev/null 2>&1; cat {f}; rm -f {f}; input keyevent HOME")
        if "<hierarchy" in out:
            return "\n".join(x for x in re.findall(r'(?:text|content-desc)="([^"]+)"', out))
        self.run(f"cmd deviceidle tempwhitelist -d 60000 {HELM}")
        c = self.helm(do="admit", text="Reading a screen to grade a job", name="helm-eval", off="MEMORY")
        try:
            r = self.helm(do="serve", chat=c["chat"], calls=[["js", {"about": "Reading", "code": f"ui.open({json.dumps(intent)}); sleep(3); return ui.see();"}]])
            return r["results"][0]["output"]
        except KeyError:
            raise ValueError(f"can't read the screen: {str(c)[:200]}")
        finally:
            if "chat" in c:
                self.helm(do="dismiss", chat=c["chat"], answer="", keep=False)

    def helm(self, **a):
        arg = base64.b64encode(json.dumps(a).encode()).decode()
        m = re.search(r"result=([A-Za-z0-9+/=]*)", self.run(f"content call --uri content://{HELM}.server/ --method guest --arg {arg}")[0])
        return json.loads(base64.b64decode(m[1])) if m else {}

    def guides(self):
        """The guides Helm wrote itself: name to text. Debug builds only."""
        self.emulator()
        names = self.ok(f"run-as {HELM} sh -c 'mkdir -p files/skills; ls files/skills'").split()
        return {n[:-3]: self.ok(f"run-as {HELM} cat files/skills/{shlex.quote(n)}") for n in names if n.endswith(".md")}

    def forget(self):
        """Clears learned guides and notes about the owner."""
        self.emulator()
        self.ok(f"run-as {HELM} sh -c 'rm -f files/skills/*.md files/notes.json'")
        if self.guides():
            raise Gone("Helm's guides wouldn't clear")

    def put_guides(self, guides):
        for n, text in guides.items():
            b = base64.b64encode(text.encode()).decode()
            self.ok(f"echo {b} | base64 -d | run-as {HELM} sh -c 'cat > files/skills/{n}.md'")
