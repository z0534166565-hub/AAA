package il.kosher.headset

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.os.Handler
import android.os.Looper
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.Executors

enum class Mode { HFP, HSP }

/**
 * לקוח בקרה (Hands-Free) מעל RFCOMM רגיל – ללא רוט.
 * מטפל בפקודות AT בלבד (חיוג, מענה, ניתוק, מצב שיחה).
 * האודיו (SCO) אינו נתמך באפליקציה רגילה באנדרואיד.
 */
class HfpClient(private val l: Listener) {

    interface Listener {
        fun onStatus(text: String)
        fun onConnected(mode: Mode)
        fun onDisconnected()
        fun onIncoming(number: String?)
        fun onCallState(inCall: Boolean, setup: Int)
        fun onLog(line: String)
    }

    companion object {
        // Hands-Free Audio Gateway
        val UUID_HFP_AG: UUID = UUID.fromString("0000111F-0000-1000-8000-00805F9B34FB")
        // Headset Audio Gateway (פרופיל אוזניה ישן, גיבוי)
        val UUID_HSP_AG: UUID = UUID.fromString("00001112-0000-1000-8000-00805F9B34FB")
    }

    private val ui = Handler(Looper.getMainLooper())
    private val writer = Executors.newSingleThreadExecutor()

    @Volatile private var socket: BluetoothSocket? = null
    @Volatile private var out: OutputStream? = null
    @Volatile var mode: Mode? = null
        private set

    private val initQueue = ArrayDeque<String>()
    @Volatile private var ready = false
    private var indicators: List<String> = emptyList()
    private var callVal = 0
    private var setupVal = 0
    private var lastNumber: String? = null

    private fun post(block: () -> Unit) {
        ui.post { block() }
    }

    @SuppressLint("MissingPermission")
    fun connect(device: BluetoothDevice) {
        disconnect()
        val t = Thread {
            var sock: BluetoothSocket? = null
            var m: Mode? = null
            val attempts = listOf(UUID_HFP_AG to Mode.HFP, UUID_HSP_AG to Mode.HSP)
            for ((uuid, md) in attempts) {
                try {
                    val s = device.createRfcommSocketToServiceRecord(uuid)
                    s.connect()
                    sock = s
                    m = md
                    break
                } catch (e: Exception) {
                    post { l.onLog("חיבור ל-$md נכשל: ${e.message}") }
                }
            }
            if (sock == null || m == null) {
                post { l.onStatus("החיבור נכשל. ודא שהפלאפון הכשר מצומד, דלוק, ושאוזניה אחרת לא תופסת אותו.") }
                post { l.onDisconnected() }
                return@Thread
            }
            socket = sock
            out = sock.outputStream
            mode = m
            ready = false
            callVal = 0
            setupVal = 0
            lastNumber = null
            val md: Mode = m
            post { l.onConnected(md) }

            if (md == Mode.HFP) {
                synchronized(initQueue) {
                    initQueue.clear()
                    initQueue.addAll(
                        listOf(
                            "AT+BRSF=0",
                            "AT+CIND=?",
                            "AT+CIND?",
                            "AT+CMER=3,0,0,1,0",
                            "AT+CLIP=1"
                        )
                    )
                }
                sendNextInit()
            } else {
                ready = true
                post { l.onStatus("מחובר בפרופיל אוזניה בסיסי (ענה/נתק בלבד)") }
            }
            readLoop(sock)
        }
        t.isDaemon = true
        t.start()
    }

