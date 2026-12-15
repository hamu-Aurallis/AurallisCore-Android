package com.aurallis.core

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.os.Build
import android.util.Log

data class UsbDacCandidate(
    val device: UsbDevice,
    val displayName: String,
    val hasPermission: Boolean,
    val vendorId: Int = device.vendorId,
    val productId: Int = device.productId,
    val vidPid: String = formatVidPid(device.vendorId, device.productId)
)

object UsbAudioManager {
    private const val TAG = "AurallisUSB"
    const val ACTION_USB_PERMISSION = "com.aurallis.core.USB_PERMISSION"

    private var registered = false
    private var onStateChanged: (() -> Unit)? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION,
                UsbManager.ACTION_USB_DEVICE_ATTACHED,
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    Log.i(TAG, "USB event: ${intent.action}")
                    onStateChanged?.invoke()
                }
            }
        }
    }

    fun register(context: Context, listener: () -> Unit) {
        onStateChanged = listener
        if (registered) return
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        val appCtx = context.applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appCtx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            appCtx.registerReceiver(receiver, filter)
        }
        registered = true
    }

    fun findAudioDac(context: Context): UsbDacCandidate? {
        val mgr = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return null
        for (dev in mgr.deviceList.values) {
            if (isUsbAudioDevice(dev)) {
                val label = listOfNotNull(dev.manufacturerName, dev.productName)
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .joinToString(" ")
                    .ifEmpty { String.format("USB DAC (%04X:%04X)", dev.vendorId, dev.productId) }
                return UsbDacCandidate(
                    device = dev,
                    displayName = label,
                    hasPermission = mgr.hasPermission(dev)
                )
            }
        }
        return null
    }

    private fun isUsbAudioDevice(dev: UsbDevice): Boolean {
        if (dev.deviceClass == UsbConstants.USB_CLASS_AUDIO) return true
        for (i in 0 until dev.interfaceCount) {
            val intf = dev.getInterface(i)
            if (intf.interfaceClass == UsbConstants.USB_CLASS_AUDIO) return true
        }
        return false
    }

    fun requestPermission(context: Context, device: UsbDevice) {
        val mgr = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pi = PendingIntent.getBroadcast(
            context,
            0,
            Intent(ACTION_USB_PERMISSION).setPackage(context.packageName),
            flags
        )
        mgr.requestPermission(device, pi)
    }

    fun openDevice(context: Context, device: UsbDevice): UsbDeviceConnection? {
        val mgr = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return null
        if (!mgr.hasPermission(device)) return null
        return mgr.openDevice(device)
    }
}
