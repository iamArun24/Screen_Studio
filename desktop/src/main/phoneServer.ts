import crypto from "node:crypto";
import fs from "node:fs";
import net from "node:net";
import os from "node:os";
import path from "node:path";
import QRCode from "qrcode";
import type { PhoneLens, PhoneMediaFrame, PhoneState, PhoneTransferState } from "../shared/types";
import { AdbBridge } from "./adb";
import {
  type ControlMessage,
  crc32,
  encodeControl,
  FLAG_CODEC_CONFIG,
  FLAG_KEYFRAME,
  FRAME_TYPE_HEVC,
  type Packet,
  PacketParser,
} from "./protocol";

export const PHONE_PORT = 8765;
const HANDSHAKE_TIMEOUT_MS = 10_000;

function hrNs(): bigint {
  return process.hrtime.bigint();
}

function lanAddress(): string {
  const nets = os.networkInterfaces();
  const candidates: string[] = [];
  for (const [name, list] of Object.entries(nets)) {
    for (const n of list ?? []) {
      if (n.family !== "IPv4" || n.internal) continue;
      if (/vEthernet|VirtualBox|VMware|WSL|Hyper-V|Loopback/i.test(name)) continue;
      candidates.push(n.address);
    }
  }
  return candidates.find((a) => a.startsWith("192.168.")) ?? candidates.find((a) => a.startsWith("10.")) ?? candidates[0] ?? "127.0.0.1";
}

interface ReadyFile {
  size: number;
  width: number;
  height: number;
  sha256?: string;
}

interface Transfer {
  /** Desktop project this original belongs to; null for phone-initiated "Send to PC" imports. */
  projectId: string | null;
  dir: string;
  recordingSessionId: string;
  transferId: string;
  fd: number | null;
  tmpPath: string;
  finalPath: string;
  bytes: number;
  total: number;
  hash: crypto.Hash | null;
  /** Expected sha256 from FILE_READY (verified before the final rename). */
  expectedSha: string | null;
  startNsPc: bigint | null;
  screenStartNs: bigint;
  width: number;
  height: number;
  requested: boolean;
}

export interface PhoneServerEvents {
  onState(state: PhoneState): void;
  onFrame(frame: PhoneMediaFrame): void;
  onTransfer(t: PhoneTransferState): void;
  /** Called when the phone original for a project has been saved. */
  onOriginalSaved(projectDir: string, info: { file: string; width: number; height: number; offsetMs: number }): void;
}

/**
 * TCP server that the Studio Camera Android app connects to (USB via `adb reverse`, or Wi-Fi via
 * QR pairing). Handles control messages, clock sync (SYNC_PONG), live H.264 preview frames and
 * resumable transfer of the phone's high-quality original recording.
 *
 * A new TCP connection only becomes "the phone" after a valid first control message (Wi-Fi must
 * carry the pairing token). Probes and stray clients therefore never disturb an active phone, and
 * nothing token-bearing is ever sent to an unauthenticated peer.
 */
export class PhoneServer {
  private server: net.Server | null = null;
  private socket: net.Socket | null = null;
  private sessionId = `studio-${Date.now().toString(36)}`;
  private token = crypto.randomBytes(4).toString("hex");
  private heartbeat: NodeJS.Timeout | null = null;
  private lastRx = 0;
  private adb: AdbBridge;
  private state: PhoneState;
  private wantPreview = true;
  private transfer: Transfer | null = null;
  private queue: Transfer[] = [];
  private readyFiles = new Map<string, ReadyFile>();
  private recordingStarts = new Map<string, bigint>(); // recordingSessionId -> phone start in PC hrtime
  private screenStarts = new Map<string, bigint>();
  private clockOffsetNs: bigint | null = null; // pcNs = phoneNs + offset, once the phone has synced
  private pendingRecordQuality: { width: number; height: number; fps: number } | null = null;
  private pendingStops = new Set<string>();
  private lastTransferEmit = 0;

