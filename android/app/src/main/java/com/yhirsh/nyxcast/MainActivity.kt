package com.yhirsh.nyxcast

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.concurrent.thread

/** Pick the TV (auto-found or typed), cast a link by hand, stop playback. */
class MainActivity : Activity() {

    companion object {
        const val EXTRA_URL = "nyxcast.url"
        const val EXTRA_TITLE = "nyxcast.title"
        private const val TEST_URL = "https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8"
        private const val REQ_MIRROR = 7789
        private const val REQ_PERMS = 7790
    }

    private lateinit var status: TextView
    private lateinit var tvField: EditText
    private lateinit var urlField: EditText
    private lateinit var muteBox: CheckBox
    private var pendingTitle: String? = null
    private lateinit var finder: TvFinder

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val pad = (24 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
            setBackgroundColor(Color.rgb(13, 8, 30))
        }

        root.addView(TextView(this).apply {
            text = "Nyx Cast"
            textSize = 34f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(170, 140, 255))
        })

        status = TextView(this).apply {
            text = "Looking for the Apple TV…"
            textSize = 15f
            setTextColor(Color.LTGRAY)
            setPadding(0, pad / 3, 0, pad)
        }
        root.addView(status)

        root.addView(label("Apple TV address"))
        tvField = EditText(this).apply {
            hint = "10.100.102.18:7788"
            setText(Tv.saved(this@MainActivity) ?: "")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
        }
        root.addView(tvField)

        root.addView(label("Video link"))
        urlField = EditText(this).apply {
            hint = "https://…"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
        }
        root.addView(urlField)

        root.addView(button("📺  Cast to TV") { cast(urlField.text.toString().trim(), pendingTitle) })
        root.addView(button("⏹  Stop on TV") { send("Stopping…") { Tv.stop(it); "Stopped" } })
        root.addView(button("🐰  Cast test video") { cast(TEST_URL, "Test from Android") })

        root.addView(label("Apple TV remote"))
        root.addView(button("🎮  Open the remote") {
            startActivity(Intent(this, RemoteActivity::class.java))
        })

        root.addView(label("Screen mirroring"))
        root.addView(button("🖥  Mirror my screen + sound") { askToMirror() })
        muteBox = CheckBox(this).apply {
            text = "🔇 Silence the phone while mirroring"
            setTextColor(Color.LTGRAY)
            isChecked = getSharedPreferences("nyxcast", MODE_PRIVATE).getBoolean("mute", false)
            setOnCheckedChangeListener { _, on ->
                getSharedPreferences("nyxcast", MODE_PRIVATE).edit().putBoolean("mute", on).apply()
            }
        }
        root.addView(muteBox)
        root.addView(button("⏹  Stop mirroring") {
            startService(Intent(this, MirrorService::class.java).setAction(MirrorService.ACTION_STOP))
            status.text = "Mirroring stopped"
        })

        root.addView(TextView(this).apply {
            text = "Tip: in any app, Share a video link → Nyx Cast, " +
                "or pick Nyx Cast as the external player. Keep Nyx Cast open on the TV."
            textSize = 13f
            setTextColor(Color.GRAY)
            setPadding(0, pad, 0, 0)
        })

        setContentView(ScrollView(this).apply {
            fitsSystemWindows = true
            setBackgroundColor(Color.rgb(13, 8, 30))
            addView(root)
        })

        intent?.getStringExtra(EXTRA_URL)?.let { urlField.setText(it) }
        pendingTitle = intent?.getStringExtra(EXTRA_TITLE)

        finder = TvFinder(this) { name, address ->
            runOnUiThread {
                if (tvField.text.isBlank() || Tv.saved(this) == null) {
                    tvField.setText(address)
                    Tv.save(this, address)
                }
                status.text = "Found \"$name\" at $address"
            }
        }
    }

    override fun onResume() {
        super.onResume()
        finder.start()
        if (Tv.saved(this) != null) status.text = "Using ${Tv.saved(this)}, still listening for TVs…"
    }

    override fun onPause() {
        finder.stop()
        super.onPause()
    }

    private fun askToMirror() {
        val address = tvField.text.toString().trim()
        if (address.isEmpty()) {
            status.text = "Type the TV address shown in Nyx Cast on the TV"
            return
        }
        Tv.save(this, Tv.normalize(address))

        // Sound capture needs RECORD_AUDIO (Android's name for it; it only takes what apps play).
        val missing = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            missing += Manifest.permission.RECORD_AUDIO
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            missing += Manifest.permission.POST_NOTIFICATIONS
        }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), REQ_PERMS)
            return
        }
        launchCapture()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERMS) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            status.text = "No sound permission: mirroring picture only"
        }
        launchCapture()
    }

    private fun launchCapture() {
        val manager = getSystemService(MediaProjectionManager::class.java)
        // Android 14+: ask for the whole screen, not a single app.
        val intent = if (Build.VERSION.SDK_INT >= 34) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQ_MIRROR)
    }

    @Deprecated("Framework Activity result API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_MIRROR) return
        if (resultCode != RESULT_OK || data == null) {
            status.text = "Mirroring cancelled"
            return
        }
        val tv = Tv.saved(this) ?: return
        startForegroundService(Intent(this, MirrorService::class.java)
            .putExtra(MirrorService.EXTRA_CODE, resultCode)
            .putExtra(MirrorService.EXTRA_DATA, data)
            .putExtra(MirrorService.EXTRA_TV, tv)
            .putExtra(MirrorService.EXTRA_MUTE, muteBox.isChecked))
        status.text = "🖥 Mirroring to $tv — stop from here or the notification"
    }

    private fun cast(url: String, title: String?) {
        if (!url.startsWith("http")) {
            status.text = "Paste a http(s) video link first"
            return
        }
        send("Sending to the TV…") { Tv.play(it, url, title); "📺 Playing on the TV" }
    }

    /** Saves the typed TV address, runs [action] off the main thread, shows the outcome. */
    private fun send(working: String, action: (String) -> String) {
        val address = tvField.text.toString().trim()
        if (address.isEmpty()) {
            status.text = "Type the TV address shown in Nyx Cast on the TV"
            return
        }
        Tv.save(this, Tv.normalize(address))
        status.text = working
        thread {
            val result = try {
                action(address)
            } catch (e: Exception) {
                "Couldn't reach the TV: ${e.message}"
            }
            runOnUiThread { status.text = result }
        }
    }

    private fun label(text: String) = TextView(this).apply {
        this.text = text
        textSize = 13f
        setTextColor(Color.rgb(120, 200, 230))
        setPadding(0, 24, 0, 0)
    }

    private fun button(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        gravity = Gravity.CENTER
        setOnClickListener { onClick() }
    }
}
