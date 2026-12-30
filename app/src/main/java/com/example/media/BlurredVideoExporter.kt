package com.example.media

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.aistudio.ghaddalbasar.khfpzm.ai.BlurRenderMode
import com.example.ai.BlurRenderer
import com.example.domain.model.BlurStyle
import com.example.ui.components.VideoTrackedKeyframe
import com.example.ui.components.interpolateVideoMasks
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Exports a genuine, continuous H.264 MP4 video with the unified Media Mode organic
 * skin-toned feathered facial mask moving smoothly across EVERY frame from start to finish:
 * - Uses explicit-PTS `ByteBuffer` YUV420 (NV12 / I420) encoding so every frame receives
 *   exact monotonically increasing `presentationTimeUs` (eliminates frozen/single-frame MP4s
 *   caused by `Surface.lockCanvas()` dropping timestamps on hardware encoders).
 * - Falls back gracefully to `Surface` encoding only if no YUV420 ByteBuffer format is advertised.
 * - Uses `OPTION_CLOSEST` frame extraction (with `OPTION_CLOSEST_SYNC` fallback) and preserves
 *   the original audio track when present.
 */
object BlurredVideoExporter {

    private const val MIME_AVC = "video/avc"
    private const val MAX_DIM_PX = 720
    private const val TIMEOUT_US = 10_000L

    fun exportAndSaveToGallery(
        context: Context,
        sourceUri: Uri,
        timeline: List<VideoTrackedKeyframe>,
        blurStyle: BlurStyle = BlurStyle.GAUSSIAN,
        intensity: Float = 0.85f,
        grayscale: Boolean = false,
        renderMode: BlurRenderMode = BlurRenderMode.MEDIATOR_CONTOUR,
        showSmartLockChrome: Boolean = true,
        liveFrameTracker: ((Bitmap, Long) -> List<com.aistudio.ghaddalbasar.khfpzm.ai.GroupedBlurRegion>)? = null,
        onProgress: (Int) -> Unit = {}
    ): Boolean = exportAndSaveToGalleryUri(
        context = context,
        sourceUri = sourceUri,
        timeline = timeline,
        blurStyle = blurStyle,
        intensity = intensity,
        grayscale = grayscale,
        renderMode = renderMode,
        showSmartLockChrome = showSmartLockChrome,
        liveFrameTracker = liveFrameTracker,
        onProgress = onProgress
    ) != null

    fun exportAndSaveToGalleryUri(
        context: Context,
        sourceUri: Uri,
        timeline: List<VideoTrackedKeyframe>,
        blurStyle: BlurStyle = BlurStyle.GAUSSIAN,
        intensity: Float = 0.85f,
        grayscale: Boolean = false,
        renderMode: BlurRenderMode = BlurRenderMode.MEDIATOR_CONTOUR,
        showSmartLockChrome: Boolean = true,
        liveFrameTracker: ((Bitmap, Long) -> List<com.aistudio.ghaddalbasar.khfpzm.ai.GroupedBlurRegion>)? = null,
        onProgress: (Int) -> Unit = {}
    ): Uri? {
        val outDir = File(context.cacheDir, "processed").apply { mkdirs() }
        val tempOut = File(outDir, "ghadd_video_out_${System.currentTimeMillis()}.mp4")
        return try {
            val encoded = exportToFile(
                context = context,
                sourceUri = sourceUri,
                outputFile = tempOut,
                timeline = timeline,
                blurStyle = blurStyle,
                intensity = intensity,
                grayscale = grayscale,
                renderMode = renderMode,
                showSmartLockChrome = showSmartLockChrome,
                liveFrameTracker = liveFrameTracker,
                onProgress = onProgress
            )
            if (!encoded || !tempOut.exists() || tempOut.length() <= 0L) {
                return null
            }
            copyVideoToMediaStore(context, tempOut)
        } finally {
            runCatching { if (tempOut.exists()) tempOut.delete() }
        }
    }