  constructor(
    private readonly events: PhoneServerEvents,
    resourcesPath: string | undefined,
    appRoot: string,
    private readonly importsDir: string,
  ) {
    this.state = {
      connected: false,
      link: "none",
      device: null,
      battery: null,
      charging: false,
      temperatureC: null,
      thermal: null,
      storageFreeGb: null,
      previewWidth: 0,
      previewHeight: 0,
      rotation: 0,
      rttMs: null,
      recording: false,
      lenses: [],
      activeCameraId: null,
      lastError: null,
      adb: { available: false, devices: [], reverseOk: false },
      wifi: { host: lanAddress(), port: PHONE_PORT, token: this.token, qr: "" },
    };
    this.adb = new AdbBridge(PHONE_PORT, resourcesPath, appRoot, (s) => {
      this.state.adb = s;
      this.emitState();
    });
  }

  async start() {
    await this.refreshQr();
    this.server = net.createServer((sock) => this.accept(sock));
    this.server.on("error", (err) => {
      this.state.lastError = `Phone server error: ${err.message}`;
      this.emitState();
    });
    this.server.listen(PHONE_PORT, "0.0.0.0");
    this.adb.start();
  }

  stop() {
    this.adb.stop();
    this.dropSocket("shutdown");
    this.server?.close();
  }

  getState(): PhoneState {
    return this.state;
  }

  setScreenStart(projectId: string) {
    this.screenStarts.set(projectId, hrNs());
  }

  async regenerateToken() {
    this.token = crypto.randomBytes(4).toString("hex");
    this.state.wifi.token = this.token;
    this.state.wifi.host = lanAddress();
    await this.refreshQr();
    this.emitState();
  }

  retryAdb() {
    void this.adb.forceRetry();
  }

  // ---------------- commands from the UI ----------------

  selectLens(cameraId: string) {
    this.send("SET_CAMERA_SETTINGS", { cameraId });
  }

  setRecordQuality(width: number, height: number, fps: number) {
    this.pendingRecordQuality = { width, height, fps };
    this.send("SET_CAMERA_SETTINGS", { width, height, fps });
  }

  startPreview() {
    this.wantPreview = true;
    this.send("CAMERA_PREVIEW_START", { width: 1280, height: 720, fps: 30, codec: "H264", bitrateBps: 4_000_000 });
  }

  stopPreview() {
    this.wantPreview = false;
    this.send("CAMERA_PREVIEW_STOP", null);
  }

  startRecording(projectId: string) {
    this.readyFiles.delete(projectId);
    this.recordingStarts.delete(projectId);
    this.send("START_RECORDING", { recordingSessionId: projectId, includeMicSyncTrack: false });
  }

  /** Stops the phone recording and pulls the HQ original into the project folder when ready. */
  stopRecording(projectId: string, dir: string) {
    if (this.socket) this.send("STOP_RECORDING", { recordingSessionId: projectId });
    else this.pendingStops.add(projectId); // delivered when the phone reconnects

    const t: Transfer = {
      projectId,
      dir,
      recordingSessionId: projectId,
      transferId: `tx-${crypto.randomBytes(4).toString("hex")}`,
      fd: null,
      tmpPath: path.join(dir, "camera-original.mp4.part"),
      finalPath: path.join(dir, "camera-original.mp4"),
      bytes: 0,
      total: 0,
      hash: null,
      expectedSha: null,
      startNsPc: this.recordingStarts.get(projectId) ?? null,
      screenStartNs: this.screenStarts.get(projectId) ?? hrNs(),
      width: 0,
      height: 0,
      requested: false,
    };
    this.events.onTransfer({ projectId, status: "waiting", bytes: 0, total: 0 });
    if (this.transfer) this.queue.push(t);
    else {
      this.transfer = t;
      this.maybeRequestTransfer();
    }
  }

  // ---------------- connection handling ----------------

