package com.simplehtmltomp4.app

import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.lifecycle.lifecycleScope
import com.simplehtmltomp4.app.databinding.ActivityMainBinding
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var exportEngine: Mp4ExportEngine? = null
    private var detectedDurationSec: Double = 0.0
    private var detectedAspectRatio: String = "16:9"
    private var currentRawHtml: String = ""

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupPreviewWebView()
        setupButtons()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupPreviewWebView() {
        binding.previewWebView.apply {
            setBackgroundColor(Color.BLACK)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                    if (consoleMessage?.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                        showMessage("JS Error: ${consoleMessage.message()}")
                    }
                    return true
                }
            }
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    // Inspect animation duration and aspect ratio after load
                    view?.postDelayed({ inspectAnimation() }, 400)
                }
            }
        }
    }

    private fun setupButtons() {
        binding.btnPaste.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = clipboard.primaryClip
            if (clip != null && clip.itemCount > 0) {
                val text = clip.getItemAt(0).coerceToText(this).toString()
                binding.codeEditor.setText(text)
                binding.codeEditor.setSelection(text.length)
            } else {
                showMessage("Clipboard is empty.")
            }
        }

        binding.btnSelectAll.setOnClickListener {
            binding.codeEditor.requestFocus()
            binding.codeEditor.selectAll()
        }

        binding.btnClear.setOnClickListener {
            binding.codeEditor.text?.clear()
            binding.previewWebView.loadUrl("about:blank")
            detectedDurationSec = 0.0
            currentRawHtml = ""
            binding.manualDurationContainer.visibility = View.GONE
            binding.tvDetectionStatus.text = "Press RUN to load and inspect animation."
            hideMessage()
        }

        binding.btnRun.setOnClickListener {
            hideMessage()
            val raw = binding.codeEditor.text?.toString()?.trim().orEmpty()
            if (raw.isEmpty()) {
                showMessage("Please paste HTML, CSS, or JavaScript code first.")
                return@setOnClickListener
            }
            currentRawHtml = raw
            binding.tvDetectionStatus.text = "Loading preview…"
            val wrapped = DeterministicBridge.wrapHtml(raw)
            binding.previewWebView.loadDataWithBaseURL("https://local.animation/", wrapped, "text/html", "utf-8", null)
        }

        binding.btnRestart.setOnClickListener {
            if (currentRawHtml.isEmpty()) {
                showMessage("Nothing to restart. Press RUN first.")
                return@setOnClickListener
            }
            val wrapped = DeterministicBridge.wrapHtml(currentRawHtml)
            binding.previewWebView.loadDataWithBaseURL("https://local.animation/", wrapped, "text/html", "utf-8", null)
        }

        binding.btnExport.setOnClickListener {
            startExport()
        }

        binding.btnCancelExport.setOnClickListener {
            exportEngine?.cancel()
            binding.tvExportStatus.text = "Cancelling…"
        }
    }

    private fun inspectAnimation() {
        binding.previewWebView.evaluateJavascript("window.__SH2M_inspect && window.__SH2M_inspect();") { rawJson ->
            if (rawJson.isNullOrBlank() || rawJson == "null") {
                detectedDurationSec = 0.0
                binding.manualDurationContainer.visibility = View.VISIBLE
                binding.tvDetectionStatus.text = "Could not inspect animation automatically."
                return@evaluateJavascript
            }
            try {
                // evaluateJavascript returns a JSON-quoted string
                val unquoted = JSONObject("{\"v\":$rawJson}").getString("v")
                val obj = JSONObject(unquoted)
                detectedDurationSec = obj.optDouble("duration", 0.0)
                val source = obj.optString("source", "none")
                detectedAspectRatio = obj.optString("aspectRatio", "16:9")
                val hasRenderAt = obj.optBoolean("hasRenderAt", false)

                applyAspectRatio(detectedAspectRatio)

                if (detectedDurationSec > 0.0) {
                    binding.manualDurationContainer.visibility = View.GONE
                    val modeText = if (hasRenderAt) "Deterministic (renderAt)" else "Controlled timeline"
                    binding.tvDetectionStatus.text =
                        "Detected: ${detectedDurationSec}s ($source) · $modeText"
                } else {
                    binding.manualDurationContainer.visibility = View.VISIBLE
                    binding.tvDetectionStatus.text =
                        "Duration not detected automatically. Enter duration below."
                }

                val errors = obj.optJSONArray("errors")
                if (errors != null && errors.length() > 0) {
                    showMessage("JavaScript warning: ${errors.getString(0)}")
                }
            } catch (e: Exception) {
                detectedDurationSec = 0.0
                binding.manualDurationContainer.visibility = View.VISIBLE
                binding.tvDetectionStatus.text = "Could not detect duration. Enter seconds below."
            }
        }
    }

    private fun applyAspectRatio(ratio: String) {
        val params = binding.previewWebView.layoutParams as ConstraintLayout.LayoutParams
        params.dimensionRatio = when (ratio) {
            "9:16" -> "9:16"
            "1:1" -> "1:1"
            else -> "16:9"
        }
        binding.previewWebView.layoutParams = params

        val resLabel = when (ratio) {
            "9:16" -> "9:16 · 1080×1920"
            "1:1" -> "1:1 · 1080×1080"
            else -> "16:9 · 1920×1080"
        }
        binding.aspectRatioBadge.text = resLabel
    }

    private fun resolveTargetResolution(ratio: String): Pair<Int, Int> {
        return when (ratio) {
            "9:16" -> 1080 to 1920
            "1:1" -> 1080 to 1080
            else -> 1920 to 1080
        }
    }

    private fun startExport() {
        hideMessage()
        val html = currentRawHtml.ifEmpty { binding.codeEditor.text?.toString()?.trim().orEmpty() }
        if (html.isEmpty()) {
            showMessage("Please paste HTML animation code and press RUN first.")
            return
        }

        val duration = if (detectedDurationSec > 0.0) {
            detectedDurationSec
        } else {
            val manual = binding.etManualDuration.text?.toString()?.trim()?.toDoubleOrNull()
            if (manual == null || manual <= 0.0) {
                binding.manualDurationContainer.visibility = View.VISIBLE
                showMessage("Please enter a valid animation duration in seconds.")
                return
            }
            manual
        }

        val (width, height) = resolveTargetResolution(detectedAspectRatio)
        val config = Mp4ExportEngine.ExportConfig(
            html = html,
            width = width,
            height = height,
            fps = 30,
            durationSeconds = duration
        )

        setExportUiActive(true)
        ExportService.start(this, "Preparing MP4 export…")

        val engine = Mp4ExportEngine(this)
        exportEngine = engine

        lifecycleScope.launch {
            engine.export(config, object : Mp4ExportEngine.Listener {
                override fun onProgress(percent: Int, renderedFrames: Int, totalFrames: Int, status: String) {
                    binding.exportProgressBar.progress = percent
                    binding.tvExportPercent.text = "$percent%"
                    binding.tvExportStatus.text = status
                    ExportService.update(this@MainActivity, percent, status)
                }

                override fun onCompleted(outputFile: File) {
                    val saved = GallerySaver.saveVideoToGallery(this@MainActivity, outputFile)
                    outputFile.delete()
                    ExportService.stop(this@MainActivity)
                    setExportUiActive(false)
                    if (saved.success) {
                        showMessage("Saved to Gallery: Movies/SimpleHtmlToMp4/${saved.displayName}")
                    } else {
                        showMessage("Export created MP4, but failed to save to Gallery: ${saved.error}")
                    }
                }

                override fun onError(message: String) {
                    ExportService.stop(this@MainActivity)
                    setExportUiActive(false)
                    showMessage("Export failed: $message")
                }

                override fun onCancelled() {
                    ExportService.stop(this@MainActivity)
                    setExportUiActive(false)
                    showMessage("Export cancelled.")
                }
            })
        }
    }

    private fun setExportUiActive(active: Boolean) {
        binding.exportProgressContainer.visibility = if (active) View.VISIBLE else View.GONE
        binding.btnExport.isEnabled = !active
        binding.btnRun.isEnabled = !active
        binding.btnRestart.isEnabled = !active
        if (active) {
            binding.exportProgressBar.progress = 0
            binding.tvExportPercent.text = "0%"
            binding.tvExportStatus.text = "Starting export…"
        }
    }

    private fun showMessage(msg: String) {
        binding.tvMessage.text = msg
        binding.tvMessage.visibility = View.VISIBLE
    }

    private fun hideMessage() {
        binding.tvMessage.visibility = View.GONE
    }

    override fun onDestroy() {
        exportEngine?.cancel()
        binding.previewWebView.destroy()
        super.onDestroy()
    }
}
