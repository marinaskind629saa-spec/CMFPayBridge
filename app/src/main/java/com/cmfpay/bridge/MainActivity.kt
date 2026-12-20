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
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.ArrayDeque
import java.util.UUID
import java.nio.charset.StandardCharsets

/**
 * Read-only BLE protocol diagnostic for CMF Watch Pro D395.
 *
 * It enables notifications on known Gadgetbridge receive characteristics.
 * It deliberately sends no undocumented watch commands and does not attempt
 * authentication until the K1 flow is implemented.
 */
class MainActivity : Activity() {

    private val deviceAddress = "2C:BE:EB:EF:FF:00"

    private data class NotifyTarget(val service: UUID, val characteristic: UUID)

    private val targets = listOf(
        NotifyTarget(uuid("0000FFF0-0000-1000-8000-00805F9B34FB"), uuid("0000FFF1-0000-1000-8000-00805F9B34FB")),
        NotifyTarget(uuid("02F00000-0000-0000-0000-00000000FFE0"), uuid("02F00000-0000-0000-0000-00000000FFE2")),
        NotifyTarget(uuid("77D4E67C-2FE2-2334-0D35-9CCD078F529C"), uuid("77D4FF02-2FE2-2334-0D35-9CCD078F529C")),
        NotifyTarget(uuid("0000FFD0-0000-1000-8000-00805F9B34FB"), uuid("0000FFD2-0000-1000-8000-00805F9B34FB")),
        NotifyTarget(uuid("0000FFD0-0000-1000-8000-00805F9B34FB"), uuid("0000FFD3-0000-1000-8000-00805F9B34FB"))
    )

    private val cccdId = uuid("00002902-0000-1000-8000-00805F9B34FB")
    private lateinit var output: TextView
    private var gatt: BluetoothGatt? = null
    private val notificationQueue = ArrayDeque<BluetoothGattCharacteristic>()
    private var waitingForDescriptor = false
    private lateinit var keyInput: EditText
    private var negotiatedMtu = 23
    private var k1: ByteArray? = null
    private var sessionKey: ByteArray? = null
    private var writeInProgress = false
    private val commandQueue = ArrayDeque<ByteArray>()

    private val bluetoothManager: BluetoothManager
        get() = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager

    private fun uuid(value: String) = UUID.fromString(value)

    private fun log(message: String) {
        runOnUiThread { output.append("\n$message") }
    }