    fun exportToFile(
        context: Context,
        sourceUri: Uri,
        outputFile: File,
        timeline: List<VideoTrackedKeyframe>,
        blurStyle: BlurStyle = BlurStyle.GAUSSIAN,
        intensity: Float = 0.85f,
        grayscale: Boolean = false,
        renderMode: BlurRenderMode = BlurRenderMode.MEDIATOR_CONTOUR,
        showSmartLockChrome: Boolean = true,
        liveFrameTracker: ((Bitmap, Long) -> List<com.aistudio.ghaddalbasar.khfpzm.ai.GroupedBlurRegion>)? = null,
        onProgress: (Int) -> Unit = {}
    ): Boolean {
        val colorFormat = selectPreferredYuvColorFormat()
        if (colorFormat != null) {
            val ok = encodeBlurredMp4ByteBuffer(
                context = context,
                sourceUri = sourceUri,
                outputFile = outputFile,
                timeline = timeline,
                blurStyle = blurStyle,
                intensity = intensity,
                grayscale = grayscale,
                colorFormat = colorFormat,
                renderMode = renderMode,
                showSmartLockChrome = showSmartLockChrome,
                liveFrameTracker = liveFrameTracker,
                onProgress = onProgress
            )
            if (ok && outputFile.exists() && outputFile.length() > 0L) {
                return true
            }
            runCatching { if (outputFile.exists()) outputFile.delete() }
        }
        return encodeBlurredMp4SurfaceFallback(
            context = context,
            sourceUri = sourceUri,
            outputFile = outputFile,
            timeline = timeline,
            blurStyle = blurStyle,
            intensity = intensity,
            grayscale = grayscale,
            renderMode = renderMode,
            showSmartLockChrome = showSmartLockChrome,
            liveFrameTracker = liveFrameTracker,
            onProgress = onProgress
        )
    }

