package org.astervia.pim

import android.app.Activity
import android.content.pm.PackageManager
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import app.tauri.plugin.Invoke
import app.tauri.plugin.JSObject
import java.util.concurrent.atomic.AtomicInteger

/**
 * Bridges Android's `Activity.onRequestPermissionsResult` callback to
 * Tauri plugin invokes. A plugin command queues a request via
 * [request], the Activity forwards every callback through [dispatch],
 * and the registry resolves the matching Invoke with a `{ <perm>: bool }`
 * map.
 *
 * Why this exists: Tauri 2's Android plugin abstraction doesn't yet
 * expose a first-class permission-request API on the `Plugin` base
 * class. Rolling our own keeps the Kotlin surface narrow and means
 * `BluetoothPlugin` / `WifiP2pPlugin` only have to call one helper.
 */
object PermissionRequestRegistry {
    private val counter = AtomicInteger(0xC100)
    private val pending = HashMap<Int, Pending>()

    private data class Pending(val invoke: Invoke, val permissions: Array<out String>)

    /**
     * Fire the system permission dialog for [permissions]. Resolves
     * [invoke] with `{ permission: granted }` once the user answers
     * (or immediately if every permission is already granted, no
     * dialog needed).
     */
    @Synchronized
    fun request(activity: Activity, invoke: Invoke, permissions: Array<String>) {
        // Fast-path: nothing to ask if all are already granted.
        val missing = permissions.filter {
            ContextCompat.checkSelfPermission(activity, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            invoke.resolveObject(buildResultObject(permissions, IntArray(permissions.size) {
                PackageManager.PERMISSION_GRANTED
            }))
            return
        }
        val requestCode = counter.incrementAndGet() and 0xFFFF
        pending[requestCode] = Pending(invoke, permissions)
        ActivityCompat.requestPermissions(activity, missing.toTypedArray(), requestCode)
    }

    /** Called by the Activity for every onRequestPermissionsResult dispatch. */
    @Synchronized
    fun dispatch(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        val pendingEntry = pending.remove(requestCode) ?: return
        // The system only reports the permissions we asked for in
        // `missing`. Permissions pre-granted at queue time aren't in
        // this list — default them to granted in the merged result.
        val answered = HashMap<String, Boolean>()
        for ((i, p) in permissions.withIndex()) {
            answered[p] = grantResults.getOrNull(i) == PackageManager.PERMISSION_GRANTED
        }
        val full = JSObject()
        for (p in pendingEntry.permissions) {
            full.put(p, answered[p] ?: true)
        }
        pendingEntry.invoke.resolveObject(full)
    }

    private fun buildResultObject(
        permissions: Array<String>,
        grantResults: IntArray,
    ): JSObject {
        val out = JSObject()
        for ((i, p) in permissions.withIndex()) {
            out.put(p, grantResults.getOrNull(i) == PackageManager.PERMISSION_GRANTED)
        }
        return out
    }
}
