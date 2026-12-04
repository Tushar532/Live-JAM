package app.livejam.capture

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.media.AudioManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import kotlin.random.Random

class MainActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var urlBox: EditText
    private lateinit var delaySpin: Spinner
    private lateinit var localBox: CheckBox
    private lateinit var trimView: TextView
    private lateinit var volBox: LinearLayout
    private lateinit var volSeek: SeekBar
    private lateinit var codeView: TextView
    private lateinit var statusView: TextView
    private lateinit var levelView: TextView
    private lateinit var meter: ProgressBar
    private lateinit var startBtn: Button
    private lateinit var inviteBtn: Button
    private lateinit var prefs: SharedPreferences
    private lateinit var audio: AudioManager
    private val delays = intArrayOf(500, 800, 1000, 1200)
    private var quietTicks = 0
    private var seekTouch = false

    private val bg = 0xFF0D1322.toInt()
    private val amber = 0xFFFFB547.toInt()
    private val panel = 0xFF27324F.toInt()
    private val mute = 0xFF8E9BB8.toInt()

    private val tick = object : Runnable {
        override fun run() {
            refresh()
            ui.postDelayed(this, 500)
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun label(text: String, size: Float, color: Int, bold: Boolean): TextView {
        val t = TextView(this)
        t.text = text
        t.textSize = size
        t.setTextColor(color)
        if (bold) t.setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        return t
    }

    private fun button(text: String, fill: Boolean): Button {
        val b = Button(this)
        b.text = text
        b.isAllCaps = false
        b.setTextColor(if (fill) 0xFF241600.toInt() else Color.WHITE)
        b.setBackgroundColor(if (fill) amber else panel)
        return b
    }

    private fun addTo(root: LinearLayout, v: View, top: Int) {
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.topMargin = dp(top)
        root.addView(v, lp)
    }

    private fun setTrim(v: Int) {
        val t = v.coerceIn(-500, 500)
        Session.trimMs = t
        trimView.text = (if (t > 0) "+" else "") + t + " ms"
        prefs.edit().putInt("trim", t).apply()
    }

    private fun trimButton(row: LinearLayout, d: Int) {
        val b = button(if (d > 0) "+" + d else d.toString(), false)
        b.setOnClickListener { setTrim(Session.trimMs + d) }
        val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        lp.leftMargin = dp(3)
        lp.rightMargin = dp(3)
        row.addView(b, lp)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("jam", Context.MODE_PRIVATE)
        audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(dp(22), dp(44), dp(22), dp(28))

        addTo(root, label("LiveJam Capture", 28f, Color.WHITE, true), 0)
        addTo(root, label("Streams the music your phone plays to everyone listening on LiveJam.", 15f, mute, false), 6)
        addTo(root, label("Works with apps that allow their sound to be captured, such as YouTube Music. Spotify blocks it.", 13f, mute, false), 6)

        addTo(root, label("LiveJam address", 13f, mute, false), 22)
        urlBox = EditText(this)
        urlBox.setSingleLine(true)
        urlBox.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        urlBox.hint = "https://your-livejam.onrender.com"
        urlBox.setTextColor(Color.WHITE)
        urlBox.setHintTextColor(mute)
        urlBox.setText(prefs.getString("url", "") ?: "")
        addTo(root, urlBox, 4)

        addTo(root, label("How far behind the source everything plays", 13f, mute, false), 16)
        delaySpin = Spinner(this)
        val items = listOf("0.5 s (best network only)", "0.8 s", "1.0 s", "1.2 s (safest)")
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, items)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        delaySpin.adapter = adapter
        delaySpin.setSelection(prefs.getInt("delayIdx", 1).coerceIn(0, 3))
        addTo(root, delaySpin, 4)

        localBox = CheckBox(this)
        localBox.text = "Play on this phone too, in sync"
        localBox.setTextColor(Color.WHITE)
        localBox.isChecked = prefs.getBoolean("local", true)
        addTo(root, localBox, 16)
        addTo(
            root,
            label(
                "Keeps this phone in step with everyone else, with no echo. While sharing, this phone's music volume is set to 0 and a delayed copy plays instead. Turn it off if you use earphones or a Bluetooth speaker.",
                12f, mute, false
            ),
            2
        )

        addTo(root, label("Fine-tune this phone's speaker", 13f, mute, false), 12)
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        trimButton(row, -50)
        trimButton(row, -10)
        trimView = label("0 ms", 16f, Color.WHITE, true)
        trimView.gravity = Gravity.CENTER
        row.addView(trimView, LinearLayout.LayoutParams(dp(78), ViewGroup.LayoutParams.WRAP_CONTENT))
        trimButton(row, 10)
        trimButton(row, 50)
        addTo(root, row, 4)
        addTo(root, label("Behind the other devices? Tap −. Ahead of them? Tap +.", 12f, mute, false), 2)
        setTrim(prefs.getInt("trim", 0))

        volBox = LinearLayout(this)
        volBox.orientation = LinearLayout.VERTICAL
        volBox.addView(label("This phone's volume while playing in sync", 13f, mute, false))
        volSeek = SeekBar(this)
        volSeek.max = audio.getStreamMaxVolume(AudioManager.STREAM_ALARM)
        volSeek.progress = audio.getStreamVolume(AudioManager.STREAM_ALARM)
        volSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    try {
                        audio.setStreamVolume(AudioManager.STREAM_ALARM, progress, 0)
                    } catch (e: Exception) {
                    }
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                seekTouch = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                seekTouch = false
            }
        })
        volBox.addView(volSeek)
        volBox.visibility = View.GONE
        addTo(root, volBox, 12)

        codeView = label("----", 44f, amber, true)
        codeView.gravity = Gravity.CENTER
        codeView.letterSpacing = 0.2f
        addTo(root, codeView, 22)

        statusView = label("Ready", 16f, Color.WHITE, false)
        statusView.gravity = Gravity.CENTER
        addTo(root, statusView, 4)

        meter = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        meter.max = 100
        meter.progress = 0
        meter.progressTintList = ColorStateList.valueOf(amber)
        meter.visibility = View.GONE
        addTo(root, meter, 8)

        levelView = label("", 13f, mute, false)
        levelView.gravity = Gravity.CENTER
        addTo(root, levelView, 4)

        startBtn = button("Start sharing my phone's sound", true)
        startBtn.setOnClickListener { onStartStop() }
        addTo(root, startBtn, 18)

        inviteBtn = button("Invite friends", false)
        inviteBtn.setOnClickListener { invite() }
        addTo(root, inviteBtn, 10)

        val scroll = ScrollView(this)
        scroll.setBackgroundColor(bg)
        scroll.isFillViewport = true
        scroll.addView(root)
        setContentView(scroll)
    }

    override fun onResume() {
        super.onResume()
        ui.post(tick)
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(tick)
    }

    private fun refresh() {
        val running = Session.running
        startBtn.text = if (running) "Stop sharing" else "Start sharing my phone's sound"
        codeView.text = if (running && Session.code.isNotEmpty()) Session.code.uppercase() else "----"
        var s = Session.status
        if (running) {
            s += "  •  " + Session.listeners + " listening"
            if (Session.local) s += "  •  playing here too"
        }
        statusView.text = s
        inviteBtn.isEnabled = running
        volBox.visibility = if (running && Session.local) View.VISIBLE else View.GONE
        if (!seekTouch) {
            try {
                volSeek.progress = audio.getStreamVolume(AudioManager.STREAM_ALARM)
            } catch (e: Exception) {
            }
        }
        meter.visibility = if (running && Session.status == "Streaming") View.VISIBLE else View.GONE
        meter.progress = (Math.sqrt(Session.level / 100.0) * 100).toInt().coerceIn(0, 100)
        if (running && Session.status == "Streaming") {
            quietTicks = if (Session.level == 0) quietTicks + 1 else 0
            var t = "Sound level: " + Session.level + "%   Sent " + Session.sent + ", skipped " + Session.dropped
            if (quietTicks >= 10) t += "\nNothing heard yet. Play music in another app. If it stays at 0, that app blocks capture (Spotify does)."
            if (Session.note.isNotEmpty()) t += "\n" + Session.note
            levelView.text = t
        } else {
            quietTicks = 0
            levelView.text = ""
        }
    }

    private fun onStartStop() {
        if (Session.running) {
            startService(Intent(this, LiveJamService::class.java).setAction(LiveJamService.ACTION_STOP))
            return
        }
        val url = urlBox.text.toString().trim().trimEnd('/')
        if (!url.startsWith("http")) {
            Session.status = "Type your LiveJam address first. It starts with https://"
            refresh()
            return
        }
        prefs.edit()
            .putString("url", url)
            .putInt("delayIdx", delaySpin.selectedItemPosition)
            .putBoolean("local", localBox.isChecked)
            .apply()
        val need = ArrayList<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) need.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 1) else askCapture()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            askCapture()
        } else {
            Session.status = "Please allow the microphone permission. Android needs it to capture sound."
            refresh()
        }
    }

    @Suppress("DEPRECATION")
    private fun askCapture() {
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val intent = if (Build.VERSION.SDK_INT >= 34) {
            mgr.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mgr.createScreenCaptureIntent()
        }
        startActivityForResult(intent, 42)
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 42) return
        if (resultCode != Activity.RESULT_OK || data == null) {
            Session.status = "Capture was not allowed"
            refresh()
            return
        }
        val letters = "abcdefghjkmnpqrstuvwxyz23456789"
        val code = (1..4).map { letters[Random.nextInt(letters.length)] }.joinToString("")
        val svc = Intent(this, LiveJamService::class.java)
        svc.putExtra("resultCode", resultCode)
        svc.putExtra("data", data)
        svc.putExtra("url", urlBox.text.toString().trim().trimEnd('/'))
        svc.putExtra("code", code)
        svc.putExtra("delay", delays[delaySpin.selectedItemPosition.coerceIn(0, 3)])
        svc.putExtra("local", localBox.isChecked)
        Session.code = code
        Session.status = "Connecting…"
        startForegroundService(svc)
    }

    private fun invite() {
        if (Session.code.isEmpty()) return
        val link = urlBox.text.toString().trim().trimEnd('/') + "/?c=" + Session.code
        val send = Intent(Intent.ACTION_SEND)
        send.type = "text/plain"
        send.putExtra(Intent.EXTRA_TEXT, "Join my LiveJam session. Open the link and tap Listen. Code: " + Session.code.uppercase() + "\n" + link)
        startActivity(Intent.createChooser(send, "Invite friends"))
    }
}
