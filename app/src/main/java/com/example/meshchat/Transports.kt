package com.example.meshchat

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.aware.AttachCallback
import android.net.wifi.aware.WifiAwareManager
import android.net.wifi.aware.WifiAwareSession
import android.os.Build
import android.os.Handler
import android.os.Looper

/** Supported transport modes; capability-detected and logged, never swapped silently. */
enum class TransportMode(val label: String) {
    BLE_GATT("BLE GATT"),
    BLE_L2CAP_COC("BLE L2CAP CoC"),
    WIFI_AWARE("Wi-Fi Aware"),
    WIFI_DIRECT("Wi-Fi Direct"),
    LAN_TCP("LAN TCP"),
    GATEWAY_WEB("Wi-Fi Gateway Web"),
}

/** Capability detection and Wi-Fi Aware fallback probe. */
object TransportMatrix {
    @Volatile var activeTransport: TransportMode = TransportMode.BLE_GATT
        private set

    @Volatile var wifiAwareSupported: Boolean = false
        private set

    @Volatile var wifiAwareAvailable: Boolean = false
        private set

    @Volatile var le2mPhySupported: Boolean = false
        private set

    private var awareSession: WifiAwareSession? = null

    fun probe(ctx: Context, log: (String) -> Unit) {
        val pm = ctx.packageManager
        le2mPhySupported = try {
            val bm = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            bm?.adapter?.isLe2MPhySupported == true
        } catch (_: Throwable) {
            false
        }

        wifiAwareSupported = pm.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE)
        if (!wifiAwareSupported) {
            wifiAwareAvailable = false
            log("transport: ${activeTransport.label} (2M PHY=$le2mPhySupported, Wi-Fi Aware unsupported)")
            return
        }

        val mgr = ctx.getSystemService(Context.WIFI_AWARE_SERVICE) as? WifiAwareManager
        wifiAwareAvailable = mgr?.isAvailable == true
        log("transport: ${activeTransport.label} (2M PHY=$le2mPhySupported, Wi-Fi Aware=$wifiAwareAvailable)")

        if (!wifiAwareAvailable || mgr == null) return
        val perm = if (Build.VERSION.SDK_INT >= 33) {
            Manifest.permission.NEARBY_WIFI_DEVICES
        } else {
            Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (ctx.checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) {
            log("wifi-aware: skipped attach (permission not granted); staying on ${activeTransport.label}")
            return
        }

        try {
            mgr.attach(
                object : AttachCallback() {
                    override fun onAttached(session: WifiAwareSession) {
                        awareSession?.close()
                        awareSession = session
                        log("wifi-aware: session ready (bulk fallback available; primary=${activeTransport.label})")
                    }

                    override fun onAttachFailed() {
                        awareSession = null
                        log("wifi-aware: attach failed; staying on ${activeTransport.label}")
                    }
                },
                Handler(Looper.getMainLooper()),
            )
        } catch (t: Throwable) {
            awareSession = null
            log("wifi-aware: ${t.javaClass.simpleName}; staying on ${activeTransport.label}")
        }
    }

    fun close() {
        try {
            awareSession?.close()
        } catch (_: Throwable) {
        }
        awareSession = null
    }
}
