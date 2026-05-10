package org.astervia.pim_ui

import android.os.Bundle
import androidx.activity.enableEdgeToEdge
import org.astervia.pim.BluetoothPlugin
import org.astervia.pim.PermissionRequestRegistry
import org.astervia.pim.VpnServicePlugin
import org.astervia.pim.WifiP2pPlugin

/**
 * Permissions are NOT requested here. They fire from
 * `BluetoothPlugin.requestPermissions` / `WifiP2pPlugin.requestPermissions`
 * which the React first-run flow (`MobilePermissionFlow`) calls when the
 * user taps the per-step "Allow" button. That keeps the system dialog
 * paired with the explainer copy the user just read, and avoids the
 * surprise of a permission prompt firing before any UI has rendered.
 */
class MainActivity : TauriActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    enableEdgeToEdge()
    super.onCreate(savedInstanceState)
  }

  override fun onWebViewCreate(webView: android.webkit.WebView) {
    super.onWebViewCreate(webView)
    pluginManager.load(webView, "pim-vpn", VpnServicePlugin(this), "{}")
    pluginManager.load(webView, "pim-bluetooth", BluetoothPlugin(this), "{}")
    pluginManager.load(webView, "pim-wifi-p2p", WifiP2pPlugin(this), "{}")
  }

  /**
   * The Tauri plugin layer wraps `requestPermissions` from inside its
   * own pipeline; we dispatch the result to whichever plugin queued
   * the request via `PermissionRequestRegistry`. Android always sends
   * the callback to the Activity, so this is the single fan-out point.
   */
  override fun onRequestPermissionsResult(
    requestCode: Int,
    permissions: Array<out String>,
    grantResults: IntArray,
  ) {
    super.onRequestPermissionsResult(requestCode, permissions, grantResults)
    PermissionRequestRegistry.dispatch(requestCode, permissions, grantResults)
  }
}
