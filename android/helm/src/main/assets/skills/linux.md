Using this chat's Debian: Python, documents, media, code, and pages that need a real browser.

One Debian machine, shared by all your chats. Each command starts in this chat's own folder, which lasts as long as the chat. What you install stays for every chat, so check what's there first, and don't remove or break what others may use: for unusual Python packages, make a venv in your folder. It can't see the phone. Files the owner attached are in in/.

- Files across: copy("/sdcard/Download/a.pdf", "linux:a.pdf"), and the other way round. Put what the owner should have in /sdcard/Download, and say so.
- Already there: python3 (pandas, numpy, matplotlib, openpyxl, pypdf, requests, pillow), node, gcc, git, ffmpeg, imagemagick, pandoc, pdftotext, tesseract, sqlite3, jq, rg. More: apt-get install -y <package>, after apt-get update; pip install <package>. Always run python3 (or your venv's explicit python path), check subprocess exit status, and confirm fresh output files exist before copying or importing them.
- Long jobs: give a longer time limit, to linux() and to the program, or start it with nohup <command> > log 2>&1 & and look at the log later. Linux stops after ten minutes with nothing to do; a background job keeps it going for up to three hours.

Web pages, public ones only: web <url> prints the title, text and links after scripts have run. Also --shot page.png, --html, --wait <ms>, --js "<expression to print>". To click, fill in or go through many pages, write a node script:
  const { chromium } = require("playwright-core");
  (async () => { const b = await chromium.launch({ executablePath: "/usr/bin/chromium", args: ["--no-sandbox"] }); const p = await b.newPage(); await p.goto("<url>"); /* p.click, p.fill, p.innerText */ await b.close(); })();
It's signed in nowhere, and don't sign it in. For a site that needs the owner's account use your own browser, Chrome Canary, on your Android screen; the web guide says how.
