package com.sentra.installer

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Haven Setup installer: a tiny four-state Welcome / Download / Installing /
 * Done flow.
 *
 * Intents are configured through:
 * - [InstallContract.EXTRA_APK_URL]      HTTPS location of the child APK
 * - [InstallContract.EXTRA_APK_SHA256]   expected SHA-256 (64 hex chars)
 * - [InstallContract.EXTRA_CHILD_PACKAGE] optional child application id
 *
 * On success the installed app is opened through a package manager launch
 * intent with the fresh pairing handoff (`code` / `session`) appended as extras.
 */
class MainInstallerActivity : Activity() {

    private enum class UiState { WELCOME, DOWNLOAD, INSTALLING, DONE, ERROR }

    private lateinit var titleView: TextView
    private lateinit var statusView: TextView
    private lateinit var progressView: ProgressBar
    private lateinit var buttonView: Button

    private val mainHandler = Handler(Looper.getMainLooper())
    private val workExecutor = Executors.newSingleThreadExecutor {
        Thread(it, "haven-installer").apply { isDaemon = true }
    }
    private val busy = AtomicBoolean(false)

    private var state = UiState.WELCOME
    private var apkUrl: String? = null
    private var apkSha256: String? = null
    private var childPackage: String = InstallContract.DEFAULT_CHILD_PACKAGE
    private var downloadTotal = -1L
    private var receiverRegistered = false

