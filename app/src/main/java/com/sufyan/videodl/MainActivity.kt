package com.sufyan.videodl

import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {

    private lateinit var urlInput: EditText
    private lateinit var downloadButton: Button
    private lateinit var pasteButton: Button
    private lateinit var updateButton: Button
    private lateinit var progressBar: ProgressBar
    private lateinit var statusText: TextView

    private val executor = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean(false)

    @Volatile
    private var engineReady = false

    @Volatile
    private var engineError: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        urlInput = findViewById(R.id.urlInput)
        downloadButton = findViewById(R.id.downloadButton)
        pasteButton = findViewById(R.id.pasteButton)
        updateButton = findViewById(R.id.updateButton)
        progressBar = findViewById(R.id.progressBar)
        statusText = findViewById(R.id.statusText)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        statusText.text = getString(R.string.status_preparing)
        prepareEngine()

        pasteButton.setOnClickListener { pasteFromClipboard() }
        downloadButton.setOnClickListener { startDownload() }
        updateButton.setOnClickListener { updateEngine() }

        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onDestroy() {
        executor.shutdown()
        super.onDestroy()
    }

    private fun prepareEngine() {
        executor.execute {
            try {
                YoutubeDL.getInstance().init(applicationContext)
                FFmpeg.getInstance().init(applicationContext)
                engineReady = true
                runOnUiThread {
                    if (!busy.get()) statusText.text = getString(R.string.status_ready)
                }
            } catch (e: Exception) {
                engineError = e.message ?: e.toString()
                runOnUiThread {
                    statusText.text = getString(R.string.status_engine_failed, engineError ?: "")
                }
            }
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val url = firstUrl(intent.getStringExtra(Intent.EXTRA_TEXT) ?: "")
            if (url != null) {
                urlInput.setText(url)
                startDownload()
            }
        }
    }

    private fun pasteFromClipboard() {
        val manager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = manager.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        val url = firstUrl(text)
        if (url != null) {
            urlInput.setText(url)
        } else {
            Toast.makeText(this, R.string.no_link_in_clipboard, Toast.LENGTH_SHORT).show()
        }
    }

    private fun firstUrl(text: String): String? {
        val match = Regex("""https?://[^\s"'<>]+""").find(text) ?: return null
        return match.value.trimEnd('.', ',', ')', ']', '}', '"', '\'', '>')
    }

    private fun startDownload() {
        val url = urlInput.text?.toString()?.trim().orEmpty()
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            Toast.makeText(this, R.string.invalid_link, Toast.LENGTH_SHORT).show()
            return
        }
        if (!busy.compareAndSet(false, true)) return

        downloadButton.isEnabled = false
        pasteButton.isEnabled = false
        updateButton.isEnabled = false
        progressBar.progress = 0
        statusText.text = getString(R.string.status_starting)

        executor.execute {
            var saved: String? = null
            var failure: String? = null
            try {
                if (!engineReady) {
                    throw IllegalStateException(engineError ?: getString(R.string.engine_not_ready))
                }
                val outDir = File(getExternalFilesDir(null), "downloads")
                if (!outDir.exists()) outDir.mkdirs()
                val before = outDir.list()?.toSet() ?: emptySet()

                val request = YoutubeDLRequest(url)
                request.addOption("-o", File(outDir, "%(title).120B.%(ext)s").absolutePath)
                request.addOption("-f", "bv*[ext=mp4]+ba[ext=m4a]/b[ext=mp4]/bv*+ba/b")
                request.addOption("--merge-output-format", "mp4/mkv")
                request.addOption("--no-mtime")
                request.addOption("--no-playlist")
                request.addOption("--newline")

                YoutubeDL.getInstance().execute(request, PROCESS_ID) { progress, etaSeconds, _ ->
                    val percent = progress.toInt().coerceIn(0, 100)
                    runOnUiThread {
                        progressBar.progress = percent
                        val eta = if (etaSeconds > 0) getString(R.string.eta, etaSeconds) else ""
                        statusText.text = getString(R.string.status_downloading, percent, eta)
                    }
                }

                val produced = outDir.listFiles()
                    ?.filter { it.name !in before && it.isFile }
                    ?.maxByOrNull { it.lastModified() }
                if (produced == null) throw IllegalStateException(getString(R.string.error_no_file))
                saved = publishToDownloads(produced)
                produced.delete()
            } catch (e: Exception) {
                failure = e.message ?: e.toString()
            } finally {
                busy.set(false)
                runOnUiThread {
                    downloadButton.isEnabled = true
                    pasteButton.isEnabled = true
                    updateButton.isEnabled = true
                    val name = saved
                    if (name != null) {
                        progressBar.progress = 100
                        statusText.text = getString(R.string.status_saved, name)
                    } else {
                        progressBar.progress = 0
                        statusText.text = getString(R.string.status_failed, failure ?: "")
                    }
                }
            }
        }
    }

    private fun publishToDownloads(file: File): String {
        val mime = when (file.extension.lowercase()) {
            "mp4" -> "video/mp4"
            "webm" -> "video/webm"
            "mkv" -> "video/x-matroska"
            "m4a" -> "audio/mp4"
            "mp3" -> "audio/mpeg"
            "opus" -> "audio/opus"
            "ogg" -> "audio/ogg"
            else -> "application/octet-stream"
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/VideoDownloader")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = contentResolver.insert(collection, values)
            ?: throw IllegalStateException(getString(R.string.error_save))
        contentResolver.openOutputStream(uri)?.use { output ->
            file.inputStream().use { input -> input.copyTo(output) }
        } ?: throw IllegalStateException(getString(R.string.error_save))
        val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        contentResolver.update(uri, done, null, null)
        return file.name
    }

    private fun updateEngine() {
        if (!busy.compareAndSet(false, true)) return
        updateButton.isEnabled = false
        statusText.text = getString(R.string.status_updating)
        executor.execute {
            var ok = false
            var error: String? = null
            try {
                if (!engineReady) {
                    throw IllegalStateException(engineError ?: getString(R.string.engine_not_ready))
                }
                YoutubeDL.getInstance().updateYoutubeDL(applicationContext, YoutubeDL.UpdateChannel.STABLE)
                ok = true
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            } finally {
                busy.set(false)
                runOnUiThread {
                    updateButton.isEnabled = true
                    statusText.text = if (ok) {
                        getString(R.string.status_updated)
                    } else {
                        getString(R.string.status_update_failed, error ?: "")
                    }
                }
            }
        }
    }

    companion object {
        private const val PROCESS_ID = "video-download"
    }
}
