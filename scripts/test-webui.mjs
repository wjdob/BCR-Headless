/* SPDX-License-Identifier: GPL-3.0-only */

import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { MOCK_SCENARIO, mockRun, mockSnapshot } from "../app/magisk/webroot/mock-api.js";
import { qualities, qualityName, storageEstimate, validBitrate } from "../app/magisk/webroot/recording-quality.js";

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const webroot = path.join(root, "app", "magisk", "webroot");
const html = fs.readFileSync(path.join(webroot, "index.html"), "utf8");
const app = fs.readFileSync(path.join(webroot, "app.js"), "utf8");

const ids = [...html.matchAll(/\bid="([^"]+)"/g)].map((match) => match[1]);
assert.equal(new Set(ids).size, ids.length, "index.html contains duplicate IDs");
for (const required of [
    "recorder-view", "library-view", "transcribe-view", "diagnostics-view",
    "recording-quality", "recording-bitrate", "recording-size",
    "library-list", "queue-list", "component-list", "save-bar", "action-error", "choice-dialog", "preview-dialog",
]) {
    assert.ok(ids.includes(required), `Missing required WebUI element: ${required}`);
}
assert.ok(!app.includes("innerHTML"), "Dynamic data must not be rendered with innerHTML");
assert.ok(!app.includes("setInterval"), "Polling must use one-shot timers to avoid overlapping root calls");
assert.ok(!ids.includes("library-channel-filter"), "Library channel filtering should not be exposed");
assert.ok(!ids.includes("transcriber-whisper-local-path"), "Local component sources should not be exposed");
assert.ok(!html.includes("Advanced component sources"), "Custom component sources should not be exposed");
assert.match(html, /<details id="recorder-settings"[^>]*>/, "Recorder settings should be collapsible");
assert.doesNotMatch(html, /<details id="recorder-settings"[^>]*\sopen(?:\s|>)/, "Recorder settings should start collapsed");
assert.ok(app.includes("queueAction: true"), "Recording rows should expose inline transcription queue actions");
assert.equal(MOCK_SCENARIO, "default");
const recorder = await mockSnapshot("recorder", {});
const formatMenu = html.match(/<select id="recording-format">([\s\S]*?)<\/select>/)[1];
const formatKeys = [...formatMenu.matchAll(/<option value="([^"]+)"/g)].map((match) => match[1]);
assert.deepEqual(formatKeys, ["wav", "opus", "aac"]);
assert.equal(recorder.status["recording.available_formats"], formatKeys.join(","));
for (const [format, rates] of [["opus", [12, 24, 48]], ["aac", [24, 48, 64]]]) {
    assert.equal(Number(recorder.status[`recording.${format}_kbps`]), rates[2]);
    assert.deepEqual(rates.map(rate => qualityName(format, rate)), ["saver", "balanced", "high"]);
    assert.equal(qualityName(format, 44), "custom");
    const { min, max } = qualities[format];
    for (const rate of [min, ...rates, 44, max]) assert(validBitrate(format, String(rate)));
    for (const rate of ["", "0", "-2", min - 1, max + 1, "2e1", "24.5", "048", "32;"]) {
        assert(!validBitrate(format, rate));
    }
}
assert(!validBitrate("wav", "24"));
assert.equal(storageEstimate(24, true), "About 21.6 MB per hour (stereo).");
assert.equal(storageEstimate(24, false), "About 10.8 MB per hour (mono).");
for (const scenario of ["empty", "download", "failure", "debug"]) {
    assert.ok(fs.readFileSync(path.join(webroot, "mock-api.js"), "utf8").includes(`MOCK_SCENARIO === "${scenario}"`));
}

const library = await mockSnapshot("library", { offset: 0, limit: 20, search: "", transcript: "all", sort: "newest", channel: "all" });
assert.equal(library.recordings.items.length, 20);
assert.equal(library.recordings.offset, 0);
assert.ok(library.recordings.hasMore);
assert.ok(library.recordings.items.every((item) => item.audioChannels === null));

const filtered = await mockSnapshot("library", { offset: 0, limit: 20, search: "", transcript: "ready", sort: "newest", channel: "mono" });
assert.ok(filtered.recordings.items.every((item) => item.selectedTranscriptExists && item.audioChannels === 1));

await mockRun("sh ./action.sh transcriber pause");
const paused = await mockSnapshot("transcriber", { offset: 0, limit: 20 });
assert.equal(paused.transcriber.runtime.state, "paused");
assert.ok(paused.transcriber.queue.jobs.every((job) => job.status !== "running"));
const activity = await mockSnapshot("activity", {});
assert.equal(activity.recordings, null);
assert.equal(activity.transcriber.workerRunning, false);
assert.equal(activity.transcriber.paused, true);
assert.equal(activity.transcriber.queueReady, true);
assert.equal(library.recordings.items[0].durationSeconds, 34);
const [existing, other] = [library.recordings.items[0], library.recordings.items[4]];
const batch = `'${existing.path}' '${other.path}'`;
const preview = JSON.parse(await mockRun(`sh ./action.sh transcriber enqueue preview ${batch}`));
assert.deepEqual(preview.conflicts, [existing.path]);
assert.equal(preview.queued.length, 0);
const result = JSON.parse(await mockRun(`sh ./action.sh transcriber enqueue skip ${batch}`));
assert.deepEqual(result.skipped, [existing.path]);
assert.equal(result.queued[0].recordingPath, other.path);
assert.equal(JSON.parse(await mockRun(`sh ./action.sh transcriber enqueue skip ${batch}`)).queued.length, 0);

console.log("WebUI contract checks passed");
