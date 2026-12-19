package com.yhirsh.nyxcast

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * Apple TV remote, like the iPhone's Control Center remote.
 * Talks to the Nyx Remote service on the NAS (pyatv), which talks to the Apple TV.
 */
class RemoteActivity : Activity() {

    private val io = Executors.newSingleThreadExecutor() // keeps key presses in order
    private val main = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("nyxcast", MODE_PRIVATE) }

    private lateinit var status: TextView
    private lateinit var pairPanel: LinearLayout
    private lateinit var remotePanel: LinearLayout
    private var powerOn = true
    private var polling = false

    private val server get() = prefs.getString("remote_server", "10.100.102.8:7790")!!
    private val token get() = prefs.getString("remote_token", null)

    // MARK: - Layout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dp = resources.displayMetrics.density
        val pad = (20 * dp).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
            setBackgroundColor(Color.rgb(13, 8, 30))
            fitsSystemWindows = true
        }

        root.addView(TextView(this).apply {
            text = "Apple TV Remote"
            textSize = 26f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(170, 140, 255))
        })
        status = TextView(this).apply {
            text = "Connecting…"
            textSize = 14f
            setTextColor(Color.LTGRAY)
            setPadding(0, pad / 4, 0, pad / 2)
            maxLines = 2
        }
        root.addView(status)

        // Pairing panel (shown until this phone has a token)
        pairPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        pairPanel.addView(TextView(this).apply {
            text = "Pair once: the TV shows a 4-digit PIN (twice: AirPlay, then Remote). " +
                "Type each one here."
            setTextColor(Color.LTGRAY)
            textSize = 15f
        })
        pairPanel.addView(button("🔗  Pair with Apple TV") { startPairing() })
        root.addView(pairPanel)

        // Remote panel
        remotePanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        remotePanel.addView(TouchPad(this) { gesture -> onGesture(gesture) }.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        remotePanel.addView(row(
            button("◀︎ Back") { key("menu") },
            button("📺 TV") { key("home") },
            button("⏯") { key("play_pause") },
        ))
        remotePanel.addView(row(
            button("⏪") { key("skip_backward") },
            button("🔉") { volume(false) },
            button("🔊") { volume(true) },
            button("⏩") { key("skip_forward") },
        ))
        remotePanel.addView(row(
            button("⌨️ Type") { openKeyboard() },
            button("📱 Apps") { openApps() },
            button("⏻") { togglePower() },
        ))
        root.addView(remotePanel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        setContentView(root)
        showPanels()
    }

    override fun onResume() {
        super.onResume()
        polling = true
        poll()
    }

    override fun onPause() {
        polling = false
        super.onPause()
    }

    override fun onDestroy() {
        io.shutdownNow()
        super.onDestroy()
    }

    private fun showPanels() {
        val paired = token != null
        pairPanel.visibility = if (paired) View.GONE else View.VISIBLE
        remotePanel.visibility = if (paired) View.VISIBLE else View.GONE
        if (!paired) status.text = "Not paired yet"
    }

    // MARK: - Hardware volume keys drive the TV while this screen is open

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (token != null) when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> { volume(true); return true }
            KeyEvent.KEYCODE_VOLUME_DOWN -> { volume(false); return true }
        }
        return super.onKeyDown(keyCode, event)
    }

    // MARK: - Commands

    private fun onGesture(g: String) {
        when (g) {
            "tap" -> key("select")
            "hold" -> key("select", "hold")
            else -> key(g) // up / down / left / right
        }
    }

    private fun key(name: String, action: String? = null) {
        window.decorView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        call("POST", "/key/$name" + (action?.let { "?action=$it" } ?: ""))
    }

    private fun volume(up: Boolean) {
        window.decorView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        call("POST", "/volume/" + if (up) "up" else "down")
    }

    private fun togglePower() {
        call("POST", "/power/" + if (powerOn) "off" else "on") { powerOn = !powerOn }
    }

    private fun openApps() {
        call("GET", "/apps") { body ->
            val list = JSONArray(body)
            val names = Array(list.length()) { list.getJSONObject(it).optString("name", "?") }
            val ids = Array(list.length()) { list.getJSONObject(it).getString("id") }
            AlertDialog.Builder(this)
                .setTitle("Open on the TV")
                .setItems(names) { _, i -> call("POST", "/app/${ids[i]}") }
                .show()
        }
    }

    private fun openKeyboard() {
        val field = EditText(this).apply {
            hint = "Type here, it appears on the TV"
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine()
        }
        val sendLater = Runnable { call("POST", "/text", JSONObject().put("text", field.text.toString())) }
        field.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                main.removeCallbacks(sendLater)
                main.postDelayed(sendLater, 250)
            }
        })
        AlertDialog.Builder(this)
            .setTitle("⌨️ Keyboard")
            .setView(field)
            .setPositiveButton("Done") { _, _ ->
                main.removeCallbacks(sendLater)
                sendLater.run()
            }
            .setNegativeButton("Close", null)
            .show()
        field.requestFocus()
    }

    private fun poll() {
        if (!polling) return
        if (token != null) {
            call("GET", "/status", quiet = true) { body ->
                val s = JSONObject(body)
                powerOn = s.optString("power") != "off"
                val title = s.optString("title").takeIf { it.isNotBlank() && it != "null" }
                val app = s.optString("app").takeIf { it.isNotBlank() && it != "null" }
                val keyboard = s.optString("keyboard") == "focused"
                status.text = when {
                    keyboard -> "⌨️ A text field is open on the TV: tap Type"
                    title != null -> "▶︎ $title" + (app?.let { " · $it" } ?: "")
                    app != null -> "📺 $app"
                    !powerOn -> "💤 Apple TV is asleep"
                    else -> "📺 Connected"
                }
            }
        }
        main.postDelayed({ poll() }, 3000)
    }

    // MARK: - Pairing

    private fun startPairing() {
        status.text = "Asking the TV for a PIN…"
        call("POST", "/pair/start", JSONObject(), auth = false) { body ->
            val protocol = JSONObject(body).optString("protocol")
            askPin(protocol)
        }
    }

    private fun askPin(protocol: String) {
        val step = if (protocol == "airplay") "Step 1 of 2 (AirPlay)" else "Step 2 of 2 (Remote)"
        val field = EditText(this).apply {
            hint = "PIN on the TV"
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        status.text = "Enter the PIN shown on the TV"
        AlertDialog.Builder(this)
            .setTitle("🔗 $step")
            .setMessage("Type the PIN the Apple TV is showing now.")
            .setView(field)
            .setCancelable(false)
            .setPositiveButton("Pair") { _, _ ->
                call("POST", "/pair/finish", JSONObject().put("pin", field.text.toString()), auth = false) { body ->
                    val r = JSONObject(body)
                    when {
                        r.has("token") -> {
                            prefs.edit().putString("remote_token", r.getString("token")).apply()
                            status.text = "✅ Paired"
                            showPanels()
                        }
                        r.has("next") -> startPairing()
                    }
                }
            }
            .setNegativeButton("Cancel") { _, _ -> status.text = "Pairing cancelled" }
            .show()
        field.requestFocus()
    }

    // MARK: - HTTP to the NAS (serialised on one thread)

    private fun call(
        method: String,
        path: String,
        json: JSONObject? = null,
        auth: Boolean = true,
        quiet: Boolean = false,
        onOk: ((String) -> Unit)? = null,
    ) {
        val tok = token
        if (auth && tok == null) { showPanels(); return }
        io.execute {
            var code = -1
            var text = ""
            try {
                val conn = URL("http://$server$path").openConnection() as HttpURLConnection
                conn.connectTimeout = 3000
                conn.readTimeout = 20000 // pairing and app lists can be slow
                conn.requestMethod = method
                if (auth) conn.setRequestProperty("X-Token", tok)
                if (json != null || method == "POST") {
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json")
                    conn.outputStream.use { it.write((json ?: JSONObject()).toString().toByteArray()) }
                }
                code = conn.responseCode
                text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.use { it.readText() } ?: ""
                conn.disconnect()
            } catch (e: Exception) {
                text = e.message ?: "network error"
            }
            main.post {
                if (isFinishing || isDestroyed) return@post
                when {
                    code in 200..299 -> runCatching { onOk?.invoke(text) }
                    code == 401 -> {
                        prefs.edit().remove("remote_token").apply()
                        showPanels()
                    }
                    !quiet -> status.text = "⚠️ " + (runCatching { JSONObject(text).optString("error") }
                        .getOrNull()?.takeIf { it.isNotBlank() } ?: text.ifBlank { "Can't reach the NAS ($server)" })
                }
            }
        }
    }

    // MARK: - Small view helpers

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 17f
        setOnClickListener { onClick() }
    }

    private fun row(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        views.forEach { addView(it, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)) }
    }
}

