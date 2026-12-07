import type { CursorKind, EditorSettings } from "@shared/types";
import type { CameraState, CursorState } from "./motion";

type Ctx = CanvasRenderingContext2D | OffscreenCanvasRenderingContext2D;

export interface BackgroundPreset {
  id: string;
  name: string;
  stops: string[];
  angle: number;
  glow?: string[];
}

export const BACKGROUND_PRESETS: BackgroundPreset[] = [
  { id: "aurora", name: "Aurora", stops: ["#1a1446", "#3b1c6e", "#0e6ba8"], angle: 135, glow: ["rgba(255,92,170,0.55)", "rgba(64,224,208,0.45)"] },
  { id: "sunset", name: "Sunset", stops: ["#ff7e5f", "#feb47b"], angle: 135, glow: ["rgba(255,255,255,0.25)"] },
  { id: "ocean", name: "Ocean", stops: ["#2e3192", "#1bffff"], angle: 135 },
  { id: "grape", name: "Grape", stops: ["#7f00ff", "#e100ff"], angle: 135 },
  { id: "midnight", name: "Midnight", stops: ["#0f2027", "#203a43", "#2c5364"], angle: 160 },
  { id: "mint", name: "Mint", stops: ["#43e97b", "#38f9d7"], angle: 135 },
  { id: "peach", name: "Peach", stops: ["#ffecd2", "#fcb69f"], angle: 135 },
  { id: "flamingo", name: "Flamingo", stops: ["#f857a6", "#ff5858"], angle: 135 },
  { id: "sky", name: "Sky", stops: ["#a1c4fd", "#c2e9fb"], angle: 160 },
  { id: "forest", name: "Forest", stops: ["#134e5e", "#71b280"], angle: 135 },
  { id: "ember", name: "Ember", stops: ["#200122", "#6f0000"], angle: 135, glow: ["rgba(255,120,40,0.35)"] },
  { id: "graphite", name: "Graphite", stops: ["#232526", "#414345"], angle: 160 },
];

export interface FrameInputs {
  settings: EditorSettings;
  width: number;
  height: number;
  screen: CanvasImageSource | null;
  screenW: number;
  screenH: number;
  camera: CanvasImageSource | null;
  cameraW: number;
  cameraH: number;
  cam: CameraState;
  cursor: CursorState | null;
  clicks: { x: number; y: number; age: number }[];
  backgroundImage: CanvasImageSource | null;
  /** Previous camera state, for motion blur. */
  prevCam?: CameraState | null;
  /** Previous cursor state, for cursor motion blur. */
  prevCursor?: CursorState | null;
}

export interface Layout {
  card: { x: number; y: number; w: number; h: number };
  view: { cx: number; cy: number; scale: number };
}

/** Where the screen "card" sits and how the zoom camera transforms it. */
export function computeLayout(f: Pick<FrameInputs, "settings" | "width" | "height" | "screenW" | "screenH" | "cam">): Layout {
  const { width: W, height: H, settings } = f;
  const pad = Math.max(0, Math.min(0.3, settings.padding)) * Math.min(W, H);
  const availW = W - pad * 2;
  const availH = H - pad * 2;
  const aspect = f.screenW / Math.max(1, f.screenH);
  let cw = availW;
  let ch = cw / aspect;
  if (ch > availH) {
    ch = availH;
    cw = ch * aspect;
  }
  const card = { x: (W - cw) / 2, y: (H - ch) / 2, w: cw, h: ch };

  const scale = Math.max(1, f.cam.scale);
  const focusX = card.x + f.cam.fx * cw;
  const focusY = card.y + f.cam.fy * ch;
  const vw = W / scale;
  const vh = H / scale;
  // The view centre is clamped so we never show outside the frame, tightening smoothly to the card
  // bounds as the zoom grows. Interpolating the clamp range keeps the motion continuous, so the
  // camera heads straight for the focus point instead of first drifting to the centre.
  const clampAxis = (focus: number, start: number, size: number, view: number, total: number) => {
    const k = size >= total ? 1 : Math.min(1, Math.max(0, (total - view) / (total - size)));
    const cv = Math.min(view, size);
    const lo = view / 2 + (start + cv / 2 - view / 2) * k;
    const hi = total - view / 2 + (start + size - cv / 2 - (total - view / 2)) * k;
    return Math.min(Math.max(lo, hi), Math.max(Math.min(lo, hi), focus));
  };
  const cx = clampAxis(focusX, card.x, cw, vw, W);
  const cy = clampAxis(focusY, card.y, ch, vh, H);
  return { card, view: { cx, cy, scale } };
}

