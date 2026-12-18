#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-only
set -euo pipefail
cd "$(dirname "$0")/.."
for file in app/magisk/*.sh scripts/*.sh app/magisk/update-binary; do
    bash -n "$file"
done
bash scripts/test-shell-contracts.sh
for file in app/magisk/webroot/*.js; do
    node --check "$file"
done
node scripts/test-webui.mjs
node --test scripts/test-release.mjs
