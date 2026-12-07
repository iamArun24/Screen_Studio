import {
  getFirstEncodableAudioCodec,
  getFirstEncodableVideoCodec,
  MediaStreamAudioTrackSource,
  MediaStreamVideoTrackSource,
  Mp4OutputFormat,
  Output,
  QUALITY_HIGH,
  QUALITY_VERY_HIGH,
  StreamTarget,
} from "mediabunny";
import type { CursorTrack, ProjectFile } from "@shared/types";
import { studio } from "../api";
import { buildAutoZooms, defaultSettings } from "../editor/model";
import { getPhoneVideo } from "../phone/PhoneVideo";

export type CameraChoice = { kind: "none" } | { kind: "phone" } | { kind: "webcam"; deviceId: string };

export interface RecordingOptions {
  countdownSeconds?: 0 | 3 | 5;
  sourceId: string;
  sourceName: string;
  fps: 30 | 60;
  hideSystemCursor: boolean;
  systemAudio: boolean;
  micDeviceId: string | null; // null = no mic
  camera: CameraChoice;
  phoneHq: boolean;
}

interface TrackedOutput {
  output: Output;
  handle: number;
  /** Date.now() corresponding to this output's t=0 (estimated from the first encoded sample). */
  baseWallMs: number | null;
}

/** Writes a mediabunny StreamTarget into a file in the project folder via the main process. */
function fileTarget(handle: number) {
  const writable = new WritableStream<{ type: "write"; data: Uint8Array; position: number }>({
    async write(chunk) {
      await studio.write(handle, chunk.position, chunk.data);
    },
  });
  return new StreamTarget(writable, { chunked: true, chunkSize: 4 * 1024 * 1024 });
}

export class RecordingSession {
  private streams: MediaStream[] = [];
  private audioCtx: AudioContext | null = null;
  private screenOut: TrackedOutput | null = null;
  private cameraOut: TrackedOutput | null = null;
  private screenSize = { width: 1920, height: 1080 };
  private screenVideo: HTMLVideoElement | null = null;
  private startedAt = 0;
  private pausedAccum = 0;
  private pausedAt: number | null = null;
  private videoSources: MediaStreamVideoTrackSource[] = [];
  private audioSources: MediaStreamAudioTrackSource[] = [];
  /** Set when an encoder/capture source fails mid-recording; the app stops and reports it. */
  onFatalError: ((message: string) => void) | null = null;
  projectId = "";
  dir = "";

  constructor(private readonly opts: RecordingOptions) {}

  get elapsedMs() {
    if (!this.startedAt) return 0;
    const now = this.pausedAt ?? performance.now();
    return now - this.startedAt - this.pausedAccum;
  }

  get paused() {
    return this.pausedAt !== null;
  }

  /** Acquires all devices up front so permission prompts / failures happen before the countdown. */
  async prepare() {
    const o = this.opts;
    await studio.selectSource(o.sourceId);
    const display = await navigator.mediaDevices.getDisplayMedia({
      video: {
        // Hide the real cursor; the editor renders a smooth, scalable one from tracked data.
        cursor: o.hideSystemCursor ? "never" : "always",
        frameRate: { ideal: o.fps, max: o.fps },
      } as MediaTrackConstraints,
      audio: o.systemAudio,
    });
    this.streams.push(display);
    const vt = display.getVideoTracks()[0];
    const s = vt.getSettings();
    this.screenSize = { width: s.width ?? 1920, height: s.height ?? 1080 };

    // Keep a <video> of the capture around for the thumbnail.
    this.screenVideo = document.createElement("video");
    this.screenVideo.muted = true;
    this.screenVideo.srcObject = new MediaStream([vt]);
    void this.screenVideo.play().catch(() => undefined);

    let mic: MediaStream | null = null;
    if (o.micDeviceId !== null) {
      mic = await navigator.mediaDevices.getUserMedia({
        audio: {
          deviceId: o.micDeviceId ? { exact: o.micDeviceId } : undefined,
          echoCancellation: true,
          noiseSuppression: true,
          autoGainControl: true,
        },
      });
      this.streams.push(mic);
    }

    if (o.camera.kind === "webcam") {
      const cam = await navigator.mediaDevices.getUserMedia({
        video: { deviceId: { exact: o.camera.deviceId }, width: { ideal: 1920 }, height: { ideal: 1080 }, frameRate: { ideal: 30 } },
      });
      this.streams.push(cam);
    }
    return { mic };
  }

