package com.vivolive.translator.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.vivolive.translator.R
import com.vivolive.translator.config.AppPrefs
import com.vivolive.translator.config.EngineType
import com.vivolive.translator.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: AppPrefs

    private val pickVideoLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) {
                runCatching {
                    contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
                val intent = Intent(this, PlayerActivity::class.java).apply {
                    putExtra(PlayerActivity.EXTRA_VIDEO_URI, uri.toString())
                }
                startActivity(intent)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = AppPrefs(this)

        binding.btnPickVideo.setOnClickListener {
            pickVideoLauncher.launch(arrayOf("video/*"))
        }

        binding.btnOpenSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
    }

    override fun onResume() {
        super.onResume()
        refreshStatusUi()
    }

    private fun refreshStatusUi() {
        val hasKey = prefs.hasValidKey()
        if (hasKey) {
            binding.tvStatusBadge.setText(R.string.ready_hint)
            binding.tvStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.status_ok))
        } else {
            binding.tvStatusBadge.setText(R.string.missing_key_hint)
            binding.tvStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.status_warn))
        }

        val engineName = when (prefs.engineType) {
            EngineType.GROQ -> "Groq (Whisper Turbo + ${prefs.groqLlmModel})"
            EngineType.GEMINI -> "Google Gemini (${prefs.geminiModel})"
        }
        val lookaheadSec = prefs.chunkDurationSec * prefs.lookaheadChunks
        binding.tvEngineSummary.text =
            "المحرك الحالي: $engineName\nالاستباق الزمني: $lookaheadSec ثانية | حجم الخط: ${prefs.subtitleSizeSp.toInt()}"
    }
}