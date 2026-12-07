import type { ClickEvent, CursorKind, CursorSample, CursorTrack, EditorSettings, ZoomRegion } from "@shared/types";

/**
 * All motion (smoothed cursor + zoom camera) is simulated once, up front, with spring physics at a
 * fixed step. Rendering then just interpolates the precomputed tables, so the live preview, seeking
 * and the final export always produce identical motion (no frame-rate dependent drift).
 */

const STEP_MS = 1000 / 120;

export interface CameraState {
  scale: number;
  /** Focus point in source-normalised coordinates (0..1). */
  fx: number;
  fy: number;
  /** Speed of the camera (normalised units per second), used for motion blur. */
  speed: number;
}

export interface CursorState {
  x: number;
  y: number;
  kind: CursorKind;
  alpha: number;
  /** Cursor speed in source-normalised units per second (for motion blur). */
  speed: number;
  vx: number;
  vy: number;
}

interface Spring {
  x: number;
  v: number;
}

function stepSpring(s: Spring, target: number, k: number, zeta: number, dt: number) {
  // Semi-implicit Euler on a damped harmonic oscillator; stable for our k/dt ranges.
  const c = 2 * zeta * Math.sqrt(k);
  const a = -k * (s.x - target) - c * s.v;
  s.v += a * dt;
  s.x += s.v * dt;
}

/** Raw cursor position at time t (linear interpolation between samples). */
function rawCursorAt(samples: CursorSample[], t: number, hint: { i: number }) {
  if (samples.length === 0) return { x: 0.5, y: 0.5, kind: "arrow" as CursorKind };
  let i = Math.min(hint.i, samples.length - 1);
  while (i > 0 && samples[i].t > t) i--;
  while (i < samples.length - 1 && samples[i + 1].t <= t) i++;
  hint.i = i;
  const a = samples[i];
  const b = samples[i + 1];
  if (!b || t <= a.t) return { x: a.x, y: a.y, kind: a.kind };
  const u = Math.min(1, (t - a.t) / Math.max(1, b.t - a.t));
  return { x: a.x + (b.x - a.x) * u, y: a.y + (b.y - a.y) * u, kind: a.kind };
}

export class MotionModel {
  private readonly n: number;
  private readonly cx: Float32Array;
  private readonly cy: Float32Array;
  private readonly cvx: Float32Array;
  private readonly cvy: Float32Array;
  private readonly calpha: Float32Array;
  private readonly ckind: CursorKind[];
  private readonly zs: Float32Array;
  private readonly zx: Float32Array;
  private readonly zy: Float32Array;
  private readonly zspeed: Float32Array;
  readonly clicks: ClickEvent[];
  readonly hasCursor: boolean;

  constructor(cursor: CursorTrack | null, zooms: ZoomRegion[], settings: EditorSettings, durationMs: number) {
    this.n = Math.max(2, Math.ceil(durationMs / STEP_MS) + 2);
    const n = this.n;
    this.cx = new Float32Array(n);
    this.cy = new Float32Array(n);
    this.cvx = new Float32Array(n);
    this.cvy = new Float32Array(n);
    this.calpha = new Float32Array(n);
    this.ckind = new Array(n);
    this.zs = new Float32Array(n);
    this.zx = new Float32Array(n);
    this.zy = new Float32Array(n);
    this.zspeed = new Float32Array(n);
    this.clicks = cursor?.clicks ?? [];
    this.hasCursor = !!cursor && cursor.samples.length > 0;
    this.simulateCursor(cursor?.samples ?? [], settings);
    this.simulateCamera(zooms, settings);
  }

  private simulateCursor(samples: CursorSample[], settings: EditorSettings) {
    const dt = STEP_MS / 1000;
    // smoothing 0 => very stiff (near raw), 1 => floaty "glide".
    const sm = Math.min(1, Math.max(0, settings.cursor.smoothing));
    const k = 2400 * Math.pow(0.04, sm); // 2400 .. ~96
    const zeta = 1.0;
    const hint = { i: 0 };
    const first = rawCursorAt(samples, 0, hint);
    const sx: Spring = { x: first.x, v: 0 };
    const sy: Spring = { x: first.y, v: 0 };
    let lastMoveT = 0;
    let lastRaw = first;
    let alpha = 1;
    const idleMs = 2500;
    for (let i = 0; i < this.n; i++) {
      const t = i * STEP_MS;
      const raw = rawCursorAt(samples, t, hint);
      if (Math.abs(raw.x - lastRaw.x) > 0.0005 || Math.abs(raw.y - lastRaw.y) > 0.0005) lastMoveT = t;
      lastRaw = raw;
      // Two half-steps for extra stability with stiff springs.
      stepSpring(sx, raw.x, k, zeta, dt / 2);
      stepSpring(sy, raw.y, k, zeta, dt / 2);
      stepSpring(sx, raw.x, k, zeta, dt / 2);
      stepSpring(sy, raw.y, k, zeta, dt / 2);
      const clickSoon = this.clicks.some((c) => c.t >= t - 300 && c.t <= t + 600);
      const targetAlpha = settings.cursor.hideWhenIdle && t - lastMoveT > idleMs && !clickSoon ? 0 : 1;
      alpha += (targetAlpha - alpha) * Math.min(1, dt * 6);
      this.cx[i] = sx.x;
      this.cy[i] = sy.x;
      this.cvx[i] = sx.v;
      this.cvy[i] = sy.v;
      this.calpha[i] = this.hasCursor ? alpha : 0;
      this.ckind[i] = raw.kind;
    }
  }

