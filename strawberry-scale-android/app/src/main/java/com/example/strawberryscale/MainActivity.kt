package com.example.strawberryscale

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.speech.tts.TextToSpeech
import android.text.InputType
import android.view.Gravity
import android.view.WindowManager
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID
import kotlin.math.round

data class GradeRule(
    val name: String,
    val minG: Double,
    val maxG: Double
)

data class GradeStat(
    var count: Int = 0,
    var totalWeightG: Double = 0.0
)

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    companion object {
        private val SERVICE_UUID: UUID = UUID.fromString("0000ffb0-0000-1000-8000-00805f9b34fb")
        private val NOTIFY_UUID: UUID = UUID.fromString("0000ffb2-0000-1000-8000-00805f9b34fb")
        private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val TARGET_MAC = "D0:5C:00:0A:4E:9E"
        private const val PREFS_NAME = "strawberry_grade_prefs"
        private const val KEY_RULES = "grade_rules_json"
        private const val KEY_WINDOW_SIZE = "stable_window_size"
        private const val KEY_MAX_SPREAD = "stable_max_spread"
        private const val KEY_STATS = "grade_stats_json"
        private const val DEFAULT_WINDOW_SIZE = 3
        private const val DEFAULT_MAX_SPREAD = 0.5
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var bluetoothGatt: BluetoothGatt? = null
    private var isScanning = false
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private val gradeRules = mutableListOf<GradeRule>()
    private val gradeStats = linkedMapOf<String, GradeStat>()
    private val stableWindow = ArrayDeque<Double>()
    private var windowSize = DEFAULT_WINDOW_SIZE
    private var maxSpread = DEFAULT_MAX_SPREAD
    private var latestStableWeight: Double? = null
    private var prevStableWeight: Double? = null
    private var isTracking = false

    private lateinit var statusText: TextView
    private lateinit var liveWeightText: TextView
    private lateinit var lastPickedText: TextView
    private lateinit var totalSummaryText: TextView
    private lateinit var statsContainer: LinearLayout
    private lateinit var rulesContainer: LinearLayout

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { granted ->
        if (granted.values.all { it }) {
            startBleScan()
        } else {
            statusText.text = "블루투스 권한이 필요합니다."
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        tts = TextToSpeech(this, this)
        loadSettings()
        loadRules()
        loadStats()
        buildUi()
        renderStats()
        renderRules()
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val result = tts?.setLanguage(Locale.KOREAN)
            ttsReady = result != TextToSpeech.LANG_MISSING_DATA &&
                result != TextToSpeech.LANG_NOT_SUPPORTED
            tts?.setSpeechRate(1.15f)
        }
    }

    private fun speak(text: String) {
        if (!ttsReady) return
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "grade_${System.nanoTime()}")
    }

    private fun roundHalfG(value: Double): Double = round(value * 2.0) / 2.0

    private fun buildUi() {
        val scroll = ScrollView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 36, 36, 48)
        }
        scroll.addView(root)

        statusText = TextView(this).apply {
            text = "상태: 연결 대기"
            textSize = 15f
        }
        liveWeightText = TextView(this).apply {
            text = "현재 무게: 0.0 g"
            textSize = 26f
            setPadding(0, 12, 0, 8)
        }
        lastPickedText = TextView(this).apply {
            text = "최근 선별: -"
            textSize = 22f
            setPadding(0, 4, 0, 20)
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val connectBtn = Button(this).apply {
            text = "저울 연결"
            setOnClickListener { ensurePermissionsAndScan() }
        }
        val startTrackBtn = Button(this).apply {
            text = "현재 무게 기준 시작"
            setOnClickListener {
                val cur = latestStableWeight
                if (cur != null) {
                    prevStableWeight = cur
                    isTracking = true
                    speak("선별 시작")
                    lastPickedText.text = String.format(
                        Locale.KOREA,
                        "기준 무게: %.1f g",
                        roundHalfG(cur)
                    )
                } else {
                    Toast.makeText(this@MainActivity, "먼저 저울을 연결해 주세요.", Toast.LENGTH_SHORT).show()
                }
            }
        }
        btnRow.addView(connectBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        btnRow.addView(startTrackBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val statsHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 28, 0, 8)
        }
        val statsTitle = TextView(this).apply {
            text = "등급별 누적 현황"
            textSize = 16f
        }
        val resetStatsBtn = Button(this).apply {
            text = "누적 초기화"
            setOnClickListener {
                gradeStats.clear()
                saveStats()
                renderStats()
                Toast.makeText(this@MainActivity, "누적 개수와 총 무게를 초기화했습니다.", Toast.LENGTH_SHORT).show()
            }
        }
        statsHeaderRow.addView(statsTitle, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        statsHeaderRow.addView(resetStatsBtn)

        totalSummaryText = TextView(this).apply {
            text = "전체 합계: 0개 / 0.0 g"
            textSize = 16f
            setPadding(0, 2, 0, 6)
        }
        statsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val stabilityTitle = TextView(this).apply {
            text = "안정화 판정 설정 (저장 개수 / 허용 오차 g)"
            textSize = 16f
            setPadding(0, 28, 0, 8)
        }
        val stabilityRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val sizeInput = EditText(this).apply {
            hint = "개수 (2~20)"
            setText(windowSize.toString())
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        val spreadInput = EditText(this).apply {
            hint = "허용 g (예: 0.5)"
            setText(maxSpread.toString())
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        }
        val saveStabilityBtn = Button(this).apply {
            text = "적용"
            setOnClickListener {
                val newSize = sizeInput.text.toString().toIntOrNull()
                val newSpread = spreadInput.text.toString().toDoubleOrNull()
                if (newSize == null || newSize !in 2..20 || newSpread == null || newSpread <= 0.0) {
                    Toast.makeText(
                        this@MainActivity,
                        "개수는 2~20, 허용 오차는 0보다 큰 숫자로 입력하세요.",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@setOnClickListener
                }
                windowSize = newSize
                maxSpread = newSpread
                while (stableWindow.size > windowSize) {
                    stableWindow.removeFirst()
                }
                saveSettings()
                Toast.makeText(
                    this@MainActivity,
                    "적용됨: ${windowSize}개 / ${maxSpread}g",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        stabilityRow.addView(sizeInput, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        stabilityRow.addView(spreadInput, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        stabilityRow.addView(saveStabilityBtn)

        val sectionTitle = TextView(this).apply {
            text = "등급별 무게 구간 설정 (이상 ~ 미만, g)"
            textSize = 16f
            setPadding(0, 28, 0, 10)
        }

        rulesContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val addNameInput = EditText(this).apply { hint = "등급명 (예: 특)" }
        val addMinInput = EditText(this).apply {
            hint = "최소 g (예: 25)"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        }
        val addMaxInput = EditText(this).apply {
            hint = "최대 g (예: 100)"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        }
        val addBtn = Button(this).apply {
            text = "구간 추가 / 저장"
            setOnClickListener {
                val name = addNameInput.text.toString().trim()
                val minG = addMinInput.text.toString().toDoubleOrNull()
                val maxG = addMaxInput.text.toString().toDoubleOrNull()
                if (name.isEmpty() || minG == null || maxG == null || minG >= maxG) {
                    Toast.makeText(this@MainActivity, "등급명과 최소 < 최대 무게를 확인하세요.", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                gradeRules.add(GradeRule(name, minG, maxG))
                gradeRules.sortByDescending { it.minG }
                saveRules()
                renderRules()
                renderStats()
                addNameInput.text.clear()
                addMinInput.text.clear()
                addMaxInput.text.clear()
            }
        }

        root.addView(statusText)
        root.addView(liveWeightText)
        root.addView(lastPickedText)
        root.addView(btnRow)
        root.addView(statsHeaderRow)
        root.addView(totalSummaryText)
        root.addView(statsContainer)
        root.addView(stabilityTitle)
        root.addView(stabilityRow)
        root.addView(sectionTitle)
        root.addView(rulesContainer)
        root.addView(addNameInput)
        root.addView(addMinInput)
        root.addView(addMaxInput)
        root.addView(addBtn)

        setContentView(scroll)
    }

    private fun renderStats() {
        statsContainer.removeAllViews()
        val orderedNames = linkedSetOf<String>()
        gradeRules.forEach { orderedNames.add(it.name) }
        gradeStats.keys.forEach { orderedNames.add(it) }

        var allCount = 0
        var allWeight = 0.0

        orderedNames.forEach { name ->
            val stat = gradeStats[name] ?: GradeStat()
            allCount += stat.count
            allWeight += stat.totalWeightG
            val row = TextView(this).apply {
                text = String.format(
                    Locale.KOREA,
                    "• %s : %d개 / %.1f g",
                    name,
                    stat.count,
                    roundHalfG(stat.totalWeightG)
                )
                textSize = 15f
                setPadding(8, 2, 0, 2)
            }
            statsContainer.addView(row)
        }

        totalSummaryText.text = String.format(
            Locale.KOREA,
            "전체 합계: %d개 / %.1f g",
            allCount,
            roundHalfG(allWeight)
        )
    }

    private fun renderRules() {
        rulesContainer.removeAllViews()
        gradeRules.forEachIndexed { index, rule ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 4, 0, 4)
            }
            val label = TextView(this).apply {
                text = String.format(Locale.KOREA, "%s : %.1f g ~ %.1f g", rule.name, rule.minG, rule.maxG)
                textSize = 15f
            }
            val testBtn = Button(this).apply {
                text = "음성"
                setOnClickListener { speak(rule.name) }
            }
            val delBtn = Button(this).apply {
                text = "삭제"
                setOnClickListener {
                    gradeRules.removeAt(index)
                    saveRules()
                    renderRules()
                    renderStats()
                }
            }
            row.addView(label, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(testBtn)
            row.addView(delBtn)
            rulesContainer.addView(row)
        }
    }

    private fun loadSettings() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        windowSize = prefs.getInt(KEY_WINDOW_SIZE, DEFAULT_WINDOW_SIZE).coerceIn(2, 20)
        val savedSpread = prefs.getFloat(KEY_MAX_SPREAD, DEFAULT_MAX_SPREAD.toFloat()).toDouble()
        maxSpread = if (savedSpread > 0.0) savedSpread else DEFAULT_MAX_SPREAD
    }

    private fun saveSettings() {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_WINDOW_SIZE, windowSize)
            .putFloat(KEY_MAX_SPREAD, maxSpread.toFloat())
            .apply()
    }

    private fun loadStats() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_STATS, null)
        gradeStats.clear()
        if (raw.isNullOrBlank()) return
        val obj = JSONObject(raw)
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val entry = obj.getJSONObject(key)
            gradeStats[key] = GradeStat(
                count = entry.optInt("count", 0),
                totalWeightG = entry.optDouble("totalWeightG", 0.0)
            )
        }
    }

    private fun saveStats() {
        val obj = JSONObject()
        gradeStats.forEach { (name, stat) ->
            obj.put(
                name,
                JSONObject().apply {
                    put("count", stat.count)
                    put("totalWeightG", stat.totalWeightG)
                }
            )
        }
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_STATS, obj.toString())
            .apply()
    }

    private fun loadRules() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_RULES, null)
        gradeRules.clear()
        if (raw.isNullOrBlank()) {
            gradeRules.addAll(
                listOf(
                    GradeRule("특", 25.0, 200.0),
                    GradeRule("상", 18.0, 25.0),
                    GradeRule("중", 12.0, 18.0),
                    GradeRule("소", 5.0, 12.0)
                )
            )
            saveRules()
            return
        }
        val arr = JSONArray(raw)
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            gradeRules.add(
                GradeRule(
                    name = obj.getString("name"),
                    minG = obj.getDouble("minG"),
                    maxG = obj.getDouble("maxG")
                )
            )
        }
        gradeRules.sortByDescending { it.minG }
    }

    private fun saveRules() {
        val arr = JSONArray()
        gradeRules.forEach { rule ->
            arr.put(
                JSONObject().apply {
                    put("name", rule.name)
                    put("minG", rule.minG)
                    put("maxG", rule.maxG)
                }
            )
        }
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_RULES, arr.toString())
            .apply()
    }

    private fun classifyWeight(weightG: Double): String {
        return gradeRules.firstOrNull { weightG >= it.minG && weightG < it.maxG }?.name ?: "미분류"
    }

    private fun ensurePermissionsAndScan() {
        val required = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        val missing = required.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            startBleScan()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    @SuppressLint("MissingPermission")
    private fun startBleScan() {
        val manager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val scanner = manager.adapter?.bluetoothLeScanner ?: run {
            statusText.text = "상태: 블루투스를 켜주세요."
            return
        }
        if (isScanning) return
        isScanning = true
        statusText.text = "상태: MY_SCALE 검색 중..."

        val filters = listOf(
            ScanFilter.Builder().setDeviceAddress(TARGET_MAC).build(),
            ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE_UUID)).build()
        )
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        scanner.startScan(filters, settings, scanCallback)
    }

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (!isScanning) return
            isScanning = false
            val manager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            manager.adapter?.bluetoothLeScanner?.stopScan(this)
            mainHandler.post { statusText.text = "상태: 연결 중 (${result.device.address})" }
            bluetoothGatt?.close()
            bluetoothGatt = result.device.connectGatt(
                this@MainActivity,
                false,
                gattCallback,
                BluetoothDevice.TRANSPORT_LE
            )
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                mainHandler.post { statusText.text = "상태: 연결됨 (서비스 탐색 중)" }
                gatt.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                mainHandler.post { statusText.text = "상태: 연결 끊김 (재연결 대기)" }
                mainHandler.postDelayed({ startBleScan() }, 1500)
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) return
            val characteristic = gatt.getService(SERVICE_UUID)?.getCharacteristic(NOTIFY_UUID) ?: return
            gatt.setCharacteristicNotification(characteristic, true)
            val descriptor = characteristic.getDescriptor(CCCD_UUID) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            } else {
                @Suppress("DEPRECATION")
                descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                gatt.writeDescriptor(descriptor)
            }
            mainHandler.post { statusText.text = "상태: 수신 중 (0xFFB2)" }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (characteristic.uuid == NOTIFY_UUID) {
                handlePacket(value)
            }
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU &&
                characteristic.uuid == NOTIFY_UUID
            ) {
                @Suppress("DEPRECATION")
                characteristic.value?.let { handlePacket(it) }
            }
        }
    }

    private fun parseMyScalePacket(bytes: ByteArray): Double? {
        if (bytes.size != 20) return null
        if (bytes[0] != 0xAC.toByte() || bytes[1] != 0x40.toByte()) return null
        var sum = 0
        for (i in 2..18) {
            sum += bytes[i].toInt() and 0xFF
        }
        if ((sum and 0xFF) != (bytes[19].toInt() and 0xFF)) return null

        val raw = ((bytes[4].toInt() and 0xFF) shl 16) or
            ((bytes[5].toInt() and 0xFF) shl 8) or
            (bytes[6].toInt() and 0xFF)
        return raw / 1000.0
    }

    private fun handlePacket(bytes: ByteArray) {
        val weightG = parseMyScalePacket(bytes) ?: return
        mainHandler.post {
            liveWeightText.text = String.format(Locale.KOREA, "현재 무게: %.1f g", roundHalfG(weightG))

            stableWindow.addLast(weightG)
            while (stableWindow.size > windowSize) {
                stableWindow.removeFirst()
            }
            if (stableWindow.size < windowSize) return@post

            val spread = (stableWindow.maxOrNull() ?: 0.0) - (stableWindow.minOrNull() ?: 0.0)
            if (spread > maxSpread) return@post

            val stable = stableWindow.average()
            latestStableWeight = stable
            if (!isTracking) return@post

            val prev = prevStableWeight ?: run {
                prevStableWeight = stable
                return@post
            }

            val picked = prev - stable
            if (picked >= 4.0) {
                val grade = classifyWeight(picked)
                lastPickedText.text = String.format(
                    Locale.KOREA,
                    "최근 선별: %s (%.1f g)",
                    grade,
                    roundHalfG(picked)
                )
                if (grade != "미분류") {
                    val stat = gradeStats.getOrPut(grade) { GradeStat() }
                    stat.count += 1
                    stat.totalWeightG += picked
                    saveStats()
                    renderStats()
                    speak(grade)
                }
                prevStableWeight = stable
            } else if (stable > prev + 4.0) {
                prevStableWeight = stable
            }
        }
    }

    override fun onDestroy() {
        bluetoothGatt?.close()
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }
}