function roundRect(ctx: Ctx, x: number, y: number, w: number, h: number, r: number) {
  const rr = Math.max(0, Math.min(r, w / 2, h / 2));
  ctx.beginPath();
  ctx.moveTo(x + rr, y);
  ctx.arcTo(x + w, y, x + w, y + h, rr);
  ctx.arcTo(x + w, y + h, x, y + h, rr);
  ctx.arcTo(x, y + h, x, y, rr);
  ctx.arcTo(x, y, x + w, y, rr);
  ctx.closePath();
}

export function drawBackground(ctx: Ctx, W: number, H: number, settings: EditorSettings, image: CanvasImageSource | null) {
  const bg = settings.background;
  if (bg.kind === "solid") {
    ctx.fillStyle = bg.color;
    ctx.fillRect(0, 0, W, H);
    return;
  }
  if (bg.kind === "image" && image) {
    const iw = (image as HTMLImageElement).naturalWidth || (image as ImageBitmap).width || W;
    const ih = (image as HTMLImageElement).naturalHeight || (image as ImageBitmap).height || H;
    const s = Math.max(W / iw, H / ih) * (bg.blur > 0 ? 1.08 : 1);
    ctx.save();
    if (bg.blur > 0) ctx.filter = `blur(${Math.round(bg.blur * Math.min(W, H) * 0.03)}px)`;
    ctx.drawImage(image, (W - iw * s) / 2, (H - ih * s) / 2, iw * s, ih * s);
    ctx.restore();
    return;
  }
  const preset = BACKGROUND_PRESETS.find((p) => p.id === bg.preset) ?? BACKGROUND_PRESETS[0];
  const a = (preset.angle * Math.PI) / 180;
  const r = Math.hypot(W, H) / 2;
  const g = ctx.createLinearGradient(W / 2 - Math.cos(a) * r, H / 2 - Math.sin(a) * r, W / 2 + Math.cos(a) * r, H / 2 + Math.sin(a) * r);
  preset.stops.forEach((c, i) => g.addColorStop(i / Math.max(1, preset.stops.length - 1), c));
  ctx.fillStyle = g;
  ctx.fillRect(0, 0, W, H);
  (preset.glow ?? []).forEach((c, i) => {
    const gx = i % 2 === 0 ? W * 0.18 : W * 0.85;
    const gy = i % 2 === 0 ? H * 0.2 : H * 0.85;
    const rg = ctx.createRadialGradient(gx, gy, 0, gx, gy, Math.max(W, H) * 0.6);
    rg.addColorStop(0, c);
    rg.addColorStop(1, "rgba(0,0,0,0)");
    ctx.fillStyle = rg;
    ctx.fillRect(0, 0, W, H);
  });
}

// ---------- cursor art (vector, so it stays crisp at any zoom) ----------

const ARROW_D = ("M 0 0 L 0 17.2 L 4.3 13.2 L 7.2 20 L 10 18.8 L 7.2 12.2 L 13 12.2 Z");
const HAND_D = (
  "M 6.2 1.6 C 6.2 0.6 7.0 0 7.8 0 C 8.7 0 9.4 0.6 9.4 1.6 L 9.4 8.0 C 9.7 7.4 10.3 7.0 11.0 7.0 C 11.9 7.0 12.5 7.6 12.6 8.4 C 12.9 7.9 13.5 7.6 14.1 7.6 C 15.0 7.6 15.6 8.2 15.7 9.0 C 16.0 8.6 16.5 8.4 17.0 8.4 C 17.9 8.4 18.6 9.1 18.6 10.0 L 18.6 15.4 C 18.6 18.6 16.4 21 13.2 21 L 11.4 21 C 9.4 21 8.0 20.1 6.9 18.6 L 2.6 12.6 C 2.1 11.9 2.3 11.0 3.0 10.5 C 3.6 10.1 4.5 10.2 5.0 10.8 L 6.2 12.2 Z"
);

