package app.livetranslate

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private companion object {
        const val REQ_OVERLAY = 1
        const val REQ_PROJECTION = 2
        const val REQ_NOTIF = 3
    }

    private lateinit var prefs: Prefs
    private lateinit var spSource: Spinner
    private lateinit var spTarget: Spinner
    private lateinit var spEngine: Spinner
    private lateinit var spSpeed: Spinner
    private lateinit var etKey: EditText
    private lateinit var etModel: EditText
    private lateinit var tvStatus: TextView

    private lateinit var etClaudeKey: EditText
    private lateinit var etClaudeModel: EditText

    private val engines = listOf(
        "claude" to "Claude AI — แปลเป็นธรรมชาติ ต้องใช้เน็ต",
        "gemini" to "Gemini AI — แปลเป็นธรรมชาติ ต้องใช้เน็ต",
        "mlkit" to "ML Kit — ฟรี แปลในเครื่อง คุณภาพพื้นฐาน",
    )
    private val speeds = listOf(
        250L to "เร็ว (0.25 วินาที)",
        400L to "ปกติ (0.4 วินาที)",
        800L to "ประหยัดแบต/โควตา (0.8 วินาที)",
    )

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)

        spSource = findViewById(R.id.spSource)
        spTarget = findViewById(R.id.spTarget)
        spEngine = findViewById(R.id.spEngine)
        spSpeed = findViewById(R.id.spSpeed)
        etKey = findViewById(R.id.etKey)
        etModel = findViewById(R.id.etModel)
        etClaudeKey = findViewById(R.id.etClaudeKey)
        etClaudeModel = findViewById(R.id.etClaudeModel)
        tvStatus = findViewById(R.id.tvStatus)

        fill(spSource, Langs.sources.map { it.label }, Langs.sources.indexOfFirst { it.code == prefs.source })
        fill(spTarget, Langs.targets.map { it.label }, Langs.targets.indexOfFirst { it.code == prefs.target })
        fill(spEngine, engines.map { it.second }, engines.indexOfFirst { it.first == prefs.engine })
        fill(spSpeed, speeds.map { it.second }, speeds.indexOfFirst { it.first == prefs.settleMs })
        etKey.setText(prefs.apiKey)
        etModel.setText(prefs.model)
        etClaudeKey.setText(prefs.claudeKey)
        etClaudeModel.setText(prefs.claudeModel)

        findViewById<TextView>(R.id.tvHelp).text =
            "วิธีใช้: กด \"เริ่มแปลอัตโนมัติ\" → อนุญาตการแสดงทับแอปอื่น → เลือก \"แชร์ทั้งหน้าจอ\" " +
                "แล้วเปิดแอปอ่านการ์ตูน เมื่อหน้าจอหยุดเลื่อน แอปจะแปลให้เอง\n\n" +
                "ปุ่มกลมสีน้ำเงินบนจอ: แตะ = พัก/เล่นต่อ, กดค้าง = ปิดแอป, ลาก = ย้าย\n\n" +
                "เปลี่ยนการตั้งค่าแล้วต้องกดหยุดและเริ่มใหม่"

        findViewById<Button>(R.id.btnStart).setOnClickListener {
            saveSettings()
            startFlow()
        }
        findViewById<Button>(R.id.btnStop).setOnClickListener {
            stopService(Intent(this, CaptureService::class.java))
            refreshStatus()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    private fun fill(sp: Spinner, labels: List<String>, selected: Int) {
        sp.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
        sp.setSelection(selected.coerceAtLeast(0))
    }

    private fun saveSettings() {
        prefs.source = Langs.sources[spSource.selectedItemPosition].code
        prefs.target = Langs.targets[spTarget.selectedItemPosition].code
        prefs.engine = engines[spEngine.selectedItemPosition].first
        prefs.settleMs = speeds[spSpeed.selectedItemPosition].first
        prefs.apiKey = etKey.text.toString()
        prefs.model = etModel.text.toString()
        prefs.claudeKey = etClaudeKey.text.toString()
        prefs.claudeModel = etClaudeModel.text.toString()
    }

    private fun refreshStatus() {
        tvStatus.text = if (CaptureService.running) "สถานะ: กำลังทำงาน" else "สถานะ: ยังไม่ได้เริ่ม"
    }

    private fun startFlow() {
        if (prefs.source == prefs.target) {
            toast("ภาษาต้นทางกับปลายทางเหมือนกัน")
            return
        }
        if (prefs.engine == "claude" && prefs.claudeKey.isBlank()) {
            toast("ใส่ Claude API key ก่อน หรือเปลี่ยนไปใช้ ML Kit")
            return
        }
        if (prefs.engine == "gemini" && prefs.apiKey.isBlank()) {
            toast("ใส่ Gemini API key ก่อน หรือเปลี่ยนไปใช้ ML Kit")
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            toast("เปิดสวิตช์ \"อนุญาตให้แสดงทับแอปอื่น\" ให้ Live Translate แล้วกดย้อนกลับ")
            startActivityForResult(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")),
                REQ_OVERLAY
            )
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
            return
        }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_PROJECTION)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (code == REQ_NOTIF) startFlow() // ไม่ว่าจะอนุญาตหรือไม่ก็ไปต่อ (แจ้งเตือนไม่จำเป็น)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_OVERLAY -> if (Settings.canDrawOverlays(this)) startFlow()
            REQ_PROJECTION -> if (resultCode == Activity.RESULT_OK && data != null) {
                startForegroundService(
                    Intent(this, CaptureService::class.java)
                        .setAction(CaptureService.ACTION_START)
                        .putExtra(CaptureService.EXTRA_CODE, resultCode)
                        .putExtra(CaptureService.EXTRA_DATA, data)
                )
                moveTaskToBack(true)
            } else {
                toast("ไม่ได้รับอนุญาตให้จับภาพหน้าจอ")
            }
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}
