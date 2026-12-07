import { screen } from "electron";
import type { ClickEvent, CursorKind, CursorSample, CursorTrack } from "../shared/types";

// Win32 bindings are loaded lazily so a missing/failed koffi never breaks recording itself.
interface Win32 {
  getCursor(): { x: number; y: number; handle: number; visible: boolean } | null;
  buttonDown(vk: number): boolean;
  windowRect(hwnd: number): { x: number; y: number; w: number; h: number } | null;
  cursorHandles: Record<number, CursorKind>;
}

let win32: Win32 | null | undefined;

function loadWin32(): Win32 | null {
  if (win32 !== undefined) return win32;
  if (process.platform !== "win32") return (win32 = null);
  try {
    // eslint-disable-next-line @typescript-eslint/no-var-requires
    const koffi = require("koffi");
    const user32 = koffi.load("user32.dll");
    const dwmapi = koffi.load("dwmapi.dll");
    const POINT = koffi.struct("SR_POINT", { x: "int32", y: "int32" });
    const RECT = koffi.struct("SR_RECT", { left: "int32", top: "int32", right: "int32", bottom: "int32" });
    const CURSORINFO = koffi.struct("SR_CURSORINFO", { cbSize: "uint32", flags: "uint32", hCursor: "uintptr_t", ptScreenPos: POINT });
    const GetCursorInfo = user32.func("bool __stdcall GetCursorInfo(_Inout_ SR_CURSORINFO *ci)");
    const GetAsyncKeyState = user32.func("int16 __stdcall GetAsyncKeyState(int vk)");
    const LoadCursorW = user32.func("uintptr_t __stdcall LoadCursorW(uintptr_t hInst, uintptr_t id)");
    const DwmGetWindowAttribute = dwmapi.func("int32 __stdcall DwmGetWindowAttribute(uintptr_t hwnd, uint32 attr, _Out_ SR_RECT *r, uint32 size)");
    const GetWindowRect = user32.func("bool __stdcall GetWindowRect(uintptr_t hwnd, _Out_ SR_RECT *r)");
    const ciSize = koffi.sizeof(CURSORINFO);
    const rectSize = koffi.sizeof(RECT);

    const handles: Record<number, CursorKind> = {};
    const map: [number, CursorKind][] = [
      [32512, "arrow"], [32649, "hand"], [32513, "ibeam"], [32514, "wait"], [32650, "wait"],
      [32515, "cross"], [32642, "resize"], [32643, "resize"], [32644, "resize"], [32645, "resize"], [32646, "resize"],
    ];
    for (const [id, kind] of map) {
      const h = Number(LoadCursorW(0, id));
      if (h) handles[h] = kind;
    }

    win32 = {
      cursorHandles: handles,
      getCursor() {
        const ci = { cbSize: ciSize, flags: 0, hCursor: 0, ptScreenPos: { x: 0, y: 0 } };
        if (!GetCursorInfo(ci)) return null;
        return { x: ci.ptScreenPos.x, y: ci.ptScreenPos.y, handle: Number(ci.hCursor), visible: (ci.flags & 1) !== 0 };
      },
      buttonDown(vk: number) {
        return (GetAsyncKeyState(vk) & 0x8000) !== 0;
      },
      windowRect(hwnd: number) {
        const r = { left: 0, top: 0, right: 0, bottom: 0 };
        // DWMWA_EXTENDED_FRAME_BOUNDS = 9 excludes the invisible resize borders (matches what WGC captures).
        if (DwmGetWindowAttribute(hwnd, 9, r, rectSize) !== 0 && !GetWindowRect(hwnd, r)) return null;
        const w = r.right - r.left;
        const h = r.bottom - r.top;
        return w > 0 && h > 0 ? { x: r.left, y: r.top, w, h } : null;
      },
    };
  } catch (err) {
    console.warn("Win32 cursor bindings unavailable, falling back to Electron screen API", err);
    win32 = null;
  }
  return win32;
}

type SourceRect = { x: number; y: number; w: number; h: number };

/**
 * Samples cursor position, shape and mouse buttons at ~120 Hz while recording. Positions are stored
 * normalised to the captured display/window so the editor can map them onto any output size.
 */
