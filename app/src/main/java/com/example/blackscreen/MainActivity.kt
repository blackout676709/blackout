package com.example.blackscreen

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout

class MainActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private val ensureOnTop = Runnable { bringToFront() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        val black = FrameLayout(this).apply {
            setBackgroundColor(0xFF000000.toInt())
            // Consume every touch: clickable + focusable + a no-op listener.
            isClickable = true
            isFocusable = true
            setOnClickListener { /* swallow */ }
            isLongClickable = true
            setOnLongClickListener {
                requestDeviceAdmin()
                true
            }
        }
        setContentView(black)

        WatchdogService.start(this)

        // Overlay permission is only needed in the non-device-owner fallback.
        val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val isOwner = dpm.isDeviceOwnerApp(packageName)
        if (!isOwner && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            val overlayIntent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:" + packageName)
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (overlayIntent.resolveActivity(packageManager) != null) {
                pauseFor(120000L)
                runCatching { startActivity(overlayIntent) }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        isOnScreen = true
        handler.removeCallbacks(ensureOnTop)
        enterImmersive()
        applyDeviceOwnerPolicy()
    }

    override fun onPause() {
        super.onPause()
        isOnScreen = false
        handler.removeCallbacks(ensureOnTop)
        if (isPaused) return
        // Max recovery: come straight back, 50 ms is only to let the transition finish.
        handler.postDelayed(ensureOnTop, 50L)
    }

    // Home pressed / app switched: bounce back immediately.
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (!isPaused) handler.post(ensureOnTop)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            enterImmersive()
        } else if (!isPaused) {
            // Recents, shade, a dialog - whatever stole focus, take it back.
            handler.postDelayed(ensureOnTop, 50L)
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        enterImmersive()
    }

    override fun onBackPressed() {
        // Swallow Back. There is no other activity in the task to go back to.
    }

    // Keep volume keys working (they are the documented exception); swallow
    // every other key that reaches the window (menu, search, media, etc.).
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val k = event.keyCode
        if (k == KeyEvent.KEYCODE_VOLUME_UP || k == KeyEvent.KEYCODE_VOLUME_DOWN) {
            return super.dispatchKeyEvent(event)
        }
        return true
    }

    private fun bringToFront() {
        if (isPaused || isFinishing || isDestroyed) return
        val i = Intent(this, MainActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
        )
        runCatching { startActivity(i) }
    }

    private fun enterImmersive() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_FULLSCREEN
            )
        }
    }

    // Everything that requires Device Owner lives here. No-ops when not the owner.
    private fun applyDeviceOwnerPolicy() {
        val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        if (!dpm.isDeviceOwnerApp(packageName)) return
        val admin = ComponentName(this, AdminReceiver::class.java)
        val self = ComponentName(this, MainActivity::class.java)

        // Lock task with NO features: disables the Home button, Recents/Overview,
        // the status bar, the keyguard, AND the power-button (global actions) menu.
        runCatching { dpm.setLockTaskPackages(admin, arrayOf(packageName)) }
        runCatching { dpm.setLockTaskFeatures(admin, DevicePolicyManager.LOCK_TASK_FEATURE_NONE) }
        runCatching { dpm.setKeyguardDisabled(admin, true) }
        runCatching { dpm.setStatusBarDisabled(admin, true) }

        // No accessibility services: shuts the other door for injected taps.
        runCatching { dpm.setPermittedAccessibilityServices(admin, emptyList<String>()) }

        // System-wide immersive: hides the navigation bar on every screen.
        runCatching {
            Settings.Global.putString(contentResolver, "policy_control", "immersive.full=*")
        }

        // Permanent HOME resolution: the stock launcher is never asked again.
        val filter = IntentFilter(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            addCategory(Intent.CATEGORY_DEFAULT)
        }
        runCatching { dpm.addPersistentPreferredActivity(admin, filter, self) }

        // Hide every other HOME app so the stock launcher cannot come back.
        val homes = packageManager.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0
        )
        for (ri in homes) {
            val pkg = ri.activityInfo.packageName
            if (pkg != packageName) {
                runCatching { dpm.setApplicationHidden(admin, pkg, true) }
            }
        }

        runCatching { startLockTask() }
    }

    private fun requestDeviceAdmin() {
        val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val admin = ComponentName(this, AdminReceiver::class.java)
        if (dpm.isAdminActive(admin)) return
        pauseFor(90000L)
        val i = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
            .putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, admin)
            .putExtra(
                DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                "Stops Blackout from being uninstalled while the screen is black."
            )
        runCatching { startActivity(i) }
    }

    companion object {
        @Volatile
        var isOnScreen: Boolean = false

        @Volatile
        private var pauseUntil: Long = 0L

        val isPaused: Boolean
            get() = System.currentTimeMillis() < pauseUntil

        fun pauseFor(millis: Long) {
            pauseUntil = System.currentTimeMillis() + millis
        }
    }
}
