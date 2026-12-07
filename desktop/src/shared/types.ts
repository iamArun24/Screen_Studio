// Types shared between the Electron main process, preload and renderer.

export type CursorKind = "arrow" | "hand" | "ibeam" | "wait" | "cross" | "resize" | "other";

export interface CursorSample {
  /** Milliseconds since the screen recording started. */
  t: number;
  /** Cursor position normalised to the captured source (0..1, may go slightly outside). */
  x: number;
  y: number;
  kind: CursorKind;
}

export interface ClickEvent {
  t: number;
  x: number;
  y: number;
  button: "left" | "right";
}

export interface CursorTrack {
  samples: CursorSample[];
  clicks: ClickEvent[];
  /** Date.now() at the tracker's t=0 (used to align with the video's t=0). */
  startWallMs?: number;
  /** Captured source size in physical pixels at recording start. */
  sourceWidth: number;
  sourceHeight: number;
}

export interface CaptureSource {
  id: string;
  name: string;
  kind: "screen" | "window";
  thumbnail: string;
  appIcon?: string | null;
  displayId?: string;
}

export interface ZoomRegion {
  id: string;
  startMs: number;
  endMs: number;
  /** 1 = no zoom. */
  scale: number;
  /** "auto" follows the cursor; "fixed" uses focusX/focusY. */
  mode: "auto" | "fixed";
  focusX: number;
  focusY: number;
}

export type BackgroundKind = "gradient" | "solid" | "image";

export interface EditorSettings {
  background: { kind: BackgroundKind; preset: string; color: string; imagePath: string | null; blur: number };
  aspect: "auto" | "16:9" | "9:16" | "1:1" | "4:3";
  padding: number; // fraction of the shorter output side, 0..0.25
  radius: number; // px at 1080p
  shadow: number; // 0..1
  cursor: {
    visible: boolean;
    size: number; // multiplier
    smoothing: number; // 0..1
    clickEffect: boolean;
    hideWhenIdle: boolean;
  };
  camera: {
    visible: boolean;
    shape: "circle" | "rounded" | "square";
    size: number; // fraction of output height
    position: "bottom-right" | "bottom-left" | "top-right" | "top-left";
    mirror: boolean;
    border: number; // px at 1080p
    shadow: boolean;
    nudgeMs: number; // manual sync correction added on top of the measured offset
    useOriginal: boolean; // prefer phone HQ original when available
  };
  zoom: {
    defaultScale: number;
    speed: number; // 0.5 .. 2 (spring stiffness multiplier)
  };
  motionBlur: number; // 0..1
  trimStartMs: number;
  trimEndMs: number | null;
}

export interface ProjectFile {
  version: 1;
  id: string;
  name: string;
  createdAt: number;
  durationMs: number;
  screen: { file: string; width: number; height: number; fps: number; hasAudio: boolean };
  camera: null | {
    file: string; // live camera recording (always synced via the same output clock)
    source: "phone" | "webcam";
    /** camera.mp4 t=0 relative to screen t=0, in ms (measured while recording). */
    liveOffsetMs: number;
    original?: {
      file: string;
      width: number;
      height: number;
      /** Offset of the original's t=0 relative to screen t=0, in ms (estimated from clock sync). */
      offsetMs: number;
    } | null;
  };
  cursor: string | null; // cursor.json
  zooms: ZoomRegion[];
  settings: EditorSettings;
}

export interface ProjectSummary {
  id: string;
  name: string;
  dir: string;
  createdAt: number;
  durationMs: number;
  thumbnail: string | null;
}

// ---------- Phone ----------

export type PhoneLink = "none" | "usb" | "wifi";

export interface PhoneLens {
  cameraId: string;
  facing: string;
  label: string;
  sizes: { width: number; height: number }[];
  maxFps: number;
}

export interface PhoneState {
  connected: boolean;
  link: PhoneLink;
  device: string | null;
  battery: number | null;
  charging: boolean;
  temperatureC: number | null;
  thermal: string | null;
  storageFreeGb: number | null;
  previewWidth: number;
  previewHeight: number;
  rotation: number;
  rttMs: number | null;
  recording: boolean;
  lenses: PhoneLens[];
  activeCameraId: string | null;
  lastError: string | null;
  adb: { available: boolean; devices: { serial: string; state: string }[]; reverseOk: boolean };
  wifi: { host: string; port: number; token: string; qr: string };
}

export interface PhoneTransferState {
  projectId: string;
  status: "waiting" | "transferring" | "done" | "failed";
  bytes: number;
  total: number;
  error?: string;
}

export interface PhoneMediaFrame {
  codec: "h264" | "hevc";
  key: boolean;
  config: boolean;
  ptsUs: number;
  rotation: number;
  data: Uint8Array;
}

export interface RecordingStartInfo {
  projectId: string;
  dir: string;
}

export type PhoneCommand =
  | { type: "selectLens"; cameraId: string }
  | { type: "setRecordQuality"; width: number; height: number; fps: number }
  | { type: "startPreview" }
  | { type: "stopPreview" }
  | { type: "startRecording"; projectId: string }
  | { type: "stopRecording"; projectId: string; dir: string }
  | { type: "retryAdb" }
  | { type: "regenerateToken" };
