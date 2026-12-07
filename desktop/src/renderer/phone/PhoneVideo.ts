import type { PhoneMediaFrame } from "@shared/types";
import { studio } from "../api";

/** Builds an RFC 6381 codec string ("avc1.PPCCLL") from an Annex-B SPS. */
export function avcCodecFromAnnexB(data: Uint8Array): string | null {
  for (let i = 0; i + 4 < data.length; i++) {
    const three = data[i] === 0 && data[i + 1] === 0 && data[i + 2] === 1;
    if (!three) continue;
    const nal = data[i + 3];
    if ((nal & 0x1f) === 7 && i + 6 < data.length) {
      const hex = (b: number) => b.toString(16).padStart(2, "0").toUpperCase();
      return `avc1.${hex(data[i + 4])}${hex(data[i + 5])}${hex(data[i + 6])}`;
    }
  }
  return null;
}

function concat(a: Uint8Array, b: Uint8Array) {
  const out = new Uint8Array(a.length + b.length);
  out.set(a, 0);
  out.set(b, a.length);
  return out;
}

type Listener = () => void;

/**
 * Decodes the phone's live H.264 stream with WebCodecs and paints it, upright, into a canvas.
 * The canvas doubles as a MediaStream source (captureStream) so the camera can be recorded with
 * exactly the same pipeline as a regular webcam.
 */
export class PhoneVideo {
  readonly canvas: HTMLCanvasElement;
  private ctx: CanvasRenderingContext2D;
  private decoder: VideoDecoder | null = null;
  private codec: string | null = null;
  private config: Uint8Array | null = null;
  private waitingForKey = true;
  private unsubscribe: (() => void) | null = null;
  private listeners = new Set<Listener>();
  private stream: MediaStream | null = null;
  lastFrameAt = 0;
  width = 0;
  height = 0;
  error: string | null = null;

  constructor() {
    this.canvas = document.createElement("canvas");
    this.canvas.width = 1280;
    this.canvas.height = 720;
    this.ctx = this.canvas.getContext("2d", { alpha: false, desynchronized: true })!;
    this.ctx.fillStyle = "#000";
    this.ctx.fillRect(0, 0, this.canvas.width, this.canvas.height);
  }

  start() {
    if (this.unsubscribe) return;
    this.unsubscribe = studio.onPhoneFrame((f) => this.onFrame(f));
  }

  stop() {
    this.unsubscribe?.();
    this.unsubscribe = null;
    this.resetDecoder();
  }

  onUpdate(l: Listener) {
    this.listeners.add(l);
    return () => this.listeners.delete(l);
  }

  get live() {
    return performance.now() - this.lastFrameAt < 1500;
  }

  captureStream(fps = 30): MediaStream {
    if (!this.stream) this.stream = this.canvas.captureStream(fps);
    return this.stream;
  }

  private resetDecoder() {
    try {
      this.decoder?.close();
    } catch {
      /* already closed */
    }
    this.decoder = null;
    this.codec = null;
    this.waitingForKey = true;
  }

  private ensureDecoder(codec: string) {
    if (this.decoder && this.codec === codec && this.decoder.state === "configured") return;
    this.resetDecoder();
    this.codec = codec;
    this.decoder = new VideoDecoder({
      output: (frame) => this.paint(frame),
      error: (e) => {
        this.error = `Decoder error: ${e.message}`;
        this.resetDecoder();
      },
    });
    // No `description` => the decoder expects Annex-B with in-band SPS/PPS, which is what the phone sends.
    this.decoder.configure({ codec, optimizeForLatency: true, hardwareAcceleration: "no-preference" });
  }

  private onFrame(f: PhoneMediaFrame) {
    if (f.codec !== "h264") {
      this.error = "Phone is streaming HEVC; live preview needs H.264.";
      return;
    }
    if (f.config) {
      this.config = new Uint8Array(f.data);
      const codec = avcCodecFromAnnexB(this.config);
      if (codec) this.ensureDecoder(codec);
      return;
    }
    if (!this.decoder || !this.config) return;
    if (this.waitingForKey && !f.key) return;
    if (this.decoder.decodeQueueSize > 8 && !f.key) return; // fall behind -> skip deltas until next key
    const data = f.key ? concat(this.config, f.data) : f.data;
    try {
      this.decoder.decode(new EncodedVideoChunk({ type: f.key ? "key" : "delta", timestamp: f.ptsUs, data }));
      if (f.key) this.waitingForKey = false;
      this.rotation = f.rotation;
    } catch (e) {
      this.error = `Decode failed: ${(e as Error).message}`;
      this.resetDecoder();
    }
  }

  private rotation = 0;

  private paint(frame: VideoFrame) {
    try {
      const rot = ((this.rotation % 360) + 360) % 360;
      const fw = frame.displayWidth;
      const fh = frame.displayHeight;
      const w = rot === 90 || rot === 270 ? fh : fw;
      const h = rot === 90 || rot === 270 ? fw : fh;
      if (this.canvas.width !== w || this.canvas.height !== h) {
        this.canvas.width = w;
        this.canvas.height = h;
      }
      const ctx = this.ctx;
      ctx.save();
      ctx.translate(w / 2, h / 2);
      ctx.rotate((rot * Math.PI) / 180);
      ctx.drawImage(frame, -fw / 2, -fh / 2, fw, fh);
      ctx.restore();
      this.width = w;
      this.height = h;
      this.lastFrameAt = performance.now();
      this.error = null;
    } finally {
      frame.close();
    }
    for (const l of this.listeners) l();
  }
}

let shared: PhoneVideo | null = null;

/** Single app-wide decoder so preview, recording and UI all share one stream. */
export function getPhoneVideo(): PhoneVideo {
  if (!shared) {
    shared = new PhoneVideo();
    shared.start();
  }
  return shared;
}
