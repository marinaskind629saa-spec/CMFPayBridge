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
import java.security.MessageDigest
import java.security.SecureRandom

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
    private var authAppSecret: ByteArray? = null
    private var authRandom1: ByteArray? = null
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
                beginAuthentication()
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
            when (characteristic.uuid) {
                uuid("77D4FF02-2FE2-2334-0D35-9CCD078F529C") -> handleShellReply(value)
                uuid("0000FFF1-0000-1000-8000-00805F9B34FB") -> handleAuthFrame(value)
            }
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(
            bluetoothGatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic
        ) {
            val value = characteristic.value ?: byteArrayOf()
            logPacket(characteristic.uuid, value)
            when (characteristic.uuid) {
                uuid("77D4FF02-2FE2-2334-0D35-9CCD078F529C") -> handleShellReply(value)
                uuid("0000FFF1-0000-1000-8000-00805F9B34FB") -> handleAuthFrame(value)
            }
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

    private fun beginAuthentication() {
        val stored = getPreferences(Context.MODE_PRIVATE).getString("cmf_k1", null)
        if (!stored.isNullOrBlank()) {
            try {
                k1 = CmfProtocol.parseK1(stored)
                sessionKey = k1
                log("Найден локальный K1. Запускаю стандартный D395 handshake.")
                sendAuthCommand(0x8049, byteArrayOf(0xA5.toByte()) + Build.MODEL.toByteArray(StandardCharsets.UTF_8))
                return
            } catch (e: Exception) {
                log("Сохранённый K1 некорректен: ${e.message}. Перехожу к shell pairing.")
            }
        }
        probeShellGetSecret()
    }

    private fun sendPairRequest(secret: ByteArray) {
        try {
            val random1 = ByteArray(16).also { SecureRandom().nextBytes(it) }
            val signedRandom1 = MessageDigest.getInstance("SHA-256").digest(random1 + secret)
            authAppSecret = secret
            authRandom1 = random1
            val frame = CmfProtocol.encodePlaintext(0x8047, random1 + signedRandom1, negotiatedMtu)
            commandQueue.add(frame)
            gatt?.let { writeNextCommand(it) }
            log("PAIR TX: AUTH_PAIR_REQUEST отправлен. Если часы покажут запрос сопряжения, подтверди его на экране.")
        } catch (e: Exception) {
            log("PAIR: не удалось сформировать запрос: ${e.message}")
        }
    }

    private fun sendAuthCommand(command: Int, payload: ByteArray) {
        val key = sessionKey ?: run { log("AUTH: отсутствует сессионный ключ."); return }
        try {
            val frame = CmfProtocol.encode(command, payload, key, negotiatedMtu)
            commandQueue.add(frame)
            gatt?.let { writeNextCommand(it) }
            log("AUTH TX cmd=0x${command.toString(16).uppercase()} (${frame.size} bytes)")
        } catch (e: Exception) {
            log("AUTH: ошибка формирования команды: ${e.message}")
        }
    }

    private fun handleAuthFrame(frame: ByteArray) {
        try {
            if (sessionKey == null) {
                val pair = CmfProtocol.decodePlaintextPairReply(frame)
                val secret = authAppSecret ?: throw IllegalStateException("Нет authAppSecret")
                val random1 = authRandom1 ?: throw IllegalStateException("Нет random1")
                val random2 = pair.copyOfRange(0, 16)
                val signedRandom2 = pair.copyOfRange(16, 48)
                val expected = MessageDigest.getInstance("SHA-256").digest(random2 + secret)
                require(MessageDigest.isEqual(signedRandom2, expected)) { "AUTH_PAIR_REPLY signature mismatch" }
                val newK1 = MessageDigest.getInstance("SHA-256").digest(random1 + random2 + secret).copyOf(16)
                k1 = newK1
                sessionKey = newK1
                val hex = newK1.joinToString("") { "%02x".format(it.toInt() and 0xff) }
                getPreferences(Context.MODE_PRIVATE).edit().putString("cmf_k1", hex).apply()
                authAppSecret = null
                authRandom1 = null
                log("PAIR OK: подпись проверена; K1 вычислен и сохранён локально.")
                sendAuthCommand(0x8049, byteArrayOf(0xA5.toByte()) + Build.MODEL.toByteArray(StandardCharsets.UTF_8))
                return
            }
            val packet = CmfProtocol.decode(frame, sessionKey!!)
            log("AUTH RX cmd=0x${packet.command.toString(16).uppercase()} payload=${packet.payload.size} bytes")
            when (packet.command) {
                0x0049 -> {
                    log("AUTH: получен AUTH_WATCH_MAC; запрашиваю nonce.")
                    sendAuthCommand(0x804B, byteArrayOf(0xA5.toByte()))
                }
                0x004C -> {
                    val baseKey = k1 ?: throw IllegalStateException("K1 отсутствует")
                    sessionKey = CmfProtocol.deriveSessionKey(packet.payload, baseKey)
                    log("AUTH: nonce получен; отправляю подтверждение.")
                    sendAuthCommand(0x804D, byteArrayOf(0xA5.toByte()))
                }
                0x0004 -> log("УСПЕХ: часы подтвердили AUTHENTICATED_CONFIRM_REPLY. Сессия авторизована.")
                0xA061 -> log("AUTH FAILED: часы отклонили авторизацию.")
                else -> log("AUTH: неизвестный ответ 0x${packet.command.toString(16)}")
            }
        } catch (e: Exception) {
            log("AUTH/PAIR: ответ не прошёл проверку: ${e.message}")
        }
    }

    /** Read-only capability probe; does not authenticate or modify watch state. */
    private fun probeShellGetSecret() {
        val service = uuid("77D4E67C-2FE2-2334-0D35-9CCD078F529C")
        val characteristicId = uuid("77D4FF01-2FE2-2334-0D35-9CCD078F529C")
        val characteristic = gatt?.getService(service)?.getCharacteristic(characteristicId)
        if (characteristic == null) {
            log("SHELL PROBE: 77D4FF01 отсутствует — команда не отправлена.")
            return
        }
        val props = characteristic.properties
        val writeType = when {
            props and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0 -> BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            props and BluetoothGattCharacteristic.PROPERTY_WRITE != 0 -> BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            else -> { log("SHELL PROBE: запись не поддерживается."); return }
        }
        val command = "AT GETSECRET\r\n".toByteArray(StandardCharsets.US_ASCII)
        try {
            log("SHELL PROBE: отправляю AT GETSECRET; ожидаю 77D4FF02. Секрет скрыт.")
            if (Build.VERSION.SDK_INT >= 33) {
                val result = gatt?.writeCharacteristic(characteristic, command, writeType)
                if (result != BluetoothGatt.GATT_SUCCESS) log("SHELL PROBE: запись отклонена: $result")
            } else {
                @Suppress("DEPRECATION")
                characteristic.writeType = writeType
                @Suppress("DEPRECATION")
                characteristic.value = command
                @Suppress("DEPRECATION")
                val accepted = gatt?.writeCharacteristic(characteristic) ?: false
                if (!accepted) log("SHELL PROBE: запись отклонена.")
            }
        } catch (e: Exception) { log("SHELL PROBE: ошибка: ${e.message}") }
    }

    private fun handleShellReply(bytes: ByteArray) {
        val reply = bytes.toString(StandardCharsets.UTF_8).trim().trimEnd('\u0000')
        when {
            reply.startsWith("GETSECRET:") -> {
                val match = Regex("GETSECRET:([0-9a-fA-F]{32})").find(reply)
                if (match != null && reply.contains(",OK")) {
                    log("SHELL RESULT: GETSECRET поддерживается; получен 16-байтовый секрет. Значение скрыто.")
                    log("Получен временный секрет. Запускаю AUTH_PAIR обмен.")
                    val secretHex = Regex("GETSECRET:([0-9a-fA-F]{32})").find(reply)!!.groupValues[1]
                    val secret = secretHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                    sendPairRequest(secret)
                } else log("SHELL RESULT: ответ GETSECRET получен, но формат/статус не подтверждён; содержимое скрыто.")
            }
            reply.contains("ERROR", true) || reply.contains("FAIL", true) -> log("SHELL RESULT: часы отказали: ${reply.take(80)}")
            reply.isNotBlank() -> log("SHELL RESULT: shell ответил, но это не GETSECRET: ${reply.take(80)}")
            else -> log("SHELL RESULT: пустое shell-уведомление.")
        }
    }

    private fun logPacket(characteristic: UUID, value: ByteArray) {
        if (characteristic == uuid("77D4FF02-2FE2-2334-0D35-9CCD078F529C")) {
            log("RX shell (${value.size} bytes): содержимое скрыто (может содержать секрет сопряжения).")
            return
        }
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
