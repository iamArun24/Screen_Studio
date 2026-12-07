package com.studio.camera.recording

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.camera.core.ImageProxy
import com.studio.camera.camera.VideoCodec
import com.studio.camera.transport.Protocol
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

data class EncodedVideoFrame(
    val frameType: Byte,
    val flags: Int,
    val ptsUs: Long,
    val data: ByteArray,
    val bufferInfo: MediaCodec.BufferInfo
)

/**
 * Hardware-first MediaCodec video encoder fed by CameraX YUV_420_888 frames.
 * Stamps every frame's presentation timestamp (PTS) using the device's monotonic
 * [SystemClock.elapsedRealtimeNanos] timebase in microseconds.
 */
class VideoEncoder {

    interface Listener {
        fun onOutputFormatChanged(format: MediaFormat)
        fun onEncodedFrame(frame: EncodedVideoFrame)
        fun onEncoderError(message: String)
    }

    private var codec: MediaCodec? = null
    private var activeCodecType: VideoCodec = VideoCodec.H264
    private var activeWidth: Int = 1280
    private var activeHeight: Int = 720
    private var activeFps: Int = 30
    private var activeBitrateBps: Int = 3_000_000
    private var colorFormat: Int = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
    private var useSemiPlanar: Boolean = true

    private val running = AtomicBoolean(false)
    private var drainThread: Thread? = null
    private var listener: Listener? = null

    private var lastSubmittedFrameNs: Long = 0L
    @Volatile private var latestCodecConfig: ByteArray? = null
    @Volatile private var latestOutputFormat: MediaFormat? = null
    @Volatile private var latestRotationDegrees: Int = 0

    // Reusable scratch rows for the YUV -> NV12/I420 conversion (only touched on the analysis thread).
    private var rowA = ByteArray(0)
    private var rowB = ByteArray(0)
    private var rowOut = ByteArray(0)
    private val encoderLock = Any()

    val currentBitrateBps: Int get() = activeBitrateBps
    val currentCodec: VideoCodec get() = activeCodecType
    val isRunning: Boolean get() = running.get()
    val outputFormat: MediaFormat? get() = latestOutputFormat
    val width: Int get() = activeWidth
    val height: Int get() = activeHeight

    /** Clockwise rotation (0/90/180/270) the receiver must apply to show frames upright. */
    val rotationDegrees: Int get() = latestRotationDegrees

    fun start(
        width: Int,
        height: Int,
        fps: Int,
        bitrateBps: Int,
        preferredCodec: VideoCodec,
        listener: Listener
    ): VideoCodec {
        stop()
        this.listener = listener
        this.activeWidth = alignEven(width)
        this.activeHeight = alignEven(height)
        this.activeFps = fps.coerceIn(10, 60)
        this.activeBitrateBps = bitrateBps.coerceIn(300_000, 60_000_000)

        val candidates = if (preferredCodec == VideoCodec.HEVC) {
            listOf(VideoCodec.HEVC, VideoCodec.H264)
        } else {
            listOf(VideoCodec.H264)
        }

        var lastError: Throwable? = null
        for (candidate in candidates) {
            try {
                configureAndStart(candidate)
                return candidate
            } catch (t: Throwable) {
                lastError = t
                runCatching { codec?.release() }
                codec = null
            }
        }
        val msg = "Failed to start MediaCodec video encoder: ${lastError?.message}"
        listener.onEncoderError(msg)
        throw IllegalStateException(msg, lastError)
    }

