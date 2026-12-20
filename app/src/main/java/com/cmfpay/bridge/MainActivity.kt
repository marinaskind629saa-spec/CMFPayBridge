
package com.cmfpay.bridge

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {

    private lateinit var output: TextView
    private var scanning = false
    private val foundDevices = mutableSetOf<String>()

    private val adapter: BluetoothAdapter?
        get() {
            val manager =
                getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            return manager.adapter
        }

    private fun log(message: String) {
        runOnUiThread {
            output.append("\n$message")
        }
    }

    private fun hasPermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= 31) {
            checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestBtPermissions() {
        val permissions = if (Build.VERSION.SDK_INT >= 31) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        requestPermissions(permissions, 100)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        output = TextView(this).apply {
            text = "CMF Pay Bridge\nДиагностика BLE\n"
            textSize = 15f
            setPadding(20, 20, 20, 20)
        }

        val scanButton = Button(this).apply {
            text = "Найти все BLE-устройства"
            setOnClickListener {
                if (hasPermissions()) {
                    scanDevices()
                } else {
                    requestBtPermissions()
                }
            }
        }

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 16, 16, 16)
            addView(scanButton)
            addView(
                ScrollView(this@MainActivity).apply {
                    addView(output)
                },
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    0,
                    1f
                )
            )
        }

        setContentView(layout)
    }

    private fun scanDevices() {
        val bluetooth = adapter

        if (bluetooth == null || !bluetooth.isEnabled) {
            log("ОШИБКА: Bluetooth выключен или недоступен.")
            return
        }

        if (scanning) {
            log("Сканирование уже выполняется.")
            return
        }

        try {
            val scanner = bluetooth.bluetoothLeScanner

            if (scanner == null) {
                log("ОШИБКА: BLE Scanner недоступен.")
                return
            }

            foundDevices.clear()
            output.text = "CMF Pay Bridge\nДиагностика BLE\n"

            log("Начинаю сканирование...")
            scanning = true

            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()

            scanner.startScan(null, settings, scanCallback)

            output.postDelayed({
                if (scanning) {
                    try {
                        scanner.stopScan(scanCallback)
                    } catch (e: Exception) {
                        log("Ошибка остановки: ${e.message}")
                    }

                    scanning = false
                    log("Сканирование завершено.")
                    log("Всего найдено устройств: ${foundDevices.size}")
                }
            }, 15000)

        } catch (e: SecurityException) {
            scanning = false
            log("ОШИБКА РАЗРЕШЕНИЙ: ${e.message}")
        } catch (e: Exception) {
            scanning = false
            log("ОШИБКА СКАНЕРА: ${e.message}")
        }
    }

    private val scanCallback = object : ScanCallback() {

        override fun onScanResult(
            callbackType: Int,
            result: ScanResult
        ) {
            try {
                val device = result.device
                val address = device.address

                if (!foundDevices.add(address)) return

                val name = result.scanRecord?.deviceName
                    ?: try {
                        device.name
                    } catch (_: SecurityException) {
                        null
                    }
                    ?: "Без имени"

                log(
                    "УСТРОЙСТВО №${foundDevices.size}\n" +
                    "Имя: $name\n" +
                    "MAC: $address\n" +
                    "RSSI: ${result.rssi} dBm\n" +
                    "----------------------"
                )

            } catch (e: Exception) {
                log("Ошибка обработки устройства: ${e.message}")
            }
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            for (result in results) {
                onScanResult(ScanSettings.CALLBACK_TYPE_ALL_MATCHES, result)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            log("ОШИБКА СКАНИРОВАНИЯ: код $errorCode")
        }
    }

    override fun onDestroy() {
        try {
            adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Exception) {
        }

        scanning = false
        super.onDestroy()
    }
}
