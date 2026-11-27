package com.tvscreenrec.app

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {

    private val REQ_PROJ = 1
    private val REQ_TREE = 2
    private val REQ_PERM = 3

    private val delayOptions = intArrayOf(0, 3, 5, 10)
    private val autoStopOptions = intArrayOf(0, 1, 5, 10, 30, 60)

    private lateinit var prefs: SharedPreferences
    private lateinit var status: TextView
    private lateinit var folderLabel: TextView
    private lateinit var audioBox: CheckBox
    private lateinit var delayBtn: Button
    private lateinit var autoStopBtn: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("cfg", MODE_PRIVATE)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(80, 40, 80, 40)
        }
        fun text(s: String, size: Float = 18f) = TextView(this).apply {
            text = s; textSize = size
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        fun btn(s: String, onClick: () -> Unit) = Button(this).apply {
            text = s; textSize = 18f; isAllCaps = false; gravity = Gravity.CENTER_VERTICAL or Gravity.START
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        col.addView(text("TV ScreenRec – Quay & chụp màn hình", 26f))
        status = text(CaptureService.lastStatus, 20f).apply { setPadding(0, 16, 0, 16) }
        col.addView(status)

        folderLabel = text("")
        col.addView(folderLabel)
        col.addView(btn("📁 Chọn thư mục lưu") { pickFolder() })
        col.addView(btn("↩ Dùng thư mục mặc định (Movies / Pictures / TVScreenRec)") {
            prefs.edit().remove("tree").apply(); refreshFolder()
        })

        audioBox = CheckBox(this).apply {
            text = "Ghi âm thanh hệ thống"; textSize = 18f
            isChecked = prefs.getBoolean("audio", true)
            setOnCheckedChangeListener { _, v -> prefs.edit().putBoolean("audio", v).apply() }
        }
        col.addView(audioBox)

        delayBtn = btn("") {
            val i = (delayOptions.indexOf(prefs.getInt("delay", 5)) + 1) % delayOptions.size
            prefs.edit().putInt("delay", delayOptions[i]).apply(); refreshOptions()
        }
        autoStopBtn = btn("") {
            val i = (autoStopOptions.indexOf(prefs.getInt("autostop", 0)) + 1) % autoStopOptions.size
            prefs.edit().putInt("autostop", autoStopOptions[i]).apply(); refreshOptions()
        }
        col.addView(delayBtn)
        col.addView(autoStopBtn)

        col.addView(btn("1️⃣ Cấp quyền quay/chụp màn hình (làm 1 lần mỗi phiên)") { requestProjection() })
        col.addView(btn("🔴 Bắt đầu quay") { send(CaptureService.A_REC) })
        col.addView(btn("⏹ Dừng quay") { send(CaptureService.A_STOP) })
        col.addView(btn("📷 Chụp ảnh màn hình") { send(CaptureService.A_SHOT) })
        col.addView(btn("⏻ Tắt phiên & thoát") { send(CaptureService.A_QUIT); finish() })

        setContentView(ScrollView(this).apply { addView(col) })
        refreshFolder(); refreshOptions()

        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.POST_NOTIFICATIONS
        if (Build.VERSION.SDK_INT < 29) perms += Manifest.permission.WRITE_EXTERNAL_STORAGE
        val need = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), REQ_PERM)
    }

    override fun onResume() {
        super.onResume()
        status.text = CaptureService.lastStatus
        CaptureService.statusListener = { msg -> runOnUiThread { status.text = msg } }
    }

    override fun onPause() {
        super.onPause()
        CaptureService.statusListener = null
    }

    private fun refreshFolder() {
        val t = prefs.getString("tree", null)
        folderLabel.text = "Nơi lưu: " + (if (t != null) Uri.decode(t) else "Movies/TVScreenRec & Pictures/TVScreenRec (bộ nhớ trong)")
    }

    private fun refreshOptions() {
        val d = prefs.getInt("delay", 5)
        val a = prefs.getInt("autostop", 0)
        delayBtn.text = "⏱ Hẹn giờ trước khi quay/chụp: " + (if (d == 0) "tắt" else "$d giây") + "  (bấm để đổi)"
        autoStopBtn.text = "⏲ Tự dừng quay sau: " + (if (a == 0) "không giới hạn" else "$a phút") + "  (bấm để đổi)"
    }

    private fun pickFolder() {
        try {
            val i = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
            )
            startActivityForResult(i, REQ_TREE)
        } catch (e: ActivityNotFoundException) {
            status.text = "Box này không có bộ chọn thư mục hệ thống → dùng thư mục mặc định Movies/TVScreenRec."
        }
    }

    private fun requestProjection() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        try {
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_PROJ)
        } catch (e: Exception) {
            status.text = "Box này không hỗ trợ hộp thoại cấp quyền quay màn hình: ${e.message}"
        }
    }

    private fun send(action: String) {
        val i = Intent(this, CaptureService::class.java).setAction(action)
            .putExtra("audio", prefs.getBoolean("audio", true))
            .putExtra("delay", prefs.getInt("delay", 5))
            .putExtra("autostop", prefs.getInt("autostop", 0))
        startService(i)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_PROJ -> if (resultCode == RESULT_OK && data != null) {
                val dm = DisplayMetrics()
                @Suppress("DEPRECATION") windowManager.defaultDisplay.getRealMetrics(dm)
                val i = Intent(this, CaptureService::class.java).setAction(CaptureService.A_INIT)
                    .putExtra("code", resultCode).putExtra("data", data)
                    .putExtra("w", dm.widthPixels).putExtra("h", dm.heightPixels).putExtra("dpi", dm.densityDpi)
                startForegroundService(i)
            } else status.text = "Bạn đã từ chối quyền quay màn hình."
            REQ_TREE -> if (resultCode == RESULT_OK && data?.data != null) {
                val uri = data.data!!
                contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
                prefs.edit().putString("tree", uri.toString()).apply()
                refreshFolder()
            }
        }
    }
}
