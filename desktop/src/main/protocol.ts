// Wire protocol shared with the Studio Camera Android app (see ../../README.md section 4).
// Every packet starts with a 1-byte channel discriminator, big-endian integers throughout.

export const CHANNEL_CONTROL = 0x01;
export const CHANNEL_MEDIA = 0x02;
export const CHANNEL_FILE = 0x03;

export const FRAME_TYPE_H264 = 0x01;
export const FRAME_TYPE_HEVC = 0x02;

export const FLAG_KEYFRAME = 0x01;
export const FLAG_CODEC_CONFIG = 0x02;
export const FLAG_END_OF_STREAM = 0x04;

const MAX_CONTROL = 8 * 1024 * 1024;
const MAX_MEDIA = 16 * 1024 * 1024;
const MAX_FILE_CHUNK = 2 * 1024 * 1024;

export interface ControlMessage {
  type: string;
  sessionId: string;
  pairingToken: string;
  timestampNs: number;
  payload?: unknown;
}

export type Packet =
  | { channel: "control"; message: ControlMessage }
  | { channel: "media"; frameType: number; flags: number; rotation: number; ptsUs: number; data: Buffer }
  | {
      channel: "file";
      transferId: string;
      offset: number;
      total: number;
      crc32: number;
      data: Buffer;
    }
  | { channel: "invalid"; reason: string };

export function encodeControl(message: ControlMessage): Buffer {
  const json = Buffer.from(JSON.stringify(message), "utf8");
  const out = Buffer.allocUnsafe(5 + json.length);
  out.writeUInt8(CHANNEL_CONTROL, 0);
  out.writeInt32BE(json.length, 1);
  json.copy(out, 5);
  return out;
}

export function encodeMedia(frameType: number, flags: number, rotationQuarterTurns: number, ptsUs: number, data: Buffer): Buffer {
  const out = Buffer.allocUnsafe(16 + data.length);
  out.writeUInt8(CHANNEL_MEDIA, 0);
  out.writeUInt8(frameType, 1);
  out.writeUInt8(flags & 0xff, 2);
  out.writeUInt8(rotationQuarterTurns & 0x03, 3);
  out.writeBigInt64BE(BigInt(Math.round(ptsUs)), 4);
  out.writeInt32BE(data.length, 12);
  data.copy(out, 16);
  return out;
}

export function encodeFileChunk(transferId: string, offset: number, total: number, crc: number, data: Buffer): Buffer {
  const id = Buffer.from(transferId, "utf8");
  const out = Buffer.allocUnsafe(1 + 4 + id.length + 8 + 8 + 4 + 4 + data.length);
  let p = 0;
  out.writeUInt8(CHANNEL_FILE, p); p += 1;
  out.writeInt32BE(id.length, p); p += 4;
  id.copy(out, p); p += id.length;
  out.writeBigInt64BE(BigInt(offset), p); p += 8;
  out.writeBigInt64BE(BigInt(total), p); p += 8;
  out.writeInt32BE(crc | 0, p); p += 4;
  out.writeInt32BE(data.length, p); p += 4;
  data.copy(out, p);
  return out;
}

/**
 * Incremental parser: feed it socket chunks, it yields complete packets. A corrupt length field
 * yields an "invalid" packet; the caller should drop the connection because framing is lost.
 */
export class PacketParser {
  private buf: Buffer = Buffer.alloc(0);

  push(chunk: Buffer): Packet[] {
    this.buf = this.buf.length === 0 ? chunk : Buffer.concat([this.buf, chunk]);
    const packets: Packet[] = [];
    for (;;) {
      const res = this.tryParse();
      if (!res) break;
      this.buf = this.buf.subarray(res.consumed);
      if (!res.packet) continue;
      packets.push(res.packet);
      if (res.packet.channel === "invalid") {
        this.buf = Buffer.alloc(0);
        break;
      }
    }
    return packets;
  }

  private tryParse(): { packet: Packet | null; consumed: number } | null {
    const b = this.buf;
    if (b.length < 1) return null;
    const channel = b.readUInt8(0);
    if (channel === CHANNEL_CONTROL) {
      if (b.length < 5) return null;
      const len = b.readInt32BE(1);
      if (len <= 0 || len > MAX_CONTROL) return { packet: { channel: "invalid", reason: `control length ${len}` }, consumed: b.length };
      if (b.length < 5 + len) return null;
      const text = b.subarray(5, 5 + len).toString("utf8");
      try {
        const message = JSON.parse(text) as ControlMessage;
        if (!message || typeof message !== "object" || typeof message.type !== "string") return { packet: null, consumed: 5 + len };
        return { packet: { channel: "control", message }, consumed: 5 + len };
      } catch {
        // Unknown/garbled JSON is skipped, framing is still intact.
        return { packet: null, consumed: 5 + len };
      }
    }
    if (channel === CHANNEL_MEDIA) {
      if (b.length < 16) return null;
      const frameType = b.readUInt8(1);
      const flags = b.readUInt8(2);
      const rotation = (b.readUInt8(3) & 0x03) * 90;
      const ptsUs = Number(b.readBigInt64BE(4));
      const size = b.readInt32BE(12);
      if (size < 0 || size > MAX_MEDIA) return { packet: { channel: "invalid", reason: `media size ${size}` }, consumed: b.length };
      if (b.length < 16 + size) return null;
      const data = Buffer.from(b.subarray(16, 16 + size));
      return { packet: { channel: "media", frameType, flags, rotation, ptsUs, data }, consumed: 16 + size };
    }
    if (channel === CHANNEL_FILE) {
      if (b.length < 5) return null;
      const idLen = b.readInt32BE(1);
      if (idLen <= 0 || idLen > 256) return { packet: { channel: "invalid", reason: `transferId length ${idLen}` }, consumed: b.length };
      const head = 5 + idLen + 8 + 8 + 4 + 4;
      if (b.length < head) return null;
      let p = 5;
      const transferId = b.subarray(p, p + idLen).toString("utf8"); p += idLen;
      const offset = Number(b.readBigInt64BE(p)); p += 8;
      const total = Number(b.readBigInt64BE(p)); p += 8;
      const crc32 = b.readInt32BE(p) >>> 0; p += 4;
      const size = b.readInt32BE(p); p += 4;
      if (size < 0 || size > MAX_FILE_CHUNK) return { packet: { channel: "invalid", reason: `file chunk ${size}` }, consumed: b.length };
      if (b.length < head + size) return null;
      const data = Buffer.from(b.subarray(head, head + size));
      return { packet: { channel: "file", transferId, offset, total, crc32, data }, consumed: head + size };
    }
    return { packet: { channel: "invalid", reason: `unknown channel ${channel}` }, consumed: b.length };
  }
}

const CRC_TABLE = (() => {
  const t = new Uint32Array(256);
  for (let n = 0; n < 256; n++) {
    let c = n;
    for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
    t[n] = c >>> 0;
  }
  return t;
})();

/** Standard CRC-32 (same as java.util.zip.CRC32). */
export function crc32(data: Uint8Array): number {
  let c = 0xffffffff;
  for (let i = 0; i < data.length; i++) c = CRC_TABLE[(c ^ data[i]) & 0xff] ^ (c >>> 8);
  return (c ^ 0xffffffff) >>> 0;
}