  private accept(sock: net.Socket) {
    const remote = sock.remoteAddress ?? "";
    const isLocal = remote === "127.0.0.1" || remote === "::1" || remote === "::ffff:127.0.0.1";
    const parser = new PacketParser();
    let promoted = false;
    sock.setNoDelay(true);
    sock.setKeepAlive(true, 3000);
    const handshakeTimer = setTimeout(() => {
      if (!promoted) sock.destroy();
    }, HANDSHAKE_TIMEOUT_MS);

    sock.on("data", (chunk) => {
      let packets: Packet[];
      try {
        packets = parser.push(chunk);
      } catch {
        sock.destroy();
        return;
      }
      for (const pkt of packets) {
        if (!promoted) {
          const ok = pkt.channel === "control" && (isLocal || pkt.message.pairingToken === this.token);
          if (!ok) {
            if (!isLocal) {
              this.state.lastError = "A device tried to connect over Wi-Fi with the wrong pairing token. Scan the QR code again.";
              this.emitState();
            }
            sock.destroy();
            return;
          }
          promoted = true;
          clearTimeout(handshakeTimer);
          this.promote(sock, isLocal);
        }
        if (this.socket !== sock) return;
        this.lastRx = Date.now();
        try {
          this.handlePacket(pkt);
        } catch (err) {
          this.state.lastError = `Phone message error: ${(err as Error).message}`;
          this.emitState();
        }
      }
    });
    sock.on("error", () => undefined);
    sock.on("close", () => {
      clearTimeout(handshakeTimer);
      if (this.socket === sock) this.dropSocket("closed");
    });
  }

  /** Makes an authenticated socket the active phone connection. */
  private promote(sock: net.Socket, isLocal: boolean) {
    if (this.socket && this.socket !== sock) this.dropSocket("replaced");
    this.socket = sock;
    this.lastRx = Date.now();
    this.state.connected = true;
    this.state.link = isLocal ? "usb" : "wifi";
    this.state.lastError = null;
    this.emitState();

    if (this.heartbeat) clearInterval(this.heartbeat);
    this.heartbeat = setInterval(() => {
      if (this.socket !== sock) return;
      this.send("HEARTBEAT", { uptimeMs: Math.round(process.uptime() * 1000), sequence: Date.now() });
      if (Date.now() - this.lastRx > 15_000) this.dropSocket("timeout");
    }, 4000);

    this.send("GET_CAPABILITIES", null);
    const later = (ms: number, fn: () => void) => setTimeout(() => {
      if (this.socket === sock) fn();
    }, ms);
    if (this.pendingRecordQuality) {
      later(200, () => this.pendingRecordQuality && this.send("SET_CAMERA_SETTINGS", this.pendingRecordQuality));
    }
    later(350, () => this.wantPreview && this.startPreview());
    for (const id of this.pendingStops) this.send("STOP_RECORDING", { recordingSessionId: id });
    this.pendingStops.clear();
    // Resume an interrupted transfer from whatever is already on disk.
    if (this.transfer) {
      this.transfer.requested = false;
      this.maybeRequestTransfer();
    }
  }

  private dropSocket(reason: string) {
    if (this.heartbeat) clearInterval(this.heartbeat);
    this.heartbeat = null;
    const s = this.socket;
    this.socket = null;
    if (s) s.destroy();
    if (this.state.connected) {
      this.state.connected = false;
      this.state.link = "none";
      this.state.recording = false;
      this.emitState();
    }
    const t = this.transfer;
    if (t && t.fd !== null) {
      // Keep the partial file; it resumes from its size when the phone reconnects.
      this.closeFd(t);
      t.requested = false;
      if (t.projectId) this.events.onTransfer({ projectId: t.projectId, status: "waiting", bytes: t.bytes, total: t.total, error: "Phone disconnected, will resume" });
    }
    void reason;
  }

  private send(type: string, payload: unknown) {
    const s = this.socket;
    if (!s || s.destroyed) return;
    const msg: ControlMessage = {
      type,
      sessionId: this.sessionId,
      pairingToken: this.token,
      timestampNs: Number(hrNs()),
      ...(payload === null ? {} : { payload }),
    };
    s.write(encodeControl(msg));
  }

  private handlePacket(pkt: Packet) {
    switch (pkt.channel) {
      case "invalid":
        this.state.lastError = `Protocol error (${pkt.reason}); reconnecting`;
        this.dropSocket("invalid");
        return;
      case "media":
        this.events.onFrame({
          codec: pkt.frameType === FRAME_TYPE_HEVC ? "hevc" : "h264",
          key: (pkt.flags & FLAG_KEYFRAME) !== 0,
          config: (pkt.flags & FLAG_CODEC_CONFIG) !== 0,
          ptsUs: pkt.ptsUs,
          rotation: pkt.rotation,
          data: new Uint8Array(pkt.data.buffer, pkt.data.byteOffset, pkt.data.byteLength),
        });
        if (pkt.rotation !== this.state.rotation) {
          this.state.rotation = pkt.rotation;
          this.emitState();
        }
        return;
      case "file":
        this.handleFileChunk(pkt);
        return;
      case "control":
        this.handleControl(pkt.message);
    }
  }

