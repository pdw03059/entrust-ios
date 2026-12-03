package kr.co.synapseai.entrust.ui

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertisingSet
import android.bluetooth.le.AdvertisingSetCallback
import android.bluetooth.le.AdvertisingSetParameters
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat

private val challengeService = ParcelUuid.fromString("6f51e440-5fd8-4a5d-aa96-d136a89d0201")
private fun allowed(context: Context, permission: String) =
    Build.VERSION.SDK_INT >= 31 && ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

@SuppressLint("MissingPermission")
@Composable
fun BroadcastGateQr(qr: String?, enabled: Boolean) {
    val app = LocalContext.current.applicationContext
    DisposableEffect(qr, enabled) {
        var stop: (() -> Unit)? = null
        if (enabled && qr != null && allowed(app, Manifest.permission.BLUETOOTH_ADVERTISE) &&
            allowed(app, Manifest.permission.BLUETOOTH_CONNECT)) {
            runCatching {
                val adapter = app.getSystemService(BluetoothManager::class.java)?.adapter
                val payload = qr.toByteArray(Charsets.UTF_8)
                val advertiser = adapter?.bluetoothLeAdvertiser
                if (adapter != null && advertiser != null && adapter.isLeExtendedAdvertisingSupported &&
                    payload.size + 36 <= adapter.leMaximumAdvertisingDataLength) {
                    val data = AdvertiseData.Builder().addServiceUuid(challengeService).addServiceData(challengeService, payload).build()
                    val parameters = AdvertisingSetParameters.Builder().setLegacyMode(false)
                        .setConnectable(false).setScannable(false)
                        .setInterval(AdvertisingSetParameters.INTERVAL_MEDIUM)
                        .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_MEDIUM).build()
                    val callback = object : AdvertisingSetCallback() {
                        override fun onAdvertisingSetStarted(set: AdvertisingSet?, txPower: Int, status: Int) = Unit
                    }
                    advertiser.startAdvertisingSet(parameters, data, null, null, null, callback)
                    stop = { advertiser.stopAdvertisingSet(callback) }
                }
            }
        }
        onDispose { runCatching { stop?.invoke() } }
    }
}

@SuppressLint("MissingPermission")
@Composable
fun ListenForGateQr(active: Boolean, onQr: (String) -> Unit) {
    val app = LocalContext.current.applicationContext
    val receive by rememberUpdatedState(onQr)
    DisposableEffect(active) {
        var stop: (() -> Unit)? = null
        if (active && allowed(app, Manifest.permission.BLUETOOTH_SCAN) && allowed(app, Manifest.permission.BLUETOOTH_CONNECT)) {
            runCatching {
                val scanner = app.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner
                if (scanner != null) {
                    val filter = ScanFilter.Builder().setServiceData(challengeService, byteArrayOf()).build()
                    val settings = ScanSettings.Builder().setLegacy(false).setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
                    val callback = object : ScanCallback() {
                        override fun onScanResult(callbackType: Int, result: ScanResult) {
                            val data = result.scanRecord?.getServiceData(challengeService) ?: return
                            if (data.size in 60..280) receive(String(data, Charsets.UTF_8))
                        }
                    }
                    scanner.startScan(listOf(filter), settings, callback)
                    stop = { scanner.stopScan(callback) }
                }
            }
        }
        onDispose { runCatching { stop?.invoke() } }
    }
}

@Composable
fun GateBluetoothPermissionButton(advertise: Boolean, active: Boolean, onChange: (Boolean) -> Unit) {
    if (Build.VERSION.SDK_INT < 31) return
    val permission = if (advertise) Manifest.permission.BLUETOOTH_ADVERTISE else Manifest.permission.BLUETOOTH_SCAN
    val context = LocalContext.current
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        onChange(grants[permission] == true && grants[Manifest.permission.BLUETOOTH_CONNECT] == true)
    }
    val title = when {
        active && advertise -> "블루투스 방송 끄기"
        active -> "블루투스 찾기 끄기"
        advertise -> "블루투스 방송 켜기"
        else -> "가까운 입구 QR 찾기"
    }
    GhostButton(title) {
        when {
            active -> onChange(false)
            allowed(context, permission) && allowed(context, Manifest.permission.BLUETOOTH_CONNECT) -> onChange(true)
            else -> request.launch(arrayOf(permission, Manifest.permission.BLUETOOTH_CONNECT))
        }
    }
}