    private fun readLoop(s: BluetoothSocket) {
        val input = s.inputStream
        val buf = ByteArray(512)
        val sb = StringBuilder()
        try {
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                sb.append(String(buf, 0, n, Charsets.US_ASCII))
                while (true) {
                    val idx = sb.indexOfFirst { it == '\r' || it == '\n' }
                    if (idx < 0) break
                    val line = sb.substring(0, idx).trim()
                    sb.delete(0, idx + 1)
                    if (line.isNotEmpty()) handleLine(line)
                }
            }
        } catch (_: Exception) {
        }
        closeQuietly()
        post { l.onDisconnected() }
    }

    private fun handleLine(line: String) {
        post { l.onLog("← $line") }
        when {
            line == "OK" -> if (!ready) sendNextInit()
            line == "ERROR" || line.startsWith("+CME ERROR") -> {
                if (!ready) sendNextInit()
                else post { l.onStatus("הפלאפון דחה את הפקודה") }
            }
            line.startsWith("+CIND:") -> parseCind(line.removePrefix("+CIND:").trim())
            line.startsWith("+CIEV:") -> parseCiev(line.removePrefix("+CIEV:").trim())
            line.startsWith("+CLIP:") -> {
                lastNumber = Regex("\"([^\"]*)\"").find(line)?.groupValues?.get(1)
                val n = lastNumber
                post { l.onIncoming(n) }
            }
            line == "RING" -> {
                val n = lastNumber
                post { l.onIncoming(n) }
            }
        }
    }

    private fun sendNextInit() {
        val next = synchronized(initQueue) { initQueue.removeFirstOrNull() }
        if (next != null) {
            send(next)
        } else if (!ready) {
            ready = true
            post { l.onStatus("מחובר ומוכן") }
        }
    }

    private fun parseCind(text: String) {
        if (text.contains('"')) {
            indicators = Regex("\\(\"([^\"]+)\"").findAll(text).map { it.groupValues[1] }.toList()
        } else {
            val values = text.split(',').map { it.trim().toIntOrNull() ?: 0 }
            values.forEachIndexed { i, v -> applyIndicator(indicators.getOrNull(i), v) }
        }
    }

    private fun parseCiev(text: String) {
        val parts = text.split(',')
        if (parts.size < 2) return
        val idx = parts[0].trim().toIntOrNull() ?: return
        val v = parts[1].trim().toIntOrNull() ?: return
        applyIndicator(indicators.getOrNull(idx - 1), v)
    }

    private fun applyIndicator(name: String?, v: Int) {
        when (name) {
            "call" -> callVal = v
            "callsetup", "call_setup" -> {
                setupVal = v
                if (v == 0) lastNumber = null
            }
            else -> return
        }
        val inCall = callVal == 1
        val setup = setupVal
        post { l.onCallState(inCall, setup) }
    }

    // ---------- פקודות ----------

    fun dial(number: String) {
        val n = number.filter { it.isDigit() || it in "+*#" }
        if (n.isEmpty()) {
            post { l.onStatus("הקלד מספר") }
            return
        }
        if (mode != Mode.HFP) {
            post { l.onStatus("חיוג דורש פרופיל HFP. הפלאפון תומך רק בפרופיל אוזניה בסיסי.") }
            return
        }
        send("ATD$n;")
    }

    fun redial() {
        when (mode) {
            Mode.HFP -> send("AT+BLDN")
            Mode.HSP -> send("AT+CKPD=200")
            null -> post { l.onStatus("לא מחובר") }
        }
    }

    fun answer() {
        when (mode) {
            Mode.HFP -> send("ATA")
            Mode.HSP -> send("AT+CKPD=200")
            null -> post { l.onStatus("לא מחובר") }
        }
    }

    fun hangup() {
        when (mode) {
            Mode.HFP -> send("AT+CHUP")
            Mode.HSP -> send("AT+CKPD=200")
            null -> post { l.onStatus("לא מחובר") }
        }
    }

    fun send(cmd: String) {
        writer.execute {
            try {
                val o = out ?: return@execute
                o.write((cmd + "\r").toByteArray(Charsets.US_ASCII))
                o.flush()
                post { l.onLog("→ $cmd") }
            } catch (e: Exception) {
                post { l.onLog("שגיאת שליחה: ${e.message}") }
            }
        }
    }

    fun disconnect() {
        closeQuietly()
    }

    private fun closeQuietly() {
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        out = null
        mode = null
        ready = false
    }
}
