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
import android.os.Handler
import android.os.Looper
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
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import com.aeon.call.NumberParser.DialMode
import com.aeon.call.NumberParser.ExtConfig
import com.aeon.call.NumberParser.ParseOutcome
import com.aeon.call.NumberParser.ParsedNumber
import com.aeon.call.ScanOverlayView.ScanState
import com.aeon.call.databinding.ActivityMainBinding
import com.aeon.call.databinding.BottomSheetHistoryBinding
import com.aeon.call.databinding.BottomSheetMultiNumbersBinding
import com.aeon.call.databinding.DialogExtSettingsBinding
import com.aeon.call.databinding.ItemMultiNumberBinding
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
        // 90 秒无操作自动暂停相机省电
        private const val IDLE_PAUSE_TIMEOUT_MS = 90 * 1000L
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var cameraExecutor: ExecutorService
    private lateinit var textRecognizer: TextRecognizer
    private lateinit var historyStore: CallHistoryStore

    private var camera: Camera? = null
    private var cameraProviderRef: ProcessCameraProvider? = null
    private var torchEnabled = false
    private var currentZoomRatio = 1f
    private var isIdlePaused = false

    private val idleHandler = Handler(Looper.getMainLooper())
    private val idlePauseRunnable = Runnable { enterIdleMode() }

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
    private var lastMultiCandidates: List<ParsedNumber> = emptyList()
    private var consecutiveMultiHits = 0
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
    private var multiNumberSheet: BottomSheetDialog? = null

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
        setupWindowInsetsAndResponsiveLayout()
        setupUi()
        setupCameraGestures()
        updateHistoryButtonBadge()
        requestNeededPermissions()
    }

    /**
     * 动态适配全屏与澎湃 OS 小窗模式：
     * - 全屏时顶部自动避开状态栏、底部避开导航条；
     * - 小窗模式下顶部状态栏 inset 为 0，自动收紧为超薄顶栏，并隐藏底部署名行最大化相机视野。
     */
    private fun setupWindowInsetsAndResponsiveLayout() {
        val density = resources.displayMetrics.density
        val baseTopPad = (8 * density).toInt()
        val baseBottomPad = (10 * density).toInt()

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.topBar.setPadding(
                binding.topBar.paddingLeft,
                baseTopPad + sysBars.top,
                binding.topBar.paddingRight,
                binding.topBar.paddingBottom
            )
            binding.bottomPanel.setPadding(
                binding.bottomPanel.paddingLeft,
                binding.bottomPanel.paddingTop,
                binding.bottomPanel.paddingRight,
                baseBottomPad + sysBars.bottom
            )
            insets
        }

        val syncOverlayRegion = {
            val rootHeightDp = binding.root.height / density
            // 小窗矮屏（总高 < 560dp）时隐藏底部署名行，最大化相机可视区
            val showFooter = rootHeightDp >= 560f
            val targetVisibility = if (showFooter) View.VISIBLE else View.GONE
            if (binding.tvAuthorFooter.visibility != targetVisibility) {
                binding.tvAuthorFooter.visibility = targetVisibility
            }
            val topEdge = binding.topBar.bottom
            val bottomEdge = if (binding.cardLastDialed.visibility == View.VISIBLE) {
                binding.cardLastDialed.top
            } else {
                binding.bottomPanel.top
            }
            if (bottomEdge > topEdge) {
                binding.scanOverlay.updateVisibleRegion(topEdge, bottomEdge)
            }
        }

        binding.root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            syncOverlayRegion()
        }
        binding.bottomPanel.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            syncOverlayRegion()
        }
    }

    override fun onResume() {
        super.onResume()
        updateHistoryButtonBadge()
        if (justDialed) {
            justDialed = false
            resetScan(bufferMs = RESUME_BUFFER_MS)
        }
        updateLastDialedBanner()
        if (!isIdlePaused) {
            resetIdleTimer()
        }
    }

    override fun onPause() {
        super.onPause()
        idleHandler.removeCallbacks(idlePauseRunnable)
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        if (!isIdlePaused) {
            resetIdleTimer()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        idleHandler.removeCallbacks(idlePauseRunnable)
        repeatDialog?.dismiss()
        historySheet?.dismiss()
        multiNumberSheet?.dismiss()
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

        // 点击识别结果卡片：直接跳转到系统原生拨号盘，方便用户手动改号或选卡拨打
        binding.layoutResultCard.setOnClickListener {
            val target = lockedNumber ?: fallbackDialCandidate ?: return@setOnClickListener
            openInSystemDialer(target)
        }

        // 单手 1x / 2x 一键变焦
        binding.btnZoom.setOnClickListener {
            toggleQuickZoom()
        }

        // 省电待机遮罩：轻点任意处瞬间唤醒相机
        binding.idleOverlay.setOnClickListener {
            exitIdleMode()
        }

        // 点击顶部品牌 Logo 或底部作者栏查看关于信息并跳转 GitHub
        binding.layoutBrand.setOnClickListener { showAboutDialog() }
        binding.tvAuthorFooter.setOnClickListener { showAboutDialog() }

        binding.btnLastDismiss.setOnClickListener {
            lastDialBannerDismissed = true
            binding.cardLastDialed.visibility = View.GONE
        }

        binding.btnLastRedial.setOnClickListener {
            val latest = historyStore.getRecords().firstOrNull() ?: return@setOnClickListener
            dialNumber(latest.toParsedNumber(), latest.dialMode())
        }
    }

    private fun showAboutDialog() {
        val authorUrl = "https://github.com/linuup/"
        MaterialAlertDialogBuilder(this)
            .setTitle("关于 AEON-Call")
            .setMessage(
                "版本：v2.2.1\n" +
                    "作者：Leo\n" +
                    "GitHub：$authorUrl\n\n" +
                    "离线实物扫码分机拨号工具"
            )
            .setNegativeButton("关闭", null)
            .setPositiveButton("访问 GitHub") { _, _ ->
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(authorUrl)))
                } catch (_: Exception) {
                    Toast.makeText(this, "无法打开浏览器", Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }

    private fun updateExtConfigButton() {
        val modeShort = when (currentMode) {
            DialMode.AUTO_2S -> "2秒"
            DialMode.AUTO_4S -> "4秒"
            DialMode.AUTO_6S -> "6秒"
            DialMode.WAIT_CONFIRM -> "手动"
        }
        binding.btnExtConfig.text = "${extConfig.summaryLabel()} · $modeShort"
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

        when (currentMode) {
            DialMode.AUTO_2S -> dialogBinding.chip2s.isChecked = true
            DialMode.AUTO_4S -> dialogBinding.chip4s.isChecked = true
            DialMode.AUTO_6S -> dialogBinding.chip6s.isChecked = true
            DialMode.WAIT_CONFIRM -> dialogBinding.chipWait.isChecked = true
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("分机与拨号设置")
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
                val mode = when (dialogBinding.chipGroupMode.checkedChipId) {
                    R.id.chip2s -> DialMode.AUTO_2S
                    R.id.chip4s -> DialMode.AUTO_4S
                    R.id.chip6s -> DialMode.AUTO_6S
                    R.id.chipWait -> DialMode.WAIT_CONFIRM
                    else -> DialMode.AUTO_4S
                }
                extConfig = ExtConfig(digits = digits, appendHash = appendHash)
                currentMode = mode
                prefs.edit()
                    .putInt("ext_digits", digits)
                    .putBoolean("ext_append_hash", appendHash)
                    .putString("dial_mode", mode.name)
                    .apply()
                updateExtConfigButton()
                lockedNumber = lockedNumber?.copy(appendHash = appendHash)
                updateResultUi()
                Toast.makeText(
                    this,
                    "已保存：${extConfig.summaryLabel()} · ${mode.label}",
                    Toast.LENGTH_SHORT
                ).show()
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
                    currentZoomRatio = targetRatio
                    updateZoomButtonText(targetRatio)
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

    private fun toggleQuickZoom() {
        val cam = camera ?: return
        val zoomState = cam.cameraInfo.zoomState.value ?: return
        val target = if (currentZoomRatio < 1.5f) {
            2.0f.coerceAtMost(zoomState.maxZoomRatio)
        } else {
            1.0f.coerceAtLeast(zoomState.minZoomRatio)
        }
        cam.cameraControl.setZoomRatio(target)
        currentZoomRatio = target
        updateZoomButtonText(target)
    }

    private fun updateZoomButtonText(ratio: Float) {
        val rounded = (Math.round(ratio * 10f) / 10f)
        binding.btnZoom.text = if (rounded % 1f == 0f) {
            "${rounded.toInt()}x"
        } else {
            "${rounded}x"
        }
    }

    private fun resetIdleTimer() {
        idleHandler.removeCallbacks(idlePauseRunnable)
        idleHandler.postDelayed(idlePauseRunnable, IDLE_PAUSE_TIMEOUT_MS)
    }

    private fun enterIdleMode() {
        if (isIdlePaused || isFinishing) return
        isIdlePaused = true
        torchEnabled = false
        binding.btnTorch.setText(R.string.btn_torch_off)
        cameraProviderRef?.unbindAll()
        camera = null
        binding.idleOverlay.visibility = View.VISIBLE
        binding.btnZoom.visibility = View.GONE
    }

    private fun exitIdleMode() {
        if (!isIdlePaused) return
        isIdlePaused = false
        binding.idleOverlay.visibility = View.GONE
        binding.btnZoom.visibility = View.VISIBLE
        startCamera()
        resetIdleTimer()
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
        binding.tvLastDialLabel.text = "上次($timeText)"
        binding.tvLastDialNumber.text = latest.toParsedNumber().displayText()
        binding.cardLastDialed.visibility = View.VISIBLE
        binding.cardLastDialed.post {
            val topEdge = binding.topBar.bottom
            val bottomEdge = binding.cardLastDialed.top
            if (bottomEdge > topEdge) {
                binding.scanOverlay.updateVisibleRegion(topEdge, bottomEdge)
            }
        }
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
                cameraProviderRef = cameraProvider
                cameraProvider.unbindAll()
                camera = cameraProvider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    imageAnalysis
                )
                // 恢复上次变焦倍率
                camera?.cameraControl?.setZoomRatio(currentZoomRatio)
                updateZoomButtonText(currentZoomRatio)
                resetIdleTimer()
                binding.previewView.post {
                    val centerRatio = binding.scanOverlay.getScanCenterYRatio()
                    focusAtPoint(
                        binding.previewView.width * 0.5f,
                        binding.previewView.height * centerRatio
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
                val centerRatio = binding.scanOverlay.getScanCenterYRatio()
                val minY = (uprightHeight * (centerRatio - 0.24f).coerceAtLeast(0.05f)).toInt()
                val maxY = (uprightHeight * (centerRatio + 0.24f).coerceAtMost(0.95f)).toInt()
                val targetCenterY = (uprightHeight * centerRatio).toInt()

                // 按距离扫描框正中心由近到远排序，实现“指哪打哪”中心优先识别
                val sortedRoiBlocks = visionText.textBlocks
                    .filter { block ->
                        val box = block.boundingBox ?: return@filter true
                        box.centerY() in minY..maxY
                    }
                    .sortedBy { block ->
                        val cy = block.boundingBox?.centerY() ?: targetCenterY
                        kotlin.math.abs(cy - targetCenterY)
                    }

                val config = extConfig
                val roiRawText = sortedRoiBlocks.joinToString("\n") { it.text }
                val roiAllNumbers = NumberParser.parseAll(roiRawText, config)

                // 面单扫描框内同时出现 2 个及以上不同号码时，进入多号码选择模式，绝不盲目自动拨打
                if (roiAllNumbers.size >= 2) {
                    onMultiCandidatesDetected(roiAllNumbers)
                    return@addOnSuccessListener
                }

                val centerOutcome = pickBestOutcomeFromBlocks(sortedRoiBlocks.map { it.text }, config)
                val roiCombinedOutcome = NumberParser.analyze(
                    sortedRoiBlocks.joinToString(" ") { it.text },
                    config
                )
                val fullOutcome = NumberParser.analyze(visionText.text, config)

                // 严格优先分机号，且优先取最靠近扫描框中心的块
                val finalOutcome = when {
                    centerOutcome is ParseOutcome.Success && centerOutcome.number.hasExtension -> centerOutcome
                    roiCombinedOutcome is ParseOutcome.Success && roiCombinedOutcome.number.hasExtension -> roiCombinedOutcome
                    fullOutcome is ParseOutcome.Success && fullOutcome.number.hasExtension -> fullOutcome
                    centerOutcome is ParseOutcome.Diagnostic && centerOutcome.fallbackCandidate?.hasExtension == true -> centerOutcome
                    roiCombinedOutcome is ParseOutcome.Diagnostic && roiCombinedOutcome.fallbackCandidate?.hasExtension == true -> roiCombinedOutcome
                    fullOutcome is ParseOutcome.Diagnostic && fullOutcome.fallbackCandidate?.hasExtension == true -> fullOutcome
                    centerOutcome is ParseOutcome.Success -> centerOutcome
                    roiCombinedOutcome is ParseOutcome.Success -> roiCombinedOutcome
                    fullOutcome is ParseOutcome.Success -> fullOutcome
                    roiCombinedOutcome is ParseOutcome.Diagnostic -> roiCombinedOutcome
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

    /**
     * 按距离中心由近到远逐块检测，优先返回离中心最近的完整分机号，其次是离中心最近的普通手机号。
     */
    private fun pickBestOutcomeFromBlocks(
        blockTexts: List<String>,
        config: ExtConfig
    ): ParseOutcome {
        var firstPlainSuccess: ParseOutcome.Success? = null
        var firstExtDiagnostic: ParseOutcome.Diagnostic? = null
        for (text in blockTexts) {
            val outcome = NumberParser.analyze(text, config)
            if (outcome is ParseOutcome.Success) {
                if (outcome.number.hasExtension) return outcome
                if (firstPlainSuccess == null) firstPlainSuccess = outcome
            } else if (outcome is ParseOutcome.Diagnostic &&
                outcome.fallbackCandidate?.hasExtension == true &&
                firstExtDiagnostic == null
            ) {
                firstExtDiagnostic = outcome
            }
        }
        return firstExtDiagnostic ?: firstPlainSuccess ?: ParseOutcome.Empty
    }

    private fun onMultiCandidatesDetected(candidates: List<ParsedNumber>) {
        if (candidates == lastMultiCandidates) {
            consecutiveMultiHits++
        } else {
            lastMultiCandidates = candidates
            consecutiveMultiHits = 1
        }

        if (consecutiveMultiHits >= 2 && !isLocked) {
            isLocked = true
            lockedNumber = null
            fallbackDialCandidate = null
            currentDiagnostic = null
            runOnUiThread {
                vibrateShort()
                binding.scanOverlay.setState(ScanState.LOCKED)
                updateLastDialedBanner()
                showMultiNumberBottomSheet(candidates)
            }
        }
    }

    private fun showMultiNumberBottomSheet(candidates: List<ParsedNumber>) {
        multiNumberSheet?.dismiss()
        val dialog = BottomSheetDialog(this)
        val sheetBinding = BottomSheetMultiNumbersBinding.inflate(layoutInflater)
        dialog.setContentView(sheetBinding.root)

        sheetBinding.tvMultiTitle.text = "检测到 ${candidates.size} 个号码，请选择拨打"
        var actionTaken = false

        sheetBinding.btnMultiRescan.setOnClickListener {
            actionTaken = true
            dialog.dismiss()
            resetScan(bufferMs = 600L)
        }

        val now = System.currentTimeMillis()
        sheetBinding.containerMultiNumbers.removeAllViews()
        for (item in candidates) {
            val itemBinding = ItemMultiNumberBinding.inflate(
                layoutInflater,
                sheetBinding.containerMultiNumbers,
                false
            )
            itemBinding.tvMultiPhone.text = item.phone
            itemBinding.tvMultiExt.text = item.badgeText()

            val lastTs = historyStore.findLastDialTimestamp(item)
            val elapsedMs = if (lastTs != null) now - lastTs else null
            if (elapsedMs != null && elapsedMs < REPEAT_COOLDOWN_MS) {
                itemBinding.tvMultiSub.text = "⚠ ${formatElapsed(elapsedMs)}刚刚拨打过 · ${item.dialReadable(currentMode)}"
                itemBinding.tvMultiSub.setTextColor(ContextCompat.getColor(this, R.color.status_warning))
            } else {
                itemBinding.tvMultiSub.text = "实际拨号：${item.dialReadable(currentMode)}"
                itemBinding.tvMultiSub.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            }

            itemBinding.layoutMultiText.setOnClickListener {
                actionTaken = true
                dialog.dismiss()
                openInSystemDialer(item)
                resetScan(bufferMs = 600L)
            }

            itemBinding.btnMultiDial.setOnClickListener {
                actionTaken = true
                dialog.dismiss()
                dialNumber(item)
            }

            sheetBinding.containerMultiNumbers.addView(itemBinding.root)
        }

        dialog.setOnDismissListener {
            if (!actionTaken && isLocked && lockedNumber == null) {
                resetScan(bufferMs = 600L)
            }
        }

        multiNumberSheet = dialog
        dialog.show()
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
                binding.tvDialPreview.text = "点号码去拨号盘修改 · ${number.dialReadable(currentMode)}"
                binding.tvDialPreview.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            } else {
                binding.tvStatusLabel.text = if (number.hasExtension) "已识别分机号码" else "已识别普通手机号"
                binding.tvStatusLabel.setTextColor(ContextCompat.getColor(this, R.color.status_green))
                binding.tvResultPhone.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
                binding.tvDialPreview.text = "点号码去拨号盘修改 · ${number.dialReadable(currentMode)}"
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
        lastMultiCandidates = emptyList()
        consecutiveMultiHits = 0
        plainPhoneFirstSeenMs = 0L
        scanPausedUntilMs = if (bufferMs > 0L) System.currentTimeMillis() + bufferMs else 0L
        binding.scanOverlay.setState(ScanState.SCANNING)
        updateResultUi()
        updateLastDialedBanner()
    }

    /**
     * 仅跳转到系统原生拨号盘并填入号码，方便用户自行修改个别数字后再拨打。
     */
    private fun openInSystemDialer(number: ParsedNumber, mode: DialMode = currentMode) {
        val uri = Uri.parse(number.toTelUriString(mode))
        try {
            startActivity(Intent(Intent.ACTION_DIAL, uri))
        } catch (e: Exception) {
            Toast.makeText(this, "无法打开系统拨号盘：${e.localizedMessage}", Toast.LENGTH_LONG).show()
        }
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
