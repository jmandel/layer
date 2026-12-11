#!/bin/sh
# Build the layer CLI into ~/.local/bin and run `layer serve` as a systemd
# user service. Safe to re-run. First time only: `layer init --name woodear`.
set -e
here=$(cd "$(dirname "$0")/.." && pwd)
(cd "$here/core" && go build -o ~/.local/bin/layer ./cmd/layer)
mkdir -p ~/.config/systemd/user
ln -sfn "$here/deploy/layer-serve.service" ~/.config/systemd/user/layer-serve.service
systemctl --user daemon-reload
systemctl --user enable --now layer-serve.service
systemctl --user restart layer-serve.service
