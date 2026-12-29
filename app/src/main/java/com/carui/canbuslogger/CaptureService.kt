package com.carui.canbuslogger

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.regex.Pattern
import kotlin.math.abs
import kotlin.math.roundToInt

class CaptureService : Service(), LocationListener {

    companion object {
        const val ACTION_START = "com.carui.canbuslogger.START"
        const val ACTION_STOP = "com.carui.canbuslogger.STOP"
        const val ACTION_MARKER = "com.carui.canbuslogger.MARKER"
        const val EXTRA_MARKER_TEXT = "marker_text"

        const val CHANNEL_ID = "canbus_live_channel"
        const val NOTIF_ID = 1001
        private const val MAX_FILE_BYTES = 15L * 1024L * 1024L // 15 MB safety cap

        @Volatile var isRunning = false
        @Volatile var rawLines = 0L
        @Volatile var changedCount = 0L
        @Volatile var lastSavedPath: String = ""
        @Volatile var lastSpeedKmh: Int = -1
        @Volatile var activeSessionFile: File? = null

        private val recentLines = ArrayDeque<String>()
        private const val MAX_RECENT = 200
        private var onUiUpdate: ((String, Long, Long, Boolean) -> Unit)? = null

        fun setUiListener(listener: ((String, Long, Long, Boolean) -> Unit)?) {
            onUiUpdate = listener
        }

        fun getRecentSnapshot(): String {
            return synchronized(recentLines) { recentLines.joinToString("\n") }
        }
    }

    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())
    private val fileFmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault())
    private val mcuPattern = Pattern.compile("mcuParse:\\[([0-9a-fA-F]+)\\]")
    private val lastFrameByCmd = ConcurrentHashMap<String, String>()

    private var writer: BufferedWriter? = null
    private var logcatProcess: Process? = null
    private var workerThread: Thread? = null
    private var locationManager: LocationManager? = null
    private var lastReportedGpsSpeed = -10

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startSession()
            ACTION_MARKER -> {
                val txt = intent.getStringExtra(EXTRA_MARKER_TEXT) ?: "手動標記"
                writeLine("========== [MARKER] $txt ==========")
            }
            ACTION_STOP -> stopSessionAndExport()
        }
        return START_STICKY
    }

    private fun startSession() {
        if (isRunning) return
        isRunning = true
        rawLines = 0L
        changedCount = 0L
        lastReportedGpsSpeed = -10
        lastFrameByCmd.clear()
        synchronized(recentLines) { recentLines.clear() }

        val dir = File(filesDir, "sessions").apply { if (!exists()) mkdirs() }
        val sessionFile = File(dir, "CX5_Drive_${fileFmt.format(Date())}.txt")
        activeSessionFile = sessionFile
        writer = BufferedWriter(FileWriter(sessionFile, true))

        startForeground(NOTIF_ID, buildNotification("正在背景紀錄 CANBUS 封包…"))

        writeLine("=== CX-5 行車背景 CANBUS 紀錄器 v3.0 ===")
        writeLine("裝置：${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        writeLine("說明：已開啟背景錄製與自動去重複，可直接切去導航/聽歌正常開車，停車後再按停止並存檔。")
        writeLine("========== [DRIVE START] ==========")

        startGpsTracking()

        workerThread = Thread {
            try {
                val cmd = arrayOf("logcat", "-v", "time", "-T", "1", "driverlog:D", "2255:D", "*:S")
                val proc = Runtime.getRuntime().exec(cmd)
                logcatProcess = proc
                val reader = BufferedReader(InputStreamReader(proc.inputStream))

                var line: String? = null
                while (isRunning && reader.readLine().also { line = it } != null) {
                    val cur = line ?: continue
                    rawLines++

                    val fileNow = activeSessionFile
                    if (fileNow != null && fileNow.length() > MAX_FILE_BYTES) {
                        writeLine("[LIMIT] 已達 15MB 保護上限，自動停止錄製")
                        stopSessionAndExport()
                        break
                    }

                    val m = mcuPattern.matcher(cur)
                    if (m.find()) {
                        val hex = m.group(1)?.lowercase(Locale.ROOT) ?: continue
                        if (hex.length >= 10 && hex.startsWith("aa55")) {
                            val lenHex = hex.substring(4, 6)
                            val typeHex = hex.substring(6, 8)
                            val cmdHex = hex.substring(8, 10)
                            val key = "$lenHex-$typeHex-$cmdHex"

                            val prev = lastFrameByCmd[key]
                            if (prev == null) {
                                lastFrameByCmd[key] = hex
                                changedCount++
                                writeLine("[NEW  $key] $hex")
                            } else if (prev != hex) {
                                val changedIndices = diffByteIndices(prev, hex)
                                // Filter known 12-01-50 byte 10 idle jitter + trailing checksum bytes
                                if (key == "12-01-50" && changedIndices.all { it == 10 || it == 20 || it == 21 }) {
                                    lastFrameByCmd[key] = hex
                                    continue
                                }
                                lastFrameByCmd[key] = hex
                                changedCount++
                                writeLine("[CHG  $key] $hex  (diff=$changedIndices)")
                            }
                        } else {
                            val key = "RAW-${hex.take(6)}"
                            if (lastFrameByCmd[key] != hex) {
                                lastFrameByCmd[key] = hex
                                changedCount++
                                writeLine("[RAW] $hex")
                            }
                        }
                    } else if (cur.contains("obtainMCU9211") && !cur.contains("value1  0,value1  = 0")) {
                        changedCount++
                        writeLine("[9211] $cur")
                    }

                    if (rawLines % 40L == 0L) {
                        notifyUi()
                        updateNotification("背景紀錄中｜變動 $changedCount 筆 (已掃描 $rawLines 行)")
                    }
                }
            } catch (e: Exception) {
                if (isRunning) {
                    writeLine("[ERROR] Logcat 異常：${e.message}")
                }
            }
        }
        workerThread?.start()
        notifyUi()
    }

    @SuppressLint("MissingPermission")
    private fun startGpsTracking() {
        val hasFine = ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasFine) {
            writeLine("[GPS] 未授予位置權限，僅記錄 CANBUS 封包")
            return
        }
        try {
            val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
            locationManager = lm
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1500L, 5f, this)
                writeLine("[GPS] 已啟用 GPS 車速輔助對照（每變化 ≥5 km/h 紀錄一次）")
            }
        } catch (e: Exception) {
            writeLine("[GPS] 啟動失敗：${e.message}")
        }
    }

    override fun onLocationChanged(location: Location) {
        val kmh = (location.speed * 3.6f).roundToInt()
        lastSpeedKmh = kmh
        if (abs(kmh - lastReportedGpsSpeed) >= 5 || (kmh == 0 && lastReportedGpsSpeed > 0)) {
            lastReportedGpsSpeed = kmh
            writeLine("[GPS] speed=${kmh}km/h")
        }
    }

    private fun stopSessionAndExport() {
        if (!isRunning) {
            stopSelf()
            return
        }
        isRunning = false
        writeLine("========== [DRIVE STOP] 共掃描 $rawLines 行 | 紀錄 $changedCount 筆變動封包 ==========")

        try { locationManager?.removeUpdates(this) } catch (_: Exception) {}
        try { logcatProcess?.destroy() } catch (_: Exception) {}
        logcatProcess = null
        workerThread = null
        try { writer?.flush(); writer?.close() } catch (_: Exception) {}
        writer = null

        val src = activeSessionFile
        if (src != null && src.exists()) {
            exportFileToDownloads(src)
        }

        notifyUi()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun exportFileToDownloads(src: File) {
        val fileName = src.name
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    contentResolver.openOutputStream(uri)?.use { out ->
                        src.inputStream().use { inp -> inp.copyTo(out) }
                    }
                    lastSavedPath = "Download/$fileName"
                }
            } else {
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                if (!dir.exists()) dir.mkdirs()
                val dst = File(dir, fileName)
                src.copyTo(dst, overwrite = true)
                lastSavedPath = "Download/$fileName"
            }
        } catch (e: Exception) {
            lastSavedPath = "匯出失敗：${e.message}"
        }
    }

    private fun writeLine(msg: String) {
        val line = "[${timeFmt.format(Date())}] $msg"
        try {
            writer?.write(line)
            writer?.newLine()
            writer?.flush()
        } catch (_: Exception) {}
        synchronized(recentLines) {
            recentLines.addLast(line)
            while (recentLines.size > MAX_RECENT) recentLines.removeFirst()
        }
        notifyUi()
    }

    private fun notifyUi() {
        onUiUpdate?.invoke(getRecentSnapshot(), rawLines, changedCount, isRunning)
    }

    private fun diffByteIndices(prev: String, cur: String): List<Int> {
        val out = mutableListOf<Int>()
        val n = minOf(prev.length, cur.length) / 2
        for (i in 0 until n) {
            if (prev.substring(i * 2, i * 2 + 2) != cur.substring(i * 2, i * 2 + 2)) out.add(i)
        }
        return out
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "CX-5 行車背景 CANBUS 紀錄",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("CX-5 CANBUS 背景紀錄器")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_save)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm?.notify(NOTIF_ID, buildNotification(text))
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        if (isRunning) stopSessionAndExport()
    }
}
