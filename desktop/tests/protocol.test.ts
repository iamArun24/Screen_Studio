import { strict as assert } from "node:assert";
import { test } from "node:test";
import {
  crc32, encodeControl, encodeFileChunk, encodeMedia, PacketParser,
} from "../src/main/protocol.ts";

const message = {
  type: "DEVICE_CONNECTED", sessionId: "studio-01", pairingToken: "pair-01",
  timestampNs: 4829103847123, payload: { deviceName: "Caméra" },
};
const control = encodeControl(message);
const frame = Buffer.from("0000000165ff", "hex");
const media = encodeMedia(1, 3, 3, 0x100000002, frame);
const data = Buffer.from("123456789");
const file = encodeFileChunk("é", 0x100000001, 0x10000000a, 0xcbf43926, data);
const expected = [
  { channel: "control", message },
  { channel: "media", frameType: 1, flags: 3, rotation: 270, ptsUs: 0x100000002, data: frame },
  { channel: "file", transferId: "é", offset: 0x100000001, total: 0x10000000a,
    crc32: 0xcbf43926, data },
];
const stream = Buffer.concat([control, media, file]);

test("control round trip uses a big-endian UTF-8 byte length", () => {
  assert.equal(control[0], 1);
  assert.equal(control.readInt32BE(1), Buffer.byteLength(JSON.stringify(message)));
  assert.deepEqual(new PacketParser().push(control), [expected[0]]);
});

test("media round trip encodes three quarter turns and decodes 270 degrees", () => {
  assert.deepEqual(media, Buffer.concat([
    Buffer.from("02010303 0000000100000002 00000006".replaceAll(" ", ""), "hex"), frame,
  ]));
  assert.deepEqual(new PacketParser().push(media), [expected[1]]);
});

test("file round trip preserves a UTF-8 ID, 64-bit positions and an unsigned CRC", () => {
  const header = "03 00000002 c3a9 0000000100000001 000000010000000a cbf43926 00000009";
  assert.deepEqual(file, Buffer.concat([Buffer.from(header.replaceAll(" ", ""), "hex"), data]));
  assert.deepEqual(new PacketParser().push(file), [expected[2]]);
});

test("one chunk yields several packets in wire order", () => {
  assert.deepEqual(new PacketParser().push(stream), expected);
});

test("one byte at a time yields each packet exactly when its last byte arrives", () => {
  const parser = new PacketParser();
  for (const [index, packet] of [control, media, file].entries()) {
    for (let i = 0; i < packet.length; i++) {
      assert.deepEqual(parser.push(packet.subarray(i, i + 1)),
        i === packet.length - 1 ? [expected[index]] : []);
    }
  }
});

test("mixed packets survive reproducible random splits", () => {
  for (let seed = 1; seed <= 16; seed++) {
    let state = seed;
    const parser = new PacketParser();
    const packets = [];
    for (let start = 0; start < stream.length;) {
      state = (Math.imul(state, 1664525) + 1013904223) >>> 0;
      const end = start + 1 + (state % 37);
      packets.push(...parser.push(stream.subarray(start, end)));
      start = end;
    }
    assert.deepEqual(packets, expected, `split seed ${seed}`);
  }
});

test("malformed JSON is skipped and the next frame is delivered", () => {
  const malformed = Buffer.from([1, 0, 0, 0, 1, 0x7b]); // Lone opening brace
  const packets = new PacketParser().push(Buffer.concat([control, malformed, media]));
  assert.deepEqual(packets.map(packet => packet.channel), ["control", "media"]);
  assert.deepEqual(packets, expected.slice(0, 2));
});

for (const [field, header, offset, lengths] of [
  ["control length", control.subarray(0, 5), 1, [-1, 0, 8 * 1024 ** 2 + 1]],
  ["media size", media.subarray(0, 16), 12, [-1, 16 * 1024 ** 2 + 1]],
  ["transfer ID length", file.subarray(0, 5), 1, [-1, 0, 257]],
  ["file chunk size", file.subarray(0, 31), 27, [-1, 2 * 1024 ** 2 + 1]],
] as const) {
  test(`invalid ${field} yields an invalid packet from the header alone`, () => {
    for (const length of lengths) {
      const invalid = Buffer.from(header);
      invalid.writeInt32BE(length, offset);
      const packets = new PacketParser().push(invalid);
      assert.deepEqual(packets.map(packet => packet.channel), ["invalid"], String(length));
    }
  });
}

test("an unknown channel yields an invalid packet", () => {
  const packets = new PacketParser().push(Buffer.from([0xff]));
  assert.deepEqual(packets.map(packet => packet.channel), ["invalid"]);
});

test("CRC-32 of ASCII 123456789 is 0xCBF43926", () => {
  assert.equal(crc32(Buffer.from("123456789")), 0xcbf43926);
});
