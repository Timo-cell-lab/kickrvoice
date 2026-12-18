package de.kickrvoice

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.util.UUID

enum class Mode { ERG, GRADE }

data class TrainerState(
    val status: String = "Nicht verbunden",
    val message: String = "",
    val connected: Boolean = false,
    val power: Int? = null,
    val cadence: Int? = null,
    val mode: Mode = Mode.ERG,
    val targetWatts: Int = 100,
    val gradePercent: Double = 0.0,
)

/**
 * Steuert den KICKR CORE über den Bluetooth-Standard FTMS (Fitness Machine Service).
 * Alle GATT-Operationen laufen über eine Warteschlange, da Android immer nur eine gleichzeitig erlaubt.
 */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
class TrainerController(private val context: Context) {

    companion object {
        val FTMS_SERVICE: UUID = UUID.fromString("00001826-0000-1000-8000-00805f9b34fb")
        val INDOOR_BIKE_DATA: UUID = UUID.fromString("00002ad2-0000-1000-8000-00805f9b34fb")
        val CONTROL_POINT: UUID = UUID.fromString("00002ad9-0000-1000-8000-00805f9b34fb")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        const val WATT_STEP = 10        // Watt pro "mehr/weniger"
        const val GRADE_STEP = 0.5      // Prozent pro "mehr/weniger"
        const val INITIAL_WATTS = 100   // Startwert nach dem Verbinden
    }

    private val _state = MutableStateFlow(TrainerState())
    val state: StateFlow<TrainerState> = _state

    private val main = Handler(Looper.getMainLooper())
    private val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    private var scanner: BluetoothLeScanner? = null
    private var gatt: BluetoothGatt? = null
    private var controlPoint: BluetoothGattCharacteristic? = null

    private val queue = ArrayDeque<() -> Boolean>()
    private var busy = false

    // ---------- Verbinden ----------

    fun connectToNearestTrainer() {
        if (adapter == null || !adapter.isEnabled) {
            _state.update { it.copy(status = "Bluetooth ist ausgeschaltet") }
            return
        }
        disconnect()
        _state.update { it.copy(status = "Suche Trainer …", message = "") }
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(FTMS_SERVICE)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner = adapter.bluetoothLeScanner
        scanner?.startScan(listOf(filter), settings, scanCallback)
        main.postDelayed({
            if (scanner != null) {
                stopScan()
                _state.update { it.copy(status = "Kein Trainer gefunden – kurz treten und erneut versuchen") }
            }
        }, 15_000)
    }

    fun disconnect() {
        stopScan()
        gatt?.disconnect()
    }

    private fun stopScan() {
        try { scanner?.stopScan(scanCallback) } catch (_: Exception) {}
        scanner = null
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (scanner == null) return
            stopScan()
            val name = result.device.name ?: result.device.address
            _state.update { it.copy(status = "Verbinde mit $name …") }
            gatt = result.device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        }

