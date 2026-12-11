"""Convert an aegis-icons release zip into the Codes app's offline icon assets.

Run with `python3 -I` (see build-icons.sh). The zip is untrusted data: it is
extracted with path checks into its own directory, and only the SVGs listed in
pack.json under icons/1_Primary/ are rasterised.

pack.json format relied on (release 2026-07-01):
  {"version": 20260701, "icons": [{"name": "GitHub",
     "filename": "icons/1_Primary/GitHub.svg", "category": null,
     "issuer": ["GitHub"]}, ...]}
  - icons/1_Primary/   one icon per service (the ones we ship)
  - icons/2_Variations/ alternate colourings; issuer names carry "bg.var"/"alt"
    suffixes that never match a real issuer, so they are skipped
  - icons/3_Generic/   generic pictograms (Mail, Key, ...); skipped so that an
    unknown issuer never gets a misleading logo
"""

import argparse
import concurrent.futures
import json
import os
import re
import shutil
import subprocess
import sys
import zipfile

# Common issuer spellings the pack does not list as aliases. Key is any
# spelling (normalised below); value is the pack icon *name*. Only applied
# when the target icon exists and the key is not already taken.
EXTRA_ALIASES = {
    "AWS": "Amazon Web Services",
    "ChatGPT": "OpenAI",
    "chatgpt.com": "OpenAI",
    "Amazon AWS": "Amazon Web Services",
    "aws.amazon.com": "Amazon Web Services",
    "X": "Twitter",
    "x.com": "Twitter",
    "X Corp": "Twitter",
    "ProtonMail": "Proton",
    "Proton Mail": "Proton",
    "proton.me": "Proton",
    "protonmail.com": "Proton",
    "Microsoft Account": "Microsoft",
    "Outlook": "Microsoft",
    "Google Account": "Google",
    "Gmail": "Google",
    "Apple ID": "Apple",
    "iCloud": "Apple",
    "Meta": "Facebook",
}

GENERIC_SLDS = {
    "mail", "email", "bank", "cloud", "online", "shop", "store", "login", "account",
    "accounts", "home", "info", "news", "live", "site", "test", "host", "hosting",
    "name", "sync", "well", "zone", "guru",
}

DOMAIN_RE = re.compile(r"^(?:[a-z0-9-]+\.)+[a-z]{2,}$")


def norm(s: str) -> str:
    return re.sub(r"[^a-z0-9]", "", s.lower())


def domain_variants(alias: str):
    """'amazon.com' -> ['amazoncom', 'amazon']; 'www.foo.co.uk' -> [..., 'foo']."""
    a = alias.strip().lower()
    if not DOMAIN_RE.match(a):
        return []
    if a.startswith("www."):
        a = a[4:]
    labels = a.split(".")
    out = [norm(a)]
    # second-level label: last label before the TLD, skipping co./com. in ccTLDs
    sld = labels[-2] if len(labels) >= 2 else labels[0]
    if len(labels) >= 3 and labels[-2] in ("co", "com", "org", "net", "ac", "gov") and len(labels[-1]) == 2:
        sld = labels[-3]
    # The bare second-level label is only a useful alias when it is a distinctive
    # name: "one.com" -> "one" or "web.de" -> "web" would hijack unrelated issuers.
    sld = norm(sld)
    if len(sld) >= 4 and sld not in GENERIC_SLDS:
        out.append(sld)
    return [v for v in out if v]


def safe_extract(zip_path: str, dest: str):
    dest_real = os.path.realpath(dest)
    with zipfile.ZipFile(zip_path) as z:
        for info in z.infolist():
            target = os.path.realpath(os.path.join(dest_real, info.filename))
            if target != dest_real and not target.startswith(dest_real + os.sep):
                raise SystemExit(f"unsafe path in zip: {info.filename!r}")
            if info.is_dir():
                os.makedirs(target, exist_ok=True)
                continue
            if (info.external_attr >> 16) & 0o170000 == 0o120000:
                raise SystemExit(f"symlink in zip: {info.filename!r}")
            os.makedirs(os.path.dirname(target), exist_ok=True)
            with z.open(info) as src, open(target, "wb") as dst:
                shutil.copyfileobj(src, dst)


