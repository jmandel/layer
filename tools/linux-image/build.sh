#!/bin/bash
# Makes Layer's Linux image from Debian's own cloud image and, with --push, puts
# it on the connected phone. Needs no root: files go in with debugfs.
#   tools/linux-image/build.sh [--push] [work dir]
set -euo pipefail
here="$(cd "$(dirname "$0")/../../android/app/src/main/assets/linux" && pwd)" # Layer sends newer ones to an installed image
push=; [ "${1:-}" = --push ] && { push=1; shift; }
out="${1:-$HOME/hobby/.agent-scratch/linux-image}"; mkdir -p "$out"; cd "$out"
# A dated build, so the same script always makes the same image.
stamp=20261217-2695; name=debian-13-nocloud-arm64-$stamp
site=https://cloud.debian.org/images/cloud/trixie
if [ "$(curl -fsSo /dev/null -w '%{http_code}' $site/$stamp/SHA512SUMS || true)" != 200 ]; then stamp=latest; name=debian-13-nocloud-arm64; fi
[ -f $name.tar.xz ] || { curl -fsSL -o $name.part $site/$stamp/$name.tar.xz; mv $name.part $name.tar.xz; }
curl -fsSL $site/$stamp/SHA512SUMS | grep " $name.tar.xz$" | sha512sum -c -
tar xJf $name.tar.xz disk.raw
read -r start size < <(sfdisk -J disk.raw | python3 -c 'import json,sys; p=max(json.load(sys.stdin)["partitiontable"]["partitions"],key=lambda p:p["size"]); print(p["start"]//2048,p["size"]//2048)')
dd if=disk.raw of=disk.img bs=1M skip="$start" count="$size" conv=sparse status=none; rm disk.raw
e2fsck -fy disk.img >/dev/null || [ $? -le 1 ]
k=$(debugfs -R "ls -p /boot" disk.img 2>/dev/null | grep -oE "vmlinuz-[^/]*" | head -1)
debugfs -R "dump /boot/$k kernel" disk.img 2>/dev/null; debugfs -R "dump /boot/initrd.img-${k#vmlinuz-} initrd" disk.img 2>/dev/null

cat > fstab <<'X'
/dev/vda / ext4 rw,discard,noatime,errors=remount-ro 0 1
X
cat > network <<'X'
[Match]
Name=en* eth*
[Network]
DHCP=yes
DNS=1.1.1.1
X
cat > layer-agent.service <<'X'
[Unit]
After=local-fs.target
[Service]
ExecStart=/opt/layer/agent.py
Restart=always
RestartSec=0.1
# Forks outlive the agent only by accident; they go with it.
KillMode=control-group
OOMScoreAdjust=-900
[Install]
WantedBy=multi-user.target
X
cat > layer-setup.service <<'X'
[Unit]
After=network-online.target
Wants=network-online.target
ConditionPathExists=!/layers/base/.ready
[Service]
Type=oneshot
ExecStart=/opt/layer/provision.sh
Restart=on-failure
RestartSec=20
StandardOutput=journal+console
StandardError=journal+console
[Install]
WantedBy=multi-user.target
X
w=/etc/systemd/system/multi-user.target.wants
debugfs -w disk.img >/dev/null 2>debugfs.log <<X
rm /etc/fstab
write fstab /etc/fstab
write network /etc/systemd/network/10-layer.network
mkdir /opt/layer
write $here/agent.py /opt/layer/agent.py
set_inode_field /opt/layer/agent.py mode 0100755
write $here/provision.sh /opt/layer/provision.sh
set_inode_field /opt/layer/provision.sh mode 0100755
write $here/web.js /opt/layer/web.js
set_inode_field /opt/layer/web.js mode 0100755
write layer-agent.service /etc/systemd/system/layer-agent.service
write layer-setup.service /etc/systemd/system/layer-setup.service
symlink $w/layer-agent.service /etc/systemd/system/layer-agent.service
symlink $w/layer-setup.service /etc/systemd/system/layer-setup.service
mkdir /layers
mkdir /forks
mkdir /shared
rm $w/unattended-upgrades.service
rm $w/grub-common.service
rm $w/e2scrub_reap.service
X
e2fsck -fy disk.img >/dev/null || [ $? -le 1 ]
debugfs -R "stat /opt/layer/agent.py" disk.img 2>/dev/null | grep -q "0755" || { echo "the agent didn't get in"; cat debugfs.log; exit 1; }
gzip -1 -c disk.img > disk.img.gz; rm -f fstab network layer-agent.service layer-setup.service debugfs.log disk.img
ls -la --block-size=M kernel initrd disk.img.gz
[ -n "$push" ] || exit 0
d=/data/local/tmp/layer-linux
layer phone shell "mkdir -p $d; rm -f $d/ready $d/tools-in" </dev/null
for f in kernel initrd disk.img.gz; do layer phone push $f $d/$f | tail -1; done
layer phone shell "cd $d && gzip -dc disk.img.gz > disk.img && rm disk.img.gz && truncate -s 48G disk.img && touch ready && ls -la" </dev/null
