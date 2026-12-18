/* SPDX-License-Identifier: GPL-3.0-only */

// The encoder multiplies each channel's target by the actual capture channel count.
export const qualities = {
    opus: { min: 6, max: 255, saver: 12, balanced: 24, high: 48 },
    aac: { min: 24, max: 128, saver: 24, balanced: 48, high: 64 },
};

export function validBitrate(format, value) {
    const spec = qualities[format];
    return Boolean(spec && /^[1-9]\d{0,2}$/.test(value) && value >= spec.min && value <= spec.max);
}

export function qualityName(format, kbps) {
    return ["saver", "balanced", "high"].find(key => qualities[format][key] === Number(kbps)) || "custom";
}

export function storageEstimate(kbps, stereo) {
    const mb = Number(kbps) * (stereo ? 2 : 1) * 3600 / 8000;
    return `About ${mb.toFixed(1)} MB per hour (${stereo ? "stereo" : "mono"}).`;
}
