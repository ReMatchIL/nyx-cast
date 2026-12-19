package com.yhirsh.nyxcast

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import kotlin.concurrent.thread

/**
 * No UI: receives a link from the Share sheet or an app's "open with / external player",
 * sends it to the saved Apple TV, shows a toast and closes.
 */
class CastActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val url = when (intent?.action) {
            Intent.ACTION_VIEW -> intent.dataString
            Intent.ACTION_SEND -> Tv.findUrl(intent.getStringExtra(Intent.EXTRA_TEXT))
            else -> null
        }
        val title = intent?.getStringExtra("title")
            ?: intent?.getStringExtra(Intent.EXTRA_TITLE)
            ?: intent?.getStringExtra(Intent.EXTRA_SUBJECT)

        if (url == null) {
            toast("Nyx Cast: no video link found")
            finish()
            return
        }

        val tv = Tv.saved(this)
        if (tv == null) {
            // No TV picked yet: open the main screen with the link filled in.
            startActivity(Intent(this, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_URL, url)
                .putExtra(MainActivity.EXTRA_TITLE, title))
            finish()
            return
        }

        thread {
            val message = try {
                Tv.play(tv, url, title)
                "📺 Casting to Apple TV"
            } catch (e: Exception) {
                "Nyx Cast: couldn't reach the TV (${e.message}). Is the app open on it?"
            }
            runOnUiThread {
                toast(message)
                finish()
            }
        }
    }

    private fun toast(text: String) = Toast.makeText(applicationContext, text, Toast.LENGTH_LONG).show()
}
