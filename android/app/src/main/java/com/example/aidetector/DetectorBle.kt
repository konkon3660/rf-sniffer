package com.example.aidetector

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.UUID

/**
 * ESP32 "AI-Detector"와 블루투스(BLE)로 통신한다.
 *
 * 장치 쪽은 Nordic UART Service(NUS)를 쓴다.
 *   - TX(장치→앱): 알림(notify)으로 JSON 한 줄씩 온다. 한 줄이 여러 알림으로 나뉠 수 있어 '\n'까지 모아서 처리한다.
 *   - RX(앱→장치): "BASELINE\n" 같은 글자 명령을 쓴다.
 *
 * 안드로이드 GATT는 한 번에 요청 하나만 처리하므로(MTU → 서비스 찾기 → 알림 켜기 → 쓰기),
 * 앞 요청의 콜백이 온 뒤에 다음 요청을 보낸다.
 *
 * 콜백(Listener)은 모두 메인 스레드에서 불린다.
 * 권한(BLUETOOTH_SCAN / BLUETOOTH_CONNECT, Android 11 이하는 위치)은 MainActivity에서 먼저 받는다.
 */
@SuppressLint("MissingPermission")
class DetectorBle(private val context: Context, private val listener: Listener) {

    interface Listener {
        fun onState(state: State, text: String)
        fun onMessage(msg: JSONObject)
    }

    enum class State { IDLE, SCANNING, CONNECTING, READY }

    companion object {
        const val DEVICE_NAME = "AI-Detector"
        val NUS_SERVICE: UUID = UUID.fromString("6E400001-B5A3-F393-E0A9-E50E24DCCA9E")
        val NUS_RX: UUID = UUID.fromString("6E400002-B5A3-F393-E0A9-E50E24DCCA9E") // 앱 → 장치 (쓰기)
        val NUS_TX: UUID = UUID.fromString("6E400003-B5A3-F393-E0A9-E50E24DCCA9E") // 장치 → 앱 (알림)
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val SCAN_TIMEOUT_MS = 15_000L
        private const val RECONNECT_DELAY_MS = 2_000L
    }

    private val main = Handler(Looper.getMainLooper())
    private val adapter: BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter

    private var gatt: BluetoothGatt? = null
    private var rxChar: BluetoothGattCharacteristic? = null
    private var scanning = false
    private var wantConnection = false
    private var discoverStarted = false

    /** 마지막으로 연결이 끊긴 이유 (블루투스 오류 코드. 8 = 응답 시간 초과) */
    var lastDrop = 0
        private set

    var state = State.IDLE
        private set

    // 명령 쓰기 대기열
    private val writeQueue = ArrayDeque<ByteArray>()
    private var writing = false

    // 알림 조각을 모아 줄로 만드는 버퍼
    private val lineBuf = ByteArrayOutputStream()

    // ---------------------------------------------------------------- 공개 함수

    /** 장치를 찾아 연결한다. 끊기면 stop() 전까지 자동으로 다시 연결한다. */
    fun start() {
        wantConnection = true
        if (state == State.IDLE) startScan()
    }

    fun stop() {
        wantConnection = false
        main.removeCallbacksAndMessages(null)
        stopScan()
        gatt?.disconnect()
        gatt?.close()
        gatt = null
        rxChar = null
        writeQueue.clear()
        writing = false
        setState(State.IDLE, "연결 안 됨")
    }

    /** 명령 한 줄을 보낸다. 예: send("BASELINE"), send("FIND ble c0:01:02:03:04:4f") */
    fun send(command: String) {
        if (state != State.READY) return
        writeQueue.addLast((command.trim() + "\n").toByteArray(Charsets.UTF_8))
        if (!writing) writeNext()
    }

