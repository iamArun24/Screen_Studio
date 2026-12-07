import {
  ALL_FORMATS,
  AudioSampleSink,
  AudioSampleSource,
  CanvasSink,
  CanvasSource,
  getFirstEncodableAudioCodec,
  getFirstEncodableVideoCodec,
  Input,
  Mp4OutputFormat,
  Output,
  Quality,
  QUALITY_HIGH,
  QUALITY_MEDIUM,
  QUALITY_VERY_HIGH,
  StreamTarget,
  UrlSource,
  type WrappedCanvas,
} from "mediabunny";
import type { ProjectFile } from "@shared/types";
import { studio } from "../api";
import { renderFrame } from "./compositor";
import { cameraOffsetMs, effectiveTrim, outputSize } from "./model";
import type { CameraState, CursorState, MotionModel } from "./motion";

export interface ExportOptions {
  path: string;
  resolution: 720 | 1080 | 1440 | 2160;
  fps: 30 | 60;
  quality: "medium" | "high" | "max";
}

export interface ExportProgress {
  frame: number;
  frames: number;
  fps: number;
  etaSec: number;
}

/** Pulls canvases for ascending timestamps from an async iterator without blocking the caller. */
class FrameFeed {
  private iter: AsyncGenerator<WrappedCanvas | null, void, unknown>;
  constructor(sink: CanvasSink, timestamps: Iterable<number>) {
    this.iter = sink.canvasesAtTimestamps(timestamps);
  }
  async next(): Promise<WrappedCanvas | null> {
    const r = await this.iter.next();
    return r.done ? null : r.value;
  }
  async close() {
    await this.iter.return?.();
  }
}

