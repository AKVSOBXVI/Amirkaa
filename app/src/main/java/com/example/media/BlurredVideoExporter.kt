package com.example.media

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaCodecInfo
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
 * Exports a continuous MP4 video with the unified Media Mode soft warm earthy/grayish-brown
 * feathered organic facial mask rendered smoothly across every frame using [interpolateVideoMasks],
 * preserving the original audio track when available, and saving locally to `Movies/GhaddAlBasar`.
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
        onProgress: (Int) -> Unit = {}
    ): Boolean {
        val outDir = File(context.cacheDir, "processed").apply { mkdirs() }
        val tempOut = File(outDir, "ghadd_video_out_${System.currentTimeMillis()}.mp4")
        return try {
            val encoded = encodeBlurredMp4(
                context = context,
                sourceUri = sourceUri,
                outputFile = tempOut,
                timeline = timeline,
                blurStyle = blurStyle,
                intensity = intensity,
                grayscale = grayscale,
                onProgress = onProgress
            )
            if (!encoded || !tempOut.exists() || tempOut.length() <= 0L) {
                return false
            }
            copyVideoToMediaStore(context, tempOut)
        } finally {
            runCatching { if (tempOut.exists()) tempOut.delete() }
        }
    }

    private fun encodeBlurredMp4(
        context: Context,
        sourceUri: Uri,
        outputFile: File,
        timeline: List<VideoTrackedKeyframe>,
        blurStyle: BlurStyle,
        intensity: Float,
        grayscale: Boolean,
        onProgress: (Int) -> Unit
    ): Boolean {
        val retriever = MediaMetadataRetriever()
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var audioExtractor: MediaExtractor? = null
        var muxerStarted = false

        return try {
            retriever.setDataSource(context, sourceUri)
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

            val fps = if (durationMs <= 12_000L) 15 else 12
            val frameStepMs = (1_000L / fps).coerceAtLeast(40L)
            val totalFrames = (durationMs / frameStepMs).toInt().coerceIn(1, 360)
            val bitRate = (outW * outH * 4).coerceIn(800_000, 3_500_000)

            val format = MediaFormat.createVideoFormat(MIME_AVC, outW, outH).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }

            encoder = MediaCodec.createEncoderByType(MIME_AVC)
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val inputSurface = encoder.createInputSurface()
            encoder.start()

            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            // Inspect original audio track to preserve sound seamlessly when possible.
            var audioTrackIndexIn = -1
            var audioFormat: MediaFormat? = null
            runCatching {
                val ex = MediaExtractor()
                ex.setDataSource(context, sourceUri, null)
                for (i in 0 until ex.trackCount) {
                    val tf = ex.getTrackFormat(i)
                    val mime = tf.getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime.startsWith("audio/")) {
                        audioTrackIndexIn = i
                        audioFormat = tf
                        ex.selectTrack(i)
                        break
                    }
                }
                if (audioTrackIndexIn >= 0) {
                    audioExtractor = ex
                } else {
                    ex.release()
                }
            }

            var videoTrackIndexOut = -1
            var audioTrackIndexOut = -1
            val bufferInfo = MediaCodec.BufferInfo()
            val dstRect = Rect(0, 0, outW, outH)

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
                                encodedData.position(bufferInfo.offset)
                                encodedData.limit(bufferInfo.offset + bufferInfo.size)
                                muxer.writeSampleData(videoTrackIndexOut, encodedData, bufferInfo)
                            }
                        }
                        encoder.releaseOutputBuffer(outIdx, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    }
                }
            }

            for (frameIdx in 0 until totalFrames) {
                val tMs = (frameIdx * frameStepMs).coerceAtMost(durationMs)
                val raw = retriever.getFrameAtTime(tMs * 1_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: retriever.getFrameAtTime(tMs * 1_000L, MediaMetadataRetriever.OPTION_CLOSEST)
                    ?: continue
                val (groups, _) = interpolateVideoMasks(timeline, tMs)
                val blurredFrame = if (groups.isNotEmpty()) {
                    BlurRenderer.renderGroupedMasks(
                        source = raw,
                        groups = groups,
                        style = blurStyle,
                        intensity = intensity,
                        grayscale = grayscale,
                        renderMode = BlurRenderMode.MEDIATOR_CONTOUR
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
                val pct = (((frameIdx + 1) * 100f) / totalFrames.toFloat()).roundToInt().coerceIn(1, 98)
                onProgress(pct)
            }

            drainEncoder(endOfStream = true)

            // Copy original audio samples seamlessly into the output MP4 container.
            val ex = audioExtractor
            if (muxerStarted && ex != null && audioTrackIndexOut >= 0) {
                val buf = ByteBuffer.allocate(128 * 1024)
                val aInfo = MediaCodec.BufferInfo()
                while (true) {
                    val sampleSize = ex.readSampleData(buf, 0)
                    if (sampleSize < 0) break
                    aInfo.offset = 0
                    aInfo.size = sampleSize
                    aInfo.presentationTimeUs = ex.sampleTime
                    aInfo.flags = ex.sampleFlags
                    if (aInfo.presentationTimeUs <= durationMs * 1_000L) {
                        muxer.writeSampleData(audioTrackIndexOut, buf, aInfo)
                    }
                    ex.advance()
                }
            }
            onProgress(100)
            muxerStarted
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

    private fun copyVideoToMediaStore(context: Context, file: File): Boolean = runCatching {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "ghadd_video_${System.currentTimeMillis()}.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/GhaddAlBasar")
            }
        }
        val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: return@runCatching false
        context.contentResolver.openOutputStream(uri)?.use { out ->
            FileInputStream(file).use { input -> input.copyTo(out) }
        } ?: return@runCatching false
        true
    }.getOrDefault(false)

    private fun evenDimension(v: Int): Int = if (v % 2 == 0) v else v - 1
}
