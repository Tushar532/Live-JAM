package app.livejam.capture

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.random.Random

class Chunk(val ts: Double, val bytes: ByteArray)

/**
 * Captures the sound other apps play and sends it to the LiveJam server in small time-stamped slices,
 * in exactly the format the LiveJam web page uses, so every listener plays it in sync.
 */
class LiveJamService : Service() {
    companion object {
        const val ACTION_STOP = "app.livejam.capture.STOP"
        const val SAMPLE_RATE = 48000
        const val FRAMES = 4096                  // 85 ms of sound per slice
        const val OUT_LATENCY_MS = 40.0          // rough delay between writing sound and hearing it on this phone
    }

    private var base = ""
    private var code = ""
    private var delayMs = 1200
    private val id = (1..8).map { "abcdefghijklmnopqrstuvwxyz0123456789"[Random.nextInt(36)] }.joinToString("")
    private var projection: MediaProjection? = null
    private var projCb: MediaProjection.Callback? = null
    private var wake: PowerManager.WakeLock? = null
    @Volatile private var eventsCon: HttpURLConnection? = null
    private val queue = LinkedBlockingQueue<Chunk>(40)
    private val playQueue = LinkedBlockingQueue<Chunk>(40)
    private var wantLocal = false
    @Volatile private var localOn = false
    private var track: AudioTrack? = null
    private var audio: AudioManager? = null
    private var savedMusic = -1

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (Session.running) return START_NOT_STICKY
        startForegroundNow()

        base = intent.getStringExtra("url") ?: ""
        code = intent.getStringExtra("code") ?: ""
        delayMs = intent.getIntExtra("delay", 1200)
        wantLocal = intent.getBooleanExtra("local", false)
        val resultCode = intent.getIntExtra("resultCode", 0)
        @Suppress("DEPRECATION")
        val data: Intent? = intent.getParcelableExtra<Intent>("data")
        if (data == null || base.isEmpty() || code.isEmpty()) {
            fail("Missing permission or address. Try again.")
            return START_NOT_STICKY
        }

