package org.astervia.pim

import android.app.Activity
import android.content.Intent
import android.net.VpnService
import android.webkit.WebView
import app.tauri.annotation.Command
import app.tauri.annotation.InvokeArg
import app.tauri.annotation.TauriPlugin
import app.tauri.plugin.Invoke
import app.tauri.plugin.Plugin

/**
 * Tauri plugin façade for `PimVpnService`. JS callable via the
 * `@tauri-apps/api`'s `invoke('plugin:pim-vpn|<command>', args)`.
 *
 * Three commands:
 *   - requestPermission()   → Promise<boolean>  (system VPN consent dialog)
 *   - start(configPath)     → Promise<void>     (boots PimVpnService)
 *   - stop()                → Promise<void>     (tears it down)
 */
@TauriPlugin
class VpnServicePlugin(private val activity: Activity) : Plugin(activity) {

    @InvokeArg
    class StartArgs {
        lateinit var configPath: String
    }

    /**
     * Trigger Android's VPN consent dialog. Returns true if the user
     * already granted (`prepare(this)` returns null), false if a
     * dialog was shown — the caller must then call this command
     * again after `onActivityResult` flows back. Tauri handles the
     * activity result via `handleOnActivityResult`.
     */
    @Command
    fun requestPermission(invoke: Invoke) {
        val intent = VpnService.prepare(activity)
        if (intent == null) {
            invoke.resolveObject(true)
        } else {
            // Stash the invoke so handleOnActivityResult can resolve it.
            startActivityForResult(invoke, intent, "handleVpnConsentResult")
        }
    }

    @app.tauri.annotation.ActivityCallback
    fun handleVpnConsentResult(invoke: Invoke, result: androidx.activity.result.ActivityResult) {
        invoke.resolveObject(result.resultCode == Activity.RESULT_OK)
    }

    /**
     * Start the foreground `VpnService`. Must be called AFTER
     * `requestPermission()` has resolved `true`.
     */
    @Command
    fun start(invoke: Invoke) {
        val args = invoke.parseArgs(StartArgs::class.java)
        val intent = Intent(activity, PimVpnService::class.java).apply {
            action = PimVpnService.ACTION_START
            putExtra(PimVpnService.EXTRA_CONFIG_PATH, args.configPath)
        }
        activity.startForegroundService(intent)
        invoke.resolve()
    }

    /**
     * Stop the foreground service. Idempotent.
     */
    @Command
    fun stop(invoke: Invoke) {
        val intent = Intent(activity, PimVpnService::class.java).apply {
            action = PimVpnService.ACTION_STOP
        }
        activity.startService(intent)
        invoke.resolve()
    }
}
