package org.astervia.pim

import android.bluetooth.BluetoothSocket
import android.util.Log
import java.io.IOException

/**
 * L2CAP Connection-Oriented Channel (CoC) session driver.
 *
 * The Hello/HelloAck wire protocol is byte-for-byte identical to
 * [RfcommSession]'s — same 4-byte BE length-prefix codec, same JSON
 * envelope, same mesh-tag truth table. The transport-specific bit is
 * how the [BluetoothSocket] is created
 * ([BluetoothDevice.createL2capChannel] / [BluetoothAdapter.listenUsingL2capChannel]
 * instead of the RFCOMM equivalents). Past that point a connected
 * `BluetoothSocket` is transport-agnostic — `inputStream` /
 * `outputStream` behave identically whether the underlying L2CAP
 * channel runs over Classic or LE.
 *
 * So [CocSession.runHandshake] delegates to [RfcommSession.runHandshake]
 * verbatim. This file exists for symbol parity with the kernel-side
 * `pim_bluetooth::coc::session` and to keep call-sites self-describing
 * ("runs the CoC handshake") even though no transport-specific logic
 * lives here today. If the wire envelope ever diverges between the two
 * transports (e.g. CoC-specific extension fields), the delegation
 * stops here and this object owns the divergence.
 */
internal object CocSession {
    private const val TAG = "pim-bt-coc"

    /**
     * Run the L2CAP CoC handshake on [btSock]. See
     * [RfcommSession.runHandshake] for parameter semantics. Returns
     * the same [RfcommSession.Established] shape — the transport
     * boundary is below this method, the handshake envelope is
     * shared.
     */
    fun runHandshake(
        btSock: BluetoothSocket,
        initiator: Boolean,
        configPath: String,
    ): RfcommSession.Established {
        Log.i(TAG, "coc handshake start initiator=$initiator")
        return RfcommSession.runHandshake(btSock, initiator, configPath)
    }
}
