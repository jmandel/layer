#!/bin/sh
# Undo deploy/install-woodear.sh (docs/key-protection.md, "Rollback"): stop
# the system relay, bring its store back to the owner's $LAYER_HOME, and drop
# the relay URL from the owner's config. Run as the owner; uses sudo.
#
# The old setup needs a plaintext device.key. If the key is already wrapped,
# first run: layer key unwrap   (PIN + touch; keeps device.keyguard and writes
# the Pass/Codes identities back as test-grade files)
# Afterwards, to get the old per-user units back:
#   git checkout 870e82f4a4 -- deploy core && deploy/install-woodear.sh
set -eu
[ "$(id -u)" != 0 ] || { echo "run as the owner, not root (it uses sudo)"; exit 1; }
lh=${LAYER_HOME:-$HOME/.local/share/layer}
[ -f "$lh/device.key" ] || { echo "no $lh/device.key: run 'layer key unwrap' first"; exit 1; }

sudo systemctl disable --now layer-serve.service || true
systemctl --user disable --now layer-helpers.path layer-helpers.timer 2>/dev/null || true
if sudo test -d /var/lib/layer/store; then
  [ ! -e "$lh/store" ] || mv "$lh/store" "$lh/store.before-rollback.$(date +%s)"
  sudo cp -a /var/lib/layer/store "$lh/store"
  sudo chown -R "$(id -u):$(id -g)" "$lh/store"
  echo "copied /var/lib/layer/store to $lh/store"
fi
python3 - "$lh/config.json" <<'EOF'
import json, sys
p = sys.argv[1]
c = json.load(open(p))
c.pop("server", None)
open(p, "w").write(json.dumps(c, indent=2) + "\n")
EOF
sudo rm -f /etc/systemd/system/layer-serve.service
sudo systemctl daemon-reload
echo "relay stopped and removed. Left in place for you to delete when sure:"
echo "  /var/lib/layer, the 'layer' user (/etc/sysusers.d/layer.conf), /usr/local/bin/layer"
