package io.github.nahida4479.ripplo

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import io.flutter.embedding.android.FlutterFragmentActivity
import io.flutter.embedding.engine.FlutterEngine
import io.github.nahida4479.ripplo.bridge.RipploMeshPlugin
import java.lang.ref.WeakReference

class MainActivity : FlutterFragmentActivity() {
    private val mesh = RipploMeshPlugin()
    private var resumed = false

    companion object {
        private var current: WeakReference<MainActivity>? = null
        private val ui = Handler(Looper.getMainLooper())

        @JvmStatic
        fun armOverLock(ctx: Context, ms: Long) {
            val km = ctx.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager?
            if (km == null || !km.isKeyguardLocked) return
            ui.post { current?.get()?.overLock(true) }
            ui.postDelayed({ current?.get()?.let { if (!it.resumed) it.overLock(false) } }, ms)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        current = WeakReference(this)
        showOverLock(intent)
        super.onCreate(savedInstanceState)
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        flutterEngine.plugins.add(mesh)
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        mesh.onHostPause()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager?
        if (km != null && !km.isKeyguardLocked) overLock(false)
        mesh.onHostResume()
    }

    override fun onNewIntent(intent: Intent) {
        showOverLock(intent)
        super.onNewIntent(intent)
    }

    private fun showOverLock(intent: Intent?) {
        if (intent == null || !RipploMeshPlugin.callTokenValid(intent.getStringExtra("ripplo.answer"))) return
        overLock(true)
    }

    private fun overLock(on: Boolean) {
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(on)
            setTurnScreenOn(on)
        } else if (on) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
    }

    override fun onDestroy() {
        if (current?.get() === this) current = null
        super.onDestroy()
    }
}
