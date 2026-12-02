package com.v2ray.ang.ui

import android.net.Uri
import android.os.Bundle
import com.v2ray.ang.AppConfig
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.R
import com.v2ray.ang.databinding.ActivityAboutBinding
import com.v2ray.ang.handler.V2RayNativeManager
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.Utils

class AboutActivity : BaseActivity() {
    private val binding by lazy { ActivityAboutBinding.inflate(layoutInflater) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        //setContentView(binding.root)
        setContentViewWithToolbar(binding.root, showHomeAsUp = true, title = getString(R.string.title_about))

        binding.layoutSoureCcode.setOnClickListener {
            Utils.openUri(this, AppConfig.APP_URL)
        }

        binding.layoutFeedback.setOnClickListener {
            Utils.openUri(this, AppConfig.APP_ISSUES_URL)
        }

        binding.layoutOssLicenses.setOnClickListener {
            val webView = android.webkit.WebView(this)
            webView.loadUrl("file:///android_asset/open_source_licenses.html")
            android.app.AlertDialog.Builder(this)
                .setTitle("Open source licenses")
                .setView(webView)
                .setPositiveButton("OK") { dialog, _ -> dialog.dismiss() }
                .show()
        }

        binding.layoutTgChannel.setOnClickListener {
            Utils.openUri(this, AppConfig.TG_CHANNEL_URL)
        }

        binding.layoutPrivacyPolicy.setOnClickListener {
            Utils.openUri(this, AppConfig.APP_PRIVACY_POLICY)
        }

        "v2crackNG ${BuildConfig.VERSION_NAME} (beta) (${V2RayNativeManager.getLibVersion()})".also {
            binding.tvVersion.text = it
        }
        BuildConfig.APPLICATION_ID.also {
            binding.tvAppId.text = it
        }

        startAboutVideo()
    }

    /**
     * Plays the bundled blur clip as a silent, endlessly looping decoration above the links.
     *
     * The clip ships inside the APK (`res/raw`), so nothing is read from the network or from
     * shared storage and no permission is involved. Playback is muted on purpose: this is a
     * visual ornament, it must never add noise or steal audio focus from whatever is running.
     */
    private fun startAboutVideo() {
        try {
            val uri = Uri.parse("android.resource://$packageName/${R.raw.blur}")
            binding.vvAbout.setVideoURI(uri)
            binding.vvAbout.setOnPreparedListener { mediaPlayer ->
                mediaPlayer.isLooping = true
                mediaPlayer.setVolume(0f, 0f)
                binding.vvAbout.start()
            }
            binding.vvAbout.setOnErrorListener { _, what, extra ->
                LogUtil.e(AppConfig.TAG, "About video failed to play (what=$what, extra=$extra)")
                true
            }
        } catch (e: Exception) {
            // A decorative clip must never be able to take the screen down with it.
            LogUtil.e(AppConfig.TAG, "Failed to start about video", e)
        }
    }

    override fun onResume() {
        super.onResume()
        // VideoView pauses itself on the way out; resume it when the screen comes back.
        if (!binding.vvAbout.isPlaying) {
            binding.vvAbout.start()
        }
    }

    override fun onPause() {
        binding.vvAbout.pause()
        super.onPause()
    }

    override fun onDestroy() {
        binding.vvAbout.stopPlayback()
        super.onDestroy()
    }
}