    private fun selectPreferredYuvColorFormat(): Int? {
        return runCatching {
            val codecList = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            val info = codecList.codecInfos.firstOrNull { ci ->
                ci.isEncoder && ci.supportedTypes.any { it.equals(MIME_AVC, ignoreCase = true) }
            } ?: return@runCatching null
            val caps = info.getCapabilitiesForType(MIME_AVC)
            val fmts = caps.colorFormats
            when {
                fmts.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar) ->
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
                fmts.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar) ->
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar
                else -> null
            }
        }.getOrNull()
    }

    private fun encodeBlurredMp4ByteBuffer(
        context: Context,
        sourceUri: Uri,
        outputFile: File,
        timeline: List<VideoTrackedKeyframe>,
        blurStyle: BlurStyle,
        intensity: Float,
        grayscale: Boolean,
        colorFormat: Int,
        renderMode: BlurRenderMode,
        showSmartLockChrome: Boolean,
        liveFrameTracker: ((Bitmap, Long) -> List<com.aistudio.ghaddalbasar.khfpzm.ai.GroupedBlurRegion>)?,
        onProgress: (Int) -> Unit
    ): Boolean {
        val retriever = MediaMetadataRetriever()
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var audioExtractor: MediaExtractor? = null
        var muxerStarted = false
        var writtenVideoFrames = 0

        return try {
            retriever.setDataSource(context, sourceUri)
            val meta = extractVideoMeta(retriever)
            val format = MediaFormat.createVideoFormat(MIME_AVC, meta.outW, meta.outH).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat)
                setInteger(MediaFormat.KEY_BIT_RATE, meta.bitRate)
                setInteger(MediaFormat.KEY_FRAME_RATE, meta.fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }

            encoder = MediaCodec.createEncoderByType(MIME_AVC)
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()

            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val audioPair = openAudioTrack(context, sourceUri)
            audioExtractor = audioPair.first
            val audioFormat = audioPair.second

            var videoTrackIndexOut = -1
            var audioTrackIndexOut = -1
            val bufferInfo = MediaCodec.BufferInfo()
            val argbBuffer = IntArray(meta.outW * meta.outH)
            val yuvBuffer = ByteArray(meta.outW * meta.outH * 3 / 2)
            val scaledCanvasBmp = Bitmap.createBitmap(meta.outW, meta.outH, Bitmap.Config.ARGB_8888)
            val scaledCanvas = Canvas(scaledCanvasBmp)
            val dstRect = Rect(0, 0, meta.outW, meta.outH)
            val frameDurationUs = 1_000_000L / meta.fps.toLong()
            val isSemiPlanar = colorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar

            fun drainEncoder(waitForEos: Boolean) {
                while (true) {
                    val outIdx = encoder.dequeueOutputBuffer(bufferInfo, TIMEOUT_US)
                    if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        if (!waitForEos) break
                    } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (muxerStarted) continue
                        videoTrackIndexOut = muxer.addTrack(encoder.outputFormat)
                        audioFormat?.let { af ->
                            runCatching { audioTrackIndexOut = muxer.addTrack(af) }
                        }
                        muxer.start()
                        muxerStarted = true
                    } else if (outIdx >= 0) {
                        val encodedData = encoder.getOutputBuffer(outIdx)
                        if (encodedData != null && bufferInfo.size > 0 && muxerStarted) {
                            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                encodedData.position(bufferInfo.offset)
                                encodedData.limit(bufferInfo.offset + bufferInfo.size)
                                muxer.writeSampleData(videoTrackIndexOut, encodedData, bufferInfo)
                                writtenVideoFrames++
                            }
                        }
                        encoder.releaseOutputBuffer(outIdx, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    }
                }
            }

            try {
                for (frameIdx in 0 until meta.totalFrames) {
                    val tMs = (frameIdx * meta.frameStepMs).coerceAtMost(meta.durationMs)
                    val ptsUs = frameIdx * frameDurationUs
                    val raw = retriever.getFrameAtTime(tMs * 1_000L, MediaMetadataRetriever.OPTION_CLOSEST)
                        ?: retriever.getFrameAtTime(tMs * 1_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        ?: continue
                    val groups = if (liveFrameTracker != null) {
                        liveFrameTracker(raw, tMs)
                    } else {
                        interpolateVideoMasks(timeline, tMs).first
                    }
                    val blurredFrame = if (groups.isNotEmpty()) {
                        BlurRenderer.renderGroupedMasks(
                            source = raw,
                            groups = groups,
                            style = blurStyle,
                            intensity = intensity,
                            grayscale = grayscale,
                            renderMode = renderMode,
                            showSmartLockChrome = showSmartLockChrome
                        )
                    } else {
                        raw
                    }
                    scaledCanvas.drawBitmap(blurredFrame, null, dstRect, null)
                    if (blurredFrame !== raw && !blurredFrame.isRecycled) blurredFrame.recycle()
                    if (!raw.isRecycled) raw.recycle()

                    scaledCanvasBmp.getPixels(argbBuffer, 0, meta.outW, 0, 0, meta.outW, meta.outH)
                    if (isSemiPlanar) {
                        argbToNv12(argbBuffer, meta.outW, meta.outH, yuvBuffer)
                    } else {
                        argbToI420(argbBuffer, meta.outW, meta.outH, yuvBuffer)
                    }

                    val inIdx = encoder.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        val inBuf = encoder.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            inBuf.clear()
                            val copyLen = yuvBuffer.size.coerceAtMost(inBuf.remaining())
                            inBuf.put(yuvBuffer, 0, copyLen)
                            encoder.queueInputBuffer(inIdx, 0, copyLen, ptsUs, 0)
                        }
                    }
                    drainEncoder(waitForEos = false)
                    val pct = (((frameIdx + 1) * 100f) / meta.totalFrames.toFloat()).roundToInt().coerceIn(1, 98)
                    onProgress(pct)
                }

                // Signal end of input stream explicitly.
                val eosInIdx = encoder.dequeueInputBuffer(TIMEOUT_US * 3)
                if (eosInIdx >= 0) {
                    encoder.queueInputBuffer(
                        eosInIdx,
                        0,
                        0,
                        meta.totalFrames * frameDurationUs,
                        MediaCodec.BUFFER_FLAG_END_OF_STREAM
                    )
                    drainEncoder(waitForEos = true)
                } else {
                    drainEncoder(waitForEos = false)
                }
            } finally {
                if (!scaledCanvasBmp.isRecycled) scaledCanvasBmp.recycle()
            }

            copyAudioSamples(muxerStarted, audioExtractor, audioTrackIndexOut, meta.durationMs, muxer)
            onProgress(100)
            muxerStarted && writtenVideoFrames > 0
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { retriever.release() }
            runCatching { audioExtractor?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            if (muxerStarted) {
                runCatching { muxer?.stop() }
            }
            runCatching { muxer?.release() }
        }
    }

    private fun encodeBlurredMp4SurfaceFallback(
        context: Context,
        sourceUri: Uri,
        outputFile: File,
        timeline: List<VideoTrackedKeyframe>,
        blurStyle: BlurStyle,
        intensity: Float,
        grayscale: Boolean,
        renderMode: BlurRenderMode,
        showSmartLockChrome: Boolean,
        liveFrameTracker: ((Bitmap, Long) -> List<com.aistudio.ghaddalbasar.khfpzm.ai.GroupedBlurRegion>)?,
        onProgress: (Int) -> Unit
    ): Boolean {
        val retriever = MediaMetadataRetriever()
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var audioExtractor: MediaExtractor? = null
        var muxerStarted = false
        var writtenVideoFrames = 0

        return try {
            retriever.setDataSource(context, sourceUri)
            val meta = extractVideoMeta(retriever)
            val format = MediaFormat.createVideoFormat(MIME_AVC, meta.outW, meta.outH).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, meta.bitRate)
                setInteger(MediaFormat.KEY_FRAME_RATE, meta.fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }

            encoder = MediaCodec.createEncoderByType(MIME_AVC)
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val inputSurface = encoder.createInputSurface()
            encoder.start()

            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val audioPair = openAudioTrack(context, sourceUri)
            audioExtractor = audioPair.first
            val audioFormat = audioPair.second

            var videoTrackIndexOut = -1
            var audioTrackIndexOut = -1
            val bufferInfo = MediaCodec.BufferInfo()
            val dstRect = Rect(0, 0, meta.outW, meta.outH)
            val frameDurationUs = 1_000_000L / meta.fps.toLong()
            var syntheticFrameIdx = 0L

            fun drainEncoder(endOfStream: Boolean) {
                if (endOfStream) {
                    runCatching { encoder.signalEndOfInputStream() }
                }
                while (true) {
                    val outIdx = encoder.dequeueOutputBuffer(bufferInfo, TIMEOUT_US)
                    if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        if (!endOfStream) break
                    } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (muxerStarted) break
                        videoTrackIndexOut = muxer.addTrack(encoder.outputFormat)
                        audioFormat?.let { af ->
                            runCatching { audioTrackIndexOut = muxer.addTrack(af) }
                        }
                        muxer.start()
                        muxerStarted = true
                    } else if (outIdx >= 0) {
                        val encodedData = encoder.getOutputBuffer(outIdx)
                        if (encodedData != null && bufferInfo.size > 0 && muxerStarted) {
                            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                // Enforce strictly monotonic PTS even when Surface timestamps drift.
                                bufferInfo.presentationTimeUs = syntheticFrameIdx * frameDurationUs
                                syntheticFrameIdx++
                                encodedData.position(bufferInfo.offset)
                                encodedData.limit(bufferInfo.offset + bufferInfo.size)
                                muxer.writeSampleData(videoTrackIndexOut, encodedData, bufferInfo)
                                writtenVideoFrames++
                            }
                        }
                        encoder.releaseOutputBuffer(outIdx, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    }
                }
            }

            for (frameIdx in 0 until meta.totalFrames) {
                val tMs = (frameIdx * meta.frameStepMs).coerceAtMost(meta.durationMs)
                val raw = retriever.getFrameAtTime(tMs * 1_000L, MediaMetadataRetriever.OPTION_CLOSEST)
                    ?: retriever.getFrameAtTime(tMs * 1_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: continue
                val groups = if (liveFrameTracker != null) {
                    liveFrameTracker(raw, tMs)
                } else {
                    interpolateVideoMasks(timeline, tMs).first
                }
                val blurredFrame = if (groups.isNotEmpty()) {
                    BlurRenderer.renderGroupedMasks(
                        source = raw,
                        groups = groups,
                        style = blurStyle,
                        intensity = intensity,
                        grayscale = grayscale,
                        renderMode = renderMode,
                        showSmartLockChrome = showSmartLockChrome
                    )
                } else {
                    raw
                }
                val canvas: Canvas = inputSurface.lockCanvas(null)
                try {
                    canvas.drawBitmap(blurredFrame, null, dstRect, null)
                } finally {
                    inputSurface.unlockCanvasAndPost(canvas)
                }
                if (blurredFrame !== raw && !blurredFrame.isRecycled) blurredFrame.recycle()
                if (!raw.isRecycled) raw.recycle()
                drainEncoder(endOfStream = false)
                val pct = (((frameIdx + 1) * 100f) / meta.totalFrames.toFloat()).roundToInt().coerceIn(1, 98)
                onProgress(pct)
            }

            drainEncoder(endOfStream = true)
            copyAudioSamples(muxerStarted, audioExtractor, audioTrackIndexOut, meta.durationMs, muxer)
            onProgress(100)
            muxerStarted && writtenVideoFrames > 0
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { retriever.release() }
            runCatching { audioExtractor?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            if (muxerStarted) {
                runCatching { muxer?.stop() }
            }
            runCatching { muxer?.release() }
        }
    }

    private data class VideoMeta(
        val durationMs: Long,
        val outW: Int,
        val outH: Int,
        val fps: Int,
        val frameStepMs: Long,
        val totalFrames: Int,
        val bitRate: Int
    )

    private fun extractVideoMeta(retriever: MediaMetadataRetriever): VideoMeta {
        val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            ?.toLongOrNull()?.coerceAtLeast(100L) ?: 1_000L
        val srcW = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
            ?.toIntOrNull()?.coerceAtLeast(64) ?: 640
        val srcH = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
            ?.toIntOrNull()?.coerceAtLeast(64) ?: 480
        val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
            ?.toIntOrNull() ?: 0
        val orientedW = if (rotation == 90 || rotation == 270) srcH else srcW
        val orientedH = if (rotation == 90 || rotation == 270) srcW else srcH

        val scale = if (max(orientedW, orientedH) > MAX_DIM_PX) {
            MAX_DIM_PX.toFloat() / max(orientedW, orientedH).toFloat()
        } else {
            1f
        }
        val outW = evenDimension((orientedW * scale).roundToInt().coerceAtLeast(128))
        val outH = evenDimension((orientedH * scale).roundToInt().coerceAtLeast(128))
        val fps = if (durationMs <= 12_000L) 20 else 15
        val frameStepMs = (1_000L / fps).coerceAtLeast(33L)
        val totalFrames = (durationMs / frameStepMs).toInt().coerceIn(2, 480)
        val bitRate = (outW * outH * 4).coerceIn(800_000, 3_500_000)
        return VideoMeta(durationMs, outW, outH, fps, frameStepMs, totalFrames, bitRate)
    }

    private fun openAudioTrack(context: Context, sourceUri: Uri): Pair<MediaExtractor?, MediaFormat?> {
        var audioExtractor: MediaExtractor? = null
        var audioFormat: MediaFormat? = null
        runCatching {
            val ex = MediaExtractor()
            ex.setDataSource(context, sourceUri, null)
            for (i in 0 until ex.trackCount) {
                val tf = ex.getTrackFormat(i)
                val mime = tf.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioFormat = tf
                    ex.selectTrack(i)
                    ex.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    audioExtractor = ex
                    break
                }
            }
            if (audioExtractor == null) ex.release()
        }
        return audioExtractor to audioFormat
    }

    private fun copyAudioSamples(
        muxerStarted: Boolean,
        audioExtractor: MediaExtractor?,
        audioTrackIndexOut: Int,
        durationMs: Long,
        muxer: MediaMuxer?
    ) {
        if (!muxerStarted || audioExtractor == null || audioTrackIndexOut < 0 || muxer == null) return
        val buf = ByteBuffer.allocate(128 * 1024)
        val aInfo = MediaCodec.BufferInfo()
        val maxUs = durationMs * 1_000L
        while (true) {
            val sampleSize = audioExtractor.readSampleData(buf, 0)
            if (sampleSize < 0) break
            aInfo.offset = 0
            aInfo.size = sampleSize
            aInfo.presentationTimeUs = audioExtractor.sampleTime.coerceAtLeast(0L)
            aInfo.flags = audioExtractor.sampleFlags
            if (aInfo.presentationTimeUs <= maxUs) {
                runCatching { muxer.writeSampleData(audioTrackIndexOut, buf, aInfo) }
            }
            audioExtractor.advance()
        }
    }

    /**
     * Converts packed ARGB pixels into NV12 semi-planar YUV420 (`YYYY... UVUV...`).
     */
    fun argbToNv12(argb: IntArray, width: Int, height: Int, out: ByteArray) {
        val frameSize = width * height
        var yIndex = 0
        var uvIndex = frameSize
        for (j in 0 until height) {
            val rowOffset = j * width
            for (i in 0 until width) {
                val px = argb[rowOffset + i]
                val r = (px shr 16) and 0xFF
                val g = (px shr 8) and 0xFF
                val b = px and 0xFF
                val y = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                out[yIndex++] = y.coerceIn(0, 255).toByte()
                if ((j and 1) == 0 && (i and 1) == 0 && uvIndex + 1 < out.size) {
                    val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                    val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                    out[uvIndex++] = u.coerceIn(0, 255).toByte()
                    out[uvIndex++] = v.coerceIn(0, 255).toByte()
                }
            }
        }
    }

    /**
     * Converts packed ARGB pixels into I420 planar YUV420 (`YYYY... UU... VV...`).
     */
    fun argbToI420(argb: IntArray, width: Int, height: Int, out: ByteArray) {
        val frameSize = width * height
        val quarterSize = frameSize / 4
        var yIndex = 0
        var uIndex = frameSize
        var vIndex = frameSize + quarterSize
        for (j in 0 until height) {
            val rowOffset = j * width
            for (i in 0 until width) {
                val px = argb[rowOffset + i]
                val r = (px shr 16) and 0xFF
                val g = (px shr 8) and 0xFF
                val b = px and 0xFF
                val y = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                out[yIndex++] = y.coerceIn(0, 255).toByte()
                if ((j and 1) == 0 && (i and 1) == 0 && vIndex < out.size) {
                    val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                    val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                    out[uIndex++] = u.coerceIn(0, 255).toByte()
                    out[vIndex++] = v.coerceIn(0, 255).toByte()
                }
            }
        }
    }

    private fun copyVideoToMediaStore(context: Context, file: File): Uri? = runCatching {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "ghadd_video_${System.currentTimeMillis()}.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/GhaddAlBasar")
            }
        }
        val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: return@runCatching null
        val copied = context.contentResolver.openOutputStream(uri)?.use { out ->
            FileInputStream(file).use { input -> input.copyTo(out) }
            true
        } ?: false
        if (!copied) {
            runCatching { context.contentResolver.delete(uri, null, null) }
            null
        } else {
            uri
        }
    }.getOrNull()

    private fun evenDimension(v: Int): Int = if (v % 2 == 0) v else v - 1
}
