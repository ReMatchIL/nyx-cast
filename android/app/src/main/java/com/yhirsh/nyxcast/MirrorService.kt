package com.yhirsh.nyxcast

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.Surface
import android.view.WindowManager
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.concurrent.thread
import kotlin.math.max
import kotlin.math.min

/**
 * Screen mirror (v0.4, picture only): MediaProjection → VirtualDisplay → hardware H.264 encoder
 * → TCP to the Nyx Cast receiver on the Apple TV (port 7789).
 *
 * Wire format per message: [type u8][flags u8][length u32 BE][payload]
 *   0 = hello (width, height as u32 BE) · 1 = SPS+PPS (Annex-B) · 2 = frame (Annex-B)
 */
class MirrorService : Service() {

    companion object {
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val EXTRA_TV = "tv"
        const val ACTION_STOP = "com.yhirsh.nyxcast.STOP_MIRROR"
        const val PORT = 7789
        private const val CHANNEL = "mirror"
        private const val NOTIFICATION_ID = 7789
        private const val MAX_SIDE = 1920
        private const val TAG = "NyxCastMirror"

        @Volatile var running = false
            private set
    }

    private val main = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    @Volatile private var encoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var socket: Socket? = null
    private var out: DataOutputStream? = null
    private var densityDpi = 320

    @Volatile private var stopping = false
    @Volatile private var pendingSize: Pair<Int, Int>? = null
    @Volatile private var currentSize: Pair<Int, Int>? = null
    private var finished = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutdown()
            return START_NOT_STICKY
        }
        if (running) return START_NOT_STICKY

        // Android 14+: the service must be in the foreground before the projection is fetched.
        startForegroundNow()

        val code = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION") intent?.getParcelableExtra(EXTRA_DATA)
        }
        val tv = intent?.getStringExtra(EXTRA_TV)
        if (data == null || tv == null) {
            shutdown()
            return START_NOT_STICKY
        }

        val manager = getSystemService(MediaProjectionManager::class.java)
        val mp = try {
            manager.getMediaProjection(code, data)
        } catch (e: Exception) {
            Log.e(TAG, "getMediaProjection failed", e)
            null
        }
        if (mp == null) {
            shutdown()
            return START_NOT_STICKY
        }
        projection = mp

        // Must be registered before the virtual display is created (Android 14+).
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                main.post { shutdown() }
            }

            // Android 14+: fires when the phone rotates or the shared app changes size.
            override fun onCapturedContentResize(width: Int, height: Int) {
                val size = fit(width, height)
                if (size != currentSize) pendingSize = size
            }
        }, main)

        running = true
        densityDpi = resources.displayMetrics.densityDpi
        thread(name = "nyxcast-mirror") { runMirror(tv) }
        return START_NOT_STICKY
    }

    // MARK: - Mirror loop (worker thread)

    private fun runMirror(tv: String) {
        try {
            val host = Tv.normalize(tv).substringBefore(':')
            val s = Socket()
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(host, PORT), 4000)
            socket = s
            out = DataOutputStream(BufferedOutputStream(s.getOutputStream(), 1 shl 16))

            val (w, h) = initialSize()
            startEncoder(w, h)
            drain()
        } catch (e: Exception) {
            if (!stopping) Log.e(TAG, "mirror stopped", e)
        } finally {
            main.post { shutdown() }
        }
    }

    private fun initialSize(): Pair<Int, Int> {
        val bounds = getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        return fit(bounds.width(), bounds.height())
    }

    /** Scales so the long side is at most 1920, both sides multiples of 16 (encoders like that). */
    private fun fit(width: Int, height: Int): Pair<Int, Int> {
        val scale = min(1.0, MAX_SIDE.toDouble() / max(width, height))
        fun align(v: Double) = max(16, (v.toInt() / 16) * 16)
        return align(width * scale) to align(height * scale)
    }

    private fun startEncoder(width: Int, height: Int) {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 8_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 60)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000) // still screen keeps sending
            setInteger(MediaFormat.KEY_PRIORITY, 0)                        // realtime
            setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }

        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            // Some encoders refuse the low-latency hint: retry without it.
            format.removeKey(MediaFormat.KEY_LOW_LATENCY)
            format.removeKey(MediaFormat.KEY_PRIORITY)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        val surface = codec.createInputSurface()
        codec.start()

        val old = encoder
        val oldSurface = inputSurface
        encoder = codec
        inputSurface = surface

        val d = display
        if (d == null) {
            display = projection?.createVirtualDisplay(
                "NyxCast", width, height, densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface, null, null)
        } else {
            d.resize(width, height, densityDpi)
            d.surface = surface
        }

        old?.let { runCatching { it.stop() }; runCatching { it.release() } }
        oldSurface?.release()

        send(0, ByteArray(8).also {
            putInt(it, 0, width)
            putInt(it, 4, height)
        })
        currentSize = width to height
        Log.i(TAG, "encoding ${width}x$height")
    }

    private fun drain() {
        val info = MediaCodec.BufferInfo()
        while (!stopping) {
            pendingSize?.let { (w, h) ->
                pendingSize = null
                startEncoder(w, h)
            }
            val codec = encoder ?: return
            val index = codec.dequeueOutputBuffer(info, 20_000)
            when {
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val f = codec.outputFormat
                    val sps = f.getByteBuffer("csd-0")
                    val pps = f.getByteBuffer("csd-1")
                    if (sps != null && pps != null) send(1, bytes(sps) + bytes(pps))
                }
                index >= 0 -> {
                    val buffer = codec.getOutputBuffer(index)
                    if (buffer != null && info.size > 0) {
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        val payload = ByteArray(info.size)
                        buffer.get(payload)
                        val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        val isKey = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                        send(if (isConfig) 1 else 2, payload, if (isKey) 1 else 0)
                    }
                    codec.releaseOutputBuffer(index, false)
                }
            }
        }
    }

    private fun bytes(buffer: java.nio.ByteBuffer): ByteArray {
        val copy = buffer.duplicate()
        copy.position(0)
        return ByteArray(copy.remaining()).also { copy.get(it) }
    }

    private fun putInt(target: ByteArray, at: Int, value: Int) {
        target[at] = (value ushr 24).toByte()
        target[at + 1] = (value ushr 16).toByte()
        target[at + 2] = (value ushr 8).toByte()
        target[at + 3] = value.toByte()
    }

    private fun send(type: Int, payload: ByteArray, flags: Int = 0) {
        val stream = out ?: return
        synchronized(stream) {
            stream.writeByte(type)
            stream.writeByte(flags)
            stream.writeInt(payload.size)
            stream.write(payload)
            stream.flush()
        }
    }

    // MARK: - Foreground notification

    private fun startForegroundNow() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Screen mirroring", NotificationManager.IMPORTANCE_LOW))

        val stopIntent = PendingIntent.getService(
            this, 0,
            Intent(this, MirrorService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_slideshow)
            .setContentTitle("Mirroring to Apple TV")
            .setContentText("Your screen is showing on the TV")
            .setOngoing(true)
            .addAction(Notification.Action.Builder(
                Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
                "Stop", stopIntent).build())
            .build()

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    // MARK: - Teardown (main thread, idempotent)

    private fun shutdown() {
        if (finished) return
        finished = true
        stopping = true
        running = false

        runCatching { socket?.close() }
        runCatching { display?.release() }
        display = null
        encoder?.let { runCatching { it.stop() }; runCatching { it.release() } }
        encoder = null
        runCatching { inputSurface?.release() }
        inputSurface = null
        projection?.let { runCatching { it.stop() } }
        projection = null

        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }
}
