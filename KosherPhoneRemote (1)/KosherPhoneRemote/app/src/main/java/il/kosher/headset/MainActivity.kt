package il.kosher.headset

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView

@SuppressLint("MissingPermission")
class MainActivity : Activity(), HfpClient.Listener {

    private val client = HfpClient(this)
    private var devices: List<BluetoothDevice> = emptyList()
    private var connected = false
    private var connecting = false
    private val logLines = ArrayDeque<String>()

    private lateinit var spinner: Spinner
    private lateinit var connectBtn: Button
    private lateinit var statusView: TextView
    private lateinit var numberView: EditText
    private lateinit var logView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        if (hasBtPermission()) {
            loadDevices()
        } else {
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 1)
        }
    }

    private fun hasBtPermission(): Boolean =
        Build.VERSION.SDK_INT < 31 ||
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            loadDevices()
        } else {
            setStatus("חסרה הרשאת בלוטות'")
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun btn(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        val scroll = ScrollView(this)
        scroll.addView(root)
        setContentView(scroll)

        root.addView(TextView(this).apply { text = "שלט לפלאפון כשר"; textSize = 22f })

        spinner = Spinner(this)
        root.addView(spinner)

        connectBtn = Button(this).apply {
            text = "התחבר"
            setOnClickListener { onConnectClicked() }
        }
        root.addView(connectBtn)

        statusView = TextView(this).apply {
            text = "לא מחובר"
            textSize = 18f
            setPadding(0, dp(8), 0, dp(8))
        }
        root.addView(statusView)

        numberView = EditText(this).apply {
            hint = "מספר טלפון"
            inputType = InputType.TYPE_CLASS_PHONE
            textSize = 26f
            gravity = Gravity.CENTER
            layoutDirection = View.LAYOUT_DIRECTION_LTR
        }
        root.addView(numberView)

        val pad = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
        }
        for (row in listOf("123", "456", "789", "*0#")) {
            val r = LinearLayout(this)
            for (ch in row) r.addView(btn(ch.toString()) { numberView.append(ch.toString()) })
            pad.addView(r)
        }
        root.addView(pad)

        val actions1 = LinearLayout(this)
        actions1.addView(btn("חייג") { client.dial(numberView.text.toString()) })
        actions1.addView(btn("חיוג חוזר") { client.redial() })
        actions1.addView(btn("מחק") {
            val t = numberView.text
            if (t.isNotEmpty()) t.delete(t.length - 1, t.length)
        })
        root.addView(actions1)

        val actions2 = LinearLayout(this)
        actions2.addView(btn("ענה") { client.answer() })
        actions2.addView(btn("נתק") { client.hangup() })
        root.addView(actions2)

        logView = TextView(this).apply {
            textSize = 11f
            setPadding(0, dp(16), 0, 0)
            layoutDirection = View.LAYOUT_DIRECTION_LTR
        }
        root.addView(logView)
    }

    private fun loadDevices() {
        val adapter = BluetoothAdapter.getDefaultAdapter()
        if (adapter == null) {
            setStatus("אין בלוטות' במכשיר")
            return
        }
        if (!adapter.isEnabled) setStatus("הבלוטות' כבוי. הפעל אותו ופתח את האפליקציה מחדש.")
        devices = adapter.bondedDevices?.toList() ?: emptyList()
        if (devices.isEmpty()) {
            setStatus("אין מכשירים מצומדים. צמד קודם את הפלאפון הכשר בהגדרות הבלוטות'.")
        }
        val names = devices.map { "${it.name ?: "?"} (${it.address})" }
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, names)
        val saved = getSharedPreferences("p", MODE_PRIVATE).getString("dev", null)
        val i = devices.indexOfFirst { it.address == saved }
        if (i >= 0) spinner.setSelection(i)
    }

    private fun onConnectClicked() {
        if (connected || connecting) {
            client.disconnect()
            return
        }
        val d = devices.getOrNull(spinner.selectedItemPosition)
        if (d == null) {
            setStatus("בחר מכשיר")
            return
        }
        getSharedPreferences("p", MODE_PRIVATE).edit().putString("dev", d.address).apply()
        connecting = true
        connectBtn.text = "בטל"
        setStatus("מתחבר...")
        client.connect(d)
    }

    private fun setStatus(s: String) {
        statusView.text = s
    }

    // ---------- HfpClient.Listener ----------

    override fun onStatus(text: String) = setStatus(text)

    override fun onConnected(mode: Mode) {
        connected = true
        connecting = false
        connectBtn.text = "נתק חיבור"
    }

    override fun onDisconnected() {
        if (connected) setStatus("מנותק")
        connected = false
        connecting = false
        connectBtn.text = "התחבר"
    }

    override fun onIncoming(number: String?) {
        setStatus("שיחה נכנסת" + (if (number.isNullOrEmpty()) "" else ": $number"))
    }

    override fun onCallState(inCall: Boolean, setup: Int) {
        setStatus(
            when {
                setup == 1 -> "שיחה נכנסת"
                setup == 2 -> "מחייג..."
                setup == 3 -> "מצלצל..."
                inCall -> "בשיחה"
                else -> "מוכן"
            }
        )
    }

    override fun onLog(line: String) {
        logLines.addLast(line)
        while (logLines.size > 40) logLines.removeFirst()
        logView.text = logLines.joinToString("\n")
    }

    override fun onDestroy() {
        client.disconnect()
        super.onDestroy()
    }
}
