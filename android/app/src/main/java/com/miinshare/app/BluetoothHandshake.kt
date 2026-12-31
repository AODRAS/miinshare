package com.miinshare.app

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 可选的安卓经典蓝牙 RFCOMM 近场安全握手模块：
 * - 仅用于近距离交换局域网配对地址与一次性密钥（拿到后再走高速 Wi-Fi 局域网同步）；
 * - 主机端：listenUsingRfcommWithServiceRecord 监听加密蓝牙通道；
 * - 客户端：先尝试标准 UUID 连接（手机↔手机），失败则尝试直连 RFCOMM 通道 7（兼容 Windows 电脑）。
 */
object BluetoothHandshake {
    private val SERVICE_UUID: UUID = UUID.fromString("7b5c6d10-4c9a-4d3e-9a4e-6c8b7f5a3e12")
    private const val PC_RFCOMM_CHANNEL = 7

    private val hosting = AtomicBoolean(false)
    private var serverSocket: BluetoothServerSocket? = null
    private var serverThread: Thread? = null

    fun isAvailable(context: Context): Boolean {
        val mgr = context.getSystemService(BluetoothManager::class.java)
        val adapter = mgr?.adapter
        return adapter != null && adapter.isEnabled
    }

    @SuppressLint("MissingPermission")
    fun listPairedDevices(context: Context): List<BluetoothDevice> {
        val adapter: BluetoothAdapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            ?: return emptyList()
        if (!adapter.isEnabled) return emptyList()
        return try {
            adapter.bondedDevices?.toList()?.sortedBy { it.name ?: it.address } ?: emptyList()
        } catch (_: SecurityException) {
            emptyList()
        }
    }

    @SuppressLint("MissingPermission")
    fun startHostHandshake(
        context: Context,
        payloadProvider: () -> JSONObject,
        onDelivered: (String) -> Unit,
    ): Pair<Boolean, String> {
        stopHostHandshake()
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            ?: return Pair(false, "本机不支持蓝牙或未开启蓝牙")
        if (!adapter.isEnabled) return Pair(false, "请先开启手机蓝牙")

        val ss = try {
            adapter.listenUsingRfcommWithServiceRecord("miinshare-pairing", SERVICE_UUID)
        } catch (e: Exception) {
            return Pair(false, "开启蓝牙握手失败：${e.message ?: "权限不足"}")
        }
        serverSocket = ss
        hosting.set(true)
        serverThread = Thread {
            try {
                while (hosting.get()) {
                    val sock = try {
                        ss.accept()
                    } catch (_: Exception) {
                        break
                    }
                    try {
                        val raw = (payloadProvider().toString() + "\n").toByteArray(Charsets.UTF_8)
                        sock.outputStream.write(raw)
                        sock.outputStream.flush()
                        onDelivered(sock.remoteDevice?.name ?: "蓝牙设备")
                    } catch (_: Exception) {
                    } finally {
                        try {
                            sock.close()
                        } catch (_: Exception) {
                        }
                    }
                }
            } finally {
                hosting.set(false)
            }
        }.apply {
            name = "android-bt-host"
            isDaemon = true
            start()
        }
        return Pair(true, "蓝牙安全握手已开启")
    }

    fun stopHostHandshake() {
        hosting.set(false)
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        serverThread?.interrupt()
        serverThread = null
    }

    /** 通过蓝牙向已配对设备请求一次性配对链接与设备身份信息。 */
    @SuppressLint("MissingPermission")
    fun fetchPairingFromDevice(device: BluetoothDevice): Pair<Boolean, JSONObject?> {
        // 1. 优先尝试标准 SDP UUID（兼容手机主机）
        val uuidSock = try {
            device.createRfcommSocketToServiceRecord(SERVICE_UUID)
        } catch (_: Exception) {
            null
        }
        if (uuidSock != null) {
            val res = tryReadHandshake(uuidSock)
            if (res != null) return Pair(true, res)
        }

        // 2. 回退尝试直连 RFCOMM 通道 7（兼容 Windows PC 主机）
        val chSock = try {
            val method = device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
            method.invoke(device, PC_RFCOMM_CHANNEL) as? BluetoothSocket
        } catch (_: Exception) {
            null
        }
        if (chSock != null) {
            val res = tryReadHandshake(chSock)
            if (res != null) return Pair(true, res)
        }
        return Pair(false, null)
    }

    @SuppressLint("MissingPermission")
    private fun tryReadHandshake(sock: BluetoothSocket): JSONObject? {
        return try {
            sock.connect()
            val line = BufferedReader(InputStreamReader(sock.inputStream, Charsets.UTF_8)).readLine()
                ?: return null
            val obj = JSONObject(line.trim())
            if (obj.optString("url").isNotEmpty()) obj else null
        } catch (_: Exception) {
            null
        } finally {
            try {
                sock.close()
            } catch (_: Exception) {
            }
        }
    }
}
