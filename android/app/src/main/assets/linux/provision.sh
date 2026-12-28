#!/bin/bash
# Runs once inside Linux, on first start: makes the base that the machine stands on.
set -e
[ -e /layers/base/.ready ] && exit 0
rm -rf /layers/base; mkdir -p /layers/base
echo "copying Debian"
tar -C / --one-file-system --exclude=./layers --exclude=./machine --exclude=./boot --exclude=./lib/modules --exclude=./usr/lib/modules --exclude=./var/cache/apt/archives/*.deb -cf - . | tar -C /layers/base -xpf -
cd /layers/base
rm -f etc/fstab etc/resolv.conf etc/systemd/system/multi-user.target.wants/layer-*; cp -L /etc/resolv.conf etc/resolv.conf
for m in proc sys dev; do mount --rbind /$m $m; done
trap 'for m in proc sys dev; do umount -lR /layers/base/$m; done' EXIT
echo "installing tools"
export DEBIAN_FRONTEND=noninteractive
chroot . apt-get -qq update
TOOLS=$(python3 /opt/layer/agent.py tools)
chroot . apt-get -qq -y install --no-upgrade --no-install-recommends $TOOLS >/dev/null
echo "installing the browser driver"
chroot . env PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1 npm install --global --silent --no-fund --no-audit playwright-core
install -m 755 /opt/layer/web.js usr/local/bin/web
chroot . bash -ec "$(python3 /opt/layer/agent.py verify)"
chroot . apt-get clean; rm -rf tmp/* var/lib/apt/lists/* root/.npm
mkdir -p work; touch .ready; sync
echo "ready"
