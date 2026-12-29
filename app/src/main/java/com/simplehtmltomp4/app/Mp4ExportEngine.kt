package com.simplehtmltomp4.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.StatFs
import android.view.View
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Incremental frame-by-frame HTML -> H.264 MP4 export engine.
 * Uses Android WebView + MediaCodec + MediaMuxer.
 */
class Mp4ExportEngine(private val context: Context) {

    data class ExportConfig(
        val html: String,
        val width: Int,
        val height: Int,
        val fps: Int = 30,
        val durationSeconds: Double,
        val bitrate: Int = 8_000_000
    )

    interface Listener {
        fun onProgress(percent: Int, renderedFrames: Int, totalFrames: Int, status: String)
        fun onCompleted(outputFile: File)
        fun onError(message: String)
        fun onCancelled()
    }

    private val cancelled = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())

    fun cancel() {
        cancelled.set(true)
    }

    suspend fun export(config: ExportConfig, listener: Listener) {
        cancelled.set(false)

        if (config.html.isBlank()) {
            listener.onError("HTML code is empty.")
            return
        }
        if (config.durationSeconds <= 0.0) {
            listener.onError("Animation duration must be greater than 0 seconds.")
            return
        }

        // Storage check (at least 50 MB free in cacheDir)
        if (!hasEnoughStorage(50L * 1024L * 1024L)) {
            listener.onError("Insufficient storage space. Free up at least 50 MB and try again.")
            return
        }

        val width = (config.width / 2) * 2
        val height = (config.height / 2) * 2
        val totalFrames = (config.durationSeconds * config.fps).toInt().coerceAtLeast(1)

        val tempFile = File(context.cacheDir, "export_${System.currentTimeMillis()}.mp4")
        val wakeLock = acquireWakeLock()

        var webView: WebView? = null
        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var trackIndex = -1
        var frameBitmap: Bitmap? = null
        var argbPixels: IntArray? = null
        var yuvBuffer: ByteArray? = null

        try {
            withContext(Dispatchers.Main) {
                listener.onProgress(0, 0, totalFrames, "Initializing renderer…")
                webView = createOffscreenWebView(width, height)
                loadHtmlAndWait(webView!!, DeterministicBridge.wrapHtml(config.html))
                evaluateJs(webView!!, "window.__SH2M_resetToZero && window.__SH2M_resetToZero();")
            }

            if (cancelled.get()) throw CancellationException()

            // Choose H.264 encoder
            val encoderInfo = findAvcEncoder()
                ?: throw IllegalStateException("No compatible H.264 video encoder found on this device.")

            val colorFormat = selectColorFormat(encoderInfo)
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat)
                setInteger(MediaFormat.KEY_BIT_RATE, config.bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, config.fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }

            val activeCodec = MediaCodec.createByCodecName(encoderInfo.name).also {
                codec = it
                it.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                it.start()
            }

            val activeMuxer = MediaMuxer(tempFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).also {
                muxer = it
            }

            val bufferInfo = MediaCodec.BufferInfo()
            val activeBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
                frameBitmap = it
            }
            val canvas = Canvas(activeBitmap)
            val pixels = IntArray(width * height).also { argbPixels = it }
            val yuv = ByteArray(width * height * 3 / 2).also { yuvBuffer = it }

            val frameDurationUs = 1_000_000L / config.fps
            val isSemiPlanar = colorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar

            withContext(Dispatchers.Default) {
                for (frameIdx in 0 until totalFrames) {
                    if (cancelled.get()) throw CancellationException()

                    val timeSec = frameIdx.toDouble() / config.fps.toDouble()

                    // Step animation & capture frame on main thread
                    withContext(Dispatchers.Main) {
                        val wv = webView ?: throw IllegalStateException("WebView disposed.")
                        evaluateJs(wv, "window.__SH2M_renderAt && window.__SH2M_renderAt($timeSec);")
                        canvas.drawColor(Color.BLACK)
                        wv.draw(canvas)
                    }

                    // Convert ARGB -> YUV420 (NV12 or I420)
                    activeBitmap.getPixels(pixels, 0, width, 0, 0, width, height)
                    encodeArgbToYuv420(pixels, yuv, width, height, isSemiPlanar)

                    // Feed input buffer to MediaCodec
                    val inputIndex = activeCodec.dequeueInputBuffer(10_000)
                    if (inputIndex >= 0) {
                        val inputBuffer: ByteBuffer? = activeCodec.getInputBuffer(inputIndex)
                        inputBuffer?.clear()
                        inputBuffer?.put(yuv, 0, yuv.size.coerceAtMost(inputBuffer.capacity()))
                        val ptsUs = frameIdx * frameDurationUs
                        activeCodec.queueInputBuffer(inputIndex, 0, yuv.size, ptsUs, 0)
                    }

                    // Drain available encoded frames
                    drainEncoder(activeCodec, activeMuxer, bufferInfo, false,
                        onFormatChanged = { newFormat ->
                            if (!muxerStarted) {
                                trackIndex = activeMuxer.addTrack(newFormat)
                                activeMuxer.start()
                                muxerStarted = true
                            }
                        },
                        getTrackIndex = { trackIndex },
                        isMuxerStarted = { muxerStarted }
                    )

                    val rendered = frameIdx + 1
                    val pct = ((rendered * 100.0) / totalFrames).toInt().coerceIn(0, 99)
                    withContext(Dispatchers.Main) {
                        listener.onProgress(pct, rendered, totalFrames, "Rendering frame $rendered / $totalFrames")
                    }
                }

                // Signal end of stream
                val eosIndex = activeCodec.dequeueInputBuffer(10_000)
                if (eosIndex >= 0) {
                    val ptsUs = totalFrames * frameDurationUs
                    activeCodec.queueInputBuffer(eosIndex, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                }

                drainEncoder(activeCodec, activeMuxer, bufferInfo, true,
                    onFormatChanged = { newFormat ->
                        if (!muxerStarted) {
                            trackIndex = activeMuxer.addTrack(newFormat)
                            activeMuxer.start()
                            muxerStarted = true
                        }
                    },
                    getTrackIndex = { trackIndex },
                    isMuxerStarted = { muxerStarted }
                )
            }

            if (cancelled.get()) throw CancellationException()

            // Finalize MP4
            if (muxerStarted) {
                activeMuxer.stop()
            }
            activeMuxer.release()
            muxer = null

            activeCodec.stop()
            activeCodec.release()
            codec = null

            withContext(Dispatchers.Main) {
                listener.onProgress(100, totalFrames, totalFrames, "Finalizing MP4…")
                listener.onCompleted(tempFile)
            }
        } catch (_: CancellationException) {
            tempFile.delete()
            withContext(Dispatchers.Main) {
                listener.onCancelled()
            }
        } catch (t: Throwable) {
            tempFile.delete()
            withContext(Dispatchers.Main) {
                listener.onError(t.localizedMessage ?: "MP4 export failed unexpectedly.")
            }
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            try { if (muxerStarted) muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            frameBitmap?.recycle()
            argbPixels = null
            yuvBuffer = null
            withContext(Dispatchers.Main) {
                try {
                    webView?.stopLoading()
                    webView?.destroy()
                } catch (_: Exception) {}
            }
            try {
                if (wakeLock.isHeld) wakeLock.release()
            } catch (_: Exception) {}
        }
    }

    private fun drainEncoder(
        codec: MediaCodec,
        muxer: MediaMuxer,
        bufferInfo: MediaCodec.BufferInfo,
        endOfStream: Boolean,
        onFormatChanged: (MediaFormat) -> Unit,
        getTrackIndex: () -> Int,
        isMuxerStarted: () -> Boolean
    ) {
        val timeoutUs = if (endOfStream) 10_000L else 0L
        var loops = 0
        while (loops < 100) {
            loops++
            val status = codec.dequeueOutputBuffer(bufferInfo, timeoutUs)
            when {
                status == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) return
                }
                status == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    onFormatChanged(codec.outputFormat)
                }
                status >= 0 -> {
                    val encodedData = codec.getOutputBuffer(status)
                    if (encodedData != null && bufferInfo.size > 0 && isMuxerStarted()) {
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            encodedData.position(bufferInfo.offset)
                            encodedData.limit(bufferInfo.offset + bufferInfo.size)
                            muxer.writeSampleData(getTrackIndex(), encodedData, bufferInfo)
                        }
                    }
                    codec.releaseOutputBuffer(status, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        return
                    }
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createOffscreenWebView(width: Int, height: Int): WebView {
        return WebView(context).apply {
            setBackgroundColor(Color.BLACK)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            val widthSpec = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
            val heightSpec = View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
            measure(widthSpec, heightSpec)
            layout(0, 0, width, height)
        }
    }

    private suspend fun loadHtmlAndWait(webView: WebView, html: String) =
        suspendCancellableCoroutine<Unit> { cont ->
            var resumed = false
            webView.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    if (!resumed) {
                        resumed = true
                        // Give CSS/SVG/Canvas a brief moment to initialize
                        mainHandler.postDelayed({
                            if (cont.isActive) cont.resume(Unit)
                        }, 300)
                    }
                }
            }
            webView.loadDataWithBaseURL("https://local.animation/", html, "text/html", "utf-8", null)
        }

    private suspend fun evaluateJs(webView: WebView, script: String): String =
        suspendCancellableCoroutine { cont ->
            webView.evaluateJavascript(script) { value ->
                if (cont.isActive) cont.resume(value ?: "")
            }
        }

    private fun findAvcEncoder(): MediaCodecInfo? {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        var fallback: MediaCodecInfo? = null
        for (info in list.codecInfos) {
            if (!info.isEncoder) continue
            if (!info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) }) continue
            val isSoftware = info.name.startsWith("OMX.google.", ignoreCase = true) ||
                info.name.startsWith("c2.android.", ignoreCase = true)
            if (!isSoftware) return info
            if (fallback == null) fallback = info
        }
        return fallback
    }

    private fun selectColorFormat(info: MediaCodecInfo): Int {
        val caps = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val preferred = listOf(
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
        )
        for (fmt in preferred) {
            if (caps.colorFormats.contains(fmt)) return fmt
        }
        return caps.colorFormats.firstOrNull()
            ?: MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
    }

    private fun encodeArgbToYuv420(argb: IntArray, yuv: ByteArray, width: Int, height: Int, semiPlanar: Boolean) {
        val frameSize = width * height
        var yIndex = 0
        var uvIndex = frameSize
        var index = 0

        for (j in 0 until height) {
            for (i in 0 until width) {
                val c = argb[index]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF

                val y = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                yuv[yIndex++] = y.coerceIn(0, 255).toByte()

                if (j % 2 == 0 && i % 2 == 0 && uvIndex + 1 < yuv.size) {
                    val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                    val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                    if (semiPlanar) {
                        yuv[uvIndex++] = u.coerceIn(0, 255).toByte()
                        yuv[uvIndex++] = v.coerceIn(0, 255).toByte()
                    } else {
                        val uPos = frameSize + (j / 2) * (width / 2) + (i / 2)
                        val vPos = frameSize + frameSize / 4 + (j / 2) * (width / 2) + (i / 2)
                        if (uPos < yuv.size) yuv[uPos] = u.coerceIn(0, 255).toByte()
                        if (vPos < yuv.size) yuv[vPos] = v.coerceIn(0, 255).toByte()
                    }
                }
                index++
            }
        }
    }

    private fun hasEnoughStorage(minBytes: Long): Boolean {
        return try {
            val stat = StatFs(context.cacheDir.absolutePath)
            stat.availableBlocksLong * stat.blockSizeLong >= minBytes
        } catch (_: Exception) {
            true
        }
    }

    private fun acquireWakeLock(): PowerManager.WakeLock {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SimpleHtmlToMp4::ExportWakeLock").apply {
            acquire(30 * 60 * 1000L) // max 30 min safety timeout
        }
    }
}