    private fun hasPermissions(): Boolean =
        Build.VERSION.SDK_INT < 31 ||
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun requestBtPermissions() {
        if (Build.VERSION.SDK_INT >= 31) {
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 100)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        output = TextView(this).apply {
            text = "CMF Pay Bridge 0.2.0\nCMF Watch Pro D395 — BLE + authentication\nK1 stays on this device.\n"
            textSize = 14f
            setPadding(20, 20, 20, 20)
        }

        keyInput = EditText(this).apply {
            hint = "K1: 32 hex-символа (хранится только на телефоне)"
            singleLine = true
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(getPreferences(Context.MODE_PRIVATE).getString("cmf_k1", ""))
        }
        val saveKeyButton = Button(this).apply {
            text = "Сохранить K1 на телефоне"
            setOnClickListener {
                val value = keyInput.text.toString().trim().removePrefix("0x").removePrefix("0X")
                if (value.matches(Regex("[0-9a-fA-F]{32}"))) {
                    getPreferences(Context.MODE_PRIVATE).edit().putString("cmf_k1", value).apply()
                    log("K1 сохранён локально. Не отправляйте его никому.")
                } else {
                    log("K1 не сохранён: требуется ровно 32 шестнадцатеричных символа.")
                }
            }
        }
        val connectButton = Button(this).apply {
            text = "Подключиться к часам"
            setOnClickListener {
                if (hasPermissions()) connectToWatch() else requestBtPermissions()
            }
        }
        val disconnectButton = Button(this).apply {
            text = "Отключиться"
            setOnClickListener { disconnectWatch() }
        }

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 16, 16, 16)
            // Move the connect button down by approximately 2 cm (126 dp).
            addView(android.view.View(this@MainActivity), LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, (126 * resources.displayMetrics.density).toInt()
            ))
            addView(keyInput)
            addView(saveKeyButton)
            addView(connectButton)
            addView(disconnectButton)
            addView(ScrollView(this@MainActivity).apply { addView(output) },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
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
            gatt = adapter.getRemoteDevice(deviceAddress).connectGatt(
                this, false, gattCallback, BluetoothDevice.TRANSPORT_LE
            )
        } catch (e: SecurityException) {
            log("Ошибка разрешения Bluetooth: ${e.message}")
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
            bluetoothGatt: BluetoothGatt, status: Int, newState: Int
        ) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                log("Ошибка соединения. GATT status=$status")
                return
            }
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    log("CONNECTED. Запрашиваю MTU…")
                    if (!bluetoothGatt.requestMtu(247)) bluetoothGatt.discoverServices()
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    log("DISCONNECTED.")
                    notificationQueue.clear()
                    commandQueue.clear()
                    waitingForDescriptor = false
                    writeInProgress = false
                    k1 = null
                    sessionKey = null
                }
            }
        }

        override fun onMtuChanged(bluetoothGatt: BluetoothGatt, mtu: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) negotiatedMtu = mtu
            log("MTU: $negotiatedMtu")
            bluetoothGatt.discoverServices()
        }

        override fun onServicesDiscovered(bluetoothGatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                log("Ошибка обнаружения сервисов: $status")
                return
            }

            log("GATT-сервисы обнаружены (${bluetoothGatt.services.size}):")
            bluetoothGatt.services.forEach { service ->
                log("SERVICE ${service.uuid}")
                service.characteristics.forEach { characteristic ->
                    val p = characteristic.properties
                    val flags = buildList {
                        if (p and BluetoothGattCharacteristic.PROPERTY_READ != 0) add("READ")
                        if (p and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) add("WRITE")
                        if (p and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) add("WRITE_NO_RESPONSE")
                        if (p and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) add("NOTIFY")
                        if (p and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) add("INDICATE")
                    }
                    log("  CHAR ${characteristic.uuid} [${flags.joinToString()}]")
                }
            }

            notificationQueue.clear()
            targets.forEach { target ->
                val characteristic = bluetoothGatt
                    .getService(target.service)
                    ?.getCharacteristic(target.characteristic)
                if (characteristic == null) {
                    log("NOT FOUND: ${target.characteristic}")
                } else {
                    val p = characteristic.properties
                    val canNotify = p and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0
                    val canIndicate = p and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0
                    if (canNotify || canIndicate) {
                        notificationQueue.add(characteristic)
                        log("RX CHANNEL: ${characteristic.uuid}")
                    } else {
                        log("FOUND WITHOUT NOTIFY/INDICATE: ${characteristic.uuid}")
                    }
                }
            }
            enableNextNotification(bluetoothGatt)
        }

        private fun enableNextNotification(bluetoothGatt: BluetoothGatt) {
            if (waitingForDescriptor) return
            if (notificationQueue.isEmpty()) {
                log("Подписка на RX-каналы завершена.")
                startAuthentication()
                return
            }

            val characteristic = notificationQueue.removeFirst()
            try {
                val localEnabled = bluetoothGatt.setCharacteristicNotification(characteristic, true)
                if (!localEnabled) {
                    log("Не удалось включить локальные уведомления: ${characteristic.uuid}")
                    enableNextNotification(bluetoothGatt)
                    return
                }
                val descriptor = characteristic.getDescriptor(cccdId)
                if (descriptor == null) {
                    log("CCCD отсутствует: ${characteristic.uuid}")
                    enableNextNotification(bluetoothGatt)
                    return
                }

                val enableValue =
                    if (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0)
                        BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE

                waitingForDescriptor = true
                if (Build.VERSION.SDK_INT >= 33) {
                    val result = bluetoothGatt.writeDescriptor(descriptor, enableValue)
                    if (result != BluetoothGatt.GATT_SUCCESS) {
                        waitingForDescriptor = false
                        log("Ошибка записи CCCD ${characteristic.uuid}: $result")
                        enableNextNotification(bluetoothGatt)
                    } else log("Включаю RX: ${characteristic.uuid}")
                } else {
                    @Suppress("DEPRECATION")
                    descriptor.value = enableValue
                    @Suppress("DEPRECATION")
                    val result = bluetoothGatt.writeDescriptor(descriptor)
                    if (!result) {
                        waitingForDescriptor = false
                        log("Не удалось записать CCCD: ${characteristic.uuid}")
                        enableNextNotification(bluetoothGatt)
                    } else log("Включаю RX: ${characteristic.uuid}")
                }
            } catch (e: Exception) {
                waitingForDescriptor = false
                log("Ошибка настройки RX ${characteristic.uuid}: ${e.message}")
                enableNextNotification(bluetoothGatt)
            }
        }

        override fun onDescriptorWrite(
            bluetoothGatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int
        ) {
            waitingForDescriptor = false
            log("CCCD ${descriptor.characteristic.uuid}: " +
                if (status == BluetoothGatt.GATT_SUCCESS) "OK" else "ошибка $status")
            enableNextNotification(bluetoothGatt)
        }

        override fun onCharacteristicChanged(
            bluetoothGatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            logPacket(characteristic.uuid, value)
            if (characteristic.uuid == uuid("0000FFF1-0000-1000-8000-00805F9B34FB")) handleAuthFrame(value)
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(
            bluetoothGatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic
        ) {
            val value = characteristic.value ?: byteArrayOf()
            logPacket(characteristic.uuid, value)
            if (characteristic.uuid == uuid("0000FFF1-0000-1000-8000-00805F9B34FB")) handleAuthFrame(value)
        }

        override fun onCharacteristicWrite(
            bluetoothGatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            writeInProgress = false
            if (status != BluetoothGatt.GATT_SUCCESS) {
                log("Ошибка записи ${characteristic.uuid}: GATT $status")
                commandQueue.clear()
            }
            writeNextCommand(bluetoothGatt)
        }
    }

    private fun startAuthentication() {
        val stored = getPreferences(Context.MODE_PRIVATE).getString("cmf_k1", null)
        if (stored.isNullOrBlank()) {
            log("АВТОРИЗАЦИЯ НЕ НАЧАТА: сначала сохраните K1 (32 hex-символа).")
            return
        }
        try {
            k1 = CmfProtocol.parseK1(stored)
            sessionKey = k1
            log("Начинаю D395 handshake: AUTH_PHONE_NAME (K1).")
            val payload = byteArrayOf(0xA5.toByte()) +
                android.os.Build.MODEL.toByteArray(StandardCharsets.UTF_8)
            sendAuthCommand(0x8049, payload)
        } catch (e: Exception) {
            log("Ошибка подготовки авторизации: ${e.message}")
        }
    }

    private fun sendAuthCommand(command: Int, payload: ByteArray) {
        val key = sessionKey ?: run {
            log("Нет ключа шифрования; команда отменена.")
            return
        }
        try {
            val frame = CmfProtocol.encode(command, payload, key, negotiatedMtu)
            commandQueue.add(frame)
            gatt?.let { writeNextCommand(it) }
            log("TX AUTH cmd=0x${command.toString(16).uppercase()} (${frame.size} bytes)")
        } catch (e: Exception) {
            log("Не удалось сформировать AUTH cmd=0x${command.toString(16)}: ${e.message}")
        }
    }

    private fun writeNextCommand(activeGatt: BluetoothGatt) {
        if (writeInProgress || commandQueue.isEmpty()) return
        val characteristic = activeGatt.getService(uuid("0000FFF0-0000-1000-8000-00805F9B34FB"))
            ?.getCharacteristic(uuid("0000FFF2-0000-1000-8000-00805F9B34FB"))
        if (characteristic == null) {
            log("ОШИБКА: FFF2 command-write characteristic не найдена.")
            commandQueue.clear()
            return
        }
        val frame = commandQueue.removeFirst()
        try {
            writeInProgress = true
            if (Build.VERSION.SDK_INT >= 33) {
                val result = activeGatt.writeCharacteristic(
                    characteristic, frame, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                )
                if (result != BluetoothGatt.GATT_SUCCESS) {
                    writeInProgress = false
                    log("writeCharacteristic вернул ошибку: $result")
                    commandQueue.clear()
                }
            } else {
                @Suppress("DEPRECATION")
                characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                @Suppress("DEPRECATION")
                characteristic.value = frame
                @Suppress("DEPRECATION")
                val accepted = activeGatt.writeCharacteristic(characteristic)
                if (!accepted) {
                    writeInProgress = false
                    log("Android отклонил запись команды.")
                    commandQueue.clear()
                }
            }
        } catch (e: Exception) {
            writeInProgress = false
            log("Ошибка BLE-записи: ${e.message}")
            commandQueue.clear()
        }
    }

    private fun handleAuthFrame(frame: ByteArray) {
        val key = sessionKey ?: return
        try {
            val packet = CmfProtocol.decode(frame, key)
            log("AUTH RX cmd=0x${packet.command.toString(16).uppercase()} payload=${packet.payload.size} bytes")
            when (packet.command) {
                0x0049 -> {
                    log("Часы ответили AUTH_WATCH_MAC. Запрашиваю nonce.")
                    sendAuthCommand(0x804B, byteArrayOf(0xA5.toByte()))
                }
                0x004C -> {
                    val baseKey = k1 ?: throw IllegalStateException("K1 отсутствует")
                    require(packet.payload.isNotEmpty()) { "Пустой AUTH_NONCE_REPLY" }
                    sessionKey = CmfProtocol.deriveSessionKey(packet.payload, baseKey)
                    log("Nonce получен. Переключаюсь на session key.")
                    sendAuthCommand(0x804D, byteArrayOf(0xA5.toByte()))
                }
                0x0004 -> log("УСПЕХ: D395 AUTHENTICATED_CONFIRM_REPLY. Сессия авторизована.")
                0xA061 -> log("Часы вернули AUTH_FAILED: K1 неверный или авторизация отклонена.")
                else -> log("Ответ авторизации не распознан: 0x${packet.command.toString(16)}")
            }
        } catch (e: Exception) {
            log("Не удалось расшифровать/проверить AUTH-ответ: ${e.message}")
        }
    }

    private fun logPacket(characteristic: UUID, value: ByteArray) {
        val hex = value.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
        log("RX ${characteristic} (${value.size} bytes):\n$hex")
    }

    override fun onDestroy() {
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (_: Exception) { }
        gatt = null
        super.onDestroy()
    }
}
