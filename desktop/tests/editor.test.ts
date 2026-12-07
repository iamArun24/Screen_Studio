import assert from "node:assert/strict";
import { test } from "node:test";
import { computeLayout } from "../src/renderer/editor/compositor.ts";
import { buildAutoZooms, defaultSettings, outputSize } from "../src/renderer/editor/model.ts";
import { MotionModel } from "../src/renderer/editor/motion.ts";

const track = (clicks: number[], samples: { t: number; x: number; y: number }[] = []) => ({
  samples: samples.map((s) => ({ ...s, kind: "arrow" as const })),
  clicks: clicks.map((t) => ({ t, x: 0.7, y: 0.3, button: "left" as const })),
  sourceWidth: 1920,
  sourceHeight: 1080,
});

test("auto zoom groups click bursts and merges near regions", () => {
  const z = buildAutoZooms(track([2000, 2500, 3000, 12000]), 20000, 2);
  assert.equal(z.length, 2);
  assert.ok(z[0].startMs < 2000 && z[0].endMs > 3000);
  assert.ok(z[1].startMs < 12000 && z[1].endMs > 12000);
  const merged = buildAutoZooms(track([2000, 5500]), 20000, 2);
  assert.equal(merged.length, 1, "clicks 3.5s apart should not zoom out and back in");
});

test("no clicks -> no automatic zooms", () => {
  assert.deepEqual(buildAutoZooms(track([]), 10000, 2), []);
});

test("camera spring reaches the zoom scale and returns to 1", () => {
  const s = defaultSettings();
  const zooms = [{ id: "a", startMs: 1000, endMs: 4000, scale: 2, mode: "fixed" as const, focusX: 0.8, focusY: 0.2 }];
  const m = new MotionModel(null, zooms, s, 8000);
  assert.ok(Math.abs(m.camera(3800).scale - 2) < 0.05);
  assert.ok(Math.abs(m.camera(3800).fx - 0.8) < 0.05);
  assert.ok(m.camera(7900).scale < 1.02);
  assert.equal(m.camera(500).scale, 1);
});

test("smoothed cursor converges to the raw cursor", () => {
  const s = defaultSettings();
  const m = new MotionModel(track([], [{ t: 0, x: 0.1, y: 0.1 }, { t: 100, x: 0.9, y: 0.9 }]), [], s, 3000);
  const c = m.cursor(2000);
  assert.ok(Math.abs(c.x - 0.9) < 0.01 && Math.abs(c.y - 0.9) < 0.01);
  const early = m.cursor(120);
  assert.ok(early.x < 0.9, "smoothing should lag behind a jump");
});

test("layout is identity at scale 1 and stays inside the card when zoomed", () => {
  const s = defaultSettings();
  const base = { settings: s, width: 1920, height: 1080, screenW: 1920, screenH: 1080 };
  const l1 = computeLayout({ ...base, cam: { scale: 1, fx: 0.9, fy: 0.9, speed: 0 } });
  assert.equal(l1.view.cx, 960);
  assert.equal(l1.view.cy, 540);
  const l2 = computeLayout({ ...base, cam: { scale: 3, fx: 1, fy: 1, speed: 0 } });
  const halfW = 1920 / 3 / 2;
  assert.ok(l2.view.cx + halfW <= l2.card.x + l2.card.w + 0.001);
});

test("output size honours aspect and even dimensions", () => {
  const p = { screen: { width: 2560, height: 1600 }, settings: { ...defaultSettings(), aspect: "9:16" } } as never;
  const o = outputSize(p, 1080);
  assert.equal(o.width, 1080);
  assert.equal(o.height % 2, 0);
  assert.ok(o.height > o.width);
});
