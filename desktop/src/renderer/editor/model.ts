import type { CursorTrack, EditorSettings, ProjectFile, ZoomRegion } from "@shared/types";

export function defaultSettings(): EditorSettings {
  return {
    background: { kind: "gradient", preset: "aurora", color: "#1d1f27", imagePath: null, blur: 0 },
    aspect: "auto",
    padding: 0.08,
    radius: 18,
    shadow: 0.6,
    cursor: { visible: true, size: 1.4, smoothing: 0.6, clickEffect: true, hideWhenIdle: true },
    camera: {
      visible: true,
      shape: "circle",
      size: 0.26,
      position: "bottom-right",
      mirror: false,
      border: 4,
      shadow: true,
      nudgeMs: 0,
      useOriginal: true,
    },
    zoom: { defaultScale: 2, speed: 1 },
    motionBlur: 0.4,
    trimStartMs: 0,
    trimEndMs: null,
  };
}

/** Fills in settings added in newer versions so old projects keep loading. */
export function normaliseProject(p: ProjectFile): ProjectFile {
  const d = defaultSettings();
  const s = p.settings ?? d;
  return {
    ...p,
    zooms: p.zooms ?? [],
    camera: p.camera ? { ...p.camera, liveOffsetMs: p.camera.liveOffsetMs ?? 0, original: p.camera.original ?? null } : null,
    settings: {
      ...d,
      ...s,
      background: { ...d.background, ...s.background },
      cursor: { ...d.cursor, ...s.cursor },
      camera: { ...d.camera, ...s.camera },
      zoom: { ...d.zoom, ...s.zoom },
    },
  };
}

let idCounter = 0;
export function newId(prefix = "z") {
  idCounter += 1;
  return `${prefix}-${Date.now().toString(36)}-${idCounter}`;
}

export const ZOOM_LEAD_MS = 700;
export const ZOOM_TAIL_MS = 1700;
const CLUSTER_GAP_MS = 2600;
const MERGE_GAP_MS = 1800;
const MIN_REGION_MS = 1600;

/**
 * Screen Studio-style automatic zooms: every burst of clicks becomes one zoom region that starts a
 * little before the first click and releases shortly after the last one. Regions that would zoom
 * out and immediately back in are merged so the camera does not "breathe".
 */
export function buildAutoZooms(cursor: CursorTrack, durationMs: number, scale: number): ZoomRegion[] {
  const clicks = cursor.clicks
    .filter((c) => c.button === "left" && c.t > 400 && c.t < durationMs - 200)
    .filter((c) => c.x >= -0.02 && c.x <= 1.02 && c.y >= -0.02 && c.y <= 1.02)
    .sort((a, b) => a.t - b.t);
  if (clicks.length === 0) return [];

  const clusters: { start: number; end: number; x: number; y: number }[] = [];
  let cur = { start: clicks[0].t, end: clicks[0].t, x: clicks[0].x, y: clicks[0].y };
  for (let i = 1; i < clicks.length; i++) {
    const c = clicks[i];
    if (c.t - cur.end > CLUSTER_GAP_MS) {
      clusters.push(cur);
      cur = { start: c.t, end: c.t, x: c.x, y: c.y };
    } else {
      cur.end = c.t;
    }
  }
  clusters.push(cur);

  const regions: ZoomRegion[] = [];
  for (const c of clusters) {
    let start = Math.max(0, c.start - ZOOM_LEAD_MS);
    let end = Math.min(durationMs, c.end + ZOOM_TAIL_MS);
    if (end - start < MIN_REGION_MS) end = Math.min(durationMs, start + MIN_REGION_MS);
    const prev = regions[regions.length - 1];
    if (prev && start - prev.endMs < MERGE_GAP_MS) {
      prev.endMs = Math.max(prev.endMs, end);
      continue;
    }
    if (end - start < 400) continue;
    start = Math.round(start);
    end = Math.round(end);
    regions.push({ id: newId(), startMs: start, endMs: end, scale, mode: "auto", focusX: c.x, focusY: c.y });
  }
  return regions;
}

export function effectiveTrim(p: ProjectFile) {
  const start = Math.max(0, Math.min(p.settings.trimStartMs, p.durationMs - 100));
  const end = Math.max(start + 100, Math.min(p.settings.trimEndMs ?? p.durationMs, p.durationMs));
  return { start, end };
}

export function cameraOffsetMs(p: ProjectFile, useOriginal: boolean) {
  if (!p.camera) return 0;
  const base = useOriginal && p.camera.original ? p.camera.original.offsetMs : p.camera.liveOffsetMs;
  return base + p.settings.camera.nudgeMs;
}

export function formatTime(ms: number, withFraction = false) {
  const total = Math.max(0, ms) / 1000;
  const m = Math.floor(total / 60);
  const s = Math.floor(total % 60);
  const base = `${m}:${String(s).padStart(2, "0")}`;
  if (!withFraction) return base;
  return `${base}.${String(Math.floor((total * 10) % 10))}`;
}

export function outputAspect(p: ProjectFile): number {
  switch (p.settings.aspect) {
    case "16:9": return 16 / 9;
    case "9:16": return 9 / 16;
    case "1:1": return 1;
    case "4:3": return 4 / 3;
    default: return p.screen.width / Math.max(1, p.screen.height);
  }
}

/** Output dimensions for a target "p" height (e.g. 1080), rounded to even numbers. */
export function outputSize(p: ProjectFile, quality: number): { width: number; height: number } {
  const aspect = outputAspect(p);
  let width: number;
  let height: number;
  if (aspect >= 1) {
    height = quality;
    width = height * aspect;
  } else {
    width = quality;
    height = width / aspect;
  }
  const even = (v: number) => Math.max(2, Math.round(v / 2) * 2);
  return { width: even(width), height: even(height) };
}
