#!/bin/sh
# Build the layer CLI into ~/.local/bin, run `layer serve` as a systemd user
# service, and run tools/helpers/* after peer uploads + hourly
# (layer-helpers.path / .timer). Safe to re-run.
# First time only: `layer init --name woodear`.
set -e
here=$(cd "$(dirname "$0")/.." && pwd)
(cd "$here/core" && go build -o ~/.local/bin/layer ./cmd/layer)
ln -sfn "$here/deploy/layer-helpers" ~/.local/bin/layer-helpers
mkdir -p ~/.config/systemd/user
for u in layer-serve.service layer-helpers.service layer-helpers.path layer-helpers.timer; do
  ln -sfn "$here/deploy/$u" ~/.config/systemd/user/$u
done
systemctl --user daemon-reload
systemctl --user enable --now layer-serve.service layer-helpers.path layer-helpers.timer
systemctl --user restart layer-serve.service