  private handleControl(msg: ControlMessage) {
    const p = (msg.payload && typeof msg.payload === "object" ? msg.payload : {}) as Record<string, any>;
    switch (msg.type) {
      case "DEVICE_CONNECTED":
        this.state.device = `${p.manufacturer ?? ""} ${p.model ?? ""}`.trim() || "Android phone";
        this.emitState();
        break;
      case "CAPABILITIES":
        this.state.lenses = parseLenses(p);
        this.emitState();
        break;
      case "SYNC_PING": {
        const recv = hrNs();
        this.send("SYNC_PONG", {
          pingId: p.pingId,
          clientSendMonoNs: p.clientSendMonoNs,
          serverReceiveNs: Number(recv),
          serverSendNs: Number(hrNs()),
        });
        break;
      }
      case "DEVICE_STATUS":
        this.state.battery = num(p.batteryPercent);
        this.state.charging = !!p.isCharging;
        this.state.temperatureC = num(p.batteryTempC);
        this.state.thermal = typeof p.thermalStatus === "string" ? p.thermalStatus : null;
        this.state.storageFreeGb = typeof p.storageFreeBytes === "number" ? Math.round((p.storageFreeBytes / 1024 ** 3) * 10) / 10 : null;
        this.state.recording = !!p.isRecording;
        this.state.activeCameraId = typeof p.activeCameraId === "string" ? p.activeCameraId : null;
        this.state.rttMs = num(p.rttMs);
        if (typeof p.previewWidth === "number" && p.previewWidth > 0) this.state.previewWidth = p.previewWidth;
        if (typeof p.previewHeight === "number" && p.previewHeight > 0) this.state.previewHeight = p.previewHeight;
        // 0 means "not synced yet" on the phone; offset = server - phone, so pcNs = phoneNs + offset.
        if (typeof p.clockOffsetNs === "number" && p.clockOffsetNs !== 0) this.clockOffsetNs = BigInt(Math.round(p.clockOffsetNs));
        if (this.wantPreview && p.isPreviewStreaming === false && p.activeCameraId) {
          // Phone dropped the stream (e.g. after a lens change re-bind) - ask again.
          this.startPreview();
        }
        this.emitState();
        break;
      case "RECORDING_STARTED": {
        const id = String(p.recordingSessionId ?? "");
        const offset = typeof p.clockOffsetNs === "number" && p.clockOffsetNs !== 0 ? BigInt(Math.round(p.clockOffsetNs)) : this.clockOffsetNs;
        let startPc: bigint;
        if (offset !== null && typeof p.startMonotonicNs === "number") {
          startPc = BigInt(Math.round(p.startMonotonicNs)) + offset;
        } else {
          // Clocks not synced yet: best estimate is "about now" minus half the round trip.
          const rtt = this.state.rttMs ?? 10;
          startPc = hrNs() - BigInt(Math.round((rtt / 2) * 1e6));
        }
        this.recordingStarts.set(id, startPc);
        if (this.transfer?.recordingSessionId === id) this.transfer.startNsPc = startPc;
        for (const q of this.queue) if (q.recordingSessionId === id) q.startNsPc = startPc;
        this.state.recording = true;
        this.emitState();
        break;
      }
      case "FILE_READY": {
        const id = String(p.recordingSessionId ?? "");
        this.readyFiles.set(id, {
          size: Number(p.fileSizeBytes ?? 0),
          width: Number(p.actualWidth ?? 0),
          height: Number(p.actualHeight ?? 0),
          sha256: typeof p.sha256 === "string" ? p.sha256.toLowerCase() : undefined,
        });
        this.maybeRequestTransfer();
        break;
      }
      case "FILE_TRANSFER_COMPLETE":
        void this.finishTransfer(p);
        break;
      case "DEVICE_ERROR":
        if (p.code !== "SETTINGS_DEFERRED") {
          this.state.lastError = `${p.code}: ${p.message}`;
          this.emitState();
        }
        break;
      default:
        break;
    }
  }