        Session.code = code
        Session.listeners = 0
        Session.level = 0
        Session.sent = 0
        Session.dropped = 0
        Session.note = ""
        Session.local = false
        Session.status = "Connecting…"
        Session.running = true

        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val w = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "livejam:capture")
            w.acquire(6 * 60 * 60 * 1000L)
            wake = w
        } catch (e: Exception) {
        }

        try {
            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val proj = mgr.getMediaProjection(resultCode, data)
            val cb = object : MediaProjection.Callback() {
                override fun onStop() {
                    stopSelf()
                }
            }
            proj.registerCallback(cb, Handler(Looper.getMainLooper()))
            projection = proj
            projCb = cb
        } catch (e: Exception) {
            fail("Could not start capture: " + e.message)
            return START_NOT_STICKY
        }

        Thread { runCapture() }.apply {
            isDaemon = true
            start()
        }
        return START_NOT_STICKY
    }

    @Suppress("DEPRECATION")
    private fun startForegroundNow() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("jam", "LiveJam streaming", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, LiveJamService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, "jam")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("LiveJam is streaming")
            .setContentText("Your phone's sound is going to your listeners")
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(0, "Stop", stop).build())
            .setOngoing(true)
            .build()
        startForeground(7, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
    }

    private fun fail(msg: String) {
        Session.status = msg
        Session.running = false
        stopSelf()
    }

    @SuppressLint("MissingPermission")
    private fun runCapture() {
        val clk = Clock(base)
        try {
            clk.sync(8, true)
        } catch (e: Exception) {
            fail("Can't reach the server. Check the address.")
            return
        }
        startEvents()
        startSenders(clk)
        startResync(clk)

        val proj = projection ?: run {
            fail("No capture permission")
            return
        }
        val rec: AudioRecord = try {
            val cfg = AudioPlaybackCaptureConfiguration.Builder(proj)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            val r = AudioRecord.Builder()
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(maxOf(minBuf, FRAMES * 4 * 4))
                .setAudioPlaybackCaptureConfig(cfg)
                .build()
            if (r.state != AudioRecord.STATE_INITIALIZED) throw IllegalStateException("capture not ready")
            r
        } catch (e: Exception) {
            fail("Could not capture sound: " + e.message)
            return
        }

        try {
            rec.startRecording()
            Session.status = "Streaming"
            val buf = ShortArray(FRAMES * 2)
            val dur = FRAMES * 1000.0 / SAMPLE_RATE
            var tl = -1.0
            var quiet = 0
            var phase = if (wantLocal) 0 else 3      // 0 waiting for music, 1 checking, 2 playing here too, 3 off
            var verifyUntil = 0L
            var verifyPeak = 0
            while (Session.running) {
                var got = 0
                while (got < buf.size && Session.running) {
                    val n = rec.read(buf, got, buf.size - got)
                    if (n < 0) {
                        if (Session.running) fail("Capture stopped (error $n)")
                        return
                    }
                    got += n
                }
                if (!Session.running) break

                // when this slice should be heard, on every device
                val end = clk.now()
                if (tl < 0 || Math.abs(tl + dur - end) > 150) tl = end - dur
                val ts = tl + delayMs
                tl += dur

                var peak = 0
                for (v in buf) {
                    val a = Math.abs(v.toInt())
                    if (a > peak) peak = a
                }
                Session.level = maxOf(peak * 100 / 32768, Session.level * 8 / 10)
                quiet = if (peak < 16) quiet + 1 else 0

                // "play here too": once music is playing, silence the original and play our delayed copy instead
                val nowMs = System.currentTimeMillis()
                if (phase == 0 && peak > 200) {
                    if (enableLocal(clk)) {
                        phase = 1
                        verifyUntil = nowMs + 2500
                        verifyPeak = 0
                    } else {
                        phase = 3
                    }
                } else if (phase == 1) {
                    if (peak > verifyPeak) verifyPeak = peak
                    if (nowMs > verifyUntil) {
                        if (verifyPeak < 50) {
                            // the capture followed the volume down, so this phone can't do it
                            restoreLocal()
                            Session.note = "This phone's capture goes silent when its volume is 0, so it can't play here in sync. Your music plays normally. Use earphones to avoid an echo."
                            phase = 3
                        } else {
                            phase = 2
                        }
                    }
                }

                val needNet = Session.listeners > 0 && quiet <= 6        // somebody is listening and something is playing
                val needLocal = localOn && quiet <= 6
                if (!needNet && !needLocal) continue

                val out = ByteArray(buf.size * 2)
                ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(buf)
                val chunk = Chunk(ts, out)
                if (needNet && !queue.offer(chunk)) Session.dropped += 1
                if (needLocal) playQueue.offer(chunk)
            }
        } catch (e: Exception) {
            if (Session.running) fail("Capture stopped: " + e.message)
        } finally {
            try {
                rec.stop()
            } catch (e: Exception) {
            }
            rec.release()
        }
    }

    /** Starts playing a delayed copy on this phone and turns the original music volume down to 0. */
    private fun enableLocal(clk: Clock): Boolean {
        return try {
            val a = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val minBuf = AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            val t = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)            // not captured by us, and has its own volume
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf, FRAMES * 4 * 2))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()
            t.play()
            track = t
            audio = a
            savedMusic = a.getStreamVolume(AudioManager.STREAM_MUSIC)
            val maxM = maxOf(1, a.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
            val maxA = a.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            val alarm = maxOf(1, Math.round(savedMusic * maxA / maxM.toFloat()))
            a.setStreamVolume(AudioManager.STREAM_ALARM, minOf(maxA, alarm), 0)
            a.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
            localOn = true
            Session.local = true
            startPlayback(t, clk)
            startVolumeGuard(a)
            true
        } catch (e: Exception) {
            restoreLocal()
            Session.note = "Could not play on this phone too: " + e.message
            false
        }
    }

    /** Stops the local copy and gives the music volume back. */
    private fun restoreLocal() {
        localOn = false
        Session.local = false
        try {
            track?.stop()
        } catch (e: Exception) {
        }
        try {
            track?.release()
        } catch (e: Exception) {
        }
        track = null
        try {
            val a = audio
            if (a != null && savedMusic >= 0) a.setStreamVolume(AudioManager.STREAM_MUSIC, savedMusic, 0)
        } catch (e: Exception) {
        }
        savedMusic = -1
        playQueue.clear()
    }

    /** Plays each slice at the same moment the listeners play it. */
    private fun startPlayback(t: AudioTrack, clk: Clock) {
        Thread {
            val shorts = ShortArray(FRAMES * 2)
            while (Session.running && localOn) {
                val c: Chunk? = try {
                    playQueue.poll(500, TimeUnit.MILLISECONDS)
                } catch (e: InterruptedException) {
                    null
                }
                if (c == null) continue
                val due = c.ts + Session.trimMs - OUT_LATENCY_MS
                if (due - clk.now() < -85.0) continue               // already a whole slice late: skip it, stay in step
                while (Session.running && localOn) {
                    val w = due - clk.now()
                    if (w <= 0.5) break
                    try {
                        Thread.sleep(if (w > 20.0) 20L else 1L)
                    } catch (e: InterruptedException) {
                    }
                }
                try {
                    ByteBuffer.wrap(c.bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts)
                    t.write(shorts, 0, shorts.size)
                } catch (e: Exception) {
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    /** If the volume-up button raises the original music, pass that to our copy and keep the original silent. */
    private fun startVolumeGuard(a: AudioManager) {
        Thread {
            val maxM = maxOf(1, a.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
            val maxA = a.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            while (Session.running && localOn) {
                try {
                    val m = a.getStreamVolume(AudioManager.STREAM_MUSIC)
                    if (m > 0) {
                        val cur = a.getStreamVolume(AudioManager.STREAM_ALARM)
                        val step = maxOf(1, Math.round(maxA / maxM.toFloat() * m))
                        a.setStreamVolume(AudioManager.STREAM_ALARM, minOf(maxA, cur + step), 0)
                        a.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
                    }
                } catch (e: Exception) {
                }
                try {
                    Thread.sleep(150)
                } catch (e: InterruptedException) {
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    /** Several senders at once, so a slow network round trip doesn't hold the sound back. */
    private fun startSenders(clk: Clock) {
        for (i in 0 until 4) {
            Thread {
                while (Session.running) {
                    val c: Chunk? = try {
                        queue.poll(500, TimeUnit.MILLISECONDS)
                    } catch (e: InterruptedException) {
                        null
                    }
                    if (c == null) continue
                    if (clk.now() > c.ts + 85) {          // already past its moment: useless to send
                        Session.dropped += 1
                        continue
                    }
                    if (post(c)) Session.sent += 1 else Session.dropped += 1
                }
            }.apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun post(c: Chunk): Boolean {
        return try {
            val ts = String.format(Locale.US, "%.1f", c.ts)
            val u = URL(base + "/audio?room=" + code + "&id=" + id + "&sr=" + SAMPLE_RATE + "&ts=" + ts)
            val con = u.openConnection() as HttpURLConnection
            con.requestMethod = "POST"
            con.doOutput = true
            con.connectTimeout = 4000
            con.readTimeout = 4000
            con.setFixedLengthStreamingMode(c.bytes.size)
            con.setRequestProperty("Content-Type", "application/octet-stream")
            con.outputStream.use { it.write(c.bytes) }
            val reply = con.responseCode
            try {
                con.inputStream.close()
            } catch (e: Exception) {
            }
            reply in 200..299
        } catch (e: Exception) {
            false
        }
    }

    /** Listens to the server so we know how many people are listening. */
    private fun startEvents() {
        Thread {
            while (Session.running) {
                try {
                    val con = URL(base + "/events?room=" + code + "&id=" + id + "&role=h").openConnection() as HttpURLConnection
                    con.connectTimeout = 6000
                    con.readTimeout = 60000
                    con.setRequestProperty("Accept", "text/event-stream")
                    con.setRequestProperty("Accept-Encoding", "identity")
                    eventsCon = con
                    val r = BufferedReader(InputStreamReader(con.inputStream, Charsets.UTF_8))
                    var ev = ""
                    while (Session.running) {
                        val line = r.readLine() ?: break
                        if (line.startsWith("event:")) {
                            ev = line.substring(6).trim()
                        } else if (line.startsWith("data:") && ev == "n") {
                            Session.listeners = line.substring(5).trim().toIntOrNull() ?: 0
                        }
                    }
                } catch (e: Exception) {
                }
                if (Session.running) {
                    try {
                        Thread.sleep(1500)
                    } catch (e: InterruptedException) {
                    }
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    private fun startResync(clk: Clock) {
        Thread {
            var waited = 0
            while (Session.running) {
                try {
                    Thread.sleep(500)
                } catch (e: InterruptedException) {
                }
                waited += 500
                if (waited >= 15000) {
                    waited = 0
                    try {
                        clk.sync(4, false)
                    } catch (e: Exception) {
                    }
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    override fun onDestroy() {
        Session.running = false
        restoreLocal()
        if (Session.status == "Streaming" || Session.status == "Connecting…") Session.status = "Stopped"
        Session.listeners = 0
        Session.level = 0
        val con = eventsCon
        eventsCon = null
        if (con != null) {
            Thread {
                try {
                    con.disconnect()
                } catch (e: Exception) {
                }
            }.start()
        }
        try {
            val p = projection
            val cb = projCb
            if (p != null && cb != null) p.unregisterCallback(cb)
            p?.stop()
        } catch (e: Exception) {
        }
        projection = null
        try {
            val w = wake
            if (w != null && w.isHeld) w.release()
        } catch (e: Exception) {
        }
        queue.clear()
        super.onDestroy()
    }
}