export class CursorTracker {
  private timer: NodeJS.Timeout | null = null;
  private samples: CursorSample[] = [];
  private clicks: ClickEvent[] = [];
  private t0 = 0;
  private startWallMs = 0;
  private pausedAt: number | null = null;
  private pausedTotal = 0;
  private leftDown = false;
  private rightDown = false;
  private rect: SourceRect = { x: 0, y: 0, w: 1, h: 1 };
  private hwnd: number | null = null;
  private lastRectCheck = 0;
  private firstRect: SourceRect | null = null;

  start(sourceId: string, displayId?: string) {
    this.stop();
    this.samples = [];
    this.clicks = [];
    this.pausedTotal = 0;
    this.pausedAt = null;
    this.t0 = performance.now();
    this.startWallMs = Date.now();
    this.hwnd = null;
    this.resolveSource(sourceId, displayId);
    this.firstRect = { ...this.rect };
    this.timer = setInterval(() => this.tick(), 8);
  }

  pause() {
    if (this.pausedAt === null) this.pausedAt = performance.now();
  }

  resume() {
    if (this.pausedAt !== null) {
      this.pausedTotal += performance.now() - this.pausedAt;
      this.pausedAt = null;
    }
  }

  stop(): CursorTrack {
    if (this.timer) clearInterval(this.timer);
    this.timer = null;
    const r = this.firstRect ?? this.rect;
    return { samples: this.samples, clicks: this.clicks, startWallMs: this.startWallMs, sourceWidth: r.w, sourceHeight: r.h };
  }

  private resolveSource(sourceId: string, displayId?: string) {
    // Electron source ids: "screen:<displayIndexOrId>:0" or "window:<HWND>:0".
    const [kind, idPart] = sourceId.split(":");
    if (kind === "window") {
      const hwnd = Number(idPart);
      const w = loadWin32();
      const rect = w && hwnd ? w.windowRect(hwnd) : null;
      if (rect) {
        this.hwnd = hwnd;
        this.rect = rect;
        return;
      }
    }
    // Screen capture (or unknown window): find the matching display in physical pixels.
    const displays = screen.getAllDisplays();
    const display = displays.find((d) => String(d.id) === (displayId ?? idPart)) ?? screen.getPrimaryDisplay();
    const phys = process.platform === "win32" ? screen.dipToScreenRect(null, display.bounds) : display.bounds;
    this.rect = { x: phys.x, y: phys.y, w: phys.width, h: phys.height };
  }

  private tick() {
    if (this.pausedAt !== null) return;
    const now = performance.now();
    const t = Math.round((now - this.t0 - this.pausedTotal) * 10) / 10;
    const w = loadWin32();

    if (this.hwnd && w && now - this.lastRectCheck > 250) {
      this.lastRectCheck = now;
      const r = w.windowRect(this.hwnd);
      if (r) this.rect = r;
    }

    let px: number;
    let py: number;
    let kind: CursorKind = "arrow";
    if (w) {
      const c = w.getCursor();
      if (!c) return; // transient failure (e.g. secure desktop) - skip this sample
      px = c.x;
      py = c.y;
      kind = c.visible ? (w.cursorHandles[c.handle] ?? "other") : "other";
    } else {
      const p = screen.dipToScreenPoint(screen.getCursorScreenPoint());
      px = p.x;
      py = p.y;
    }
    const x = (px - this.rect.x) / this.rect.w;
    const y = (py - this.rect.y) / this.rect.h;

    const last = this.samples[this.samples.length - 1];
    if (!last || last.x !== x || last.y !== y || last.kind !== kind || t - last.t > 250) {
      this.samples.push({ t, x: round4(x), y: round4(y), kind });
    }

    if (w) {
      const left = w.buttonDown(0x01);
      const right = w.buttonDown(0x02);
      if (left && !this.leftDown) this.clicks.push({ t, x: round4(x), y: round4(y), button: "left" });
      if (right && !this.rightDown) this.clicks.push({ t, x: round4(x), y: round4(y), button: "right" });
      this.leftDown = left;
      this.rightDown = right;
    }
  }
}

function round4(v: number) {
  return Math.round(v * 10000) / 10000;
}
