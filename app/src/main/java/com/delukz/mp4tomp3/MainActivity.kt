package com.delukz.mp4tomp3

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : ComponentActivity() {

    private lateinit var infoText: TextView
    private lateinit var statusText: TextView
    private lateinit var progress: ProgressBar
    private lateinit var pickBtn: Button
    private lateinit var convertBtn: Button
    private lateinit var cancelBtn: Button
    private lateinit var openBtn: Button
    private lateinit var shareBtn: Button
    private lateinit var bitrateSpinner: Spinner

    private val queue = mutableListOf<Pair<Uri, VideoInfo>>()
    private var lastResult: ConvertResult? = null
    private val cancelled = AtomicBoolean(false)
    private val executor = Executors.newSingleThreadExecutor()
    @Volatile private var converting = false

    private val picker = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) addFiles(uris)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        val uri: Uri? = when (intent?.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri
            else -> null
        }
        if (uri != null) addFiles(listOf(uri))
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun bigButton(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        textSize = 18f
        setPadding(dp(16), dp(16), dp(16), dp(16))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) }
        setOnClickListener { onClick() }
    }

    private fun label(text: String, size: Float = 16f) = TextView(this).apply {
        this.text = text; textSize = size; setTextColor(Color.WHITE)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) }
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#121212"))
            // Safe-area padding clear of status/nav bars.
            setPadding(dp(20), dp(48), dp(20), dp(48))
        }
        root.addView(label("MP4 to MP3", 28f).apply { gravity = Gravity.CENTER })
        root.addView(label("Pick a video, choose quality, convert. MP3 saves to Music/MP4toMP3.", 14f))

        pickBtn = bigButton("📂  Pick Video(s)") {
            picker.launch(arrayOf("video/*", "audio/*"))
        }
        root.addView(pickBtn)

        infoText = label("No file picked yet.")
        root.addView(infoText)

        root.addView(label("MP3 bitrate:"))
        bitrateSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                Mp3Encoder.BITRATES.map { "$it kbps" }
            )
            setSelection(1) // 192 kbps default
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(56)
            ).apply { topMargin = dp(6) }
            setBackgroundColor(Color.parseColor("#2A2A2A"))
        }
        root.addView(bitrateSpinner)

        convertBtn = bigButton("🎵  Convert to MP3") { startConvert() }
        convertBtn.isEnabled = false
        root.addView(convertBtn)

        cancelBtn = bigButton("✖  Cancel") { cancelled.set(true) }
        cancelBtn.visibility = View.GONE
        root.addView(cancelBtn)

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000; progress = 0; visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(24)
            ).apply { topMargin = dp(14) }
        }
        root.addView(progress)

        statusText = label("")
        root.addView(statusText)

        openBtn = bigButton("▶  Open MP3") {
            lastResult?.let {
                startActivity(Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(it.uri, "audio/mpeg")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                })
            }
        }
        openBtn.visibility = View.GONE
        root.addView(openBtn)

        shareBtn = bigButton("↗  Share MP3") {
            lastResult?.let {
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                    type = "audio/mpeg"
                    putExtra(Intent.EXTRA_STREAM, it.uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }, "Share MP3"))
            }
        }
        shareBtn.visibility = View.GONE
        root.addView(shareBtn)

        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun addFiles(uris: List<Uri>) {
        statusText.text = "Reading file info…"
        executor.execute {
            val added = mutableListOf<Pair<Uri, VideoInfo>>()
            val errors = mutableListOf<String>()
            for (uri in uris) {
                runCatching {
                    runCatching {
                        contentResolver.takePersistableUriPermission(
                            uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                        )
                    }
                    added += uri to Converter.probe(this, uri)
                }.onFailure { errors += "${uri.lastPathSegment}: ${it.message}" }
            }
            runOnUiThread {
                queue.clear(); queue.addAll(added)
                infoText.text = if (added.isEmpty()) "No readable file picked."
                else added.joinToString("\n\n") { (_, i) ->
                    buildString {
                        append("🎬 ${i.name}\n")
                        append("Size: ${Names.humanSize(i.sizeBytes)}   Length: ${Names.humanDuration(i.durationUs)}\n")
                        if (i.audioMime == null) append("⚠ No audio track found")
                        else append("Audio: ${i.audioMime}  ${i.sampleRate} Hz  ${i.channels} ch")
                    }
                }
                convertBtn.isEnabled = added.any { it.second.audioMime != null } && !converting
                statusText.text = errors.joinToString("\n")
            }
        }
    }

    private fun startConvert() {
        if (converting || queue.isEmpty()) return
        val bitrate = Mp3Encoder.BITRATES[bitrateSpinner.selectedItemPosition]
        val jobs = queue.toList()
        converting = true
        cancelled.set(false)
        convertBtn.isEnabled = false; pickBtn.isEnabled = false
        cancelBtn.visibility = View.VISIBLE
        progress.visibility = View.VISIBLE; progress.progress = 0
        openBtn.visibility = View.GONE; shareBtn.visibility = View.GONE

        executor.execute {
            var doneCount = 0
            var lastError: String? = null
            for ((index, job) in jobs.withIndex()) {
                if (cancelled.get()) break
                val (uri, info) = job
                runOnUiThread {
                    statusText.text = "Converting ${index + 1}/${jobs.size}: ${info.name} @ $bitrate kbps…"
                }
                try {
                    val result = Converter.convert(this, uri, info, bitrate, cancelled) { frac ->
                        runOnUiThread {
                            progress.progress =
                                (((index + frac) / jobs.size) * 1000).toInt()
                        }
                    }
                    lastResult = result
                    doneCount++
                } catch (e: ConvertCancelled) {
                    lastError = "Cancelled."
                    break
                } catch (e: Exception) {
                    lastError = "${info.name}: ${e.message}"
                }
            }
            runOnUiThread {
                converting = false
                cancelBtn.visibility = View.GONE
                pickBtn.isEnabled = true
                convertBtn.isEnabled = queue.isNotEmpty()
                progress.progress = if (doneCount == jobs.size) 1000 else progress.progress
                statusText.text = when {
                    cancelled.get() -> "Cancelled. ${doneCount} file(s) finished before cancel."
                    lastError != null && doneCount == 0 -> "❌ $lastError"
                    lastError != null -> "Done $doneCount/${jobs.size}. ⚠ $lastError"
                    else -> "✅ Done! ${lastResult?.name} (${Names.humanSize(lastResult?.sizeBytes ?: -1)})" +
                        if (jobs.size > 1) " — $doneCount files in Music/MP4toMP3" else " saved to Music/MP4toMP3"
                }
                if (lastResult != null && doneCount > 0) {
                    openBtn.visibility = View.VISIBLE
                    shareBtn.visibility = View.VISIBLE
                }
            }
        }
    }
}
