#!/usr/bin/env bash
# Regenerate nix/deps.json, the Gradle dependency cache the nix package builds from.
# Run after changing dependencies or plugins in the Gradle build.
set -euo pipefail

# The update script writes nix/deps.json relative to the working directory.
cd "$(dirname "$(readlink -f "$0")")"

# An inherited LD_LIBRARY_PATH can stop nix-built tools from starting.
unset LD_LIBRARY_PATH

script=$(nix build .#transcode.mitmCache.updateScript --no-link --print-out-paths)
"$script"
