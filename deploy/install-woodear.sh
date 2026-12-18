#!/bin/sh
# Install or update layer on woodear (docs/key-protection.md). Run as the
# owner, not root; it uses sudo for the system parts. Safe to re-run.
#
#  - builds the CLI into /usr/local/bin/layer (root-owned, so code running as
#    the owner can't replace the binary that handles the key)
#  - runs `layer serve`, the keyless relay, as the `layer` system user from
#    /var/lib/layer (0700), via the system unit layer-serve.service
#  - first time only: stops the old per-user units (keyed `layer serve` on
#    :7321), copies the owner's store to /var/lib/layer and points the
#    owner's config at the relay. Phones see :7321 down for the few seconds
#    between the old service stopping and the relay starting; their next
#    sync works as before (same port, same files, same device IDs).
#  - links the layer-helpers user units: after phone uploads (the relay
#    stamps /run/layer/received) and hourly they run `layer helpers
#    --if-unlocked`, i.e. only while a `layer unlock` agent is running
#
# The device key itself is wrapped separately, by the owner: layer key migrate.
set -eu
here=$(cd "$(dirname "$0")/.." && pwd)
[ "$(id -u)" != 0 ] || { echo "run as the owner, not root (it uses sudo)"; exit 1; }
lh=${LAYER_HOME:-$HOME/.local/share/layer}
[ -f "$lh/config.json" ] || { echo "no $lh/config.json: run 'layer init' first"; exit 1; }

tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
(cd "$here/core" && go build -o "$tmp/layer" ./cmd/layer)
sudo install -o root -g root -m 0755 "$tmp/layer" /usr/local/bin/layer

# Old per-user setup (plaintext key, keyed `layer serve`, helpers script on a
# timer). Stopped before the store is copied, so no upload lands in the old
# copy after it.
for u in layer-serve.service layer-helpers.path layer-helpers.timer layer-helpers.service; do
  if [ -e "$HOME/.config/systemd/user/$u" ]; then
    systemctl --user disable --now "$u" 2>/dev/null || true
    rm -f "$HOME/.config/systemd/user/$u"
  fi
done
systemctl --user daemon-reload
rm -f "$HOME/.local/bin/layer" "$HOME/.local/bin/layer-helpers"

sudo install -D -o root -g root -m 0644 "$here/deploy/layer.sysusers" /etc/sysusers.d/layer.conf
sudo systemd-sysusers /etc/sysusers.d/layer.conf
sudo usermod -aG layer "$USER" 2>/dev/null || true

owner_uid=$(id -u)
if ! sudo test -d /var/lib/layer/store; then
  [ -d "$lh/store" ] || { echo "no $lh/store to move"; exit 1; }
  sudo install -d -o layer -g layer -m 0700 /var/lib/layer
  sudo cp -a "$lh/store" /var/lib/layer/store
  # The relay's config: the pinned device, its own device (may prune), and
  # the local owner UID permitted on /run/layer/agent-door.sock (SO_PEERCRED).
  python3 - "$lh/config.json" "$owner_uid" > "$tmp/relay.json" <<'EOF'
import json, sys
c = json.load(open(sys.argv[1]))
uid = int(sys.argv[2])
print(json.dumps({
    "pinned": c["pinned"],
    "self": c.get("self") or c["pinned"],
    "agent_door_uids": [uid],
}, indent=2))
EOF
  sudo install -o layer -g layer -m 0600 "$tmp/relay.json" /var/lib/layer/config.json
  sudo chown -R layer:layer /var/lib/layer
  mv "$lh/store" "$lh/store.pre-relay"
  echo "copied $lh/store to /var/lib/layer/store (old copy kept as $lh/store.pre-relay)"
else
  # Ensure existing relay config authorizes this owner's UID on /run/layer/agent-door.sock.
  sudo python3 - /var/lib/layer/config.json "$owner_uid" <<'EOF'
import json, sys
p, uid = sys.argv[1], int(sys.argv[2])
c = json.load(open(p))
uids = list(c.get("agent_door_uids") or [])
if uid not in uids:
    uids.append(uid)
    c["agent_door_uids"] = uids
    open(p, "w").write(json.dumps(c, indent=2) + "\n")
EOF
  sudo chown layer:layer /var/lib/layer/config.json
  sudo chmod 0600 /var/lib/layer/config.json
fi

sudo install -o root -g root -m 0644 "$here/deploy/layer-serve.service" /etc/systemd/system/layer-serve.service
sudo systemctl daemon-reload
sudo systemctl enable layer-serve.service
sudo systemctl restart layer-serve.service

# The owner's config: the relay is this device's store; helpers live here.
python3 - "$lh/config.json" "$here/tools/helpers" <<'EOF'
import json, sys
p, helpers = sys.argv[1], sys.argv[2]
c = json.load(open(p))
c["server"] = "http://127.0.0.1:7321"
c["helpers_dir"] = helpers
c.setdefault("self", c["pinned"])
open(p, "w").write(json.dumps(c, indent=2) + "\n")
EOF

for i in 1 2 3 4 5 6 7 8 9 10; do
  curl -fsS http://127.0.0.1:7321/v1/ping >/dev/null 2>&1 && break
  sleep 0.5
done
curl -fsS http://127.0.0.1:7321/v1/ping >/dev/null || { echo "relay not answering; see: journalctl -u layer-serve"; exit 1; }
# Helpers (user units): run only while unlocked; see docs/key-protection.md.
mkdir -p "$HOME/.config/systemd/user"
for u in layer-helpers.service layer-helpers.path layer-helpers.timer; do
  ln -sfn "$here/deploy/$u" "$HOME/.config/systemd/user/$u"
done
systemctl --user daemon-reload
systemctl --user enable --now layer-helpers.path layer-helpers.timer

echo "relay up (systemctl status layer-serve); key: $(/usr/local/bin/layer status)"
