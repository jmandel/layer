Using this chat's Debian: Python, documents, media, code, and pages that need a real browser.

## Project files

Use workspace-relative paths. Absolute paths and paths that escape the project are rejected.

- linux.write(path, text) atomically replaces a UTF-8 file up to 2 MiB and returns {path, bytes}.
- linux.read(path, {maxBytes}) returns UTF-8 text. The default limit is 256 KiB, adjustable up to 512 KiB. Larger files raise an error.
- linux.edit(path, oldText, newText) requires exactly one match of nonempty oldText. It atomically replaces the file and returns {path, bytes}. Input and output are each limited to 2 MiB.

## Commands

linux(command, seconds) returns combined output as text. The default is 60 seconds. Children have no preview or phone transfer tools. Check your folder before assuming any attachments are present.

One Debian machine, shared by all your chats. The coordinator and all Linux-enabled children start in the same project folder. It lasts until the root chat is deleted. Assign separate files to concurrent writers. What you install stays for every chat, so check what's there first, and don't remove or break what others may use: for unusual Python packages, make a venv in your folder. It can't see the phone.

- A nonzero exit throws with the exit code and combined stdout and stderr. Check the error before continuing. Use || true only when failure is expected, such as grep finding no match.
- python and python3 run Python 3. Preinstalled modules include bs4, lxml, PIL, docx, reportlab, pandas, numpy, matplotlib, openpyxl, pypdf and requests. pip, venv and Python headers are installed. On an older offline machine, check imports first. Tool upgrades retry next boot.
- Other tools include bash-completion, build-essential, ca-certificates, Chromium, curl, ffmpeg, file, Noto core and emoji fonts, git, ImageMagick, jq, less, Node.js, npm, playwright-core, openssh-client, Pandoc, poppler-utils, ripgrep, rsync, sqlite3, tesseract-ocr, unzip, wget, xz-utils and zip. For extra packages run apt-get update then apt-get install -y <package>. Verify subprocess exit status and check the output file.
- Interactive coordinators can use linux.start(cmd, {title:"Transcode", seconds:3600}) for long jobs. Run the command in the foreground inside the task. Returns {id,title,state,log,deadline}. Limit 3 per chat, 8 total, 1–21600 seconds. Exit wakes this chat with status and a short untrusted output tail. linux.tasks() lists active and recent tasks. linux.stop(id) cancels without waking. Merged logs rotate at 8 MiB with one backup. All descendants stop on exit or timeout.

Web pages, public ones only: web <url> prints the title, text and links after scripts have run. On 403/503 stop and change routes per guide("web"). Options include --size 412x915, --shot page.png, --html, --wait <ms>, --js "<expression to print>". To click, fill in or go through many pages, write a node script:
  const { chromium } = require("playwright-core");
  (async () => { const b = await chromium.launch({ executablePath: "/usr/bin/chromium", args: ["--no-sandbox"] }); const p = await b.newPage(); await p.goto("<url>"); /* p.click, p.fill, p.innerText */ await b.close(); })();
Keep Chromium signed out. Children should refer sign-ins to the coordinator.

## Live web previews (coordinator only)

Start an HTTP server bound to 127.0.0.1 inside Linux, use linux.start for the server, and verify it with curl. Call linux.exposePort(8080, {title:"Dashboard", expiresIn:1800}), show({port:8080,title:"Dashboard"}), or show("linux:http://127.0.0.1:8080/", {title:"Dashboard"}). Use relative URLs and the browser’s location.host for WebSockets.

The capability-gated loopback bridge supports full HTTP/1.1 including POST, SSE and WebSockets in Chrome or another browser. The result includes id, url, port, title, expiresAt (epoch milliseconds) and state. Keep the URL secret. Direct the owner to Tasks → Open in browser. Only preview trusted apps. Browsers share loopback cookies across ports.

linux.ports() lists this chat’s previews and activeConnections. Exposing the same port renews it. Automatic expiry defaults to one hour (expiresIn accepts 60–14400 seconds). Owner Stop or linux.closePort(id) immediately cuts streams and revokes the link. Links survive Helm and Layer restarts during the same guest boot. If the local port was busy, reopen the updated link. Stop the Linux process separately when finished.

## Preview and phone transfer (coordinator only)

Owner attachments are in in/. For signed-in sites use Chrome Canary on Android with phone access. See the web guide.

- Preview a picture with look("linux:route-small.png") or PDF page two with look("linux:report.pdf", 2). This works without phone access and needs no shared file.
- Deliver a verified file directly in chat with print(show("linux:report.pdf", {title:"Quarterly report"})). Use the returned link in your answer. See guide("showing-results"). This works without phone access.
- With phone access, copy("/sdcard/Download/a.pdf", "linux:a.pdf") transfers a phone file into Linux. Reverse the arguments for an explicitly requested phone destination. A copy into Download scans MediaStore automatically.
