#!/bin/bash
# Runs once inside Linux, on first start: makes the base layer that every fork stands on.
set -e
[ -e /layers/base/.ready ] && exit 0
rm -rf /layers/base; mkdir -p /layers/base /forks /shared
echo "copying Debian"
tar -C / --one-file-system --exclude=./layers --exclude=./forks --exclude=./shared --exclude=./boot --exclude=./lib/modules --exclude=./usr/lib/modules --exclude=./var/cache/apt/archives/*.deb -cf - . | tar -C /layers/base -xpf -
cd /layers/base
rm -f etc/fstab etc/resolv.conf etc/systemd/system/multi-user.target.wants/layer-*; cp -L /etc/resolv.conf etc/resolv.conf
for m in proc sys dev; do mount --rbind /$m $m; done
trap 'for m in proc sys dev; do umount -lR /layers/base/$m; done' EXIT
echo "installing tools"
export DEBIAN_FRONTEND=noninteractive
chroot . apt-get -qq update
chroot . apt-get -qq -y install --no-install-recommends bash-completion build-essential ca-certificates chromium curl file ffmpeg fonts-noto-core \
  fonts-noto-color-emoji git imagemagick jq less nodejs npm openssh-client pandoc poppler-utils python3-dev python3-matplotlib python3-numpy \
  python3-openpyxl python3-pandas python3-pip python3-pypdf python3-requests python3-venv ripgrep rsync sqlite3 tesseract-ocr unzip wget xz-utils zip >/dev/null
echo "installing the browser driver"
chroot . env PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1 npm install --global --silent --no-fund --no-audit playwright-core
install -m 755 /opt/layer/web.js usr/local/bin/web
chroot . apt-get clean; rm -rf tmp/* var/lib/apt/lists/* root/.npm
mkdir -p work shared; touch .ready; sync
echo "ready"
