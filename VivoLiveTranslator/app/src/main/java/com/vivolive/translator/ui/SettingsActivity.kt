package com.vivolive.translator.ui

import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.vivolive.translator.R
import com.vivolive.translator.config.AppPrefs
import com.vivolive.translator.config.EngineType
import com.vivolive.translator.databinding.ActivitySettingsBinding

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var prefs: AppPrefs

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = AppPrefs(this)

        loadCurrentValues()
        setupListeners()
    }

    private fun loadCurrentValues() {
        if (prefs.engineType == EngineType.GROQ) {
            binding.rbGroq.isChecked = true
            showEngineSection(EngineType.GROQ)
        } else {
            binding.rbGemini.isChecked = true
            showEngineSection(EngineType.GEMINI)
        }

        binding.etGroqKey.setText(prefs.groqApiKey)
        binding.etGroqModel.setText(prefs.groqLlmModel)

        binding.etGeminiKey.setText(prefs.geminiApiKey)
        binding.etGeminiModel.setText(prefs.geminiModel)

        binding.sliderSubSize.value = prefs.subtitleSizeSp
        binding.tvSubSizeValue.text = "حجم خط الترجمة: ${prefs.subtitleSizeSp.toInt()}"

        binding.sliderChunkSec.value = prefs.chunkDurationSec.toFloat()
        binding.tvChunkSecValue.text = "طول المقطع الصوتي: ${prefs.chunkDurationSec} ثانية"

        binding.sliderLookahead.value = prefs.lookaheadChunks.toFloat()
        binding.tvLookaheadValue.text = "عدد المقاطع الاستباقية: ${prefs.lookaheadChunks}"
    }

    private fun setupListeners() {
        binding.btnBack.setOnClickListener { finish() }

        binding.rgEngine.setOnCheckedChangeListener { _, checkedId ->
            if (checkedId == R.id.rbGroq) {
                showEngineSection(EngineType.GROQ)
            } else {
                showEngineSection(EngineType.GEMINI)
            }
        }

        binding.sliderSubSize.addOnChangeListener { _, value, _ ->
            binding.tvSubSizeValue.text = "حجم خط الترجمة: ${value.toInt()}"
        }

        binding.sliderChunkSec.addOnChangeListener { _, value, _ ->
            binding.tvChunkSecValue.text = "طول المقطع الصوتي: ${value.toInt()} ثانية"
        }

        binding.sliderLookahead.addOnChangeListener { _, value, _ ->
            binding.tvLookaheadValue.text = "عدد المقاطع الاستباقية: ${value.toInt()}"
        }

        binding.btnSaveSettings.setOnClickListener {
            val selectedEngine = if (binding.rbGroq.isChecked) EngineType.GROQ else EngineType.GEMINI
            prefs.engineType = selectedEngine
            prefs.groqApiKey = binding.etGroqKey.text?.toString().orEmpty()
            prefs.groqLlmModel = binding.etGroqModel.text?.toString().orEmpty()
            prefs.geminiApiKey = binding.etGeminiKey.text?.toString().orEmpty()
            prefs.geminiModel = binding.etGeminiModel.text?.toString().orEmpty()
            prefs.subtitleSizeSp = binding.sliderSubSize.value
            prefs.chunkDurationSec = binding.sliderChunkSec.value.toInt()
            prefs.lookaheadChunks = binding.sliderLookahead.value.toInt()

            if (!prefs.hasValidKey()) {
                Toast.makeText(this, "تم الحفظ، لكن لا تنسَ وضع مفتاح الـ API للمحرك المختار", Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this, "تم حفظ الإعدادات بنجاح", Toast.LENGTH_SHORT).show()
            }
            finish()
        }
    }

    private fun showEngineSection(engine: EngineType) {
        binding.layoutGroqSection.visibility = if (engine == EngineType.GROQ) View.VISIBLE else View.GONE
        binding.layoutGeminiSection.visibility = if (engine == EngineType.GEMINI) View.VISIBLE else View.GONE
    }
}