  // ---------------- HQ original transfer ----------------

  private maybeRequestTransfer() {
    const t = this.transfer;
    if (!t || t.requested || !this.socket) return;
    const ready = this.readyFiles.get(t.recordingSessionId);
    if (!ready) return;
    t.requested = true;
    void this.requestTransfer(t, ready);
  }

  private async requestTransfer(t: Transfer, info: ReadyFile) {
    t.total = info.size;
    t.width = info.width;
    t.height = info.height;
    t.expectedSha = info.sha256 ?? null;
    let have = 0;
    try {
      have = fs.statSync(t.tmpPath).size;
    } catch {
      have = 0;
    }
    if (have > info.size) have = 0;
    t.hash = crypto.createHash("sha256");
    if (have > 0) {
      // Re-hash the existing prefix asynchronously so the UI never freezes on big files.
      try {
        await new Promise<void>((resolve, reject) => {
          const rs = fs.createReadStream(t.tmpPath, { start: 0, end: have - 1 });
          rs.on("data", (d) => t.hash!.update(d));
          rs.on("end", () => resolve());
          rs.on("error", reject);
        });
      } catch {
        have = 0;
        t.hash = crypto.createHash("sha256");
      }
    }
    if (this.transfer !== t || !this.socket) {
      t.requested = false;
      return;
    }
    try {
      t.fd = fs.openSync(t.tmpPath, have > 0 ? "r+" : "w");
    } catch (err) {
      this.failTransfer(`Cannot write camera file: ${(err as Error).message}`);
      return;
    }
    t.bytes = have;
    if (t.projectId) this.events.onTransfer({ projectId: t.projectId, status: "transferring", bytes: have, total: info.size });
    this.send("TRANSFER_FILE", {
      recordingSessionId: t.recordingSessionId,
      transferId: t.transferId,
      resumeOffsetBytes: have,
      chunkSizeBytes: 1024 * 1024,
    });
  }

  private handleFileChunk(pkt: Extract<Packet, { channel: "file" }>) {
    let t = this.transfer;
    if (!t || pkt.transferId !== t.transferId) {
      // Phone-initiated "Send to PC" from the Recordings screen: save it as an import.
      if (t || pkt.offset !== 0) return;
      t = this.startImport(pkt.transferId, pkt.total);
      if (!t) return;
    }
    if (t.fd === null) return;
    if (crc32(pkt.data) !== pkt.crc32) {
      this.failTransfer("Checksum mismatch in received chunk");
      return;
    }
    if (pkt.offset !== t.bytes) return; // duplicate or out-of-order chunk
    if (t.total > 0 && pkt.offset + pkt.data.length > t.total) {
      this.failTransfer("Phone sent more data than announced");
      return;
    }
    try {
      let written = 0;
      while (written < pkt.data.length) {
        const n = fs.writeSync(t.fd, pkt.data, written, pkt.data.length - written, pkt.offset + written);
        if (n <= 0) throw new Error("disk write made no progress");
        written += n;
      }
    } catch (err) {
      this.failTransfer(`Disk write failed: ${(err as Error).message}`);
      return;
    }
    t.hash?.update(pkt.data);
    t.bytes += pkt.data.length;
    t.total = pkt.total;
    const now = Date.now();
    if (t.projectId && (now - this.lastTransferEmit > 200 || t.bytes >= t.total)) {
      this.lastTransferEmit = now;
      this.events.onTransfer({ projectId: t.projectId, status: "transferring", bytes: t.bytes, total: t.total });
    }
  }

  private startImport(transferId: string, total: number): Transfer | null {
    try {
      fs.mkdirSync(this.importsDir, { recursive: true });
      const base = path.join(this.importsDir, `phone-${new Date().toISOString().replace(/[:.]/g, "-")}`);
      const t: Transfer = {
        projectId: null,
        dir: this.importsDir,
        recordingSessionId: "",
        transferId,
        fd: fs.openSync(`${base}.mp4.part`, "w"),
        tmpPath: `${base}.mp4.part`,
        finalPath: `${base}.mp4`,
        bytes: 0,
        total,
        hash: crypto.createHash("sha256"),
        expectedSha: null,
        startNsPc: null,
        screenStartNs: hrNs(),
        width: 0,
        height: 0,
        requested: true,
      };
      this.transfer = t;
      return t;
    } catch {
      return null;
    }
  }

