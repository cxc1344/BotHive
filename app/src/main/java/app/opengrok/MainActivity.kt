package app.opengrok

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // v0.9.0: system bar icons follow the light / dark theme.
        if (android.os.Build.VERSION.SDK_INT >= 31 && !StartupHealth.recovery) enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT)
        )
        val store = (application as OgApp).store
        Policy.init(this)
        UsageLedger.init(this)
        Vault.init(this)
        AgentMode.init(this)
        PhoneModel.init(this)
        GlassStyle.init(this)
        HiveWallpaper.init(this)
        // Restore the background keep-alive service whenever the app is opened.
        if (KeepAlive.isEnabled(this)) KeepAlive.start(this)
        if (WebhookServer.isEnabled(this) && !WebhookServer.running.value) WebhookServer.start(this, store)
        handleOpenChat(intent)
        setContent { App(store) }
        StartupHealth.observe(this)
        if (!StartupHealth.recovery && android.os.Build.VERSION.SDK_INT >= 31) requestHighRefreshRate()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleOpenChat(intent)
    }

    override fun onResume() {
        super.onResume()
        val store = (application as OgApp).store
        store.setAppVisible(true)
        store.markAppOpened()
        runCatching { GlassStyle.refreshSystemState(this) }
    }

    override fun onPause() {
        (application as OgApp).store.setAppVisible(false)
        super.onPause()
    }

    /**
     * v0.7.0: a tapped notification carries the chat to open; the UI navigates and clears openRequest.
     * v0.9.0: also the Quick Settings tile ([OPEN_COMPOSE], optionally with voice) and the share
     * trampoline (the payload is already in [ShareInbox]; this just brings the app forward).
     */
    private fun handleOpenChat(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_START_VOICE, false) == true) {
            intent.removeExtra(EXTRA_START_VOICE)
            ComposeRequest.voice.value = true
        }
        if (intent?.getBooleanExtra(EXTRA_FOCUS_COMPOSER, false) == true) {
            intent.removeExtra(EXTRA_FOCUS_COMPOSER)
            ComposeRequest.focus.value = true
        }
        val id = intent?.getStringExtra(Notify.EXTRA_OPEN_CHAT)?.trim().orEmpty()
        if (id.isEmpty() || id.length > 200) return
        intent?.removeExtra(Notify.EXTRA_OPEN_CHAT)
        (application as OgApp).store.openRequest.value = id
    }

    /** Ask the system for the panel's highest refresh rate at the current resolution (120/144 Hz where available). */
    private fun requestHighRefreshRate() {
        try {
            @Suppress("DEPRECATION")
            val d = windowManager.defaultDisplay ?: return
            val cur = d.mode
            val best = d.supportedModes
                .filter { it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight }
                .maxByOrNull { it.refreshRate } ?: return
            val lp = window.attributes
            lp.preferredDisplayModeId = best.modeId
            window.attributes = lp
        } catch (_: Throwable) {
        }
    }
}
