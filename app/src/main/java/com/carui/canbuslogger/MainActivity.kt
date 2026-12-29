package com.carui.canbuslogger

import android.Manifest
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatusSummary: TextView
    private lateinit var tvLogOutput: TextView
    private lateinit var scrollLog: ScrollView
    private lateinit var btnToggleCapture: Button

    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())
    private val fileFmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault())

    private val logBuffer = StringBuilder()
    private val displayLines = ArrayDeque<String>()
    private val maxDisplayLines = 220

    private var isCapturing = false
    private var eventCount = 0
    private var boundServiceDesc: String = "尚未嘗試綁定"

    private val keywords = listOf(
        "canbus", "smartpie", "mcu", "hvac", "mazda", "vsh",
        "carinfo", "vehicle", "syu", "fyt", "xyauto", "ts10",
        "ts18", "hct", "kld", "carset", "aircond", "door"
    )

    private val candidateActions = listOf(
        "com.vsh.canbus.ACTION_VEHICLE_STATUS",
        "com.smartpie.canbus.ACTION_CANBUS",
        "com.smartpie.canbus.ACTION_DOOR",
        "com.smartpie.canbus.ACTION_HVAC",
        "com.smartpie.canbus.ACTION_MCU",
        "com.smartpie.ACTION_CANBUS_DATA",
        "com.smartpie.ACTION_VEHICLE_STATE",
        "com.syu.ms.canbus",
        "com.syu.canbus.UPDATE",
        "com.tw.service.canbus",
        "com.hct.canbus.ACTION_CAN_INFO",
        "com.android.music.metachanged",
        "com.android.music.playstatechanged",
        "com.spotify.music.metadatachanged",
        "com.google.android.music.metachanged",
        "android.intent.action.AIRPLANE_MODE",
        "com.autochips.canbus.update"
    )

    private val canReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null) return
            eventCount++
            val action = intent.action ?: "(null)"
            val extrasDesc = dumpExtras(intent.extras)
            appendLog("[BROADCAST #$eventCount] action=$action $extrasDesc")
            updateSummary()
        }
    }

    private var activeConnection: ServiceConnection? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatusSummary = findViewById(R.id.tvStatusSummary)
        tvLogOutput = findViewById(R.id.tvLogOutput)
        scrollLog = findViewById(R.id.scrollLog)
        btnToggleCapture = findViewById(R.id.btnToggleCapture)

        findViewById<Button>(R.id.btnScanServices).setOnClickListener {
            scanSystemCanbusInfo()
        }
        btnToggleCapture.setOnClickListener {
            if (isCapturing) stopCapture() else startCapture()
        }
        findViewById<Button>(R.id.btnSaveDownload).setOnClickListener {
            saveLogToDownloads()
        }
        findViewById<Button>(R.id.btnShareLog).setOnClickListener {
            shareLogText()
        }
        findViewById<Button>(R.id.btnClearLog).setOnClickListener {
            clearLogs()
        }

        val markers = listOf(
            R.id.mkDoorFl to "操作：開/關 左前門（駕駛門）",
            R.id.mkDoorFr to "操作：開/關 右前門（副駕門）",
            R.id.mkDoorRear to "操作：開/關 後門或尾門",
            R.id.mkLight to "操作：開/關 大燈",
            R.id.mkTurnL to "操作：打左方向燈",
            R.id.mkTurnR to "操作：打右方向燈",
            R.id.mkBrake to "操作：踩/放 煞車",
            R.id.mkAc to "操作：調整冷氣溫度/風量",
            R.id.mkGear to "操作：切換 P / R / N / D 檔"
        )
        markers.forEach { (id, label) ->
            findViewById<Button>(id).setOnClickListener {
                appendLog("========== [MARKER] $label ==========")
                Toast.makeText(this, "已標記：$label", Toast.LENGTH_SHORT).show()
            }
        }

        appendLog("=== CX-5 CANBUS 本機擷取器已啟動 ===")
        appendLog("裝置：${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        appendLog("提示：請先點「1. 掃描車機服務」，再點「2. 開始監聽」，操作車門/大燈/冷氣時按上方標記按鈕，最後按「3. 存到 Download」。")
        checkReadLogsPermission()
        updateSummary()
    }

    private fun checkReadLogsPermission() {
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_LOGS) ==
            PackageManager.PERMISSION_GRANTED
        appendLog("READ_LOGS 權限狀態：${if (granted) "已取得（可讀系統 Logcat）" else "未取得（仍可掃描服務與監聽廣播；如需完整 Logcat 可用 ADB 一次性授權）"}")
    }

    private fun scanSystemCanbusInfo() {
        appendLog("========== [SCAN START] 掃描車機相關套件與服務 ==========")
        val pm = packageManager
        val flags = PackageManager.GET_SERVICES or PackageManager.GET_RECEIVERS or PackageManager.GET_PROVIDERS

        val matchedPackages = try {
            pm.getInstalledPackages(flags).filter { pkg ->
                val name = pkg.packageName.lowercase(Locale.ROOT)
                keywords.any { kw -> name.contains(kw) }
            }
        } catch (e: Exception) {
            appendLog("[WARN] 掃描套件失敗：${e.message}")
            emptyList()
        }

        appendLog("找到 ${matchedPackages.size} 個疑似車控/CANBUS 套件：")
        val discoveredServices = mutableListOf<Pair<String, String>>()

        matchedPackages.forEach { pkg ->
            val ver = pkg.versionName ?: "?"
            appendLog("  • PKG: ${pkg.packageName} (v$ver)")
            pkg.services?.forEach { srv ->
                val exp = if (srv.exported) "exported=true" else "exported=false"
                val perm = if (srv.permission.isNullOrEmpty()) "" else " perm=${srv.permission}"
                appendLog("      [Service] ${srv.name} ($exp$perm)")
                discoveredServices.add(pkg.packageName to srv.name)
            }
            pkg.receivers?.forEach { rcv ->
                val exp = if (rcv.exported) "exported=true" else "exported=false"
                appendLog("      [Receiver] ${rcv.name} ($exp)")
            }
            pkg.providers?.forEach { prv ->
                appendLog("      [Provider] ${prv.authority} (${prv.name})")
            }
        }

        // Try binding to Smartpie CanBusService specifically
        val targets = mutableListOf(
            "com.smartpie.canbus" to "com.smartpie.canbus.service.CanBusService"
        )
        discoveredServices.filter {
            it.second.contains("can", ignoreCase = true) ||
                it.second.contains("mcu", ignoreCase = true) ||
                it.second.contains("hvac", ignoreCase = true)
        }.take(6).forEach {
            if (it !in targets) targets.add(it)
        }

        appendLog("--- 嘗試測試綁定 CANBUS Service ---")
        targets.forEach { (pkgName, clsName) ->
            tryBindTest(pkgName, clsName)
        }

        // Snapshot logcat if permitted
        snapshotLogcat()
        appendLog("========== [SCAN END] ==========")
    }

    private fun tryBindTest(pkgName: String, clsName: String) {
        try {
            val intent = Intent().apply {
                component = ComponentName(pkgName, clsName)
            }
            val conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                    val desc = try {
                        service?.interfaceDescriptor ?: "(null)"
                    } catch (e: Exception) {
                        "err:${e.message}"
                    }
                    boundServiceDesc = "已連上 $clsName"
                    appendLog("  [BIND OK] ${name?.flattenToShortString()} descriptor=$desc")
                    updateSummary()
                    try {
                        unbindService(this)
                    } catch (_: Exception) {
                    }
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    appendLog("  [BIND LOST] ${name?.flattenToShortString()}")
                }
            }
            val ok = bindService(intent, conn, Context.BIND_AUTO_CREATE)
            appendLog("  [BIND TRY] $pkgName / $clsName -> returned=$ok")
            if (ok) {
                activeConnection = conn
            }
        } catch (e: Exception) {
            appendLog("  [BIND FAIL] $pkgName / $clsName -> ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun snapshotLogcat() {
        try {
            val proc = Runtime.getRuntime().exec(arrayOf("logcat", "-v", "time", "-d", "-t", "500"))
            val reader = BufferedReader(InputStreamReader(proc.inputStream))
            var count = 0
            val hits = mutableListOf<String>()
            reader.useLines { lines ->
                lines.forEach { line ->
                    val low = line.lowercase(Locale.ROOT)
                    if (keywords.any { kw -> low.contains(kw) }) {
                        hits.add(line)
                        count++
                    }
                }
            }
            appendLog("--- Logcat 關鍵字快照：命中 $count 行 ---")
            hits.takeLast(80).forEach { appendLog("  [LC] $it") }
        } catch (e: Exception) {
            appendLog("[WARN] Logcat 讀取失敗：${e.message}")
        }
    }

    private fun startCapture() {
        val filter = IntentFilter().apply {
            candidateActions.forEach { addAction(it) }
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(canReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(canReceiver, filter)
            }
            isCapturing = true
            btnToggleCapture.text = "2. 停止監聽"
            btnToggleCapture.backgroundTintList = ContextCompat.getColorStateList(this, R.color.accent_amber)
            appendLog("========== [CAPTURE START] 已開始監聽 ${candidateActions.size} 組常見車機廣播 ==========")
            updateSummary()
        } catch (e: Exception) {
            appendLog("[ERROR] 啟動監聽失敗：${e.message}")
        }
    }

    private fun stopCapture() {
        if (!isCapturing) return
        try {
            unregisterReceiver(canReceiver)
        } catch (_: Exception) {
        }
        isCapturing = false
        btnToggleCapture.text = "2. 開始監聽"
        btnToggleCapture.backgroundTintList = ContextCompat.getColorStateList(this, R.color.accent_blue)
        snapshotLogcat()
        appendLog("========== [CAPTURE STOP] 共收到 $eventCount 筆廣播 ==========")
        updateSummary()
    }

    private fun dumpExtras(bundle: Bundle?): String {
        if (bundle == null || bundle.isEmpty) return "extras={}"
        val parts = bundle.keySet().map { key ->
            val v = try {
                @Suppress("DEPRECATION")
                bundle.get(key)
            } catch (e: Exception) {
                "<err>"
            }
            val valStr = when (v) {
                is ByteArray -> "ByteArray[${v.joinToString(",") { b -> String.format("%02X", b) }}]"
                is IntArray -> "IntArray[${v.joinToString(",")}]"
                is Array<*> -> "Array[${v.joinToString(",")}]"
                else -> "${v?.javaClass?.simpleName ?: "null"}:$v"
            }
            "$key=$valStr"
        }
        return "extras={${parts.joinToString(", ")}}"
    }

    private fun saveLogToDownloads() {
        val fileName = "CX5_Canbus_${fileFmt.format(Date())}.txt"
        val content = logBuffer.toString()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("無法建立 Download 檔案")
                contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(content.toByteArray(Charsets.UTF_8))
                }
                appendLog("[SAVED] 已儲存至 Download/$fileName (${content.length} bytes)")
                Toast.makeText(this, "已儲存：Download/$fileName", Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                appendLog("[ERROR] 儲存失敗：${e.message}")
                Toast.makeText(this, "儲存失敗：${e.message}", Toast.LENGTH_LONG).show()
            }
        } else {
            val perm = ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            if (perm != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 101)
                Toast.makeText(this, "請允許儲存權限後再按一次「存到 Download」", Toast.LENGTH_LONG).show()
                return
            }
            try {
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                if (!dir.exists()) dir.mkdirs()
                val file = File(dir, fileName)
                file.writeText(content, Charsets.UTF_8)
                appendLog("[SAVED] 已儲存至 ${file.absolutePath}")
                Toast.makeText(this, "已儲存：Download/$fileName", Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                appendLog("[ERROR] 儲存失敗：${e.message}")
                Toast.makeText(this, "儲存失敗：${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun shareLogText() {
        val text = logBuffer.toString().takeLast(60000)
        if (text.isBlank()) {
            Toast.makeText(this, "目前沒有紀錄可分享", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "CX-5 CANBUS Log")
            putExtra(Intent.EXTRA_TEXT, text)
        }
        startActivity(Intent.createChooser(intent, "分享 CANBUS 紀錄"))
    }

    private fun clearLogs() {
        logBuffer.setLength(0)
        displayLines.clear()
        eventCount = 0
        tvLogOutput.text = ""
        appendLog("=== 已清空紀錄 ===")
        updateSummary()
    }

    private fun appendLog(msg: String) {
        val line = "[${timeFmt.format(Date())}] $msg"
        logBuffer.append(line).append('\n')
        displayLines.addLast(line)
        while (displayLines.size > maxDisplayLines) {
            displayLines.removeFirst()
        }
        runOnUiThread {
            tvLogOutput.text = displayLines.joinToString("\n")
            scrollLog.post { scrollLog.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun updateSummary() {
        val status = if (isCapturing) "監聽中" else "待命"
        runOnUiThread {
            tvStatusSummary.text = "狀態：$status | 廣播：$eventCount 筆 | $boundServiceDesc"
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isCapturing) {
            try {
                unregisterReceiver(canReceiver)
            } catch (_: Exception) {
            }
        }
        activeConnection?.let {
            try {
                unbindService(it)
            } catch (_: Exception) {
            }
        }
    }
}
