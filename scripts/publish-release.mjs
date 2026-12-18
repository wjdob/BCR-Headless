/* SPDX-License-Identifier: GPL-3.0-only */

import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import { readFileSync } from "node:fs";
import { join } from "node:path";
import { pathToFileURL } from "node:url";

const stable = /^v(\d+)\.(\d+)\.(\d+)$/;

function newer(tag, version) {
    const match = stable.exec(tag);
    if (!match) return false;
    const parts = version.split(".").map(Number);
    for (let i = 0; i < 3; i++) {
        const n = Number(match[i + 1]);
        if (n !== parts[i]) return n > parts[i];
    }
    return false;
}

export function verifiedFiles(version, dir, mode) {
    assert(["--draft", "--publish", "--check"].includes(mode), "Explicit release mode required");
    assert(/^\d+\.\d+\.\d+(-test\.\d+)?$/.test(version), "Invalid version");
    assert(mode === "--draft" || stable.test("v" + version), "Test versions are draft-only");
    const name = `BCR-Headless-${version}-headless.zip`;
    const files = [name, name + ".sha256"].map(name => {
        const path = join(dir, name);
        const bytes = readFileSync(path);
        assert(bytes.length > 0, `Empty file: ${name}`);
        const digest = createHash("sha256").update(bytes).digest("hex");
        return { name, path, digest };
    });
    // Validate the exact basename as well as the digest. Never follow paths from a checksum.
    assert.equal(readFileSync(files[1].path, "utf8"), `${files[0].digest}  ${name}\n`, "Invalid ZIP checksum or filename");
    return files;
}

function github(repo) {
    const endpoint = "repos/" + repo;
    function api(path, method = "GET", data, ...args) {
        const input = data ? JSON.stringify(data) : undefined;
        if (input) args.push("--input", "-");
        return JSON.parse(execFileSync("gh", ["api", endpoint + path, "-X", method, ...args], {
            input, encoding: "utf8", maxBuffer: 16 * 1024 * 1024,
        }));
    }
    return {
        releases: () => api("/releases?per_page=100", "GET", null, "--paginate", "--slurp").flat(),
        tagCommit: tag => api("/commits/refs/tags/" + tag).sha,
        onMain: sha => ["identical", "ahead"].includes(api(`/compare/${sha}...main`).status),
        create: data => api("/releases", "POST", data),
        get: id => api("/releases/" + id),
        upload: (tag, path) => execFileSync("gh", ["release", "upload", tag, path, "--repo", repo], { stdio: "inherit" }),
        publish: id => api("/releases/" + id, "PATCH", { draft: false, make_latest: "true" }),
    };
}

export function publish(api, { version, sha, files, notes, draft }) {
    const tag = "v" + version;
    assert(/^[0-9a-f]{40}$/.test(sha), "Invalid release commit");
    assert(draft || stable.test(tag), "Test versions are draft-only");
    const marker = `<!-- bcr-module:${tag}:${sha}:${draft ? "private" : "stable"} -->`;
    const releases = api.releases();
    const matches = releases.filter(r => r.tag_name === tag);
    assert(matches.length <= 1, `Ambiguous release for ${tag}; review drafts`);
    let release = matches[0];

    function checkTarget() {
        assert.equal(api.tagCommit(tag), sha, `${tag} must already point to the build commit`);
        assert(api.onMain(sha), "Push the release commit to main before publishing");
    }

    function checkAssets(r) {
        assert.equal(r.tag_name, tag, "Release tag changed");
        if (r.draft) {
            assert(r.body?.includes(marker), "Refusing to change an unrelated draft");
            assert.equal(r.prerelease, version.includes("-test."), "Draft type changed");
            assert(r.assets.every(a => files.some(f => f.name === a.name)), "Unexpected draft assets");
        }
        const missing = [];
        for (const file of files) {
            const asset = r.assets.find(a => a.name === file.name);
            if (!asset) {
                missing.push(file);
            } else {
                assert(asset.state === "uploaded" && asset.digest === "sha256:" + file.digest,
                    `Conflicting or incomplete ${file.name}; refusing to overwrite`);
            }
        }
        return missing;
    }

    if (!draft) checkTarget();
    if (release && !release.draft) {
        assert(!draft && !release.prerelease && checkAssets(release).length === 0,
            "Refusing to change an existing published release");
        return `${tag} already published with matching files. No changes.`;
    }
    if (!draft) {
        assert(!releases.some(r => !r.draft && !r.prerelease && newer(r.tag_name, version)),
            "Refusing to supersede a newer stable release");
    }
    if (!release) {
        // Stable tags already exist. Do not ask the Actions token to create or move a ref.
        release = api.create({
            tag_name: tag, name: "Version " + version, body: notes.trimEnd() + "\n\n" + marker,
            draft: true, prerelease: version.includes("-test."),
            ...(draft ? { target_commitish: sha } : {}),
        });
    }
    assert(release.draft, "Expected a draft");
    for (const file of checkAssets(release)) api.upload(tag, file.path);
    const staged = api.get(release.id);
    assert(staged.draft && checkAssets(staged).length === 0, "Draft verification failed");
    if (draft) {
        return `${tag} verified and left as a private draft.`;
    }
    checkTarget();
    const published = api.publish(staged.id);
    assert(!published.draft && !published.prerelease && checkAssets(published).length === 0,
        "Published release did not match the verified package");
    return `Published ${tag}: ${published.html_url}`;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
    const [, , version, dir, mode] = process.argv;
    const files = verifiedFiles(version, dir, mode);
    console.log("ZIP SHA-256:", files[0].digest);
    if (mode !== "--check") {
        const sha = execFileSync("git", ["rev-parse", "HEAD"], { encoding: "utf8" }).trim();
        const repo = process.env.GITHUB_REPOSITORY || "wjdob/BCR-Headless";
        assert(!process.env.GITHUB_SHA || process.env.GITHUB_SHA === sha, "Unexpected checkout");
        console.log(publish(github(repo), {
            version, sha, files, notes: readFileSync("RELEASE.md", "utf8"), draft: mode === "--draft",
        }));
    }
}
