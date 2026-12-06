package com.nova.care

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.TimeZone
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private val navy = Color.rgb(10, 20, 38)
    private val panel = Color.rgb(23, 39, 62)
    private val cyan = Color.rgb(42, 190, 210)
    private lateinit var host: EditText
    private lateinit var status: TextView
    private lateinit var bpm: TextView
    private lateinit var sensor: TextView
    private lateinit var motor: TextView
    private lateinit var log: TextView
    private lateinit var meds: EditText
    private lateinit var time: EditText
    private lateinit var interval: EditText
    private lateinit var duration: EditText
    private lateinit var handOn: Switch

    private val ui = Handler(Looper.getMainLooper())
    private var polling = false
    private var updatingSwitch = false
    private var lastAutoSync = 0L
    private var netCallback: ConnectivityManager.NetworkCallback? = null

    private val pollTask = object : Runnable {
        override fun run() {
            if (!polling) return
            refresh()
            ui.postDelayed(this, 3000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
    }

    override fun onResume() {
        super.onResume()
        bindToWifi()
        polling = true
        ui.post(pollTask)
    }

    override fun onPause() {
        super.onPause()
        polling = false
        ui.removeCallbacks(pollTask)
    }

    override fun onDestroy() {
        super.onDestroy()
        releaseWifiBinding()
    }

    // When the phone is joined to the ESP32 access point (no internet), Android may route traffic
    // over mobile data and the request never reaches 192.168.4.1. Bind this app to the Wi-Fi network.
    private fun bindToWifi() {
        if (netCallback != null) return
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) { cm.bindProcessToNetwork(network) }
                override fun onLost(network: Network) { cm.bindProcessToNetwork(null) }
            }
            cm.registerNetworkCallback(req, cb)
            netCallback = cb
        } catch (_: Exception) { }
    }

    private fun releaseWifiBinding() {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            netCallback?.let { cm.unregisterNetworkCallback(it) }
            cm.bindProcessToNetwork(null)
        } catch (_: Exception) { }
        netCallback = null
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            setBackgroundColor(navy)
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        val scroll = ScrollView(this)
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(content)
        root.addView(scroll)
        setContentView(root)

        content.addView(label("NOVA CARE", 28, cyan, true))
        content.addView(label("سامانه پایش و یادآوری دارو", 16, Color.WHITE))
        host = edit("آدرس ESP32 (مثلاً 192.168.4.1)", "192.168.4.1").apply {
            textDirection = View.TEXT_DIRECTION_LTR
            gravity = Gravity.START
        }
        content.addView(host)
        content.addView(button("اتصال و همگام‌سازی ساعت گوشی") { syncTime(true) })
        status = label("وضعیت اتصال: در انتظار", 15, Color.WHITE)
        content.addView(card(status))

        content.addView(label("پایش بیمار", 21, cyan, true))
        bpm = label("-- BPM", 32, Color.WHITE, true)
        sensor = label("وضعیت سنسور: نامشخص", 16, Color.WHITE)
        motor = label("موتور: خاموش", 16, Color.WHITE)
        content.addView(card(bpm, sensor, motor))
        handOn = Switch(this).apply {
            text = "بیمار سنسور را روی دست گذاشته و آماده پایش است"
            setTextColor(Color.WHITE)
            setOnCheckedChangeListener { _, checked ->
                if (!updatingSwitch) sendPost("/wear", JSONObject().put("wearing", checked))
            }
        }
        content.addView(handOn)

        content.addView(label("برنامه تحویل دارو", 21, cyan, true))
        meds = edit("نام دارو", "دارو")
        time = edit("اولین زمان (HH:mm)", "08:00")
        interval = edit("فاصله تکرار به دقیقه (۰ = فقط یک‌بار)", "480")
        duration = edit("حداکثر زمان روشن بودن موتور (ثانیه)", "5")
        content.addView(meds); content.addView(time); content.addView(interval); content.addView(duration)
        content.addView(button("ثبت برنامه دارویی") { addMedication() })
        content.addView(button("دریافت وضعیت و سوابق") { refresh() })
        content.addView(label("گزارش رویدادها", 20, cyan, true))
        log = label("هنوز گزارشی دریافت نشده است.", 14, Color.LTGRAY)
        content.addView(card(log))
        content.addView(label("هشدار: این برنامه نمونه آزمایشگاهی است و برای تصمیم‌گیری درمانی یا تحویل داروی واقعی تأیید نشده است.", 13, Color.YELLOW))
    }

    private fun label(s: String, size: Int, color: Int, bold: Boolean = false) =
        TextView(this).apply {
            text = s; textSize = size.toFloat(); setTextColor(color); gravity = Gravity.CENTER_VERTICAL
            if (bold) setTypeface(null, Typeface.BOLD)
            setPadding(dp(4), dp(6), dp(4), dp(6))
        }

    private fun card(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(10), dp(8), dp(10), dp(8)); setBackgroundColor(panel)
        views.forEach { addView(it) }
        val p = LinearLayout.LayoutParams(-1, -2); p.setMargins(0, dp(6), 0, dp(10)); layoutParams = p
    }

    private fun edit(hintText: String, value: String) = EditText(this).apply {
        hint = hintText; maxLines = 1; isSingleLine = true; setText(value)
        setTextColor(Color.WHITE); setHintTextColor(Color.LTGRAY)
        setPadding(dp(10), dp(8), dp(10), dp(8)); setBackgroundColor(panel)
    }

    private fun button(text: String, action: () -> Unit) = Button(this).apply {
        this.text = text; setTextColor(Color.WHITE); setBackgroundColor(Color.rgb(20, 115, 145))
        setOnClickListener { action() }
    }

    // Convert Persian/Arabic-Indic digits to ASCII so "۰۸:۳۰" works.
    private fun normalizeDigits(s: String): String {
        val sb = StringBuilder()
        for (ch in s) {
            sb.append(
                when (ch) {
                    in '۰'..'۹' -> '0' + (ch - '۰')
                    in '٠'..'٩' -> '0' + (ch - '٠')
                    '٫', '،' -> '.'
                    else -> ch
                }
            )
        }
        return sb.toString()
    }

    private fun base(): String {
        var h = normalizeDigits(host.text.toString()).trim()
        h = h.removePrefix("http://").removePrefix("https://").trimEnd('/')
        return "http://$h"
    }

    private class Reply(val code: Int, val body: String)

    private fun request(path: String, body: JSONObject? = null, method: String = "GET", callback: (Reply?) -> Unit) {
        val hostText = host.text.toString().trim()
        if (hostText.isEmpty()) { callback(null); return }
        val address = base() + path
        thread {
            var result: Reply? = null
            try {
                val c = URL(address).openConnection() as HttpURLConnection
                c.requestMethod = method
                c.connectTimeout = 3500
                c.readTimeout = 3500
                c.useCaches = false
                if (body != null) {
                    c.doOutput = true
                    c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                }
                val code = c.responseCode
                val stream = if (code in 200..299) c.inputStream else c.errorStream
                val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                c.disconnect()
                result = Reply(code, text)
            } catch (_: Exception) { }
            runOnUiThread { if (!isFinishing) callback(result) }
        }
    }

    private fun sendPost(path: String, body: JSONObject, done: ((Boolean) -> Unit)? = null) {
        request(path, body, "POST") { r ->
            when {
                r == null -> status.text = "اتصال ناموفق؛ آدرس و Wi-Fi را بررسی کنید."
                r.code in 200..299 -> status.text = "فرمان ارسال شد"
                else -> status.text = "دستگاه فرمان را نپذیرفت (کد ${r.code}): ${r.body}"
            }
            done?.invoke(r != null && r.code in 200..299)
        }
    }

    private fun syncTime(manual: Boolean) {
        val now = System.currentTimeMillis()
        val tz = TimeZone.getDefault().getOffset(now) / 1000
        // epoch must be real UTC seconds; the time-zone offset is sent separately.
        sendPost("/time", JSONObject().put("epoch", now / 1000L).put("tzOffsetSec", tz)) { ok ->
            if (ok) { refresh() } else if (manual) {
                Toast.makeText(this, "همگام‌سازی ساعت انجام نشد", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun addMedication() {
        val name = meds.text.toString().trim()
        val t = normalizeDigits(time.text.toString()).trim()
        val mins = normalizeDigits(interval.text.toString()).trim().toIntOrNull()
        val secs = normalizeDigits(duration.text.toString()).trim().toIntOrNull()
        val validTime = Regex("([01]\\d|2[0-3]):[0-5]\\d").matches(t)
        if (name.isEmpty() || name.length > 20 || !validTime || mins == null || mins !in 0..10080 || secs == null || secs !in 1..30) {
            Toast.makeText(
                this,
                "اطلاعات را بررسی کنید؛ زمان HH:mm، فاصله تا ۱۰۰۸۰ دقیقه و محدودیت موتور ۱ تا ۳۰ ثانیه است.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val p = JSONObject().put("name", name).put("time", t).put("intervalMin", mins).put("maxRunSec", secs)
        sendPost("/medication", p)
    }

    private fun refresh() {
        request("/status") { r ->
            if (r == null || r.code !in 200..299) { status.text = "ESP32 در دسترس نیست"; return@request }
            try {
                val j = JSONObject(r.body)
                val synced = j.optBoolean("timeValid")
                status.text = "متصل • IP: ${j.optString("ip")} • ساعت: ${if (synced) "همگام" else "نیازمند همگام‌سازی"}"
                bpm.text = "${j.optInt("bpm", 0)} BPM"
                sensor.text = "سنسور: ${j.optString("wearState", "نامشخص")} • کیفیت: ${j.optString("signal", "نامشخص")}"
                motor.text = "موتور: ${if (j.optBoolean("motorOn")) "روشن" else "خاموش"}"
                val wearing = j.optBoolean("wearing", false)
                if (!handOn.isPressed && handOn.isChecked != wearing) {
                    updatingSwitch = true   // do not send /wear back to the device
                    handOn.isChecked = wearing
                    updatingSwitch = false
                }
                log.text = j.optString("lastEvent", "رویدادی ثبت نشده")
                // After an ESP32 reboot its clock is unset: sync automatically (at most every 15 s).
                val nowMs = System.currentTimeMillis()
                if (!synced && nowMs - lastAutoSync > 15000) {
                    lastAutoSync = nowMs
                    syncTime(false)
                }
            } catch (_: Exception) { status.text = "پاسخ دستگاه قابل‌خواندن نیست" }
        }
    }
}
