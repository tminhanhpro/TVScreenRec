package com.tvscreenrec.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class CaptureService : Service() {

    companion object {
        const val A_INIT = "init"
        const val A_REC = "rec"
        const val A_STOP = "stop"
        const val A_SHOT = "shot"
        const val A_QUIT = "quit"

        @Volatile var statusListener: ((String) -> Unit)? = null
        @Volatile var lastStatus: String = "Chưa cấp quyền. Bấm \"Cấp quyền quay/chụp màn hình\" trước."
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var thread: HandlerThread
    private lateinit var bg: Handler

    private var projection: MediaProjection? = null
    private var vd: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var latest: Image? = null
    private val imgLock = Any()
    private var recorder: Recorder? = null
    private var recUri: Uri? = null
    private var w = 0
    private var h = 0
    private var dpi = 0
    private val autoStop = Runnable { stopRecording() }

    override fun onCreate() {
        super.onCreate()
        thread = HandlerThread("cap").also { it.start() }
        bg = Handler(thread.looper)
        val ch = NotificationChannel("cap", "Ghi màn hình", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            A_INIT -> {
                if (Build.VERSION.SDK_INT >= 29)
                    startForeground(1, notif("Sẵn sàng"), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
                else
                    startForeground(1, notif("Sẵn sàng"))
                val code = intent.getIntExtra("code", 0)
                @Suppress("DEPRECATION") val data = intent.getParcelableExtra<Intent>("data")
                val sw = intent.getIntExtra("w", 1920)
                val sh = intent.getIntExtra("h", 1080)
                val sd = intent.getIntExtra("dpi", 240)
                bg.post { if (data != null) initProjection(code, data, sw, sh, sd) }
            }
            A_REC -> {
                val audio = intent.getBooleanExtra("audio", true)
                val auto = intent.getIntExtra("autostop", 0)
                bg.post {
                    if (!ready()) return@post
                    countdown(intent.getIntExtra("delay", 0), "quay") { startRecording(audio, auto) }
                }
            }
            A_SHOT -> bg.post {
                if (!ready()) return@post
                countdown(intent.getIntExtra("delay", 0), "chụp") { screenshot() }
            }
            A_STOP -> bg.post { stopRecording() }
            A_QUIT -> bg.post {
                stopRecording(); releaseAll(); setStatus("Đã tắt phiên.")
                stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun ready(): Boolean {
        if (projection == null || vd == null) {
            setStatus("Chưa cấp quyền quay/chụp. Bấm nút \"Cấp quyền\" trước.")
            return false
        }
        return true
    }

    private fun countdown(sec: Int, label: String, action: () -> Unit) {
        if (sec <= 0) { action(); return }
        setStatus("Sẽ $label sau $sec giây – hãy chuyển sang màn hình cần ghi (nút Home)…")
        bg.postDelayed({ countdown(sec - 1, label, action) }, 1000)
    }

    private fun initProjection(code: Int, data: Intent, sw: Int, sh: Int, sd: Int) {
        try {
            releaseAll()
            val max = 1920
            var ww = sw; var hh = sh
            if (maxOf(ww, hh) > max) {
                val s = max.toFloat() / maxOf(ww, hh)
                ww = (ww * s).toInt(); hh = (hh * s).toInt()
            }
            w = ww - ww % 2; h = hh - hh % 2; dpi = sd

            val p = getSystemService(MediaProjectionManager::class.java).getMediaProjection(code, data)
            p.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    bg.post {
                        if (projection === p) {
                            stopRecording(); releaseAll()
                            setStatus("Hệ thống đã dừng phiên quay. Cấp quyền lại để tiếp tục.")
                        }
                    }
                }
            }, bg)
            projection = p

            val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
            r.setOnImageAvailableListener({ ir ->
                val img = try { ir.acquireLatestImage() } catch (e: Exception) { null } ?: return@setOnImageAvailableListener
                synchronized(imgLock) { latest?.close(); latest = img }
            }, bg)
            reader = r
            vd = p.createVirtualDisplay(
                "TVScreenRec", w, h, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, bg
            )
            setStatus("Sẵn sàng (${w}x$h). Bấm Quay hoặc Chụp.")
        } catch (e: Exception) {
            setStatus("Lỗi khởi tạo: ${e.message}")
        }
    }

    private fun startRecording(audio: Boolean, autoStopMin: Int) {
        if (recorder != null) { setStatus("Đang quay rồi."); return }
        val p = projection ?: return
        val v = vd ?: return
        val rd = reader ?: return
        val name = "REC_" + stamp() + ".mp4"
        var pfd: android.os.ParcelFileDescriptor? = null
        val rec = Recorder(w, h, audio, p)
        try {
            val uri = createTarget(name, "video/mp4", true)
            pfd = contentResolver.openFileDescriptor(uri, "rw") ?: throw IllegalStateException("Không mở được file đích")
            synchronized(imgLock) { latest?.close(); latest = null }
            rec.start(pfd, v)
            recorder = rec
            recUri = uri
            val note = if (audio && rec.audioError != null) " (KHÔNG có âm thanh: ${rec.audioError})" else if (audio) " (có âm thanh hệ thống)" else ""
            setStatus("ĐANG QUAY → $name$note")
            notify("Đang quay $name")
            if (autoStopMin > 0) bg.postDelayed(autoStop, autoStopMin * 60_000L)
        } catch (e: Exception) {
            rec.abort()
            try { pfd?.close() } catch (_: Exception) {}
            v.setSurface(rd.surface)
            setStatus("Lỗi khi quay: ${e.message}")
        }
    }

    private fun stopRecording() {
        val r = recorder ?: return
        recorder = null
        bg.removeCallbacks(autoStop)
        reader?.let { vd?.setSurface(it.surface) }
        r.stop()
        scan(recUri)
        setStatus("Đã dừng và lưu video.")
        notify("Sẵn sàng")
    }

    private fun screenshot() {
        if (recorder != null) { setStatus("Đang quay nên không chụp được. Dừng quay rồi chụp."); return }
        val bmp = synchronized(imgLock) { latest?.let { toBitmap(it) } }
        if (bmp == null) { setStatus("Chưa có khung hình mới, thử lại sau vài giây."); return }
        try {
            val name = "IMG_" + stamp() + ".png"
            val uri = createTarget(name, "image/png", false)
            contentResolver.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            scan(uri)
            setStatus("Đã lưu ảnh → $name")
            main.post { Toast.makeText(this, "Đã chụp: $name", Toast.LENGTH_SHORT).show() }
        } catch (e: Exception) {
            setStatus("Lỗi lưu ảnh: ${e.message}")
        }
    }

    private fun toBitmap(img: Image): Bitmap {
        val plane = img.planes[0]
        val ps = plane.pixelStride
        val padding = plane.rowStride - ps * img.width
        val full = Bitmap.createBitmap(img.width + padding / ps, img.height, Bitmap.Config.ARGB_8888)
        full.copyPixelsFromBuffer(plane.buffer)
        return if (padding == 0) full else Bitmap.createBitmap(full, 0, 0, img.width, img.height)
    }

    private fun createTarget(name: String, mime: String, video: Boolean): Uri {
        val tree = getSharedPreferences("cfg", MODE_PRIVATE).getString("tree", null)
        if (tree != null) {
            try {
                val t = Uri.parse(tree)
                val dir = DocumentsContract.buildDocumentUriUsingTree(t, DocumentsContract.getTreeDocumentId(t))
                DocumentsContract.createDocument(contentResolver, dir, mime, name)?.let { return it }
            } catch (e: Exception) {
                setStatus("Không ghi được vào thư mục đã chọn, dùng thư mục mặc định.")
            }
        }
        if (Build.VERSION.SDK_INT < 29) {
            val base = Environment.getExternalStoragePublicDirectory(if (video) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES)
            val dir = File(base, "TVScreenRec")
            dir.mkdirs()
            val f = File(dir, name)
            f.createNewFile()
            return Uri.fromFile(f)
        }
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, if (video) "Movies/TVScreenRec" else "Pictures/TVScreenRec")
        }
        val coll = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        return contentResolver.insert(coll, cv) ?: throw IllegalStateException("Không tạo được file")
    }

    private fun scan(uri: Uri?) {
        val path = uri?.takeIf { it.scheme == "file" }?.path ?: return
        MediaScannerConnection.scanFile(this, arrayOf(path), null, null)
    }

    private fun releaseAll() {
        synchronized(imgLock) { latest?.close(); latest = null }
        try { vd?.release() } catch (_: Exception) {}
        vd = null
        try { reader?.close() } catch (_: Exception) {}
        reader = null
        val p = projection
        projection = null
        try { p?.stop() } catch (_: Exception) {}
    }

    private fun stamp() = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    private fun setStatus(s: String) {
        lastStatus = s
        main.post { statusListener?.invoke(s) }
    }

    private fun notify(text: String) {
        getSystemService(NotificationManager::class.java).notify(1, notif(text))
    }

    private fun notif(text: String): Notification {
        fun pi(action: String, code: Int) = PendingIntent.getService(
            this, code, Intent(this, CaptureService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE
        )
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "cap")
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle("TV ScreenRec")
            .setContentText(text)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, android.R.drawable.ic_media_pause), "Dừng quay", pi(A_STOP, 1)).build())
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, android.R.drawable.ic_menu_camera), "Chụp", pi(A_SHOT, 2)).build())
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        stopRecording()
        releaseAll()
        thread.quitSafely()
        super.onDestroy()
    }
}
