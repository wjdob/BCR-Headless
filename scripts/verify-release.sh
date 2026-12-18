#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-only
set -euo pipefail
version=$1
zip=$2
[[ "${zip##*/}" == "BCR-Headless-$version-headless.zip" && -s "$zip" ]]
unzip -tq "$zip"
props=$(unzip -p "$zip" module.prop)
MODULE_PROPS="$props" node --input-type=module - "$version" "${zip##*/}" <<'NODE'
import assert from "node:assert/strict";
import fs from "node:fs";
const [, , version, filename] = process.argv;
const props = Object.fromEntries(process.env.MODULE_PROPS.split(/\r?\n/).map(line => line.split(/=(.*)/s)));
assert.equal(props.id, "bcr.headless");
assert.equal(props.version, "v" + version);
const [major, minor, patch] = version.split("-")[0].split(".").map(Number);
const base = major * 1000000 + minor * 10000 + patch * 100;
if (version.includes("-test.")) {
    assert.ok(Number(props.versionCode) > base && Number(props.versionCode) < base + 99);
} else {
    const feed = "app/magisk/updates/release/";
    const live = JSON.parse(fs.readFileSync(feed + "info.json", "utf8"));
    // Keep the last working download live while a release is built and published.
    const staged = fs.existsSync(feed + "next.json");
    const info = staged ? JSON.parse(fs.readFileSync(feed + "next.json", "utf8")) : live;
    if (staged) assert.ok(info.versionCode > live.versionCode, "Staged feed must advance versionCode");
    const repo = "https://github.com/" + (process.env.GITHUB_REPOSITORY || "wjdob/BCR-Headless");
    assert.equal(info.version, version);
    assert.equal(info.versionCode, base + 99);
    assert.equal(Number(props.versionCode), info.versionCode);
    assert.equal(info.zipUrl, repo + "/releases/download/v" + version + "/" + filename);
    assert.equal(info.changelog, repo + "/raw/v" + version + "/app/magisk/updates/release/changelog.txt");
    assert.equal(props.updateJson, repo + "/raw/main/app/magisk/updates/release/info.json");
    assert.equal(fs.readFileSync("RELEASE.md", "utf8").split(/\r?\n/)[0], "# BCR Headless " + version);
}
NODE
