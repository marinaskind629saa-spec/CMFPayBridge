
package com.cmfpay.bridge

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.UUID

class MainActivity : Activity() {

    private val serviceId =
        UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb")
    private val notifyId =
        UUID.fromString("0000fff1-0000-1000-8000-00805f9b34fb")
    private val writeId =
        UUID.fromString("0000fff2-0000-1000-8000-00805f9b34fb")
    private val cccdId =
        UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    private lateinit var output: TextView
    private var gatt: BluetoothGatt? = null
    private var scanning = false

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
            text = "CMF Pay Bridge\nДиагностический режим BLE\n"
            textSize = 16f
            setPadding(20, 20, 20, 20)
        }

        val scanButton = Button(this).apply {
            text = "Найти часы"
            setOnClickListener {
                if (hasPermissions()) scanDevices()
                else requestBtPermissions()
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
            log("Bluetooth выключен или недоступен.")
            return
        }

        if (scanning) return

        try {
            log("Поиск BLE-устройств...")
            scanning = true

            bluetooth.bluetoothLeScanner.startScan(scanCallback)

            output.postDelayed({
                if (scanning) {
                    try {
                        bluetooth.bluetoothLeScanner.stopScan(scanCallback)
                    } catch (_: SecurityException) {
                    }
                    scanning = false
                    log("Поиск завершён.")
                }
            }, 12000)

        } catch (e: SecurityException) {
            scanning = false
            log("Нет разрешения Bluetooth: ${e.message}")
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(
            callbackType: Int,
            result: ScanResult
        ) {
            val device = result.device

            try {
                val name = device.name ?: "Без имени"
                log("Найдено: $name | ${device.address}")

                if (name.contains("CMF", true) ||
                    name.contains("Watch", true)) {
                    try {
                        adapter?.bluetoothLeScanner?.stopScan(this)
                    } catch (_: SecurityException) {
                    }
                    scanning = false
                    connect(device)
                }
            } catch (e: SecurityException) {
                log("Ошибка доступа к устройству.")
            }
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            log("Ошибка сканирования: $errorCode")
        }
    }

    private fun connect(device: BluetoothDevice) {
        try {
            log("Подключение к ${device.address}...")
            gatt?.close()
            gatt = device.connectGatt(
                this,
                false,
                gattCallback,
                BluetoothDevice.TRANSPORT_LE
            )
        } catch (e: SecurityException) {
            log("Не удалось подключиться: ${e.message}")
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(
            bluetoothGatt: BluetoothGatt,
            status: Int,
            newState: Int
        ) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                log("Часы подключены. Поиск сервисов...")
                bluetoothGatt.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                log("Соединение разорвано. Код: $status")
            }
        }

        override fun onServicesDiscovered(
            bluetoothGatt: BluetoothGatt,
            status: Int
        ) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                log("Ошибка поиска сервисов: $status")
                return
            }

            val service = bluetoothGatt.getService(serviceId)

            if (service == null) {
                log("Сервис FFF0 не найден.")
                return
            }

            log("Сервис FFF0 найден.")

            val notify = service.getCharacteristic(notifyId)
            val write = service.getCharacteristic(writeId)

            log("FFF1 Notify: ${notify != null}")
            log("FFF2 Write: ${write != null}")

            if (notify != null) {
                enableNotifications(bluetoothGatt, notify)
            }
        }

        private fun enableNotifications(
            bluetoothGatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            try {
                bluetoothGatt.setCharacteristicNotification(
                    characteristic,
                    true
                )

                val descriptor = characteristic.getDescriptor(cccdId)

                if (descriptor == null) {
                    log("Дескриптор уведомлений не найден.")
                    return
                }

                if (Build.VERSION.SDK_INT >= 33) {
                    val result = bluetoothGatt.writeDescriptor(
                        descriptor,
                        BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    )
                    log("Включение уведомлений: $result")
                } else {
                    @Suppress("DEPRECATION")
                    descriptor.value =
                        BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    @Suppress("DEPRECATION")
                    val result = bluetoothGatt.writeDescriptor(descriptor)
                    log("Включение уведомлений: $result")
                }
            } catch (e: SecurityException) {
                log("Ошибка разрешения: ${e.message}")
            }
        }

        override fun onDescriptorWrite(
            bluetoothGatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            log("Настройка уведомлений: $status")
        }

        override fun onCharacteristicChanged(
            bluetoothGatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            log("Получен пакет ${characteristic.uuid}: " +
                value.joinToString(" ") { "%02X".format(it) })
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(
            bluetoothGatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            val value = characteristic.value ?: return
            log("Получен пакет: " +
                value.joinToString(" ") { "%02X".format(it) })
        }
    }

    override fun onDestroy() {
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (_: SecurityException) {
        }
        gatt = null
        super.onDestroy()
    }
}
