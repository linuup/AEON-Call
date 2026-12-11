package com.aeon.call

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Size
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import com.aeon.call.NumberParser.DialMode
import com.aeon.call.NumberParser.ExtConfig
import com.aeon.call.NumberParser.ParseOutcome
import com.aeon.call.NumberParser.ParsedNumber
import com.aeon.call.ScanOverlayView.ScanState
import com.aeon.call.databinding.ActivityMainBinding
import com.aeon.call.databinding.BottomSheetHistoryBinding
import com.aeon.call.databinding.DialogExtSettingsBinding
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    companion object {
        // 短时间重复识别拦截窗口：60 秒内扫到同一号码强制提示，不自动拨号
        private const val REPEAT_COOLDOWN_MS = 60 * 1000L
        // 挂断返回/二次打开后防误扫缓冲时间（毫秒）
        private const val RESUME_BUFFER_MS = 800L
        // 发起拨号后延迟退到后台的时间（毫秒），确保系统通话界面已正常接管
        private const val MINIMIZE_AFTER_DIAL_DELAY_MS = 180L
        // 取消重复提醒后给用户移开镜头的缓冲时间（毫秒）
        private const val CANCEL_RESCAN_BUFFER_MS = 1500L
        // OCR 分析帧间隔节流（毫秒），降低发热耗电同时保持流畅
        private const val ANALYZE_INTERVAL_MS = 150L
        // 诊断提示刷新防抖间隔（毫秒），防止画面微动导致文字频繁闪烁
        private const val DIAGNOSTIC_UPDATE_INTERVAL_MS = 500L
        // 普通手机号（无分机）必须稳定持续的最短时间（毫秒），给分机号绝对优先权
        private const val PLAIN_PHONE_CONFIRM_MS = 1100L
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var cameraExecutor: ExecutorService
    private lateinit var textRecognizer: TextRecognizer
    private lateinit var historyStore: CallHistoryStore

    private var camera: Camera? = null
    private var torchEnabled = false

    // 扫描锁定与防抖状态
    @Volatile
    private var isLocked = false
    @Volatile
    private var scanPausedUntilMs = 0L
    @Volatile
    private var lastAnalyzeTimeMs = 0L
    private var lastDiagnosticTimeMs = 0L

    private var lastCandidate: ParsedNumber? = null
    private var consecutiveHits = 0
    private var plainPhoneFirstSeenMs = 0L
    private var lockedNumber: ParsedNumber? = null
    private var fallbackDialCandidate: ParsedNumber? = null
    private var isLockedDuplicate = false
    private var lockedDuplicateAgoText: String? = null
    private var currentDiagnostic: String? = null

    private var justDialed = false
    private var lastDialBannerDismissed = false
    private var repeatDialog: AlertDialog? = null
    private var historySheet: BottomSheetDialog? = null

    private var currentMode: DialMode = DialMode.AUTO_4S
    private var extConfig: ExtConfig = ExtConfig(digits = 3, appendHash = true)
    private var autoDialEnabled = false

    private val prefs by lazy { getSharedPreferences("ext_dial_prefs", Context.MODE_PRIVATE) }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (result[Manifest.permission.CAMERA] == true) {
            startCamera()
        } else {
            Toast.makeText(this, "需要相机权限才能扫描号码", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        cameraExecutor = Executors.newSingleThreadExecutor()
        textRecognizer = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
        historyStore = CallHistoryStore(this)

        restorePreferences()
        setupUi()
        setupCameraGestures()
        updateHistoryButtonBadge()
        requestNeededPermissions()
    }

    override fun onResume() {
        super.onResume()
        updateHistoryButtonBadge()
        // 二次打开或拨号返回时：若刚才已拨打过，确保扫描区保持清空，并给短暂防误扫缓冲
        if (justDialed) {
            justDialed = false
            resetScan(bufferMs = RESUME_BUFFER_MS)
        }
        updateLastDialedBanner()
    }

    override fun onDestroy() {
        super.onDestroy()
        repeatDialog?.dismiss()
        historySheet?.dismiss()
        cameraExecutor.shutdown()
        textRecognizer.close()
    }

    private fun restorePreferences() {
        val savedModeName = prefs.getString("dial_mode", DialMode.AUTO_4S.name)
        currentMode = DialMode.entries.firstOrNull { it.name == savedModeName } ?: DialMode.AUTO_4S
        autoDialEnabled = prefs.getBoolean("auto_dial", false)
        val savedDigits = prefs.getInt("ext_digits", 3)
        val savedHash = prefs.getBoolean("ext_append_hash", true)
        extConfig = ExtConfig(digits = savedDigits, appendHash = savedHash)
    }

    private fun setupUi() {
        binding.switchAutoDial.isChecked = autoDialEnabled
        binding.switchAutoDial.setOnCheckedChangeListener { _, isChecked ->
            autoDialEnabled = isChecked
            prefs.edit().putBoolean("auto_dial", isChecked).apply()
        }

        updateExtConfigButton()
        binding.btnExtConfig.setOnClickListener {
            showExtSettingsDialog()
        }

        when (currentMode) {
            DialMode.AUTO_2S -> binding.chip2s.isChecked = true
            DialMode.AUTO_4S -> binding.chip4s.isChecked = true
            DialMode.AUTO_6S -> binding.chip6s.isChecked = true
            DialMode.WAIT_CONFIRM -> binding.chipWait.isChecked = true
        }

        binding.chipGroupMode.setOnCheckedStateChangeListener { _, checkedIds ->
            val id = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            currentMode = when (id) {
                R.id.chip2s -> DialMode.AUTO_2S
                R.id.chip4s -> DialMode.AUTO_4S
                R.id.chip6s -> DialMode.AUTO_6S
                R.id.chipWait -> DialMode.WAIT_CONFIRM
                else -> DialMode.AUTO_4S
            }
            prefs.edit().putString("dial_mode", currentMode.name).apply()
            updateResultUi()
        }

        binding.btnHistory.setOnClickListener {
            showHistoryBottomSheet()
        }

        binding.btnTorch.setOnClickListener {
            val cam = camera ?: return@setOnClickListener
            if (cam.cameraInfo.hasFlashUnit()) {
                torchEnabled = !torchEnabled
                cam.cameraControl.enableTorch(torchEnabled)
                binding.btnTorch.setText(
                    if (torchEnabled) R.string.btn_torch_on else R.string.btn_torch_off
                )
            } else {
                Toast.makeText(this, "当前设备不支持手电筒", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnRescan.setOnClickListener {
            resetScan(bufferMs = 400L)
        }

        binding.btnDial.setOnClickListener {
            val target = lockedNumber ?: fallbackDialCandidate
            if (target != null) {
                dialNumber(target)
            }
        }

        binding.btnLastDismiss.setOnClickListener {
            lastDialBannerDismissed = true
            binding.cardLastDialed.visibility = View.GONE
        }

        binding.btnLastRedial.setOnClickListener {
            val latest = historyStore.getRecords().firstOrNull() ?: return@setOnClickListener
            dialNumber(latest.toParsedNumber(), latest.dialMode())
        }
    }

    private fun updateExtConfigButton() {
        binding.btnExtConfig.text = "分机: ${extConfig.summaryLabel()}"
    }

    private fun showExtSettingsDialog() {
        val dialogBinding = DialogExtSettingsBinding.inflate(layoutInflater)
        when (extConfig.digits) {
            2 -> dialogBinding.chipDigit2.isChecked = true
            3 -> dialogBinding.chipDigit3.isChecked = true
            4 -> dialogBinding.chipDigit4.isChecked = true
            5 -> dialogBinding.chipDigit5.isChecked = true
            6 -> dialogBinding.chipDigit6.isChecked = true
            else -> dialogBinding.chipDigitAny.isChecked = true
        }
        dialogBinding.switchAppendHash.isChecked = extConfig.appendHash

        MaterialAlertDialogBuilder(this)
            .setTitle("分机号规则设置")
            .setView(dialogBinding.root)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存") { _, _ ->
                val digits = when (dialogBinding.chipGroupDigits.checkedChipId) {
                    R.id.chipDigit2 -> 2
                    R.id.chipDigit3 -> 3
                    R.id.chipDigit4 -> 4
                    R.id.chipDigit5 -> 5
                    R.id.chipDigit6 -> 6
                    else -> 0
                }
                val appendHash = dialogBinding.switchAppendHash.isChecked
                extConfig = ExtConfig(digits = digits, appendHash = appendHash)
                prefs.edit()
                    .putInt("ext_digits", digits)
                    .putBoolean("ext_append_hash", appendHash)
                    .apply()
                updateExtConfigButton()
                // 若当前已锁定带分机号码，同步刷新末尾 # 显示
                lockedNumber = lockedNumber?.copy(appendHash = appendHash)
                updateResultUi()
                Toast.makeText(this, "已保存：分机 ${extConfig.summaryLabel()}", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    /**
     * 支持点击屏幕手动对焦 + 双指捏合缩放，方便拍小号印刷数字。
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun setupCameraGestures() {
        val scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val cam = camera ?: return false
                    val zoomState = cam.cameraInfo.zoomState.value ?: return false
                    val targetRatio = (zoomState.zoomRatio * detector.scaleFactor)
                        .coerceIn(zoomState.minZoomRatio, zoomState.maxZoomRatio)
                    cam.cameraControl.setZoomRatio(targetRatio)
                    return true
                }
            }
        )

        binding.previewView.setOnTouchListener { _, event ->
            scaleDetector.onTouchEvent(event)
            if (event.action == MotionEvent.ACTION_UP && !scaleDetector.isInProgress) {
                focusAtPoint(event.x, event.y)
            }
            true
        }
    }

    private fun focusAtPoint(x: Float, y: Float) {
        val cam = camera ?: return
        val point = binding.previewView.meteringPointFactory.createPoint(x, y)
        val action = FocusMeteringAction.Builder(
            point,
            FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
        )
            .setAutoCancelDuration(3, TimeUnit.SECONDS)
            .build()
        cam.cameraControl.startFocusAndMetering(action)
    }

    private fun updateHistoryButtonBadge() {
        val count = historyStore.getRecords().size
        binding.btnHistory.text = if (count > 0) "记录 ($count)" else getString(R.string.btn_history)
    }

    private fun updateLastDialedBanner() {
        // 已有锁定号码或用户主动关闭时隐藏悬浮重拨条，避免干扰
        if (lastDialBannerDismissed || isLocked) {
            binding.cardLastDialed.visibility = View.GONE
            return
        }
        val latest = historyStore.getRecords().firstOrNull()
        if (latest == null) {
            binding.cardLastDialed.visibility = View.GONE
            return
        }
        val elapsedMs = (System.currentTimeMillis() - latest.timestamp).coerceAtLeast(0L)
        val timeText = formatLastBannerTime(elapsedMs)
        binding.tvLastDialLabel.text = "上次拨打 · $timeText"
        binding.tvLastDialNumber.text = latest.toParsedNumber().displayText()
        binding.cardLastDialed.visibility = View.VISIBLE
    }

    private fun formatLastBannerTime(elapsedMs: Long): String {
        val sec = elapsedMs / 1000L
        return when {
            sec < 60L -> "刚刚"
            sec < 3600L -> "${sec / 60L}分钟前"
            sec < 86400L -> "${sec / 3600L}小时前"
            else -> "${sec / 86400L}天前"
        }
    }

    private fun showHistoryBottomSheet() {
        historySheet?.dismiss()
        val dialog = BottomSheetDialog(this)
        val sheetBinding = BottomSheetHistoryBinding.inflate(layoutInflater)
        dialog.setContentView(sheetBinding.root)

        lateinit var adapter: CallHistoryAdapter

        fun refreshList() {
            val records = historyStore.getRecords()
            adapter.submitList(records)
            sheetBinding.tvHistoryTitle.text = "拨打记录 (${records.size})"
            sheetBinding.tvHistoryEmpty.visibility = if (records.isEmpty()) View.VISIBLE else View.GONE
            sheetBinding.rvHistory.visibility = if (records.isEmpty()) View.GONE else View.VISIBLE
            sheetBinding.btnClearHistory.visibility = if (records.isEmpty()) View.GONE else View.VISIBLE
            updateHistoryButtonBadge()
            updateLastDialedBanner()
        }

        adapter = CallHistoryAdapter(
            onRedial = { record ->
                dialog.dismiss()
                dialNumber(record.toParsedNumber(), record.dialMode())
            },
            onLongDelete = { record ->
                MaterialAlertDialogBuilder(this)
                    .setTitle("删除该条记录？")
                    .setMessage(record.toParsedNumber().displayText())
                    .setNegativeButton("取消", null)
                    .setPositiveButton("删除") { _, _ ->
                        historyStore.deleteRecord(record.id)
                        refreshList()
                    }
                    .show()
            }
        )

        sheetBinding.rvHistory.layoutManager = LinearLayoutManager(this)
        sheetBinding.rvHistory.adapter = adapter

        sheetBinding.btnClearHistory.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle("清空全部拨打记录？")
                .setMessage("清空后无法恢复。")
                .setNegativeButton("取消", null)
                .setPositiveButton("清空") { _, _ ->
                    historyStore.clearAll()
                    refreshList()
                }
                .show()
        }

        refreshList()
        historySheet = dialog
        dialog.show()
    }

    private fun requestNeededPermissions() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.CAMERA)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CALL_PHONE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.CALL_PHONE)
        }

        if (needed.isEmpty()) {
            startCamera()
        } else {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            val cameraProvider = cameraProviderFuture.get()

            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(binding.previewView.surfaceProvider)
            }

            // 提升分析分辨率至 720p，显著增强纸面小字号数字识别率
            val resolutionSelector = ResolutionSelector.Builder()
                .setResolutionStrategy(
                    ResolutionStrategy(
                        Size(1280, 720),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                    )
                )
                .build()

            val imageAnalysis = ImageAnalysis.Builder()
                .setResolutionSelector(resolutionSelector)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
                .also { analysis ->
                    analysis.setAnalyzer(cameraExecutor) { imageProxy ->
                        processImageProxy(imageProxy)
                    }
                }

            try {
                cameraProvider.unbindAll()
                camera = cameraProvider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    imageAnalysis
                )
                binding.previewView.post {
                    focusAtPoint(
                        binding.previewView.width * 0.5f,
                        binding.previewView.height * 0.38f
                    )
                }
            } catch (e: Exception) {
                Toast.makeText(this, "相机启动失败：${e.localizedMessage}", Toast.LENGTH_LONG).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    @OptIn(ExperimentalGetImage::class)
    private fun processImageProxy(imageProxy: ImageProxy) {
        val now = System.currentTimeMillis()
        if (isLocked || now < scanPausedUntilMs || now - lastAnalyzeTimeMs < ANALYZE_INTERVAL_MS) {
            imageProxy.close()
            return
        }
        lastAnalyzeTimeMs = now

        val mediaImage = imageProxy.image
        if (mediaImage == null) {
            imageProxy.close()
            return
        }

        val rotation = imageProxy.imageInfo.rotationDegrees
        val inputImage = InputImage.fromMediaImage(mediaImage, rotation)
        val uprightHeight = if (rotation == 90 || rotation == 270) {
            imageProxy.width
        } else {
            imageProxy.height
        }

        textRecognizer.process(inputImage)
            .addOnSuccessListener { visionText ->
                val minY = (uprightHeight * 0.20f).toInt()
                val maxY = (uprightHeight * 0.64f).toInt()

                val roiText = visionText.textBlocks
                    .filter { block ->
                        val box = block.boundingBox ?: return@filter true
                        box.centerY() in minY..maxY
                    }
                    .sortedBy { it.boundingBox?.top ?: 0 }
                    .joinToString(" ") { it.text }

                val config = extConfig
                val roiOutcome = NumberParser.analyze(roiText, config)
                val fullOutcome = NumberParser.analyze(visionText.text, config)

                // 严格优先分机号：无论在扫描框还是全图，只要识别到完整分机号就优先采用
                val finalOutcome = when {
                    roiOutcome is ParseOutcome.Success && roiOutcome.number.hasExtension -> roiOutcome
                    fullOutcome is ParseOutcome.Success && fullOutcome.number.hasExtension -> fullOutcome
                    roiOutcome is ParseOutcome.Diagnostic && roiOutcome.fallbackCandidate?.hasExtension == true -> roiOutcome
                    fullOutcome is ParseOutcome.Diagnostic && fullOutcome.fallbackCandidate?.hasExtension == true -> fullOutcome
                    roiOutcome is ParseOutcome.Success -> roiOutcome
                    fullOutcome is ParseOutcome.Success -> fullOutcome
                    roiOutcome is ParseOutcome.Diagnostic -> roiOutcome
                    else -> fullOutcome
                }

                when (finalOutcome) {
                    is ParseOutcome.Success -> onCandidateDetected(finalOutcome.number)
                    is ParseOutcome.Diagnostic -> onDiagnosticHint(
                        reason = finalOutcome.reason,
                        fallback = finalOutcome.fallbackCandidate
                    )
                    is ParseOutcome.Empty -> onDiagnosticHint(reason = null, fallback = null)
                }
            }
            .addOnCompleteListener {
                imageProxy.close()
            }
    }

    private fun onDiagnosticHint(reason: String?, fallback: ParsedNumber?) {
        if (isLocked) return
        val now = System.currentTimeMillis()
        if (now - lastDiagnosticTimeMs < DIAGNOSTIC_UPDATE_INTERVAL_MS &&
            fallback == fallbackDialCandidate
        ) {
            return
        }
        if (reason == currentDiagnostic && fallback == fallbackDialCandidate) return

        lastDiagnosticTimeMs = now
        currentDiagnostic = reason
        fallbackDialCandidate = fallback
        runOnUiThread {
            if (!isLocked) {
                updateResultUi()
            }
        }
    }

    private fun onCandidateDetected(candidate: ParsedNumber) {
        val now = System.currentTimeMillis()
        if (candidate == lastCandidate) {
            consecutiveHits++
        } else {
            lastCandidate = candidate
            consecutiveHits = 1
            plainPhoneFirstSeenMs = if (!candidate.hasExtension) now else 0L
        }

        // 带分机号 2 帧即锁定；普通手机号需持续稳定 1.1 秒且至少 5 帧无分机号才自动锁定
        val readyToLock = if (candidate.hasExtension) {
            consecutiveHits >= 2
        } else {
            fallbackDialCandidate = candidate
            if (now - lastDiagnosticTimeMs >= 300L) {
                lastDiagnosticTimeMs = now
                currentDiagnostic = "已识别主号 ${candidate.phone}，等待确认有无分机（可直接点拨打）"
                runOnUiThread { if (!isLocked) updateResultUi() }
            }
            consecutiveHits >= 5 && (now - plainPhoneFirstSeenMs) >= PLAIN_PHONE_CONFIRM_MS
        }

        if (readyToLock && !isLocked) {
            isLocked = true
            lockedNumber = candidate
            fallbackDialCandidate = null
            currentDiagnostic = null

            val now = System.currentTimeMillis()
            val lastDialTime = historyStore.findLastDialTimestamp(candidate)
            val elapsedMs = if (lastDialTime != null) now - lastDialTime else null
            val isRecentRepeat = elapsedMs != null && elapsedMs < REPEAT_COOLDOWN_MS

            runOnUiThread {
                if (isRecentRepeat && elapsedMs != null) {
                    val agoText = formatElapsed(elapsedMs)
                    isLockedDuplicate = true
                    lockedDuplicateAgoText = agoText
                    vibrateDoubleWarning()
                    binding.scanOverlay.setState(ScanState.DUPLICATE_WARNING)
                    updateResultUi()
                    updateLastDialedBanner()
                    showRepeatConfirmDialog(candidate, agoText)
                } else {
                    isLockedDuplicate = false
                    lockedDuplicateAgoText = null
                    vibrateShort()
                    binding.scanOverlay.setState(ScanState.LOCKED)
                    updateResultUi()
                    updateLastDialedBanner()
                    if (autoDialEnabled) {
                        dialNumber(candidate)
                    }
                }
            }
        }
    }

    private fun showRepeatConfirmDialog(number: ParsedNumber, agoText: String) {
        repeatDialog?.dismiss()
        repeatDialog = MaterialAlertDialogBuilder(this)
            .setTitle("重复号码提醒")
            .setMessage(
                "该号码在 $agoText 刚刚拨打过：\n\n${number.displayText()}\n\n是否再次拨打？"
            )
            .setNegativeButton("取消并重扫") { _, _ ->
                resetScan(bufferMs = CANCEL_RESCAN_BUFFER_MS)
            }
            .setPositiveButton("再次拨打") { _, _ ->
                dialNumber(number)
            }
            .setCancelable(true)
            .show()
    }

    private fun formatElapsed(elapsedMs: Long): String {
        val seconds = (elapsedMs / 1000L).coerceAtLeast(1L)
        return "${seconds}秒前"
    }

    private fun updateResultUi() {
        val number = lockedNumber
        if (number == null) {
            val fallback = fallbackDialCandidate
            binding.tvStatusLabel.text = if (fallback != null) "候选号码（可手动拨打）" else "实时离线识别"
            binding.tvStatusLabel.setTextColor(
                if (fallback != null) ContextCompat.getColor(this, R.color.status_warning)
                else ContextCompat.getColor(this, R.color.text_secondary)
            )
            if (fallback != null) {
                binding.tvResultPhone.text = fallback.phone
                binding.tvResultPhone.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
                binding.tvResultExt.text = fallback.badgeText()
                binding.tvResultExt.visibility = View.VISIBLE
                binding.btnDial.isEnabled = true
            } else {
                binding.tvResultPhone.setText(R.string.status_scanning)
                binding.tvResultPhone.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
                binding.tvResultExt.visibility = View.GONE
                binding.btnDial.isEnabled = false
            }
            binding.btnRescan.visibility = View.GONE

            val diag = currentDiagnostic
            if (diag != null) {
                binding.tvDialPreview.text = "分析：$diag"
                binding.tvDialPreview.setTextColor(ContextCompat.getColor(this, R.color.status_warning))
                binding.tvDialPreview.visibility = View.VISIBLE
            } else {
                binding.tvDialPreview.visibility = View.GONE
            }
        } else {
            binding.tvResultPhone.text = number.phone
            binding.tvResultExt.text = number.badgeText()
            binding.tvResultExt.visibility = View.VISIBLE

            if (isLockedDuplicate) {
                val ago = lockedDuplicateAgoText ?: "刚刚"
                binding.tvStatusLabel.text = "⚠ 短时间重复识别（${ago}已拨打）"
                binding.tvStatusLabel.setTextColor(ContextCompat.getColor(this, R.color.status_warning))
                binding.tvResultPhone.setTextColor(ContextCompat.getColor(this, R.color.status_warning))
                binding.tvDialPreview.text = "实际拨号：${number.dialReadable(currentMode)}"
                binding.tvDialPreview.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            } else {
                binding.tvStatusLabel.text = if (number.hasExtension) "已识别分机号码" else "已识别普通手机号"
                binding.tvStatusLabel.setTextColor(ContextCompat.getColor(this, R.color.status_green))
                binding.tvResultPhone.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
                binding.tvDialPreview.text = "实际拨号：${number.dialReadable(currentMode)}"
                binding.tvDialPreview.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            }

            binding.tvDialPreview.visibility = View.VISIBLE
            binding.btnRescan.visibility = View.VISIBLE
            binding.btnDial.isEnabled = true
        }
    }

    private fun resetScan(bufferMs: Long = 0L) {
        isLocked = false
        lockedNumber = null
        fallbackDialCandidate = null
        isLockedDuplicate = false
        lockedDuplicateAgoText = null
        currentDiagnostic = null
        lastCandidate = null
        consecutiveHits = 0
        plainPhoneFirstSeenMs = 0L
        scanPausedUntilMs = if (bufferMs > 0L) System.currentTimeMillis() + bufferMs else 0L
        binding.scanOverlay.setState(ScanState.SCANNING)
        updateResultUi()
        updateLastDialedBanner()
    }

    private fun dialNumber(number: ParsedNumber, mode: DialMode = currentMode) {
        historyStore.addRecord(number, mode)
        lastDialBannerDismissed = false
        updateHistoryButtonBadge()
        justDialed = true

        val uri = Uri.parse(number.toTelUriString(mode))
        val hasCallPermission = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CALL_PHONE
        ) == PackageManager.PERMISSION_GRANTED

        val primaryAction = if (hasCallPermission) Intent.ACTION_CALL else Intent.ACTION_DIAL
        var started = false
        try {
            startActivity(Intent(primaryAction, uri))
            started = true
        } catch (_: Exception) {
            // 如果直接呼出被系统权限策略拦截，自动降级为拉起系统拨号盘，确保一定能拨打
            try {
                startActivity(Intent(Intent.ACTION_DIAL, uri))
                started = true
            } catch (e: Exception) {
                justDialed = false
                Toast.makeText(this, "拨号失败：${e.localizedMessage}", Toast.LENGTH_LONG).show()
            }
        }

        if (started) {
            // 拨打后立即清空当前扫描状态，避免二次打开还停留在上一个号码
            resetScan(bufferMs = RESUME_BUFFER_MS)
            // 延迟 180ms 自动最小化退到后台，通话结束不挡屏幕
            binding.root.postDelayed({
                moveTaskToBack(true)
            }, MINIMIZE_AFTER_DIAL_DELAY_MS)
        }
    }

    private fun getVibrator(): Vibrator {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val manager = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            manager.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }
    }

    private fun vibrateShort() {
        val vibrator = getVibrator()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(VibrationEffect.createOneShot(60, VibrationEffect.DEFAULT_AMPLITUDE))
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(60)
        }
    }

    private fun vibrateDoubleWarning() {
        val vibrator = getVibrator()
        val pattern = longArrayOf(0, 70, 80, 70)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1))
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(pattern, -1)
        }
    }
}
