package org.astervia.pim_ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.enableEdgeToEdge
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.astervia.pim.BluetoothPlugin
import org.astervia.pim.VpnServicePlugin
import org.astervia.pim.WifiP2pPlugin

class MainActivity : TauriActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    enableEdgeToEdge()
    super.onCreate(savedInstanceState)
    requestRuntimePermissions()
  }

  override fun onWebViewCreate(webView: android.webkit.WebView) {
    super.onWebViewCreate(webView)
    pluginManager.load(webView, "pim-vpn", VpnServicePlugin(this), "{}")
    pluginManager.load(webView, "pim-bluetooth", BluetoothPlugin(this), "{}")
    pluginManager.load(webView, "pim-wifi-p2p", WifiP2pPlugin(this), "{}")
  }

  /**
   * Android 12+ requires runtime grants for BT and (api 33+) NEARBY_WIFI_DEVICES.
   * The manifest's <uses-permission> only declares them; without an explicit
   * `requestPermissions` call the OS denies silently and the plugins' BT/P2P
   * APIs throw SecurityException at first use.
   */
  private fun requestRuntimePermissions() {
    val needed = mutableListOf<String>()
    val candidates = mutableListOf(
      Manifest.permission.BLUETOOTH_CONNECT,
      Manifest.permission.BLUETOOTH_SCAN,
      Manifest.permission.BLUETOOTH_ADVERTISE,
    )
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      candidates.add(Manifest.permission.NEARBY_WIFI_DEVICES)
      candidates.add(Manifest.permission.POST_NOTIFICATIONS)
    } else {
      // Pre-api-33 fallback for Wi-Fi P2P discovery + BT scan.
      candidates.add(Manifest.permission.ACCESS_FINE_LOCATION)
    }
    for (p in candidates) {
      if (ContextCompat.checkSelfPermission(this, p) != PackageManager.PERMISSION_GRANTED) {
        needed.add(p)
      }
    }
    if (needed.isNotEmpty()) {
      ActivityCompat.requestPermissions(this, needed.toTypedArray(), REQ_PERMISSIONS)
    }
  }

  companion object {
    private const val REQ_PERMISSIONS = 0xC101
  }
}