/**
 * Glass touchpad: drag to move (one arrow per ~48dp, so long swipes scroll),
 * tap to select, press and hold for the context menu.
 */
class TouchPad(context: Context, private val onGesture: (String) -> Unit) : View(context) {
    private val step = 48 * resources.displayMetrics.density
    private val slop = 10 * resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(29, 22, 64) }
    private val hint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(110, 100, 150)
        textAlign = Paint.Align.CENTER
        textSize = 15 * resources.displayMetrics.density
    }
    private val rect = RectF()
    private val ticker = Handler(Looper.getMainLooper())

    private var lastX = 0f
    private var lastY = 0f
    private var accX = 0f
    private var accY = 0f
    private var moved = false
    private var held = false
    private val holdCheck = Runnable {
        if (!moved) {
            held = true
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            onGesture("hold")
        }
    }

    override fun onDraw(canvas: Canvas) {
        val r = 28 * resources.displayMetrics.density
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawRoundRect(rect, r, r, paint)
        canvas.drawText("swipe · tap · hold", width / 2f, height / 2f, hint)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = e.x; lastY = e.y; accX = 0f; accY = 0f
                moved = false; held = false
                ticker.postDelayed(holdCheck, 550)
            }
            MotionEvent.ACTION_MOVE -> {
                accX += e.x - lastX
                accY += e.y - lastY
                lastX = e.x; lastY = e.y
                if (abs(accX) > slop || abs(accY) > slop) {
                    moved = true
                    ticker.removeCallbacks(holdCheck)
                }
                // Emit along the dominant axis, one step at a time.
                while (abs(accX) >= step || abs(accY) >= step) {
                    if (abs(accX) >= abs(accY)) {
                        onGesture(if (accX > 0) "right" else "left")
                        accX -= if (accX > 0) step else -step
                        accY = 0f
                    } else {
                        onGesture(if (accY > 0) "down" else "up")
                        accY -= if (accY > 0) step else -step
                        accX = 0f
                    }
                }
            }
            MotionEvent.ACTION_UP -> {
                ticker.removeCallbacks(holdCheck)
                if (!moved && !held) {
                    performClick()
                    onGesture("tap")
                }
            }
            MotionEvent.ACTION_CANCEL -> ticker.removeCallbacks(holdCheck)
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