let arrowPath: Path2D | null = null;
let handPath: Path2D | null = null;
const ARROW_PATH = () => (arrowPath ??= new Path2D(ARROW_D));
const HAND_PATH = () => (handPath ??= new Path2D(HAND_D));

function drawCursorShape(ctx: Ctx, kind: CursorKind, size: number) {
  // `size` is the arrow height in px. Paths are authored on a ~20px grid.
  const s = size / 20;
  ctx.save();
  ctx.lineJoin = "round";
  ctx.shadowColor = "rgba(0,0,0,0.35)";
  ctx.shadowBlur = size * 0.18;
  ctx.shadowOffsetY = size * 0.06;
  if (kind === "ibeam") {
    ctx.scale(s, s);
    ctx.translate(-4, -10);
    ctx.strokeStyle = "#fff";
    ctx.lineWidth = 4;
    const p = new Path2D("M 1 0 L 7 0 M 4 0 L 4 20 M 1 20 L 7 20");
    ctx.stroke(p);
    ctx.shadowColor = "transparent";
    ctx.strokeStyle = "#111";
    ctx.lineWidth = 1.6;
    ctx.stroke(p);
  } else if (kind === "hand") {
    ctx.scale(s, s);
    ctx.translate(-7.8, -0.5);
    ctx.fillStyle = "#fff";
    ctx.strokeStyle = "#111";
    ctx.lineWidth = 1.4;
    ctx.fill(HAND_PATH());
    ctx.shadowColor = "transparent";
    ctx.stroke(HAND_PATH());
  } else {
    ctx.scale(s, s);
    ctx.fillStyle = "#111";
    ctx.strokeStyle = "#fff";
    ctx.lineWidth = 1.6;
    ctx.stroke(ARROW_PATH());
    ctx.shadowColor = "transparent";
    ctx.fill(ARROW_PATH());
    ctx.stroke(ARROW_PATH());
  }
  ctx.restore();
}

// ---------- main frame renderer ----------

export function renderFrame(ctx: Ctx, f: FrameInputs) {
  const { settings: st, width: W, height: H } = f;
  ctx.save();
  ctx.setTransform(1, 0, 0, 1, 0, 0);
  ctx.globalAlpha = 1;
  ctx.filter = "none";
  drawBackground(ctx, W, H, st, f.backgroundImage);

  const layout = computeLayout(f);
  const { card, view } = layout;
  const unit = H / 1080; // design unit so settings look the same at any export size

  ctx.save();
  ctx.translate(W / 2, H / 2);
  ctx.scale(view.scale, view.scale);
  ctx.translate(-view.cx, -view.cy);

  // Shadow + rounded card
  const radius = st.radius * unit;
  if (st.shadow > 0) {
    ctx.save();
    ctx.shadowColor = `rgba(0,0,0,${0.55 * st.shadow})`;
    ctx.shadowBlur = 60 * unit * st.shadow;
    ctx.shadowOffsetY = 18 * unit * st.shadow;
    ctx.fillStyle = "#000";
    roundRect(ctx, card.x, card.y, card.w, card.h, radius);
    ctx.fill();
    ctx.restore();
  }

  ctx.save();
  roundRect(ctx, card.x, card.y, card.w, card.h, radius);
  ctx.clip();
  if (f.screen) {
    const blur = motionBlurPx(f, layout, unit);
    if (blur > 0.6) ctx.filter = `blur(${blur.toFixed(1)}px)`;
    ctx.drawImage(f.screen, card.x, card.y, card.w, card.h);
    ctx.filter = "none";
  } else {
    ctx.fillStyle = "#111";
    ctx.fillRect(card.x, card.y, card.w, card.h);
  }

  // Click ripples (under the cursor)
  if (st.cursor.clickEffect) {
    for (const c of f.clicks) {
      const p = c.age / 450;
      const r = (10 + 34 * easeOut(p)) * unit * (card.h / H) * 1.6;
      ctx.beginPath();
      ctx.arc(card.x + c.x * card.w, card.y + c.y * card.h, r, 0, Math.PI * 2);
      ctx.fillStyle = `rgba(255,255,255,${0.35 * (1 - p)})`;
      ctx.fill();
      ctx.lineWidth = 2.2 * unit;
      ctx.strokeStyle = `rgba(255,255,255,${0.85 * (1 - p)})`;
      ctx.stroke();
    }
  }

  // Cursor
  const cur = f.cursor;
  if (cur && st.cursor.visible && cur.alpha > 0.01) {
    const px = card.x + cur.x * card.w;
    const py = card.y + cur.y * card.h;
    const size = 0.03 * card.h * st.cursor.size;
    const pressed = f.clicks.some((c) => c.age < 160);
    const blurAmt = st.motionBlur * Math.min(1, cur.speed / 3);
    ctx.save();
    ctx.globalAlpha = cur.alpha;
    if (blurAmt > 0.05) {
      // Cheap motion trail: a few faded copies behind the cursor along its velocity.
      const trail = 3;
      for (let i = trail; i >= 1; i--) {
        const k = (i / trail) * blurAmt * 0.045;
        ctx.save();
        ctx.globalAlpha = cur.alpha * 0.18;
        ctx.translate(px - cur.vx * k * card.w * 0.3, py - cur.vy * k * card.h * 0.3);
        drawCursorShape(ctx, cur.kind, size);
        ctx.restore();
      }
    }
    ctx.translate(px, py);
    if (pressed) ctx.scale(0.86, 0.86);
    drawCursorShape(ctx, cur.kind, size);
    ctx.restore();
  }
  ctx.restore(); // card clip
  ctx.restore(); // camera transform

  // Webcam / phone camera bubble (fixed in output space)
  if (f.camera && st.camera.visible && f.cameraW > 0) drawCameraBubble(ctx, f, unit);

  ctx.restore();
  return layout;
}