def convert(svg: str, out: str, size: int):
    tmp = out + ".tmp.webp"
    r = subprocess.run(
        ["rsvg-convert", "-w", str(size), "-h", str(size), "-f", "png", svg],
        capture_output=True,
    )
    if r.returncode != 0 or not r.stdout:
        return f"rsvg-convert failed for {svg}: {r.stderr.decode(errors='replace')[:200]}"
    r2 = subprocess.run(
        ["magick", "png:-", "-strip", "-define", "webp:lossless=true",
         "-define", "webp:method=6", "webp:" + tmp],
        input=r.stdout, capture_output=True,
    )
    if r2.returncode != 0:
        return f"magick failed for {svg}: {r2.stderr.decode(errors='replace')[:200]}"
    os.replace(tmp, out)
    return None


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--zip", required=True)
    ap.add_argument("--extract-dir", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--license", required=True, help="LICENSE.md fetched from the repo")
    ap.add_argument("--tag", required=True)
    ap.add_argument("--size", type=int, default=96)
    ap.add_argument("--stamp", required=True, help="build stamp file (kept outside assets)")
    ap.add_argument("--force", action="store_true")
    args = ap.parse_args()

    out = args.out
    os.makedirs(out, exist_ok=True)
    stamp_path = args.stamp
    stamp = f"{args.tag} size={args.size}\n"

    # Fresh extraction every run (cheap: ~2 MB); never reuse a dir we did not create.
    if os.path.exists(args.extract_dir):
        shutil.rmtree(args.extract_dir)
    os.makedirs(args.extract_dir)
    safe_extract(args.zip, args.extract_dir)
    root = os.path.realpath(args.extract_dir)

    with open(os.path.join(root, "pack.json"), encoding="utf-8") as f:
        pack = json.load(f)

    icons = []  # (name, svg_path, aliases)
    for ic in pack.get("icons", []):
        fn = ic.get("filename") or ""
        if not isinstance(fn, str) or not fn.startswith("icons/1_Primary/") or not fn.endswith(".svg"):
            continue
        svg = os.path.realpath(os.path.join(root, fn))
        if not svg.startswith(root + os.sep) or not os.path.isfile(svg):
            print(f"skip (missing/unsafe): {fn!r}", file=sys.stderr)
            continue
        name = str(ic.get("name") or "")
        aliases = [str(a) for a in (ic.get("issuer") or []) if isinstance(a, str)]
        icons.append((name, svg, [name] + aliases))

    # Assign output file names: normalised icon name, de-duplicated.
    used = set()
    files = {}  # name -> file
    for i, (name, _svg, _a) in enumerate(icons):
        base = norm(name) or f"icon{i}"
        cand, n = base, 2
        while cand in used:
            cand, n = f"{base}{n}", n + 1
        used.add(cand)
        files[name] = cand + ".webp"

    # Build alias index. Pass 1: exact aliases (first icon wins). Pass 2:
    # domain-derived variants, only where nothing exact claimed the key.
    index = {}
    for name, _svg, aliases in icons:
        for a in aliases:
            k = norm(a)
            if k and k not in index:
                index[k] = files[name]
    for name, _svg, aliases in icons:
        for a in aliases:
            for k in domain_variants(a):
                index.setdefault(k, files[name])
    for alias, target in EXTRA_ALIASES.items():
        if target in files:
            index.setdefault(norm(alias), files[target])

    # Remove stale managed outputs.
    wanted = set(files.values())
    for f in os.listdir(out):
        if f.endswith(".webp") and f not in wanted:
            os.remove(os.path.join(out, f))

    rebuild = args.force
    try:
        with open(stamp_path) as f:
            rebuild = rebuild or f.read() != stamp
    except FileNotFoundError:
        rebuild = True

    jobs = [(svg, os.path.join(out, files[name])) for name, svg, _ in icons
            if rebuild or not os.path.exists(os.path.join(out, files[name]))]
    errors = []
    with concurrent.futures.ThreadPoolExecutor(max_workers=os.cpu_count() or 4) as ex:
        for err in ex.map(lambda j: convert(j[0], j[1], args.size), jobs):
            if err:
                errors.append(err)
    for e in errors:
        print(e, file=sys.stderr)
    # Drop index entries whose icon failed to convert.
    index = {k: v for k, v in index.items() if os.path.exists(os.path.join(out, v))}

    with open(os.path.join(out, "index.json"), "w", encoding="utf-8") as f:
        json.dump(dict(sorted(index.items())), f, separators=(",", ":"))
        f.write("\n")

    with open(args.license, encoding="utf-8") as f:
        lic = f.read()
    with open(os.path.join(out, "LICENSE-aegis-icons.txt"), "w", encoding="utf-8") as f:
        f.write(
            "Icons in this directory are derived from aegis-icons\n"
            f"(https://github.com/aegis-icons/aegis-icons, release {args.tag}),\n"
            f"rasterised to {args.size}x{args.size} WebP. Licensed CC0 1.0 Universal;\n"
            "the logos remain trademarks of their respective owners.\n\n"
            "----- LICENSE.md from the aegis-icons repository -----\n\n" + lic
        )

    if not errors:
        with open(stamp_path, "w") as f:
            f.write(stamp)

    total = sum(os.path.getsize(os.path.join(out, f)) for f in os.listdir(out))
    print(f"icons: {len(wanted) - len(errors)}  aliases: {len(index)}  "
          f"converted this run: {len(jobs) - len(errors)}  "
          f"total asset size: {total / 1024 / 1024:.2f} MiB ({total} bytes)")
    if errors:
        sys.exit(1)


if __name__ == "__main__":
    main()