    private fun configureAndStart(videoCodec: VideoCodec) {
        val mime = videoCodec.mimeType
        val selectedInfo = selectEncoderInfo(mime)
        val caps = selectedInfo?.getCapabilitiesForType(mime)
        val pickedFormat = pickColorFormat(caps)

        colorFormat = pickedFormat
        useSemiPlanar = pickedFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar

        val format = MediaFormat.createVideoFormat(mime, activeWidth, activeHeight).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, pickedFormat)
            setInteger(MediaFormat.KEY_BIT_RATE, activeBitrateBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, activeFps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
            )
        }

        val mc = if (selectedInfo != null) {
            MediaCodec.createByCodecName(selectedInfo.name)
        } else {
            MediaCodec.createEncoderByType(mime)
        }
        mc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        mc.start()

        codec = mc
        activeCodecType = videoCodec
        latestCodecConfig = null
        latestOutputFormat = null
        lastSubmittedFrameNs = 0L
        running.set(true)

        drainThread = Thread({ drainLoop(mc) }, "StudioVideoEncoderDrain").apply {
            isDaemon = true
            start()
        }
    }

    fun encodeFrame(image: ImageProxy) {
        try {
            if (!running.get()) return
            val mc = codec ?: return
            latestRotationDegrees = image.imageInfo.rotationDegrees

            // Pace frames to target stream FPS if camera runs faster (e.g. 60fps capture -> 30fps stream)
            val nowNs = SystemClock.elapsedRealtimeNanos()
            val minIntervalNs = (1_000_000_000L / activeFps.coerceAtLeast(1)) * 85L / 100L
            if (lastSubmittedFrameNs > 0L && (nowNs - lastSubmittedFrameNs) < minIntervalNs) {
                return
            }

            synchronized(encoderLock) {
                if (!running.get()) return
                val inputIndex = mc.dequeueInputBuffer(0L)
                if (inputIndex < 0) return

                // Preferred path: the codec describes its own input layout (NV12, I420, padded
                // strides...), so colours are correct on every vendor encoder.
                val inputImage = runCatching { mc.getInputImage(inputIndex) }.getOrNull()
                if (inputImage != null) {
                    writeYuv420ToImage(image, inputImage)
                    val ptsUs = nowNs / 1000L
                    lastSubmittedFrameNs = nowNs
                    mc.queueInputBuffer(inputIndex, 0, activeWidth * activeHeight * 3 / 2, ptsUs, 0)
                    return
                }

                val inputBuffer = mc.getInputBuffer(inputIndex) ?: run {
                    mc.queueInputBuffer(inputIndex, 0, 0, 0L, 0)
                    return
                }

                val bytesWritten = writeYuv420ToBuffer(
                    image = image,
                    dst = inputBuffer,
                    targetWidth = activeWidth,
                    targetHeight = activeHeight,
                    semiPlanar = useSemiPlanar
                )

                val ptsUs = nowNs / 1000L
                lastSubmittedFrameNs = nowNs
                mc.queueInputBuffer(inputIndex, 0, bytesWritten, ptsUs, 0)
            }
        } catch (t: Throwable) {
            if (running.get()) {
                listener?.onEncoderError("Encoder input error: ${t.message}")
            }
        } finally {
            image.close()
        }
    }

    fun updateBitrate(newBitrateBps: Int) {
        val clamped = newBitrateBps.coerceIn(350_000, 45_000_000)
        if (clamped == activeBitrateBps) return
        activeBitrateBps = clamped
        val mc = codec ?: return
        runCatching {
            mc.setParameters(
                Bundle().apply {
                    putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, clamped)
                }
            )
        }
    }

    fun requestKeyFrame() {
        val mc = codec ?: return
        runCatching {
            mc.setParameters(
                Bundle().apply {
                    putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                }
            )
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) {
            runCatching { codec?.release() }
            codec = null
            return
        }
        synchronized(encoderLock) {
            runCatching { codec?.signalEndOfInputStream() }
        }
        runCatching { drainThread?.join(700L) }
        drainThread = null
        synchronized(encoderLock) {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            codec = null
        }
    }

    private fun drainLoop(mc: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        val frameType = if (activeCodecType == VideoCodec.HEVC) {
            Protocol.FRAME_TYPE_HEVC
        } else {
            Protocol.FRAME_TYPE_H264
        }

        while (running.get()) {
            try {
                val outIndex = mc.dequeueOutputBuffer(info, 15_000L)
                when {
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val fmt = mc.outputFormat
                        latestOutputFormat = fmt
                        listener?.onOutputFormatChanged(fmt)
                    }

                    outIndex >= 0 -> {
                        val outBuf = mc.getOutputBuffer(outIndex)
                        if (outBuf != null && info.size > 0) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            val data = ByteArray(info.size)
                            outBuf.get(data)

                            var flags = 0
                            val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                            val isEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            if (isConfig) {
                                latestCodecConfig = data
                                flags = flags or Protocol.FLAG_CODEC_CONFIG
                            }
                            if (isKey) flags = flags or Protocol.FLAG_KEYFRAME
                            if (isEos) flags = flags or Protocol.FLAG_END_OF_STREAM

                            // Clone BufferInfo for muxer consumers
                            val copyInfo = MediaCodec.BufferInfo().apply {
                                set(0, data.size, info.presentationTimeUs, info.flags)
                            }
                            listener?.onEncodedFrame(
                                EncodedVideoFrame(
                                    frameType = frameType,
                                    flags = flags,
                                    ptsUs = info.presentationTimeUs,
                                    data = data,
                                    bufferInfo = copyInfo
                                )
                            )
                        }
                        mc.releaseOutputBuffer(outIndex, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            break
                        }
                    }
                }
            } catch (_: IllegalStateException) {
                break
            } catch (t: Throwable) {
                if (running.get()) {
                    listener?.onEncoderError("Encoder output error: ${t.message}")
                }
                break
            }
        }
    }

    fun getLatestCodecConfig(): ByteArray? = latestCodecConfig

    private fun selectEncoderInfo(mime: String): MediaCodecInfo? {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        val matching = list.filter { info ->
            info.isEncoder && info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
        }
        return matching.firstOrNull { info ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                info.isHardwareAccelerated
            } else {
                val n = info.name.lowercase()
                !n.startsWith("omx.google.") && !n.startsWith("c2.android.")
            }
        } ?: matching.firstOrNull()
    }

    private fun pickColorFormat(caps: MediaCodecInfo.CodecCapabilities?): Int {
        val formats = caps?.colorFormats ?: intArrayOf()
        val preferred = listOf(
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
        )
        return preferred.firstOrNull { it in formats }
            ?: MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
    }

    private fun alignEven(value: Int): Int = if (value % 2 == 0) value else value - 1

    /**
     * Converts CameraX YUV_420_888 planes (with arbitrary rowStride / pixelStride) into a tightly
     * packed NV12 (semi-planar) or I420 (planar) ByteBuffer for MediaCodec input.
     *
     * Works row-by-row with bulk ByteBuffer reads/writes into reusable arrays; per-byte ByteBuffer
     * calls were far too slow to sustain 1080p30. If the camera frame is smaller than the encoder
     * size, the last row/column is repeated as padding.
     */
    private fun writeYuv420ToBuffer(
        image: ImageProxy,
        dst: ByteBuffer,
        targetWidth: Int,
        targetHeight: Int,
        semiPlanar: Boolean
    ): Int {
        dst.clear()
        val copyW = minOf(targetWidth, image.width)
        val copyH = minOf(targetHeight, image.height)
        val need = maxOf(image.width * 2 + 8, targetWidth + 8)
        if (rowA.size < need) rowA = ByteArray(need)
        if (rowB.size < need) rowB = ByteArray(need)
        if (rowOut.size < need) rowOut = ByteArray(need)

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        // ---- Y plane ----
        for (row in 0 until targetHeight) {
            val srcRow = row.coerceAtMost(copyH - 1)
            readPlaneRow(yPlane.buffer, srcRow * yPlane.rowStride, copyW, yPlane.pixelStride, rowA)
            if (yPlane.pixelStride == 1) {
                if (copyW < targetWidth) {
                    val last = rowA[copyW - 1]
                    for (c in copyW until targetWidth) rowA[c] = last
                }
                dst.put(rowA, 0, targetWidth)
            } else {
                val ps = yPlane.pixelStride
                for (col in 0 until targetWidth) {
                    rowOut[col] = rowA[col.coerceAtMost(copyW - 1) * ps]
                }
                dst.put(rowOut, 0, targetWidth)
            }
        }

        // ---- Chroma planes ----
        val chromaH = targetHeight / 2
        val chromaW = targetWidth / 2
        val srcChromaH = (copyH / 2).coerceAtLeast(1)
        val srcChromaW = (copyW / 2).coerceAtLeast(1)
        val ups = uPlane.pixelStride
        val vps = vPlane.pixelStride

        if (semiPlanar) {
            // NV12: interleaved U,V
            for (row in 0 until chromaH) {
                val srcRow = row.coerceAtMost(srcChromaH - 1)
                readPlaneRow(uPlane.buffer, srcRow * uPlane.rowStride, srcChromaW, ups, rowA)
                readPlaneRow(vPlane.buffer, srcRow * vPlane.rowStride, srcChromaW, vps, rowB)
                var o = 0
                for (col in 0 until chromaW) {
                    val sc = col.coerceAtMost(srcChromaW - 1)
                    rowOut[o++] = rowA[sc * ups]
                    rowOut[o++] = rowB[sc * vps]
                }
                dst.put(rowOut, 0, chromaW * 2)
            }
        } else {
            // I420: full U plane then full V plane
            for ((plane, ps) in listOf(uPlane to ups, vPlane to vps)) {
                for (row in 0 until chromaH) {
                    val srcRow = row.coerceAtMost(srcChromaH - 1)
                    readPlaneRow(plane.buffer, srcRow * plane.rowStride, srcChromaW, ps, rowA)
                    for (col in 0 until chromaW) {
                        rowOut[col] = rowA[col.coerceAtMost(srcChromaW - 1) * ps]
                    }
                    dst.put(rowOut, 0, chromaW)
                }
            }
        }

        return dst.position()
    }

    /**
     * Copies a YUV_420_888 camera frame into the codec's own input [android.media.Image], honouring
     * the destination row/pixel strides. Interleaved NV12/NV21 and planar layouts use bulk row
     * writes; anything unusual falls back to per-sample writes.
     */
    private fun writeYuv420ToImage(src: ImageProxy, dst: android.media.Image) {
        val targetWidth = dst.width
        val targetHeight = dst.height
        val copyW = minOf(targetWidth, src.width)
        val copyH = minOf(targetHeight, src.height)
        val need = maxOf(src.width * 2 + 8, targetWidth * 2 + 8)
        if (rowA.size < need) rowA = ByteArray(need)
        if (rowB.size < need) rowB = ByteArray(need)
        if (rowOut.size < need) rowOut = ByteArray(need)

        val sY = src.planes[0]
        val sU = src.planes[1]
        val sV = src.planes[2]
        val dY = dst.planes[0]
        val dU = dst.planes[1]
        val dV = dst.planes[2]

        // ---- Y ----
        val dYBuf = dY.buffer
        for (row in 0 until targetHeight) {
            val srcRow = row.coerceAtMost(copyH - 1)
            readPlaneRow(sY.buffer, srcRow * sY.rowStride, copyW, sY.pixelStride, rowA)
            val sps = sY.pixelStride
            for (col in 0 until targetWidth) rowOut[col] = rowA[col.coerceAtMost(copyW - 1) * sps]
            writePlaneRow(dYBuf, row * dY.rowStride, rowOut, targetWidth, dY.pixelStride)
        }

        // ---- Chroma ----
        val chromaH = targetHeight / 2
        val chromaW = targetWidth / 2
        val srcChromaH = (copyH / 2).coerceAtLeast(1)
        val srcChromaW = (copyW / 2).coerceAtLeast(1)
        if (chromaW <= 0) return
        val uRow = ByteArray(chromaW)
        val vRow = ByteArray(chromaW)
        val layout = detectInterleavedLayout(dU, dV)
        for (row in 0 until chromaH) {
            val srcRow = row.coerceAtMost(srcChromaH - 1)
            readPlaneRow(sU.buffer, srcRow * sU.rowStride, srcChromaW, sU.pixelStride, rowA)
            readPlaneRow(sV.buffer, srcRow * sV.rowStride, srcChromaW, sV.pixelStride, rowB)
            for (col in 0 until chromaW) {
                val sc = col.coerceAtMost(srcChromaW - 1)
                uRow[col] = rowA[sc * sU.pixelStride]
                vRow[col] = rowB[sc * sV.pixelStride]
            }
            when (layout) {
                1 -> { // NV12: U at +0, V at +1 of one interleaved buffer
                    var k = 0
                    for (c in 0 until chromaW) { rowOut[k++] = uRow[c]; rowOut[k++] = vRow[c] }
                    bulkPut(dU.buffer, row * dU.rowStride, rowOut, chromaW * 2 - 1)
                    putAt(dV.buffer, row * dV.rowStride + (chromaW - 1) * 2, vRow[chromaW - 1])
                }
                2 -> { // NV21: V at +0, U at +1
                    var k = 0
                    for (c in 0 until chromaW) { rowOut[k++] = vRow[c]; rowOut[k++] = uRow[c] }
                    bulkPut(dV.buffer, row * dV.rowStride, rowOut, chromaW * 2 - 1)
                    putAt(dU.buffer, row * dU.rowStride + (chromaW - 1) * 2, uRow[chromaW - 1])
                }
                else -> {
                    writePlaneRow(dU.buffer, row * dU.rowStride, uRow, chromaW, dU.pixelStride)
                    writePlaneRow(dV.buffer, row * dV.rowStride, vRow, chromaW, dV.pixelStride)
                }
            }
        }
    }

    /**
     * Detects whether the codec's U/V planes are views into one interleaved buffer.
     * Returns 1 for NV12 (V = U + 1), 2 for NV21 (U = V + 1), 0 otherwise.
     */
    private fun detectInterleavedLayout(dU: android.media.Image.Plane, dV: android.media.Image.Plane): Int {
        if (dU.pixelStride != 2 || dV.pixelStride != 2) return 0
        val u = dU.buffer
        val v = dV.buffer
        if (u.limit() < 2 || v.limit() < 2) return 0
        u.put(0, 0x11); v.put(0, 0x22)
        if (u.get(1) == 0x22.toByte()) return 1
        if (v.get(1) == 0x11.toByte()) return 2
        return 0
    }

    private fun putAt(buf: ByteBuffer, index: Int, value: Byte) {
        if (index in 0 until buf.limit()) buf.put(index, value)
    }

    private fun writePlaneRow(buf: ByteBuffer, rowOffset: Int, data: ByteArray, pixels: Int, pixelStride: Int) {
        if (pixelStride == 1) {
            bulkPut(buf, rowOffset, data, pixels)
        } else {
            for (i in 0 until pixels) {
                val idx = rowOffset + i * pixelStride
                if (idx < buf.limit()) buf.put(idx, data[i])
            }
        }
    }

    private fun bulkPut(buf: ByteBuffer, offset: Int, data: ByteArray, length: Int) {
        val len = length.coerceAtMost(buf.limit() - offset)
        if (len <= 0) return
        buf.position(offset)
        buf.put(data, 0, len)
    }

    /** Bulk-reads the bytes spanning [pixels] samples of one row into [out] (sample i at i*pixelStride). */
    private fun readPlaneRow(buf: ByteBuffer, rowOffset: Int, pixels: Int, pixelStride: Int, out: ByteArray) {
        val span = ((pixels - 1) * pixelStride + 1).coerceAtMost(buf.limit() - rowOffset).coerceAtMost(out.size)
        if (span <= 0) return
        buf.position(rowOffset)
        buf.get(out, 0, span)
    }
}