  private async finishTransfer(p: Record<string, any>) {
    const t = this.transfer;
    if (!t || p.transferId !== t.transferId) return;
    if (!p.success) {
      this.failTransfer(String(p.error ?? "Phone reported transfer failure"));
      return;
    }
    this.closeFd(t);
    if (t.bytes !== t.total || t.total <= 0) {
      this.failTransfer(`Incomplete transfer (${t.bytes} of ${t.total} bytes)`);
      return;
    }
    const digest = t.hash?.digest("hex") ?? "";
    const expected = (typeof p.sha256 === "string" && p.sha256 ? p.sha256 : t.expectedSha ?? "").toLowerCase();
    if (expected && expected !== digest) {
      this.failTransfer("SHA-256 mismatch after transfer");
      return;
    }
    try {
      fs.renameSync(t.tmpPath, t.finalPath);
    } catch (err) {
      this.failTransfer(`Could not save camera file: ${(err as Error).message}`, true);
      return;
    }
    if (t.projectId) {
      const offsetMs = t.startNsPc !== null ? Number(t.startNsPc - t.screenStartNs) / 1e6 : 0;
      this.events.onOriginalSaved(t.dir, { file: path.basename(t.finalPath), width: t.width, height: t.height, offsetMs: Math.round(offsetMs) });
      this.events.onTransfer({ projectId: t.projectId, status: "done", bytes: t.total, total: t.total });
      this.readyFiles.delete(t.recordingSessionId);
    }
    this.nextTransfer();
  }

  private failTransfer(error: string, keepPartial = false) {
    const t = this.transfer;
    if (!t) return;
    this.closeFd(t);
    if (!keepPartial) {
      try {
        fs.unlinkSync(t.tmpPath);
      } catch {
        /* ignore */
      }
    }
    if (t.projectId) this.events.onTransfer({ projectId: t.projectId, status: "failed", bytes: t.bytes, total: t.total, error });
    this.nextTransfer();
  }

  private nextTransfer() {
    this.transfer = this.queue.shift() ?? null;
    this.maybeRequestTransfer();
  }

  private closeFd(t: Transfer) {
    if (t.fd === null) return;
    try {
      fs.closeSync(t.fd);
    } catch {
      /* ignore */
    }
    t.fd = null;
  }

  private async refreshQr() {
    const payload = JSON.stringify({ host: this.state.wifi.host, port: PHONE_PORT, token: this.token, sessionId: this.sessionId });
    this.state.wifi.qr = await QRCode.toDataURL(payload, { margin: 1, width: 240 });
  }

  private emitState() {
    this.events.onState({ ...this.state });
  }
}

function num(v: unknown): number | null {
  return typeof v === "number" && Number.isFinite(v) ? v : null;
}

function parseLenses(caps: Record<string, any>): PhoneLens[] {
  const cams: any[] = Array.isArray(caps.cameras) ? caps.cameras : [];
  return cams
    .filter((c) => c && c.canOpen !== false)
    .map((c) => {
      const sizes: { width: number; height: number }[] = (Array.isArray(c.supportedVideoSizes) ? c.supportedVideoSizes : [])
        .map((s: any) => ({ width: Number(s?.width), height: Number(s?.height) }))
        .filter((s: { width: number; height: number }) => s.width > 0 && s.height > 0);
      const fpsList: number[] = (Array.isArray(c.supportedFpsRanges) ? c.supportedFpsRanges : []).map((r: any) => Number(r?.max) || 0);
      const maxFps = Math.max(30, ...fpsList);
      const facing = String(c.facing ?? "BACK");
      const label = String(c.lensLabel ?? `${facing === "FRONT" ? "Front" : "Rear"} camera ${c.cameraId}`);
      return { cameraId: String(c.cameraId), facing, label, sizes, maxFps };
    });
}
