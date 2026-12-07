package com.studio.camera

import com.studio.camera.camera.AutoBestResolver
import com.studio.camera.camera.CameraLensCapability
import com.studio.camera.camera.EncoderCapability
import com.studio.camera.camera.FpsRange
import com.studio.camera.camera.ManualControlCapabilities
import com.studio.camera.camera.VideoCodec
import com.studio.camera.camera.VideoSize
import com.studio.camera.storage.CodecPreference
import com.studio.camera.transport.ControlMessage
import com.studio.camera.transport.HeartbeatPayload
import com.studio.camera.transport.IncomingPacket
import com.studio.camera.transport.MessageType
import com.studio.camera.transport.Protocol
import com.studio.camera.util.ThermalSeverity
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

class ProtocolAndResolverTest {

    @Test
    fun mediaHeaderCarriesRotationInQuarterTurns() {
        val baos = ByteArrayOutputStream()
        Protocol.writeMediaFrame(
            DataOutputStream(baos),
            Protocol.FRAME_TYPE_H264,
            Protocol.FLAG_KEYFRAME,
            123L,
            byteArrayOf(0, 0, 0, 1),
            rotationDegrees = 270
        )
        val bytes = baos.toByteArray()
        assertEquals(16 + 4, bytes.size)
        assertEquals(Protocol.CHANNEL_MEDIA, bytes[0])
        assertEquals(3.toByte(), bytes[3])
    }

    @Test
    fun unknownControlMessageIsIgnoredWithoutBreakingStream() {
        val baos = ByteArrayOutputStream()
        val out = DataOutputStream(baos)
        val bogus = """{"type":"SOMETHING_NEW","sessionId":"s","pairingToken":"t","timestampNs":1}""".toByteArray()
        out.writeByte(Protocol.CHANNEL_CONTROL.toInt())
        out.writeInt(bogus.size)
        out.write(bogus)
        Protocol.writeMediaFrame(out, Protocol.FRAME_TYPE_H264, 0, 5L, byteArrayOf(9))

        val input = DataInputStream(ByteArrayInputStream(baos.toByteArray()))
        assertEquals(IncomingPacket.Ignored, Protocol.readPacket(input))
        val media = Protocol.readPacket(input)
        assertTrue(media is IncomingPacket.Media)
        assertEquals(5L, (media as IncomingPacket.Media).ptsUs)
    }

    @Test
    fun controlAndMediaFramingRoundTrip() {
        val baos = ByteArrayOutputStream()
        val out = DataOutputStream(baos)

        val ctrl = ControlMessage(
            type = MessageType.HEARTBEAT,
            sessionId = "sess-1",
            pairingToken = "tok-xyz",
            timestampNs = 999_000L,
            payload = Protocol.json.encodeToJsonElement(
                HeartbeatPayload.serializer(),
                HeartbeatPayload(uptimeMs = 1234L, sequence = 7L)
            )
        )
        Protocol.writeControlMessage(out, ctrl)

        val sampleNal = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65, 0x11, 0x22)
        Protocol.writeMediaFrame(
            out = out,
            frameType = Protocol.FRAME_TYPE_H264,
            flags = Protocol.FLAG_KEYFRAME or Protocol.FLAG_CODEC_CONFIG,
            ptsUs = 42_000_000L,
            data = sampleNal
        )
        out.flush()

        val input = DataInputStream(ByteArrayInputStream(baos.toByteArray()))
        val p1 = Protocol.readPacket(input) as IncomingPacket.Control
        assertEquals(MessageType.HEARTBEAT, p1.message.type)
        assertEquals("sess-1", p1.message.sessionId)
        assertEquals("tok-xyz", p1.message.pairingToken)

        val p2 = Protocol.readPacket(input) as IncomingPacket.Media
        assertEquals(Protocol.FRAME_TYPE_H264, p2.frameType)
        assertEquals(Protocol.FLAG_KEYFRAME or Protocol.FLAG_CODEC_CONFIG, p2.flags)
        assertEquals(42_000_000L, p2.ptsUs)
        assertArrayEquals(sampleNal, p2.data)
    }

    @Test
    fun parseQrJsonPayload() {
        val raw = """{"host":"192.168.1.42","port":8765,"token":"abc123","sessionId":"studio-9"}"""
        val parsed = Protocol.parseQrPairing(raw)
        assertNotNull(parsed)
        assertEquals("192.168.1.42", parsed?.host)
        assertEquals(8765, parsed?.port)
        assertEquals("abc123", parsed?.pairingToken)
        assertEquals("studio-9", parsed?.sessionId)
    }

    @Test
    fun autoBestRespectsThermalThrottlingAndHardwareCodec() {
        val lens = CameraLensCapability(
            cameraId = "0",
            facing = "BACK",
            lensLabel = "Rear Main",
            hardwareLevel = "LEVEL_3",
            supportedVideoSizes = listOf(
                VideoSize(3840, 2160),
                VideoSize(1920, 1080),
                VideoSize(1280, 720)
            ),
            supportedFpsRanges = listOf(FpsRange(30, 60), FpsRange(30, 30)),
            cameraXQualities = listOf("UHD", "FHD", "HD"),
            supports60Fps = true,
            supports4K = true,
            stabilizationModes = listOf("STANDARD"),
            maxStreamCombinations = emptyList(),
            supportsDualStream = true,
            manualControls = ManualControlCapabilities()
        )
        val encoders = listOf(
            EncoderCapability("c2.qti.hevc.encoder", "video/hevc", "HEVC", true, 3840, 2160, 100_000, 100_000_000, 60),
            EncoderCapability("c2.qti.avc.encoder", "video/avc", "H.264", true, 3840, 2160, 100_000, 100_000_000, 60)
        )

        val normal = AutoBestResolver.resolveAutoBest(
            lens = lens,
            encoders = encoders,
            codecPreference = CodecPreference.AUTO_HEVC_IF_SUPPORTED,
            thermalSeverity = ThermalSeverity.NONE,
            previewResolutionPref = "720p",
            previewFpsPref = 30
        )
        assertEquals(VideoSize(3840, 2160), normal.resolution)
        assertEquals(VideoCodec.HEVC, normal.codec)

        val hot = AutoBestResolver.resolveAutoBest(
            lens = lens,
            encoders = encoders,
            codecPreference = CodecPreference.AUTO_HEVC_IF_SUPPORTED,
            thermalSeverity = ThermalSeverity.SEVERE,
            previewResolutionPref = "720p",
            previewFpsPref = 30
        )
        assertTrue(hot.resolution.width <= 1920)
        assertEquals(30, hot.fps)
    }
}