        override fun onScanFailed(errorCode: Int) {
            scanner = null
            _state.update { it.copy(status = "Scan fehlgeschlagen (Code $errorCode)") }
        }
    }

    // ---------- GATT ----------

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                _state.update { it.copy(status = "Verbunden, richte ein …") }
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                g.close()
                main.post {
                    if (gatt === g) gatt = null
                    queue.clear()
                    busy = false
                    controlPoint = null
                    _state.update {
                        it.copy(connected = false, status = "Verbindung getrennt", power = null, cadence = null)
                    }
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val service = g.getService(FTMS_SERVICE)
            val cp = service?.getCharacteristic(CONTROL_POINT)
            val bike = service?.getCharacteristic(INDOOR_BIKE_DATA)
            if (cp == null || bike == null) {
                _state.update { it.copy(status = "Kein FTMS-Dienst gefunden") }
                g.disconnect()
                return
            }
            main.post {
                gatt = g
                controlPoint = cp
                enableCccd(g, cp, BluetoothGattDescriptor.ENABLE_INDICATION_VALUE)
                enableCccd(g, bike, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                writeControl(byteArrayOf(0x00))   // Request Control
                writeControl(byteArrayOf(0x07))   // Start / Resume
                enqueue {
                    _state.update { it.copy(connected = true, status = "Verbunden") }
                    setTargetWatts(INITIAL_WATTS)
                    opDone()
                    true
                }
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) = opDone()

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) = opDone()

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            when (c.uuid) {
                INDOOR_BIKE_DATA -> parseBikeData(c.value ?: return)
                CONTROL_POINT -> handleControlResponse(c.value ?: return)
            }
        }
    }

    // ---------- Operations-Warteschlange ----------

    private fun enqueue(op: () -> Boolean) {
        main.post {
            queue.addLast(op)
            if (!busy) next()
        }
    }

    private fun next() {
        val op = queue.removeFirstOrNull() ?: return
        busy = true
        if (!op()) {
            busy = false
            next()
        }
    }

    private fun opDone() {
        main.post {
            busy = false
            next()
        }
    }

    private fun enableCccd(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
        enqueue {
            g.setCharacteristicNotification(c, true)
            val d = c.getDescriptor(CCCD) ?: return@enqueue false
            d.value = value
            g.writeDescriptor(d)
        }
    }

    private fun writeControl(bytes: ByteArray) {
        enqueue {
            val g = gatt ?: return@enqueue false
            val c = controlPoint ?: return@enqueue false
            c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            c.value = bytes
            g.writeCharacteristic(c)
        }
    }

    // ---------- Befehle ----------

    fun setTargetWatts(watts: Int) {
        val w = watts.coerceIn(0, 1800)
        writeControl(byteArrayOf(0x05, (w and 0xFF).toByte(), ((w shr 8) and 0xFF).toByte()))
        _state.update { it.copy(mode = Mode.ERG, targetWatts = w) }
    }

    fun setGrade(percent: Double) {
        val p = percent.coerceIn(-10.0, 20.0)
        val g = Math.round(p * 100).toInt()          // 0,01 %-Einheiten
        val crr = 40                                  // 0,004
        val cw = 51                                   // 0,51 kg/m
        writeControl(
            byteArrayOf(
                0x11,
                0x00, 0x00,                           // Windgeschwindigkeit 0
                (g and 0xFF).toByte(), ((g shr 8) and 0xFF).toByte(),
                crr.toByte(), cw.toByte(),
            )
        )
        _state.update { it.copy(mode = Mode.GRADE, gradePercent = p) }
    }

    fun adjust(steps: Int) {
        val s = _state.value
        if (s.mode == Mode.ERG) setTargetWatts(s.targetWatts + steps * WATT_STEP)
        else setGrade(s.gradePercent + steps * GRADE_STEP)
    }

    // ---------- Daten vom Trainer ----------

    private fun handleControlResponse(d: ByteArray) {
        if (d.size >= 3 && d[0] == 0x80.toByte()) {
            val op = d[1].toInt() and 0xFF
            val result = d[2].toInt() and 0xFF
            if (result != 1) {
                _state.update { it.copy(message = "Trainer lehnte Befehl 0x%02X ab (Code %d)".format(op, result)) }
            }
        }
    }

    private fun parseBikeData(d: ByteArray) {
        try {
            if (d.size < 2) return
            val flags = (d[0].toInt() and 0xFF) or ((d[1].toInt() and 0xFF) shl 8)
            var i = 2
            fun u16(): Int {
                val v = (d[i].toInt() and 0xFF) or ((d[i + 1].toInt() and 0xFF) shl 8)
                i += 2
                return v
            }
            if ((flags and 0x01) == 0) i += 2          // Geschwindigkeit
            if ((flags and 0x02) != 0) i += 2          // Ø-Geschwindigkeit
            var cadence: Int? = null
            if ((flags and 0x04) != 0) cadence = u16() / 2
            if ((flags and 0x08) != 0) i += 2          // Ø-Trittfrequenz
            if ((flags and 0x10) != 0) i += 3          // Distanz
            if ((flags and 0x20) != 0) i += 2          // Widerstandslevel
            var power: Int? = null
            if ((flags and 0x40) != 0) power = u16().toShort().toInt()
            _state.update { it.copy(power = power ?: it.power, cadence = cadence ?: it.cadence) }
        } catch (_: IndexOutOfBoundsException) {
        }
    }
}
