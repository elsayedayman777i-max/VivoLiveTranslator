package com.vivolive.translator.ui

import android.net.Uri
import android.os.Bundle
import android.util.TypedValue
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.vivolive.translator.R
import com.vivolive.translator.config.AppPrefs
import com.vivolive.translator.databinding.ActivityPlayerBinding
import com.vivolive.translator.engine.LookaheadTranslationManager
import com.vivolive.translator.model.SubtitleTimelineStore
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale

class PlayerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPlayerBinding
    private lateinit var prefs: AppPrefs
    private lateinit var exoPlayer: ExoPlayer
    private lateinit var translationManager: LookaheadTranslationManager
    private val timelineStore = SubtitleTimelineStore()

    private var subtitleTickerJob: Job? = null
    private var subtitleShiftMs: Long = 0L
    private var isHudVisible: Boolean = true

    private val createSrtLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/x-subrip")) { uri: Uri? ->
            if (uri != null) {
                val srtText = timelineStore.exportSrt()
                if (srtText.isBlank()) {
                    Toast.makeText(this, "لا توجد ترجمة محفوظة بعد لتصديرها", Toast.LENGTH_SHORT).show()
                    return@registerForActivityResult
                }
                runCatching {
                    contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(srtText.toByteArray(Charsets.UTF_8))
                    }
                }.onSuccess {
                    Toast.makeText(this, "تم حفظ ملف الترجمة SRT بنجاح", Toast.LENGTH_SHORT).show()
                }.onFailure { err ->
                    Toast.makeText(this, "فشل الحفظ: ${err.localizedMessage}", Toast.LENGTH_LONG).show()
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        enableImmersiveFullscreen()

        prefs = AppPrefs(this)
        val uriString = intent.getStringExtra(EXTRA_VIDEO_URI) ?: intent.data?.toString()
        if (uriString.isNullOrBlank()) {
            Toast.makeText(this, "لم يتم تحديد ملف فيديو", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val videoUri = Uri.parse(uriString)

        binding.tvSubtitleOverlay.setTextSize(TypedValue.COMPLEX_UNIT_SP, prefs.subtitleSizeSp)

        setupPlayer(videoUri)
        setupTranslationManager(videoUri)
        setupControls()
        observeStatus()
    }

    private fun setupPlayer(videoUri: Uri) {
        exoPlayer = ExoPlayer.Builder(this).build()
        binding.playerView.player = exoPlayer

        exoPlayer.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) {
                    translationManager.start()
                }
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK ||
                    reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT
                ) {
                    translationManager.onPlayerSeek(newPosition.positionMs)
                    renderCurrentSubtitle()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                Toast.makeText(
                    this@PlayerActivity,
                    "تعذر تشغيل الفيديو: ${error.localizedMessage}",
                    Toast.LENGTH_LONG
                ).show()
            }
        })

        exoPlayer.setMediaItem(MediaItem.fromUri(videoUri))
        exoPlayer.prepare()
        exoPlayer.playWhenReady = true
    }

    private fun setupTranslationManager(videoUri: Uri) {
        translationManager = LookaheadTranslationManager(
            context = applicationContext,
            videoUri = videoUri,
            prefs = prefs,
            timelineStore = timelineStore,
            positionProvider = { exoPlayer.currentPosition },
            durationProvider = { exoPlayer.duration }
        )
    }

    private fun setupControls() {
        binding.btnBackPlayer.setOnClickListener { finish() }

        binding.btnToggleHud.setOnClickListener {
            isHudVisible = !isHudVisible
            binding.hudContainer.visibility = if (isHudVisible) View.VISIBLE else View.GONE
        }

        binding.btnSyncMinus.setOnClickListener {
            subtitleShiftMs -= 500L
            updateSyncLabel()
            renderCurrentSubtitle()
        }

        binding.btnSyncPlus.setOnClickListener {
            subtitleShiftMs += 500L
            updateSyncLabel()
            renderCurrentSubtitle()
        }

        binding.switchLive.setOnCheckedChangeListener { _, isChecked ->
            translationManager.setEnabled(isChecked)
            if (!isChecked) {
                binding.tvSubtitleOverlay.visibility = View.GONE
            }
        }

        binding.btnExportSrt.setOnClickListener {
            createSrtLauncher.launch("movie_arabic_subtitles.srt")
        }

        updateSyncLabel()
    }

    private fun observeStatus() {
        lifecycleScope.launch {
            translationManager.status.collect { st ->
                binding.tvLiveStatus.text = st.message
                val statusColor = when {
                    st.isError -> R.color.status_error
                    st.isProcessing -> R.color.status_warn
                    else -> R.color.accent_teal
                }
                binding.tvLiveStatus.setTextColor(ContextCompat.getColor(this@PlayerActivity, statusColor))

                if (st.detectedLanguage.isNotBlank() && st.detectedLanguage != "none") {
                    binding.tvLangChip.visibility = View.VISIBLE
                    binding.tvLangChip.text = "[${st.detectedLanguage.uppercase(Locale.US)}]"
                } else {
                    binding.tvLangChip.visibility = View.GONE
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        startSubtitleTicker()
    }

    override fun onStop() {
        super.onStop()
        subtitleTickerJob?.cancel()
        if (::exoPlayer.isInitialized && exoPlayer.isPlaying) {
            exoPlayer.pause()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        subtitleTickerJob?.cancel()
        if (::translationManager.isInitialized) {
            translationManager.release()
        }
        if (::exoPlayer.isInitialized) {
            exoPlayer.release()
        }
    }

    private fun startSubtitleTicker() {
        subtitleTickerJob?.cancel()
        subtitleTickerJob = lifecycleScope.launch {
            while (isActive) {
                if (binding.switchLive.isChecked) {
                    renderCurrentSubtitle()
                }
                delay(120L)
            }
        }
    }

    private fun renderCurrentSubtitle() {
        if (!::exoPlayer.isInitialized || !binding.switchLive.isChecked) return
        val queryPosMs = (exoPlayer.currentPosition - subtitleShiftMs).coerceAtLeast(0L)
        val active = timelineStore.getActiveCues(queryPosMs)
        if (active.isEmpty()) {
            binding.tvSubtitleOverlay.visibility = View.GONE
        } else {
            val joined = active.joinToString("\n") { it.textAr }
            if (binding.tvSubtitleOverlay.text?.toString() != joined) {
                binding.tvSubtitleOverlay.text = joined
            }
            binding.tvSubtitleOverlay.visibility = View.VISIBLE
        }
    }

    private fun updateSyncLabel() {
        val sec = subtitleShiftMs / 1000.0
        binding.tvSyncValue.text = String.format(Locale.US, "%+.1fث", sec)
    }

    private fun enableImmersiveFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, binding.root)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    companion object {
        const val EXTRA_VIDEO_URI = "extra_video_uri"
    }
}