  async start(prepared: { mic: MediaStream | null }) {
    const o = this.opts;
    const { projectId, dir } = await studio.createProject();
    this.projectId = projectId;
    this.dir = dir;

    // ----- audio: mix system loopback + microphone into one track -----
    const display = this.streams[0];
    const audioInputs: MediaStreamTrack[] = [...display.getAudioTracks(), ...(prepared.mic?.getAudioTracks() ?? [])];
    let mixedAudio: MediaStreamTrack | null = null;
    if (audioInputs.length > 0) {
      this.audioCtx = new AudioContext({ sampleRate: 48000 });
      const dest = this.audioCtx.createMediaStreamDestination();
      for (const t of audioInputs) {
        const src = this.audioCtx.createMediaStreamSource(new MediaStream([t]));
        src.connect(dest);
      }
      mixedAudio = dest.stream.getAudioTracks()[0];
    }

    // ----- screen output -----
    const { width, height } = this.screenSize;
    const videoCodec = (await getFirstEncodableVideoCodec(["avc", "vp9", "av1"], { width, height })) ?? "avc";
    const audioCodec = mixedAudio ? ((await getFirstEncodableAudioCodec(["aac", "opus"])) ?? "opus") : null;

    this.screenOut = await this.createOutput("screen.mp4");
    const screenTrack = display.getVideoTracks()[0];
    const screenSrc = new MediaStreamVideoTrackSource(
      screenTrack as MediaStreamVideoTrack,
      {
        codec: videoCodec,
        quality: QUALITY_VERY_HIGH,
        keyFrameInterval: 1,
        sizeChangeBehavior: "contain",
        latencyMode: "quality",
        onEncodedSample: this.baseTracker(this.screenOut),
      },
      { frameRate: o.fps },
    );
    this.videoSources.push(screenSrc);
    this.screenOut.output.addVideoTrack(screenSrc, { frameRate: o.fps });
    if (mixedAudio && audioCodec) {
      const a = new MediaStreamAudioTrackSource(mixedAudio as MediaStreamAudioTrack, { codec: audioCodec, quality: QUALITY_HIGH });
      this.audioSources.push(a);
      this.screenOut.output.addAudioTrack(a);
    }

    // ----- camera output -----
    let cameraTrack: MediaStreamTrack | null = null;
    if (o.camera.kind === "webcam") cameraTrack = this.streams[this.streams.length - 1].getVideoTracks()[0];
    if (o.camera.kind === "phone") cameraTrack = getPhoneVideo().captureStream(30).getVideoTracks()[0];
    if (cameraTrack) {
      this.cameraOut = await this.createOutput("camera.mp4");
      const camSrc = new MediaStreamVideoTrackSource(
        cameraTrack as MediaStreamVideoTrack,
        {
          codec: "avc",
          quality: QUALITY_HIGH,
          keyFrameInterval: 1,
          sizeChangeBehavior: "contain",
          onEncodedSample: this.baseTracker(this.cameraOut),
        },
        { frameRate: 30 },
      );
      this.videoSources.push(camSrc);
      this.cameraOut.output.addVideoTrack(camSrc, { frameRate: 30 });
    }

    if (o.camera.kind === "phone" && o.phoneHq) {
      await studio.phoneCommand({ type: "startRecording", projectId });
    }

    for (const src of [...this.videoSources, ...this.audioSources]) {
      src.errorPromise.catch((err: Error) => this.onFatalError?.(err?.message ?? String(err)));
    }
    await Promise.all([this.screenOut.output.start(), this.cameraOut?.output.start()]);
    this.startedAt = performance.now();
    await studio.recordingStarted(projectId, o.sourceId, o.hideSystemCursor);
  }

  private baseTracker(out: TrackedOutput) {
    return (sample: { timestamp: number }) => {
      if (out.baseWallMs === null) out.baseWallMs = Date.now() - sample.timestamp * 1000;
    };
  }

  private async createOutput(file: string): Promise<TrackedOutput> {
    const handle = await studio.openWriter(this.dir, file);
    const output = new Output({ format: new Mp4OutputFormat({ fastStart: false }), target: fileTarget(handle) });
    return { output, handle, baseWallMs: null };
  }

  pause() {
    if (this.pausedAt !== null) return;
    this.pausedAt = performance.now();
    this.videoSources.forEach((s) => s.pause());
    this.audioSources.forEach((s) => s.pause());
    studio.hudCommand("pause");
  }