export async function exportVideo(
  project: ProjectFile,
  dir: string,
  motion: MotionModel,
  backgroundImage: CanvasImageSource | null,
  opts: ExportOptions,
  onProgress: (p: ExportProgress) => void,
  signal: { cancelled: boolean },
): Promise<void> {
  const { start, end } = effectiveTrim(project);
  const { width, height } = outputSize(project, opts.resolution);
  const frames = Math.max(1, Math.floor(((end - start) / 1000) * opts.fps));
  const dt = 1 / opts.fps;
  const quality: Quality = opts.quality === "max" ? QUALITY_VERY_HIGH : opts.quality === "high" ? QUALITY_HIGH : QUALITY_MEDIUM;

  // ---- inputs ----
  const screenInput = new Input({ formats: ALL_FORMATS, source: new UrlSource(studio.mediaUrl(dir, project.screen.file)) });
  const screenTrack = await screenInput.getPrimaryVideoTrack();
  if (!screenTrack) throw new Error("screen.mp4 has no video track");
  const screenSink = new CanvasSink(screenTrack, { poolSize: 3 });
  const screenW = screenTrack.displayWidth;
  const screenH = screenTrack.displayHeight;

  const useOriginal = !!(project.settings.camera.useOriginal && project.camera?.original);
  const camFile = project.camera ? (useOriginal ? project.camera.original!.file : project.camera.file) : null;
  const camOffset = cameraOffsetMs(project, useOriginal);
  let camSink: CanvasSink | null = null;
  let camInput: Input | null = null;
  let camW = 0;
  let camH = 0;
  if (camFile && project.settings.camera.visible) {
    camInput = new Input({ formats: ALL_FORMATS, source: new UrlSource(studio.mediaUrl(dir, camFile)) });
    const t = await camInput.getPrimaryVideoTrack();
    if (t) {
      camW = t.displayWidth;
      camH = t.displayHeight;
      // Downscale big phone originals: the bubble is never larger than ~60% of the frame.
      const maxSide = Math.round(Math.min(width, height) * 0.7);
      const scale = Math.min(1, maxSide / Math.max(camW, camH));
      camSink = new CanvasSink(t, { poolSize: 3, width: Math.round(camW * scale), height: Math.round(camH * scale), fit: "fill" });
    }
  }

  // ---- output ----
  const handle = await studio.openPathWriter(opts.path);
  const writable = new WritableStream<{ type: "write"; data: Uint8Array; position: number }>({
    async write(chunk) {
      await studio.write(handle, chunk.position, chunk.data);
    },
  });
  const output = new Output({ format: new Mp4OutputFormat({ fastStart: false }), target: new StreamTarget(writable, { chunked: true, chunkSize: 8 * 1024 * 1024 }) });

  const canvas = new OffscreenCanvas(width, height);
  const ctx = canvas.getContext("2d", { alpha: false })!;
  ctx.imageSmoothingQuality = "high";
  const videoCodec = (await getFirstEncodableVideoCodec(["avc", "hevc", "vp9"], { width, height })) ?? "avc";
  const videoSource = new CanvasSource(canvas, { codec: videoCodec, quality, keyFrameInterval: 2 });
  output.addVideoTrack(videoSource, { frameRate: opts.fps });

  const audioTrack = await screenInput.getPrimaryAudioTrack();
  let audioSource: AudioSampleSource | null = null;
  if (audioTrack) {
    const codec = (await getFirstEncodableAudioCodec(["aac", "opus"])) ?? "opus";
    audioSource = new AudioSampleSource({ codec, quality: QUALITY_HIGH });
    output.addAudioTrack(audioSource);
  }

  await output.start();

  const screenTimes = function* () {
    for (let i = 0; i < frames; i++) yield (start / 1000) + i * dt;
  };
  const camTimes = function* () {
    for (let i = 0; i < frames; i++) yield Math.max(0, (start - camOffset) / 1000 + i * dt);
  };
  const screenFeed = new FrameFeed(screenSink, screenTimes());
  const camFeed = camSink ? new FrameFeed(camSink, camTimes()) : null;

  const videoJob = (async () => {
    const t0 = performance.now();
    let prevCam: CameraState | null = null;
    let prevCursor: CursorState | null = null;
    for (let i = 0; i < frames; i++) {
      if (signal.cancelled) throw new Error("Export cancelled");
      const tMs = start + i * dt * 1000;
      const [screenFrame, camFrame] = await Promise.all([screenFeed.next(), camFeed ? camFeed.next() : Promise.resolve(null)]);
      const cam = motion.camera(tMs);
      const cursor = motion.cursor(tMs);
      const camVisible = !!camFrame;
      renderFrame(ctx, {
        settings: project.settings,
        width,
        height,
        screen: screenFrame?.canvas ?? null,
        screenW,
        screenH,
        camera: camVisible ? camFrame!.canvas : null,
        cameraW: camW,
        cameraH: camH,
        cam,
        cursor,
        clicks: motion.activeClicks(tMs),
        backgroundImage,
        prevCam,
        prevCursor,
      });
      prevCam = cam;
      prevCursor = cursor;
      await videoSource.add(i * dt, dt);
      if (i % 5 === 0 || i === frames - 1) {
        const elapsed = (performance.now() - t0) / 1000;
        const rate = (i + 1) / Math.max(0.001, elapsed);
        onProgress({ frame: i + 1, frames, fps: rate, etaSec: (frames - i - 1) / Math.max(0.1, rate) });
      }
    }
    videoSource.close();
  })().catch((err) => {
    signal.cancelled = true; // stop the audio job too, it may be waiting on muxer backpressure
    throw err;
  });

  const audioJob = (async () => {
    if (!audioTrack || !audioSource) return;
    const sink = new AudioSampleSink(audioTrack);
    for await (const sample of sink.samples(start / 1000, end / 1000)) {
      if (signal.cancelled) {
        sample.close();
        break;
      }
      const ts = sample.timestamp - start / 1000;
      if (ts < 0) {
        sample.close();
        continue;
      }
      sample.setTimestamp(ts);
      if (signal.cancelled) {
        sample.close();
        break;
      }
      await audioSource.add(sample);
      sample.close();
    }
    audioSource.close();
  })();

  try {
    // allSettled: never tear down the output while the other job is still writing into it.
    const results = await Promise.allSettled([videoJob, audioJob]);
    const failed = results.find((r): r is PromiseRejectedResult => r.status === "rejected");
    if (failed) throw failed.reason;
    await output.finalize();
  } catch (err) {
    await output.cancel().catch(() => undefined);
    throw err;
  } finally {
    await screenFeed.close().catch(() => undefined);
    await camFeed?.close().catch(() => undefined);
    await studio.closeWriter(handle);
    screenInput.dispose();
    camInput?.dispose();
  }
}
