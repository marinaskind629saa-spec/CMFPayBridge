
package com.cmfpay.bridge

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.ArrayDeque
import java.util.UUID

class MainActivity : Activity() {

    private val deviceAddress = "2C:BE:EB:EF:FF:00"

    private val serviceId =
        UUID.fromString("0000FFD0-0000-1000-8000-00805F9B34FB")

    private val notifyId =
        UUID.fromString("0000FFD2-0000-1000-8000-00805F9B34FB")

    private val writeNotifyId =
        UUID.fromString("0000FFD3-0000-1000-8000-00805F9B34FB")

    private val cccdId =
        UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")

    private lateinit var output: TextView
    private var gatt: BluetoothGatt? = null

    private val notificationQueue =
        ArrayDeque<BluetoothGattCharacteristic>()

    private var waitingForDescriptor = false

    private val bluetoothManager: BluetoothManager
        get() = getSystemService(
            Context.BLUETOOTH_SERVICE
        ) as BluetoothManager

    private fun log(message: String) {
        runOnUiThread {
            output.append("\n$message")
        }
    }

    private fun hasPermissions(): Boolean {
        return Build.VERSION.SDK_INT < 31 ||
            checkSelfPermission(
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestBtPermissions() {
        if (Build.VERSION.SDK_INT >= 31) {
            requestPermissions(
                arrayOf(Manifest.permission.BLUETOOTH_CONNECT),
                100
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        output = TextView(this).apply {
            text = "CMF Pay Bridge\nДиагностика CMF Watch Pro\n"
            textSize = 15f
            setPadding(20, 20, 20, 20)
        }

        val connectButton = Button(this).apply {
            text = "Подключиться к CMF Watch Pro"
            setOnClickListener {
                if (hasPermissions()) {
                    connectToWatch()
                } else {
                    requestBtPermissions()
                }
            }
        }

        val disconnectButton = Button(this).apply {
            text = "Отключиться"
            setOnClickListener {
                disconnectWatch()
            }
        }

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 16, 16, 16)
            addView(connectButton)
            addView(disconnectButton)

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

    private fun connectToWatch() {
        try {
            val adapter = bluetoothManager.adapter

            if (adapter == null || !adapter.isEnabled) {
                log("ОШИБКА: Bluetooth выключен.")
                return
            }

            log("Подключение к $deviceAddress ...")

            gatt?.close()
            gatt = null

            val device = adapter.getRemoteDevice(deviceAddress)

            gatt = device.connectGatt(
                this,
                false,
                gattCallback,
                BluetoothDevice.TRANSPORT_LE
            )

        } catch (e: SecurityException) {
            log("Ошибка разрешения: ${e.message}")
        } catch (e: IllegalArgumentException) {
            log("Некорректный MAC-адрес: ${e.message}")
        } catch (e: Exception) {
            log("Ошибка подключения: ${e.message}")
        }
    }

    private fun disconnectWatch() {
        try {
            gatt?.disconnect()
            log("Запрошено отключение.")
        } catch (e: Exception) {
            log("Ошибка отключения: ${e.message}")
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(
            bluetoothGatt: BluetoothGatt,
            status: Int,
            newState: Int
        ) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                log("Ошибка соединения. Код: $status")
                return
            }

            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    log("CONNECTED: часы подключены.")
                    log("Поиск BLE-сервисов...")
                    bluetoothGatt.discoverServices()
                }

                BluetoothProfile.STATE_DISCONNECTED -> {
                    log("DISCONNECTED: соединение закрыто.")
                    notificationQueue.clear()
                    waitingForDescriptor = false
                }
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

            log("Сервисы обнаружены.")

            val service = bluetoothGatt.getService(serviceId)

            if (service == null) {
                log("Сервис FFD0 НЕ найден.")
                log("Доступные сервисы:")

                for (item in bluetoothGatt.services) {
                    log(item.uuid.toString())
                }
                return
            }

            log("Сервис FFD0 найден.")

            val ffd1 = service.getCharacteristic(
                UUID.fromString(
                    "0000FFD1-0000-1000-8000-00805F9B34FB"
                )
            )

            val ffd2 = service.getCharacteristic(notifyId)
            val ffd3 = service.getCharacteristic(writeNotifyId)

            log("FFD1 найден: ${ffd1 != null}")
            log("FFD2 найден: ${ffd2 != null}")
            log("FFD3 найден: ${ffd3 != null}")

            notificationQueue.clear()

            if (ffd2 != null &&
                ffd2.properties and
                BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0
            ) {
                notificationQueue.add(ffd2)
            }

            if (ffd3 != null &&
                ffd3.properties and
                BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0
            ) {
                notificationQueue.add(ffd3)
            }

            enableNextNotification(bluetoothGatt)
        }

        private fun enableNextNotification(
            bluetoothGatt: BluetoothGatt
        ) {
            if (waitingForDescriptor) return

            if (notificationQueue.isEmpty()) {
                log("Настройка уведомлений завершена.")
                return
            }

            val characteristic = notificationQueue.removeFirst()

            try {
                val enabled =
                    bluetoothGatt.setCharacteristicNotification(
                        characteristic,
                        true
                    )

                if (!enabled) {
                    log("Не удалось включить локальные уведомления: ${characteristic.uuid}")
                    enableNextNotification(bluetoothGatt)
                    return
                }

                val descriptor =
                    characteristic.getDescriptor(cccdId)

                if (descriptor == null) {
                    log("CCCD отсутствует: ${characteristic.uuid}")
                    enableNextNotification(bluetoothGatt)
                    return
                }

                waitingForDescriptor = true

                if (Build.VERSION.SDK_INT >= 33) {
                    val result = bluetoothGatt.writeDescriptor(
                        descriptor,
                        BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    )

                    if (result != BluetoothGatt.GATT_SUCCESS) {
                        waitingForDescriptor = false
                        log("Ошибка записи CCCD: $result")
                        enableNextNotification(bluetoothGatt)
                    } else {
                        log("Настройка уведомлений: ${characteristic.uuid}")
                    }
                } else {
                    @Suppress("DEPRECATION")
                    descriptor.value =
                        BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE

                    @Suppress("DEPRECATION")
                    val result =
                        bluetoothGatt.writeDescriptor(descriptor)

                    if (!result) {
                        waitingForDescriptor = false
                        log("Не удалось записать CCCD.")
                        enableNextNotification(bluetoothGatt)
                    } else {
                        log("Настройка уведомлений: ${characteristic.uuid}")
                    }
                }

            } catch (e: Exception) {
                waitingForDescriptor = false
                log("Ошибка уведомлений: ${e.message}")
                enableNextNotification(bluetoothGatt)
            }
        }

        override fun onDescriptorWrite(
            bluetoothGatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            waitingForDescriptor = false

            log(
                "CCCD ${descriptor.characteristic.uuid}: " +
                    if (status == BluetoothGatt.GATT_SUCCESS)
                        "успешно включён"
                    else
                        "ошибка $status"
            )

            enableNextNotification(bluetoothGatt)
        }

        override fun onCharacteristicChanged(
            bluetoothGatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            log(
                "ПАКЕТ ${characteristic.uuid}:\n" +
                    value.joinToString(" ") {
                        "%02X".format(it.toInt() and 0xFF)
                    }
            )
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(
            bluetoothGatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            val value = characteristic.value ?: return

            log(
                "ПАКЕТ ${characteristic.uuid}:\n" +
                    value.joinToString(" ") {
                        "%02X".format(it.toInt() and 0xFF)
                    }
            )
        }
    }

    override fun onDestroy() {
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (_: Exception) {
        }

        gatt = null
        super.onDestroy()
    }
}