    // ---------------------------------------------------------------- 스캔

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val record = result.scanRecord ?: return
            val hasNus = record.serviceUuids?.contains(ParcelUuid(NUS_SERVICE)) == true
            val nameMatch = record.deviceName == DEVICE_NAME
            if (!hasNus && !nameMatch) return
            main.post { if (scanning) connect(result.device) }
        }

        override fun onScanFailed(errorCode: Int) {
            main.post {
                scanning = false
                setState(State.IDLE, "검색 실패 (코드 $errorCode)")
                scheduleReconnect()
            }
        }
    }

    private fun startScan() {
        val scanner = adapter?.bluetoothLeScanner
        if (adapter == null || !adapter.isEnabled || scanner == null) {
            setState(State.IDLE, "블루투스가 꺼져 있습니다")
            return
        }
        // 필터 없이 스캔하고 결과에서 이름/서비스 UUID로 고른다.
        // (128비트 UUID와 이름이 광고 패킷과 스캔 응답 중 어디에 실리는지에 상관없이 찾기 위해)
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        scanning = true
        scanner.startScan(null, settings, scanCallback)
        setState(State.SCANNING, "$DEVICE_NAME 찾는 중…")
        main.postDelayed({
            if (scanning) {
                stopScan()
                setState(State.IDLE, "장치를 찾지 못했습니다. 전원과 거리를 확인하세요")
                scheduleReconnect()
            }
        }, SCAN_TIMEOUT_MS)
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        adapter?.bluetoothLeScanner?.stopScan(scanCallback)
    }

    // ---------------------------------------------------------------- 연결

    private fun connect(device: BluetoothDevice) {
        stopScan()
        setState(State.CONNECTING, "연결 중…")
        discoverStarted = false
        gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    private fun scheduleReconnect() {
        if (!wantConnection) return
        main.postDelayed({ if (wantConnection && state == State.IDLE) startScan() }, RECONNECT_DELAY_MS)
    }

    private fun startDiscovery(g: BluetoothGatt) {
        if (discoverStarted) return
        discoverStarted = true
        g.discoverServices()
    }

    private val gattCallback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            main.post {
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    // 1) MTU를 키운다 (장치는 247로 설정됨). 결과는 onMtuChanged로 온다.
                    if (!g.requestMtu(247)) startDiscovery(g)
                    // MTU 콜백이 안 오는 기기 대비: 1.5초 뒤에도 시작 안 했으면 바로 진행
                    main.postDelayed({ if (gatt === g) startDiscovery(g) }, 1_500)
                } else {
                    g.close()
                    if (gatt === g) gatt = null
                    rxChar = null
                    writeQueue.clear()
                    writing = false
                    lastDrop = status
                    setState(State.IDLE, "연결 끊김")
                    scheduleReconnect()
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            // 2) 서비스 찾기
            main.post { startDiscovery(g) }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            main.post {
                val service = g.getService(NUS_SERVICE)
                val tx = service?.getCharacteristic(NUS_TX)
                val rx = service?.getCharacteristic(NUS_RX)
                val cccd = tx?.getDescriptor(CCCD)
                if (status != BluetoothGatt.GATT_SUCCESS || tx == null || rx == null || cccd == null) {
                    setState(State.CONNECTING, "장치의 통신 서비스를 찾지 못했습니다")
                    g.disconnect()
                    return@post
                }
                rxChar = rx
                // 3) 알림 켜기: 휴대폰 쪽 설정 + 장치의 CCCD(0x2902)에 쓰기, 둘 다 필요
                g.setCharacteristicNotification(tx, true)
                val enable = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                if (Build.VERSION.SDK_INT >= 33) {
                    g.writeDescriptor(cccd, enable)
                } else {
                    @Suppress("DEPRECATION")
                    cccd.value = enable
                    @Suppress("DEPRECATION")
                    g.writeDescriptor(cccd)
                }
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            main.post {
                if (descriptor.uuid != CCCD) return@post
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    setState(State.CONNECTING, "알림 켜기 실패 (코드 $status)")
                    g.disconnect()
                    return@post
                }
                lineBuf.reset()
                setState(State.READY, "연결됨")
                // 4) 알림을 켠 뒤에 HELLO → 장치가 hello·status·rows를 바로 보낸다
                send("HELLO")
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            main.post {
                writing = false
                writeNext()
            }
        }

        // 알림 수신. Android 13(API 33) 이상은 값이 같이 오는 버전이 있어서 두 버전을 모두 구현한다.
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            if (characteristic.uuid == NUS_TX) {
                val copy = value.copyOf()
                main.post { onBytes(copy) }
            }
        }

        @Deprecated("Android 12 이하용")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (characteristic.uuid == NUS_TX) {
                @Suppress("DEPRECATION")
                val copy = characteristic.value?.copyOf() ?: return
                main.post { onBytes(copy) }
            }
        }
    }

    // ---------------------------------------------------------------- 쓰기

    private fun writeNext() {
        val g = gatt ?: return
        val rx = rxChar ?: return
        val data = writeQueue.firstOrNull() ?: return
        val started = if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(rx, data, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            rx.value = data
            rx.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            @Suppress("DEPRECATION")
            g.writeCharacteristic(rx)
        }
        if (started) {
            writeQueue.removeFirst()
            writing = true
        } else {
            // 다른 요청이 처리 중이면 잠시 뒤 다시 시도
            main.postDelayed({ if (!writing) writeNext() }, 50)
        }
    }

    // ---------------------------------------------------------------- 수신 줄 조립

    private fun onBytes(bytes: ByteArray) {
        for (b in bytes) {
            if (b == '\n'.code.toByte()) {
                val line = lineBuf.toString(Charsets.UTF_8.name()).trim()
                lineBuf.reset()
                if (line.isNotEmpty()) {
                    try {
                        listener.onMessage(JSONObject(line))
                    } catch (e: Exception) {
                        // 깨진 줄은 버린다 (장치는 줄 단위로만 보내므로 정상이라면 생기지 않음)
                    }
                }
            } else if (lineBuf.size() < 4096) {
                lineBuf.write(b.toInt())
            }
        }
    }

    private fun setState(s: State, text: String) {
        state = s
        listener.onState(s, text)
    }
}
