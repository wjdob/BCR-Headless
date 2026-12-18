/* SPDX-License-Identifier: GPL-3.0-only */

import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import { publish, verifiedFiles } from "./publish-release.mjs";

function fixture(t, draft = false) {
    const dir = mkdtempSync(join(tmpdir(), "bcr-release-"));
    t.after(() => rmSync(dir, { recursive: true, force: true }));
    const version = draft ? "1.3.2-test.1" : "1.3.2";
    const sha = "a".repeat(40);
    const name = `BCR-Headless-${version}-headless.zip`;
    const digest = createHash("sha256").update("package").digest("hex");
    writeFileSync(join(dir, name), "package");
    writeFileSync(join(dir, name + ".sha256"), `${digest}  ${name}\n`);
    const files = verifiedFiles(version, dir, draft ? "--draft" : "--publish");
    const input = { version, sha, files, notes: "Notes", draft };
    const writes = [];
    const releases = [];
    const api = {
        releases: () => releases,
        tagCommit: () => sha,
        onMain: () => true,
        create(data) {
            writes.push("create");
            assert.equal(data.draft, true);
            assert.equal(data.target_commitish, draft ? sha : undefined);
            const r = { ...data, id: 1, assets: [] };
            releases.push(r);
            return r;
        },
        get: id => releases.find(r => r.id === id),
        upload(tag, path) {
            const r = releases.find(r => r.tag_name === tag);
            assert(r.draft);
            const file = files.find(f => f.path === path);
            assert(!r.assets.some(a => a.name === file.name));
            writes.push(file.name);
            r.assets.push({ name: file.name, state: "uploaded", digest: "sha256:" + file.digest });
        },
        publish(id) {
            const r = api.get(id);
            assert(r.draft && r.assets.length === 2);
            writes.push("publish");
            r.draft = false;
            return r;
        },
    };
    return { dir, input, api, releases, writes, run: () => publish(api, input) };
}

test("a denied create can be retried; a completed release is never rewritten", t => {
    const { api, input, run, writes, releases } = fixture(t);
    const create = api.create;
    api.create = () => { throw Error("403 Resource not accessible by integration"); };
    assert.throws(run, /403/);
    assert.deepEqual(writes, []);
    api.create = create;
    run();
    run();
    assert.deepEqual(writes, ["create", ...input.files.map(f => f.name), "publish"]);
    releases[0].assets.pop();
    assert.throws(run, /existing published/);
    assert.equal(writes.length, 4);
});

test("an interrupted upload resumes with the missing file only", t => {
    const { api, input, run, writes, releases } = fixture(t);
    const upload = api.upload;
    api.upload = (tag, path) => {
        if (path.endsWith(".sha256")) throw Error("connection lost");
        upload(tag, path);
    };
    assert.throws(run, /connection lost/);
    assert(releases[0].draft);
    api.upload = upload;
    run();
    assert.deepEqual(writes, ["create", ...input.files.map(f => f.name), "publish"]);
});

test("conflicting and unrelated drafts cannot be overwritten or promoted", t => {
    const { api, run, writes, releases } = fixture(t);
    api.publish = () => { throw Error("publish denied"); };
    assert.throws(run, /publish denied/);
    releases[0].assets[0].digest = "sha256:wrong";
    assert.throws(run, /refusing to overwrite/);
    releases[0].body = "Manual draft";
    assert.throws(run, /unrelated draft/);
    assert.equal(writes.length, 3);
});

test("wrong tags, unpublished commits and rollbacks stop before writes", t => {
    const { api, run, writes, releases, input } = fixture(t);
    api.tagCommit = () => "b".repeat(40);
    assert.throws(run, /build commit/);
    api.tagCommit = () => input.sha;
    api.onMain = () => false;
    assert.throws(run, /to main/);
    api.onMain = () => true;
    releases.push({ tag_name: "v1.3.10", draft: false, prerelease: false });
    assert.throws(run, /newer stable/);
    assert.deepEqual(writes, []);
});

test("a tag moved during upload prevents publication", t => {
    const { api, input, run, releases } = fixture(t);
    api.tagCommit = () => releases.length ? "f".repeat(40) : input.sha;
    assert.throws(run, /build commit/);
    assert(releases[0].draft);
});

test("private build retries never publish or need a public tag", t => {
    const { api, run, releases, input, dir, writes } = fixture(t, true);
    api.tagCommit = () => assert.fail("Private draft checked a public tag");
    run();
    run();
    assert(releases[0].draft && releases[0].prerelease);
    assert.equal(writes.length, 3);
    assert.throws(() => verifiedFiles(input.version, dir, "--publish"), /draft-only/);
    assert.throws(() => publish(api, { ...input, draft: false }), /draft-only/);
});

test("altered artifacts and checksums naming another file are rejected", t => {
    const { dir, input } = fixture(t);
    const [zip, checksum] = input.files;
    const check = () => verifiedFiles(input.version, dir, "--check");
    check();
    writeFileSync(zip.path, "changed");
    assert.throws(check, /checksum/);
    writeFileSync(zip.path, "package");
    writeFileSync(checksum.path, `${zip.digest}  ../other.zip\n`);
    assert.throws(check, /filename/);
});
