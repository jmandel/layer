Using this chat's Debian: Python, documents, media, code, and pages that need a real browser.

## Commands

linux(command, seconds) returns combined output as text. The default is 60 seconds. Children have no preview or phone transfer tools. Check your folder before assuming any attachments are present.

One Debian machine, shared by all your chats. Each command starts in this chat's own folder, which lasts as long as the chat. What you install stays for every chat, so check what's there first, and don't remove or break what others may use: for unusual Python packages, make a venv in your folder. It can't see the phone.

- A nonzero exit throws with the exit code and combined stdout and stderr. Check the error before continuing. Use || true only when failure is expected, such as grep finding no match.
- Already there: python3 (pandas, numpy, matplotlib, openpyxl, pypdf, requests, pillow), node, gcc, git, ffmpeg, imagemagick, pandoc, pdftotext, tesseract, sqlite3, jq, rg. More: apt-get install -y <package>, after apt-get update; pip install <package>. Always run python3 (or your venv's explicit python path), check subprocess exit status, and confirm fresh output files exist before copying or importing them.
- Long jobs: give a longer time limit, to linux() and to the program, or start it with nohup <command> > log 2>&1 & and look at the log later. Linux stops after ten minutes with nothing to do; a background job keeps it going for up to three hours.

Web pages, public ones only: web <url> prints the title, text and links after scripts have run. Also --shot page.png, --html, --wait <ms>, --js "<expression to print>". To click, fill in or go through many pages, write a node script:
  const { chromium } = require("playwright-core");
  (async () => { const b = await chromium.launch({ executablePath: "/usr/bin/chromium", args: ["--no-sandbox"] }); const p = await b.newPage(); await p.goto("<url>"); /* p.click, p.fill, p.innerText */ await b.close(); })();
Keep Chromium signed out. Children should refer sign-ins to the coordinator.

## Preview and phone transfer (coordinator only)

Owner attachments are in in/. For signed-in sites use Chrome Canary on Android with phone access. See the web guide.

- Preview a picture with look("linux:route-small.png") or PDF page two with look("linux:report.pdf", 2). This works without phone access and needs no shared file.
- With phone access, transfer files using copy("/sdcard/Download/a.pdf", "linux:a.pdf"), and the other way round. Use copy("linux:report.pdf", "/sdcard/Download/report.pdf") for the owner and tell them where it is. This scans MediaStore automatically. Skip manual broadcasts and content calls.