  resume() {
    if (this.pausedAt === null) return;
    this.pausedAccum += performance.now() - this.pausedAt;
    this.pausedAt = null;
    this.videoSources.forEach((s) => s.resume());
    this.audioSources.forEach((s) => s.resume());
    studio.hudCommand("resume");
  }

  /** Stops everything, writes project.json and returns the project folder. */
  async stop(): Promise<string> {
    const o = this.opts;
    const durationMs = this.elapsedMs;
    const cursor = await studio.recordingStopped();
    const thumb = await this.grabThumbnail();

    await Promise.all([this.finalize(this.screenOut), this.finalize(this.cameraOut)]);
    this.releaseDevices();

    if (o.camera.kind === "phone" && o.phoneHq) {
      await studio.phoneCommand({ type: "stopRecording", projectId: this.projectId, dir: this.dir });
    }

    // Align cursor + camera to the screen's t=0.
    const screenBase = this.screenOut?.baseWallMs ?? Date.now() - durationMs;
    if (cursor) {
      const shift = (cursor.startWallMs ?? screenBase) - screenBase;
      for (const s of cursor.samples) s.t = Math.round((s.t + shift) * 10) / 10;
      for (const c of cursor.clicks) c.t = Math.round((c.t + shift) * 10) / 10;
      await this.writeJson("cursor.json", cursor);
    }
    if (thumb) await this.writeBlob("thumbnail.jpg", thumb);

    const settings = defaultSettings();
    const liveOffsetMs = this.cameraOut?.baseWallMs != null ? Math.round(this.cameraOut.baseWallMs - screenBase) : 0;
    if (o.camera.kind === "phone") settings.camera.mirror = false;
    if (o.camera.kind === "webcam") settings.camera.mirror = true;

    const project: ProjectFile = {
      version: 1,
      id: this.projectId,
      name: `${o.sourceName || "Recording"}`.slice(0, 60),
      createdAt: Date.now(),
      durationMs: Math.round(durationMs),
      screen: { file: "screen.mp4", width: this.screenSize.width, height: this.screenSize.height, fps: o.fps, hasAudio: this.audioSources.length > 0 },
      camera: this.cameraOut ? { file: "camera.mp4", source: o.camera.kind === "phone" ? "phone" : "webcam", liveOffsetMs, original: null } : null,
      cursor: cursor ? "cursor.json" : null,
      zooms: cursor ? buildAutoZooms(cursor as CursorTrack, durationMs, settings.zoom.defaultScale) : [],
      settings,
    };
    await studio.saveProject(this.dir, project);
    return this.dir;
  }

  /** Abort without keeping anything usable (files are left for manual recovery). */
  async cancel() {
    await studio.recordingStopped();
    try {
      await this.screenOut?.output.cancel();
      await this.cameraOut?.output.cancel();
    } catch {
      /* ignore */
    }
    if (this.screenOut) await studio.closeWriter(this.screenOut.handle);
    if (this.cameraOut) await studio.closeWriter(this.cameraOut.handle);
    this.releaseDevices();
    if (this.dir) await studio.deleteProject(this.dir).catch(() => undefined);
  }

  releaseDevices() {
    for (const s of this.streams) s.getTracks().forEach((t) => t.stop());
    this.streams = [];
    void this.audioCtx?.close().catch(() => undefined);
    this.audioCtx = null;
    if (this.screenVideo) this.screenVideo.srcObject = null;
  }

  private async finalize(out: TrackedOutput | null) {
    if (!out) return;
    try {
      await out.output.finalize();
    } finally {
      await studio.closeWriter(out.handle);
    }
  }

  private async grabThumbnail(): Promise<Blob | null> {
    const v = this.screenVideo;
    if (!v || !v.videoWidth) return null;
    const c = document.createElement("canvas");
    c.width = 480;
    c.height = Math.round((480 * v.videoHeight) / v.videoWidth);
    c.getContext("2d")!.drawImage(v, 0, 0, c.width, c.height);
    return new Promise((r) => c.toBlob((b) => r(b), "image/jpeg", 0.8));
  }

  private async writeBlob(file: string, blob: Blob) {
    const h = await studio.openWriter(this.dir, file);
    await studio.write(h, 0, new Uint8Array(await blob.arrayBuffer()));
    await studio.closeWriter(h);
  }

  private async writeJson(file: string, value: unknown) {
    await this.writeBlob(file, new Blob([JSON.stringify(value)], { type: "application/json" }));
  }
}
