package com.andrerinas.openheadunit.tesla

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import com.andrerinas.openheadunit.utils.AppLog

/**
 * The Tesla browser refuses private addresses (10.x, 172.16-31.x, 192.168.x), and the phone's
 * hotspot address is always one. This VPN gives the phone one extra, public-looking address
 * ([ADDRESS]) on its tunnel. The car sends traffic for it to its gateway, the phone, and since the
 * phone owns that address the kernel hands it to the bridge's server, which listens on every address.
 *
 * The tunnel has no routes and only this app is allowed in it, so no other traffic is touched.
 */
class TeslaVpnService : VpnService() {

    companion object {
        const val ADDRESS = "3.3.3.3"
        @Volatile var running = false
            private set

        /** Starts the VPN, asking the user once for permission when Android needs it. */
        fun ensure(activity: Activity) {
            if (!TeslaBridge.ENABLED || running || Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) return
            try {
                if (prepare(activity) != null) {
                    activity.startActivity(Intent(activity, TeslaVpnPermissionActivity::class.java))
                } else {
                    start(activity)
                }
            } catch (e: Exception) {
                AppLog.w("TeslaVpn: could not start: ${e.message}")
            }
        }

        fun start(context: Context) {
            context.startService(Intent(context, TeslaVpnService::class.java))
        }
    }

    private var tun: ParcelFileDescriptor? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (tun == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            try {
                val builder = Builder()
                    .setSession("Tesla AA")
                    .addAddress(ADDRESS, 32)
                    .allowBypass()
                // Only an app that does no networking is put in the tunnel. If this app were, the
                // server's own replies to the car would be steered into the route-less tunnel and lost.
                val parked = listOf("com.android.vpndialogs", "com.android.providers.userdictionary", "com.android.settings")
                    .firstOrNull { pkg -> try { builder.addAllowedApplication(pkg); true } catch (_: Exception) { false } }
                AppLog.i("TeslaVpn: tunnel limited to $parked")
                tun = builder.establish()
                running = tun != null
                AppLog.i("TeslaVpn: ${if (running) "up, open http://$ADDRESS:${TeslaBridge.PORT} in the Tesla" else "not established"}")
            } catch (e: Exception) {
                AppLog.w("TeslaVpn: establish failed: ${e.message}")
            }
        }
        return START_STICKY
    }

    override fun onRevoke() {
        close()
        super.onRevoke()
    }

    override fun onDestroy() {
        close()
        super.onDestroy()
    }

    private fun close() {
        try { tun?.close() } catch (_: Exception) {}
        tun = null
        running = false
        AppLog.i("TeslaVpn: down")
    }
}

/** Shows Android's one-time VPN consent dialog, then starts the service. */
class TeslaVpnPermissionActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val consent = try { VpnService.prepare(this) } catch (_: Exception) { null }
        if (consent == null) {
            TeslaVpnService.start(this)
            finish()
        } else {
            @Suppress("DEPRECATION")
            startActivityForResult(consent, 1)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode == RESULT_OK) TeslaVpnService.start(this)
        else AppLog.w("TeslaVpn: permission refused")
        finish()
    }
}