  private simulateCamera(zooms: ZoomRegion[], settings: EditorSettings) {
    const dt = STEP_MS / 1000;
    const speed = Math.min(2.5, Math.max(0.3, settings.zoom.speed));
    const kScale = 26 * speed * speed;
    const kPan = 22 * speed * speed;
    const zeta = 0.92;
    const sorted = [...zooms].sort((a, b) => a.startMs - b.startMs);
    const s: Spring = { x: 1, v: 0 };
    const px: Spring = { x: 0.5, v: 0 };
    const py: Spring = { x: 0.5, v: 0 };
    let targetX = 0.5;
    let targetY = 0.5;
    let ri = 0;
    let wasInRegion = false;
    for (let i = 0; i < this.n; i++) {
      const t = i * STEP_MS;
      while (ri < sorted.length && sorted[ri].endMs <= t) ri++;
      const region = ri < sorted.length && sorted[ri].startMs <= t ? sorted[ri] : null;
      const targetScale = region ? Math.max(1, region.scale) : 1;
      if (region) {
        if (region.mode === "fixed" || !this.hasCursor) {
          targetX = region.focusX;
          targetY = region.focusY;
        } else {
          // Follow the (smoothed) cursor with a dead-zone: only re-target once the cursor leaves
          // the middle part of the current view, which avoids constant drifting.
          const cxs = this.cx[i];
          const cys = this.cy[i];
          const view = 1 / Math.max(1, s.x);
          if (!wasInRegion) {
            targetX = cxs;
            targetY = cys;
          } else if (Math.abs(cxs - targetX) > view * 0.28 || Math.abs(cys - targetY) > view * 0.28) {
            targetX = cxs;
            targetY = cys;
          }
        }
      }
      wasInRegion = !!region;
      stepSpring(s, targetScale, kScale, zeta, dt);
      stepSpring(px, targetX, kPan, zeta, dt);
      stepSpring(py, targetY, kPan, zeta, dt);
      if (s.x < 1) {
        s.x = 1;
        s.v = Math.max(0, s.v);
      }
      this.zs[i] = s.x;
      this.zx[i] = px.x;
      this.zy[i] = py.x;
      this.zspeed[i] = Math.hypot(px.v, py.v) * s.x + Math.abs(s.v) * 0.5;
    }
  }

  private index(tMs: number) {
    const f = Math.max(0, Math.min(this.n - 1.001, tMs / STEP_MS));
    const i = Math.floor(f);
    return { i, u: f - i };
  }

  camera(tMs: number): CameraState {
    const { i, u } = this.index(tMs);
    const lerp = (a: Float32Array) => a[i] + (a[i + 1] - a[i]) * u;
    return { scale: lerp(this.zs), fx: lerp(this.zx), fy: lerp(this.zy), speed: lerp(this.zspeed) };
  }

  cursor(tMs: number): CursorState {
    const { i, u } = this.index(tMs);
    const lerp = (a: Float32Array) => a[i] + (a[i + 1] - a[i]) * u;
    const vx = lerp(this.cvx);
    const vy = lerp(this.cvy);
    return { x: lerp(this.cx), y: lerp(this.cy), kind: this.ckind[i] ?? "arrow", alpha: lerp(this.calpha), vx, vy, speed: Math.hypot(vx, vy) };
  }

  /** Clicks whose ripple is visible at time t, with their age in ms. */
  activeClicks(tMs: number, durationMs = 450): { x: number; y: number; age: number }[] {
    const out: { x: number; y: number; age: number }[] = [];
    for (const c of this.clicks) {
      if (c.button !== "left") continue;
      const age = tMs - c.t;
      if (age >= 0 && age <= durationMs) out.push({ x: c.x, y: c.y, age });
    }
    return out;
  }
}
