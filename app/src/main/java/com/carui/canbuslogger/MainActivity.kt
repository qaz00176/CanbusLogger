package com.carui.canbuslogger

import android.Manifest
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import android.view.View
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatusSummary: TextView
    private lateinit var tvLogOutput: TextView
    private lateinit var scrollLog: ScrollView
    private lateinit var btnToggleCapture: Button

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        // Proceed regardless; GPS and notifications are optional helpers
        Toast.makeText(this, "權限設定完成，可開始背景紀錄", Toast.LENGTH_SHORT).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatusSummary = findViewById(R.id.tvStatusSummary)
        tvLogOutput = findViewById(R.id.tvLogOutput)
        scrollLog = findViewById(R.id.scrollLog)
        btnToggleCapture = findViewById(R.id.btnToggleCapture)

        requestHelpfulPermissions()

        findViewById<Button>(R.id.btnScanServices).setOnClickListener {
            testBindMazdaAidl()
        }
        btnToggleCapture.setOnClickListener {
            if (CaptureService.isRunning) {
                val i = Intent(this, CaptureService::class.java).apply { action = CaptureService.ACTION_STOP }
                startService(i)
                Toast.makeText(this, "已停止並自動匯出至 Download！", Toast.LENGTH_LONG).show()
            } else {
                val i = Intent(this, CaptureService::class.java).apply { action = CaptureService.ACTION_START }
                ContextCompat.startForegroundService(this, i)
                Toast.makeText(this, "背景紀錄已啟動，現在可以直接切去導航開車！", Toast.LENGTH_LONG).show()
            }
        }
        findViewById<Button>(R.id.btnSaveDownload).setOnClickListener {
            exportLatestSessionManually()
        }
        findViewById<Button>(R.id.btnShareLog).setOnClickListener {
            shareLatestSession()
        }
        findViewById<Button>(R.id.btnClearLog).setOnClickListener {
            val dir = File(filesDir, "sessions")
            dir.listFiles()?.forEach { if (it != CaptureService.activeSessionFile || !CaptureService.isRunning) it.delete() }
            tvLogOutput.text = "已清除歷史暫存紀錄。"
            Toast.makeText(this, "已清除舊紀錄", Toast.LENGTH_SHORT).show()
        }

        val markers = listOf(
            R.id.mkDoorFl to "左前門（駕駛門）",
            R.id.mkDoorFr to "右前門（副駕門）",
            R.id.mkDoorRear to "後門/尾門",
            R.id.mkLight to "開/關 大燈",
            R.id.mkTurnL to "打左方向燈",
            R.id.mkTurnR to "打右方向燈",
            R.id.mkBrake to "踩/放 煞車",
            R.id.mkAc to "調整冷氣",
            R.id.mkGear to "切換 P/R/N/D"
        )
        markers.forEach { (id, label) ->
            findViewById<Button>(id).setOnClickListener {
                if (!CaptureService.isRunning) {
                    Toast.makeText(this, "請先按「2. 開始背景紀錄」", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val i = Intent(this, CaptureService::class.java).apply {
                    action = CaptureService.ACTION_MARKER
                    putExtra(CaptureService.EXTRA_MARKER_TEXT, label)
                }
                startService(i)
                Toast.makeText(this, "已標記：$label", Toast.LENGTH_SHORT).show()
            }
        }

        CaptureService.setUiListener { snapshot, raw, chg, running ->
            runOnUiThread {
                updateUiState(snapshot, raw, chg, running)
            }
        }

        // Initial render
        updateUiState(
            CaptureService.getRecentSnapshot().ifBlank {
                "=== CX-5 行車背景 CANBUS 紀錄器 v3.0 ===\n" +
                    "用法超簡單：\n" +
                    "1. 上車按「2. 開始背景紀錄」\n" +
                    "2. 直接切去導航王／YT Music 正常開車（背景會持續錄製並即時寫檔）\n" +
                    "3. 停車後打開本 App 按「2. 停止並存檔」，檔案會自動存進 Download 資料夾！\n" +
                    "（選用：停車時也可以按上方黃色按鈕做車門／大燈標記）"
            },
            CaptureService.rawLines,
            CaptureService.changedCount,
            CaptureService.isRunning
        )
    }

    private fun requestHelpfulPermissions() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
            needed.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (needed.isNotEmpty()) {
            permLauncher.launch(needed.toTypedArray())
        }
    }

    private fun updateUiState(snapshot: String, raw: Long, chg: Long, running: Boolean) {
        if (running) {
            btnToggleCapture.text = "2. 停止並存檔"
            btnToggleCapture.backgroundTintList = ContextCompat.getColorStateList(this, R.color.accent_amber)
            val spd = if (CaptureService.lastSpeedKmh >= 0) " | GPS:${CaptureService.lastSpeedKmh}km/h" else ""
            tvStatusSummary.text = "背景紀錄中｜變動：$chg 筆（掃描 $raw 行）$spd"
        } else {
            btnToggleCapture.text = "2. 開始背景紀錄"
            btnToggleCapture.backgroundTintList = ContextCompat.getColorStateList(this, R.color.accent_blue)
            val saved = if (CaptureService.lastSavedPath.isNotBlank()) " | 已存：${CaptureService.lastSavedPath}" else ""
            tvStatusSummary.text = "待命中｜上次變動：$chg 筆$saved"
        }
        tvLogOutput.text = snapshot
        scrollLog.post { scrollLog.fullScroll(View.FOCUS_DOWN) }
    }

    private fun findLatestSessionFile(): File? {
        val dir = File(filesDir, "sessions")
        return dir.listFiles()?.maxByOrNull { it.lastModified() }
    }

    private fun exportLatestSessionManually() {
        val src = findLatestSessionFile()
        if (src == null || !src.exists()) {
            Toast.makeText(this, "目前還沒有任何紀錄檔", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, src.name)
                    put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("無法建立 Download 檔案")
                contentResolver.openOutputStream(uri)?.use { out ->
                    src.inputStream().use { inp -> inp.copyTo(out) }
                }
            } else {
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                if (!dir.exists()) dir.mkdirs()
                src.copyTo(File(dir, src.name), overwrite = true)
            }
            CaptureService.lastSavedPath = "Download/${src.name}"
            Toast.makeText(this, "已匯出：Download/${src.name}", Toast.LENGTH_LONG).show()
            updateUiState(CaptureService.getRecentSnapshot(), CaptureService.rawLines, CaptureService.changedCount, CaptureService.isRunning)
        } catch (e: Exception) {
            Toast.makeText(this, "匯出失敗：${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun shareLatestSession() {
        val src = findLatestSessionFile()
        if (src == null || !src.exists()) {
            Toast.makeText(this, "目前沒有紀錄可分享", Toast.LENGTH_SHORT).show()
            return
        }
        val text = src.readText(Charsets.UTF_8).takeLast(60000)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, src.name)
            putExtra(Intent.EXTRA_TEXT, text)
        }
        startActivity(Intent.createChooser(intent, "分享 CANBUS 行車紀錄"))
    }

    private fun testBindMazdaAidl() {
        val intent = Intent().apply {
            component = ComponentName(
                "com.touchus.mazdalauncher",
                "com.touchus.mazdalauncher.service.binder.AIDLService"
            )
        }
        try {
            val conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                    val desc = try { service?.interfaceDescriptor ?: "(null)" } catch (e: Exception) { "err" }
                    Toast.makeText(this@MainActivity, "AIDL 連線成功：$desc", Toast.LENGTH_LONG).show()
                    tvLogOutput.append("\n[AIDL OK] $desc")
                    try { unbindService(this) } catch (_: Exception) {}
                }
                override fun onServiceDisconnected(name: ComponentName?) {}
            }
            val ok = bindService(intent, conn, Context.BIND_AUTO_CREATE)
            if (!ok) Toast.makeText(this, "AIDL 綁定回傳 false", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "AIDL 失敗：${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        CaptureService.setUiListener(null)
    }
}
