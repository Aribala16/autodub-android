package com.autodub.player.ui

import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.autodub.player.databinding.ActivityMainBinding
import com.autodub.player.dub.AndroidAutoDubEngine
import com.autodub.player.player.DualAudioDubManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var dubManager: DualAudioDubManager
    private lateinit var dubEngine: AndroidAutoDubEngine

    private var selectedVideoUri: Uri? = null
    private var dubJob: Job? = null

    private val openVideoLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            loadVideoUri(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        dubManager = DualAudioDubManager(this)
        dubEngine = AndroidAutoDubEngine(this)
        binding.playerView.player = dubManager.videoPlayer

        setupLanguageSpinner()
        setupControls()

        intent?.data?.let { loadVideoUri(it) }
    }

    private fun setupLanguageSpinner() {
        val names = AndroidAutoDubEngine.LANGUAGES.map { it.displayName }
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, names)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        binding.spinnerLanguage.adapter = adapter
    }

    private fun setupControls() {
        binding.btnOpenVideo.setOnClickListener {
            openVideoLauncher.launch(arrayOf("video/*", "audio/*"))
        }

        binding.btnGenerateDub.setOnClickListener {
            startAutoDub()
        }

        binding.switchDubActive.setOnCheckedChangeListener { _, isChecked ->
            dubManager.setDubMode(enabled = isChecked, duck = binding.switchDuckOriginal.isChecked)
        }

        binding.switchDuckOriginal.setOnCheckedChangeListener { _, isChecked ->
            dubManager.setDubMode(enabled = binding.switchDubActive.isChecked, duck = isChecked)
        }

        // Sync offset slider: 0..100 mapped to -5.0s .. +5.0s (50 = 0.0s)
        binding.seekSyncOffset.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val offsetSec = (progress - 50) / 10.0f
                binding.tvSyncOffset.text = String.format(Locale.US, "Sync: %+.1fs", offsetSec)
                dubManager.setSyncOffsetSeconds(offsetSec)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
    }

    private fun loadVideoUri(uri: Uri) {
        dubJob?.cancel()
        selectedVideoUri = uri
        binding.switchDubActive.isChecked = false
        binding.switchDubActive.isEnabled = false
        binding.tvStatus.text = "Loaded: ${uri.lastPathSegment ?: "Media"}"
        dubManager.loadMedia(uri)
    }

    private fun startAutoDub() {
        val uri = selectedVideoUri
        if (uri == null) {
            Toast.makeText(this, "Select a video file first", Toast.LENGTH_SHORT).show()
            return
        }

        val lang = AndroidAutoDubEngine.LANGUAGES[binding.spinnerLanguage.selectedItemPosition]
        binding.btnGenerateDub.isEnabled = false
        binding.progressBar.visibility = View.VISIBLE
        binding.progressBar.progress = 5

        dubJob?.cancel()
        dubJob = lifecycleScope.launch {
            try {
                val result = dubEngine.generateDub(uri, lang) { pct, msg ->
                    runOnUiThread {
                        binding.progressBar.progress = pct
                        binding.tvStatus.text = msg
                    }
                }
                dubManager.attachDubTrack(result.dubWavFile, result.srtFile, enableNow = true)
                binding.switchDubActive.isEnabled = true
                binding.switchDubActive.isChecked = true
                binding.tvStatus.text = "Auto-Dub active (${lang.displayName})"
            } catch (e: Exception) {
                binding.tvStatus.text = "Auto-Dub failed"
                Toast.makeText(this@MainActivity, e.message ?: "Error", Toast.LENGTH_LONG).show()
            } finally {
                binding.btnGenerateDub.isEnabled = true
                binding.progressBar.visibility = View.GONE
            }
        }
    }

    override fun onStop() {
        super.onStop()
        dubManager.videoPlayer.pause()
    }

    override fun onDestroy() {
        super.onDestroy()
        dubJob?.cancel()
        dubManager.release()
    }
}