function motionBlurPx(f: FrameInputs, layout: Layout, unit: number) {
  if (!f.prevCam || f.settings.motionBlur <= 0) return 0;
  const speed = f.cam.speed; // normalised units/sec
  return Math.min(10, speed * f.settings.motionBlur * 3.5 * unit * (layout.view.scale > 1.02 ? 1 : 0));
}

function drawCameraBubble(ctx: Ctx, f: FrameInputs, unit: number) {
  const st = f.settings.camera;
  const W = f.width;
  const H = f.height;
  const size = Math.round(Math.min(W, H) * Math.max(0.08, Math.min(0.6, st.size)));
  const shapeW = size;
  const shapeH = st.shape === "circle" ? size : Math.round(size * (st.shape === "rounded" ? 0.75 : 1));
  const margin = Math.round(Math.min(W, H) * 0.035);
  const x = st.position.endsWith("right") ? W - shapeW - margin : margin;
  const y = st.position.startsWith("bottom") ? H - shapeH - margin : margin;
  const radius = st.shape === "circle" ? shapeW / 2 : st.shape === "rounded" ? 22 * unit : 6 * unit;

  ctx.save();
  if (st.shadow) {
    ctx.save();
    ctx.shadowColor = "rgba(0,0,0,0.45)";
    ctx.shadowBlur = 40 * unit;
    ctx.shadowOffsetY = 12 * unit;
    ctx.fillStyle = "#000";
    roundRect(ctx, x, y, shapeW, shapeH, radius);
    ctx.fill();
    ctx.restore();
  }
  ctx.save();
  roundRect(ctx, x, y, shapeW, shapeH, radius);
  ctx.clip();
  // cover-crop the camera into the shape
  const s = Math.max(shapeW / f.cameraW, shapeH / f.cameraH);
  const dw = f.cameraW * s;
  const dh = f.cameraH * s;
  if (st.mirror) {
    ctx.translate(x + shapeW, y);
    ctx.scale(-1, 1);
    ctx.drawImage(f.camera!, (shapeW - dw) / 2, (shapeH - dh) / 2, dw, dh);
  } else {
    ctx.drawImage(f.camera!, x + (shapeW - dw) / 2, y + (shapeH - dh) / 2, dw, dh);
  }
  ctx.restore();
  if (st.border > 0) {
    ctx.lineWidth = st.border * unit;
    ctx.strokeStyle = "rgba(255,255,255,0.92)";
    roundRect(ctx, x + ctx.lineWidth / 2, y + ctx.lineWidth / 2, shapeW - ctx.lineWidth, shapeH - ctx.lineWidth, Math.max(0, radius - ctx.lineWidth / 2));
    ctx.stroke();
  }
  ctx.restore();
}

function easeOut(p: number) {
  return 1 - Math.pow(1 - Math.min(1, Math.max(0, p)), 3);
}