    private val installStatusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getStringExtra(ApkInstallReceiver.EXTRA_STATE)) {
                ApkInstallReceiver.STATE_PROMPTING -> {
                    state = UiState.INSTALLING
                    statusView.text = "Waiting for your confirmation in the system prompt\u2026"
                    render()
                }

                ApkInstallReceiver.STATE_INSTALLED -> {
                    busy.set(false)
                    state = UiState.DONE
                    statusView.text = "Haven is installed and ready."
                    render()
                }

                ApkInstallReceiver.STATE_FAILED -> {
                    val detail = intent.getStringExtra(ApkInstallReceiver.EXTRA_DETAIL)
                    if (state != UiState.DONE) {
                        busy.set(false)
                        fail(detail ?: "Install failed")
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildContentView()
        readLaunchParams(intent)
        if (savedInstanceState != null) {
            state = runCatching {
                UiState.valueOf(savedInstanceState.getString(KEY_STATE, UiState.WELCOME.name))
            }.getOrDefault(UiState.WELCOME)
            savedInstanceState.getString(KEY_STATUS)?.let { statusView.text = it }
        }
        registerInstallStatusReceiver()
        render()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        readLaunchParams(intent)
        render()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_STATE, state.name)
        outState.putString(KEY_STATUS, statusView.text?.toString())
    }

    override fun onDestroy() {
        if (receiverRegistered) {
            runCatching { unregisterReceiver(installStatusReceiver) }
            receiverRegistered = false
        }
        workExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun readLaunchParams(source: Intent?) {
        // Extras first (deep link / adb); fall back to baked-in release defaults so
        // opening the app straight from the launcher still works.
        if (source?.getStringExtra(InstallContract.EXTRA_APK_URL)?.isNotBlank() == true) {
            apkUrl = source!!.getStringExtra(InstallContract.EXTRA_APK_URL)
        }
        if (apkUrl.isNullOrBlank()) apkUrl = Defaults.CHILD_APK_URL
        if (source?.getStringExtra(InstallContract.EXTRA_APK_SHA256)?.isNotBlank() == true) {
            apkSha256 = source!!.getStringExtra(InstallContract.EXTRA_APK_SHA256)
        }
        if (apkSha256.isNullOrBlank()) apkSha256 = Defaults.CHILD_APK_SHA256
        if (source?.getStringExtra(InstallContract.EXTRA_CHILD_PACKAGE)?.isNotBlank() == true) {
            childPackage = source!!.getStringExtra(InstallContract.EXTRA_CHILD_PACKAGE)!!
        }
    }

    private fun registerInstallStatusReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter(ApkInstallReceiver.ACTION_INSTALL_STATUS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(installStatusReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(installStatusReceiver, filter)
        }
        receiverRegistered = true
    }

    // region UI

    private fun buildContentView() {
        val pad = dp(20)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.parseColor("#FAFAFC"))
            setPadding(pad, dp(48), pad, pad)
        }

        titleView = TextView(this).apply {
            text = "Haven Setup"
            textSize = 28f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#12121A"))
        }

        statusView = TextView(this).apply {
            text = ""
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#3A3A46"))
            setPadding(0, dp(28), 0, 0)
        }

        progressView = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            visibility = View.GONE
            setPadding(0, dp(24), 0, 0)
        }

        buttonView = Button(this).apply {
            isAllCaps = false
            textSize = 16f
            setOnClickListener { onPrimaryAction() }
        }

        val buttonParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(32) }

        root.addView(titleView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(statusView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(progressView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(buttonView, buttonParams)
        setContentView(root)
    }

    private fun render() {
        when (state) {
            UiState.WELCOME -> {
                progressView.visibility = View.GONE
                if (statusView.text.isNullOrBlank()) {
                    statusView.text = "Installs the Haven family safety app on this device."
                }
                buttonView.isEnabled = true
                buttonView.text = "Install Haven"
            }

            UiState.DOWNLOAD -> {
                progressView.visibility = View.VISIBLE
                if (downloadTotal > 0) {
                    progressView.isIndeterminate = false
                    progressView.max = 100
                    progressView.progress =
                        ((statusPercent(downloadTotal)) ).coerceIn(0, 100)
                } else {
                    progressView.isIndeterminate = true
                }
                buttonView.isEnabled = false
                buttonView.text = "Downloading\u2026"
            }

            UiState.INSTALLING -> {
                progressView.visibility = View.VISIBLE
                progressView.isIndeterminate = true
                buttonView.isEnabled = false
                buttonView.text = "Installing\u2026"
            }

            UiState.DONE -> {
                progressView.visibility = View.GONE
                buttonView.isEnabled = true
                buttonView.text = "Open Haven"
            }

            UiState.ERROR -> {
                progressView.visibility = View.GONE
                buttonView.isEnabled = true
                buttonView.text = "Retry"
            }
        }
    }

    private var downloadRead = 0L

    private fun statusPercent(total: Long): Int =
        if (total <= 0) 0 else ((downloadRead * 100) / total).toInt()

    // endregion

    private fun onPrimaryAction() {
        when (state) {
            UiState.WELCOME, UiState.ERROR -> startInstall()
            UiState.DONE -> openChild()
            UiState.DOWNLOAD, UiState.INSTALLING -> Unit // busy
        }
    }

    private fun startInstall() {
        if (!busy.compareAndSet(false, true)) return

        val url = apkUrl
        val expected = apkSha256
        if (url.isNullOrBlank()) {
            fail("No download URL was supplied (extra ${InstallContract.EXTRA_APK_URL}).")
            return
        }
        if (!DownloadUtil.isValidSha256Hex(expected)) {
            fail("Expected SHA-256 (64 hex characters) was not supplied (extra ${InstallContract.EXTRA_APK_SHA256}).")
            return
        }
        val expectedHash = expected ?: ""

        downloadTotal = -1L
        downloadRead = 0L
        state = UiState.DOWNLOAD
        statusView.text = "Downloading Haven\u2026"
        render()

        workExecutor.execute {
            try {
                val apk = DownloadUtil.download(applicationContext, url, expectedHash) { read, total ->
                    mainHandler.post {
                        downloadRead = read
                        downloadTotal = total
                        statusView.text =
                            if (total > 0) "Downloading\u2026 ${formatKb(read)} / ${formatKb(total)}"
                            else "Downloading\u2026 ${formatKb(read)}"
                        render()
                    }
                }

                // Explicit second verification pass immediately before the sideload:
                // the SHA-256 from the intent extra must match the file on disk.
                if (!DownloadUtil.verify(apk, expectedHash)) {
                    throw SecurityException("SHA-256 verification failed before install")
                }

                mainHandler.post {
                    state = UiState.INSTALLING
                    statusView.text = "Installing\u2026 confirm the system prompt."
                    render()
                }
                ApkInstaller.install(applicationContext, apk, childPackage)
            } catch (e: Exception) {
                mainHandler.post {
                    if (state != UiState.DONE) fail(e.message ?: e.javaClass.simpleName)
                }
            }
        }
    }

    /** Opens the installed child app, appending the fresh pairing handoff extras. */
    private fun openChild() {
        val launch = packageManager.getLaunchIntentForPackage(childPackage)
        if (launch == null) {
            statusView.text = "Could not open $childPackage - is it installed?"
            state = UiState.ERROR
            render()
            return
        }
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val handedOff = PairingHandoff.appendTo(this, launch)
        try {
            startActivity(launch)
            if (handedOff) PairingHandoff.clear(this)
        } catch (e: Exception) {
            fail("Could not open Haven: ${e.message}")
        }
    }

    private fun fail(message: String) {
        state = UiState.ERROR
        statusView.text = message
        render()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun formatKb(bytes: Long): String = "${bytes / 1024} KB"

    companion object {
        private const val KEY_STATE = "haven.installer.state"
        private const val KEY_STATUS = "haven.installer.status"
    }
}