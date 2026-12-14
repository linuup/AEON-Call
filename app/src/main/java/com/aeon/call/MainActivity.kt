package com.aeon.call

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.RectF
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.Size
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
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
import com.google.mlkit.vision.text.Text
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
        // 直拨静默拦截检测超时（毫秒）：若超过该时间未离开前台，自动降级为跳转系统拨号盘
        private const val CALL_FALLBACK_TIMEOUT_MS = 650L
        // OCR 分析帧间隔节流（毫秒），降低发热耗电同时保持流畅
        private const val ANALYZE_INTERVAL_MS = 150L
        // 诊断提示刷新防抖间隔（毫秒），防止画面微动导致文字频繁闪烁
        private const val DIAGNOSTIC_UPDATE_INTERVAL_MS = 500L
        // 普通手机号（无分机）必须稳定持续的最短时间（毫秒），给分机号绝对优先权
        private const val PLAIN_PHONE_CONFIRM_MS = 1100L
        // 非阻塞重复提醒防连震间隔（毫秒），对着同一张旧纸时不持续狂震
        private const val REPEAT_VIBRATE_COOLDOWN_MS = 3000L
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

    private val voteConsensus = VoteConsensus(plainConfirmMs = PLAIN_PHONE_CONFIRM_MS)
    private var lastMultiCandidates: List<ParsedNumber> = emptyList()
    private var consecutiveMultiHits = 0
    private var lockedNumber: ParsedNumber? = null
    private var fallbackDialCandidate: ParsedNumber? = null
    private var currentDiagnostic: String? = null
    private var lastRepeatVibrateMs = 0L
    private var activeRepeatBannerNumber: ParsedNumber? = null

    private var justDialed = false
    private var pendingDirectCallCheck = false
    private var minimizeOnStop = false
    private var pendingCallNumber: ParsedNumber? = null
    private var pendingCallMode: DialMode = DialMode.AUTO_4S
    private var silentBlockCount = 0
    private var preferDialerOnly = false
    private var lastDialBannerDismissed = false
    private var historySheet: BottomSheetDialog? = null
    private var multiNumberSheet: BottomSheetDialog? = null
    private var toneGenerator: ToneGenerator? = null

    private val callFallbackRunnable = Runnable {
        if (pendingDirectCallCheck && !isFinishing) {
            pendingDirectCallCheck = false
            minimizeOnStop = false
            val target = pendingCallNumber
            val mode = pendingCallMode
            pendingCallNumber = null
            if (target != null) {
                silentBlockCount++
                if (silentBlockCount >= 2 && !preferDialerOnly) {
                    preferDialerOnly = true
                    prefs.edit().putBoolean("prefer_dialer_only", true).apply()
                    Toast.makeText(
                        this,
                        "检测到当前系统限制直拨分机，已自动切换为跳转拨号盘模式",
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    Toast.makeText(
                        this,
                        "系统限制直拨分机，已自动为您填入拨号盘",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                launchSystemDialerWithFallback(target, mode)
            }
        }
    }

    private var currentMode: DialMode = DialMode.AUTO_4S
    private var extConfig: ExtConfig = ExtConfig(digits = 0, appendHash = true)
    private var autoDialEnabled = false

    private val prefs by lazy { getSharedPreferences("ext_dial_prefs", Context.MODE_PRIVATE) }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (result[Manifest.permission.CAMERA] == true) {
            startCamera()
        } else {
            showCameraPermissionGuideDialog()
        }
    }

    private fun showCameraPermissionGuideDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle("需要相机权限")
            .setMessage("AEON-Call 需要使用摄像头离线识别小票与面单上的号码。请在系统设置中开启相机权限。")
            .setNegativeButton("暂不开启", null)
            .setPositiveButton("去设置开启") { _, _ ->
                try {
                    val intent = Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", packageName, null)
                    )
                    startActivity(intent)
                } catch (_: Exception) {
                    Toast.makeText(this, "请在系统设置中手动开启相机权限", Toast.LENGTH_LONG).show()
                }
            }
            .show()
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
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            val safeTop = maxOf(sysBars.top, cutout.top)
            binding.topBar.setPadding(
                binding.topBar.paddingLeft,
                baseTopPad + safeTop,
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
        minimizeOnStop = false
        updateHistoryButtonBadge()
        if (justDialed) {
            justDialed = false
            resetScan(bufferMs = RESUME_BUFFER_MS)
        }
        updateLastDialedBanner()
        if (!isIdlePaused) {
            resetIdleTimer()
            val hasCameraPerm = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED
            if (camera == null && hasCameraPerm) {
                startCamera()
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // 小窗或双卡选卡弹窗弹出时会立即失去窗口焦点，说明系统已响应，取消降级定时器
        if (!hasFocus && pendingDirectCallCheck) {
            pendingDirectCallCheck = false
            pendingCallNumber = null
            idleHandler.removeCallbacks(callFallbackRunnable)
        }
    }

    override fun onPause() {
        super.onPause()
        idleHandler.removeCallbacks(idlePauseRunnable)
        // 成功切离前台：说明系统拨号/选卡界面已正常拉起，取消静默拦截降级定时器
        if (pendingDirectCallCheck) {
            pendingDirectCallCheck = false
            pendingCallNumber = null
            idleHandler.removeCallbacks(callFallbackRunnable)
        }
    }

    override fun onStop() {
        super.onStop()
        // 仅在系统通话界面已完全覆盖前台后才安全退后台，绝不抢在双卡选卡弹窗前打断
        if (minimizeOnStop) {
            minimizeOnStop = false
            moveTaskToBack(true)
        }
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
        idleHandler.removeCallbacks(callFallbackRunnable)
        historySheet?.dismiss()
        multiNumberSheet?.dismiss()
        toneGenerator?.release()
        toneGenerator = null
        cameraProviderRef?.unbindAll()
        cameraExecutor.shutdown()
        textRecognizer.close()
    }

    private fun restorePreferences() {
        val savedModeName = prefs.getString("dial_mode", DialMode.AUTO_4S.name)
        currentMode = DialMode.entries.firstOrNull { it.name == savedModeName } ?: DialMode.AUTO_4S
        autoDialEnabled = prefs.getBoolean("auto_dial", false)
        // 默认 0（不限 2~6 位），开箱同时兼容 3 位与 4 位分机号
        val savedDigits = prefs.getInt("ext_digits", 0)
        val savedHash = prefs.getBoolean("ext_append_hash", true)
        preferDialerOnly = prefs.getBoolean("prefer_dialer_only", false)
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
            activeRepeatBannerNumber = null
            binding.cardLastDialed.visibility = View.GONE
        }

        binding.btnLastRedial.setOnClickListener {
            val repeatTarget = activeRepeatBannerNumber
            if (repeatTarget != null) {
                activeRepeatBannerNumber = null
                dialNumber(repeatTarget, currentMode)
                return@setOnClickListener
            }
            val latest = historyStore.getRecords().firstOrNull() ?: return@setOnClickListener
            dialNumber(latest.toParsedNumber(), latest.dialMode())
        }
    }

    private fun showAboutDialog() {
        val authorUrl = "https://github.com/linuup/"
        MaterialAlertDialogBuilder(this)
            .setTitle("关于 AEON-Call")
            .setMessage(
                "版本：v2.3.3\n" +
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
        dialogBinding.switchPreferDialerOnly.isChecked = preferDialerOnly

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
                val dialerOnly = dialogBinding.switchPreferDialerOnly.isChecked
                extConfig = ExtConfig(digits = digits, appendHash = appendHash)
                currentMode = mode
                preferDialerOnly = dialerOnly
                if (!dialerOnly) {
                    silentBlockCount = 0
                }
                prefs.edit()
                    .putInt("ext_digits", digits)
                    .putBoolean("ext_append_hash", appendHash)
                    .putString("dial_mode", mode.name)
                    .putBoolean("prefer_dialer_only", dialerOnly)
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
                if (isLocked && lockedNumber != null) {
                    // 单手快捷：锁定时轻点相机画面任意处直接重扫
                    resetScan(bufferMs = 350L)
                } else {
                    focusAtPoint(event.x, event.y)
                }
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
        activeRepeatBannerNumber = null
        binding.tvLastDialLabel.text = "上次($timeText)"
        binding.tvLastDialLabel.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
        binding.tvLastDialNumber.text = latest.toParsedNumber().displayText()
        binding.btnLastRedial.text = getString(R.string.history_redial)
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

            // 提升分析分辨率至 1080p，显著增强热敏小票细小数字与断针笔画识别率
            val resolutionSelector = ResolutionSelector.Builder()
                .setResolutionStrategy(
                    ResolutionStrategy(
                        Size(1920, 1080),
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
                // 压低约 -0.5EV 曝光补偿，从硬件源头压住热敏白纸强光过曝，让淡墨字迹更实
                camera?.let { applyThermalExposureCompensation(it) }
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

    /**
     * 针对热敏白纸强光反光场景，自动微压约 -0.5EV 曝光，防止淡墨笔画被过曝吃掉。
     */
    private fun applyThermalExposureCompensation(cam: Camera) {
        try {
            val state = cam.cameraInfo.exposureState
            if (!state.isExposureCompensationSupported) return
            val stepEv = state.exposureCompensationStep.toFloat()
            if (stepEv <= 0f) return
            val targetIdx = Math.round(-0.5f / stepEv)
                .coerceIn(state.exposureCompensationRange.lower, state.exposureCompensationRange.upper)
            cam.cameraControl.setExposureCompensationIndex(targetIdx)
        } catch (_: Exception) {
            // 忽略不支持的设备
        }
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
        val uprightWidth = if (rotation == 90 || rotation == 270) {
            imageProxy.height
        } else {
            imageProxy.width
        }
        val uprightHeight = if (rotation == 90 || rotation == 270) {
            imageProxy.width
        } else {
            imageProxy.height
        }
        val centerRatio = binding.scanOverlay.getScanCenterYRatio()
        val config = extConfig

        // 通道 1（快通道）：回调显式指定在 cameraExecutor 后台线程运行，绝不阻塞 UI 主线程
        textRecognizer.process(inputImage)
            .addOnSuccessListener(cameraExecutor) { visionText ->
                val fastEval = evaluateVisionText(
                    visionText,
                    uprightWidth,
                    uprightHeight,
                    centerRatio,
                    config
                )

                // 快通道已拿到多号码或完整分机号，直接采用并立即释放帧
                if (fastEval.multiNumbers.size >= 2) {
                    imageProxy.close()
                    onMultiCandidatesDetected(fastEval.multiNumbers)
                    return@addOnSuccessListener
                }
                if (fastEval.outcome is ParseOutcome.Success && fastEval.outcome.number.hasExtension) {
                    imageProxy.close()
                    onCandidateDetected(
                        candidate = fastEval.outcome.number,
                        confidence = fastEval.confidence,
                        highlightRect = fastEval.highlightNormRect
                    )
                    return@addOnSuccessListener
                }

                // 通道 2（热敏增强通道）：在关闭 imageProxy 前同步提取 ROI 增强图，随后立刻释放帧
                val enhancedBitmap = if (!isLocked) {
                    ThermalImageEnhancer.extractEnhancedRoiBitmap(
                        imageProxy = imageProxy,
                        centerYRatio = centerRatio,
                        halfHeightRatio = 0.28f
                    )
                } else {
                    null
                }
                imageProxy.close()

                if (enhancedBitmap == null) {
                    dispatchSingleOutcome(fastEval.outcome, fastEval.confidence, fastEval.highlightNormRect)
                    return@addOnSuccessListener
                }

                textRecognizer.process(InputImage.fromBitmap(enhancedBitmap, 0))
                    .addOnSuccessListener(cameraExecutor) { enhancedText ->
                        val enhancedLines = extractAllLines(enhancedText)
                        val enhancedReadingText = buildReadingOrderText(enhancedLines)
                        val enhancedMulti = NumberParser.parseAll(enhancedReadingText, config)
                        if (enhancedMulti.size >= 2) {
                            onMultiCandidatesDetected(enhancedMulti)
                            return@addOnSuccessListener
                        }
                        val enhancedOutcome = NumberParser.analyze(enhancedReadingText, config)
                        val enhancedConf = if (enhancedOutcome is ParseOutcome.Success) {
                            estimateConfidenceForNumber(enhancedLines, enhancedOutcome.number)
                        } else {
                            0.80f
                        }
                        val chosen = chooseBetterOutcome(fastEval.outcome, enhancedOutcome)
                        val useFast = chosen === fastEval.outcome
                        dispatchSingleOutcome(
                            outcome = chosen,
                            confidence = if (useFast) fastEval.confidence else enhancedConf,
                            highlightRect = if (useFast) fastEval.highlightNormRect else null
                        )
                    }
                    .addOnFailureListener {
                        dispatchSingleOutcome(fastEval.outcome, fastEval.confidence, fastEval.highlightNormRect)
                    }
                    .addOnCompleteListener {
                        enhancedBitmap.recycle()
                    }
            }
            .addOnFailureListener {
                imageProxy.close()
            }
            .addOnCanceledListener {
                imageProxy.close()
            }
    }

    private data class FrameEvaluation(
        val multiNumbers: List<ParsedNumber>,
        val outcome: ParseOutcome,
        val confidence: Float = 0.80f,
        val highlightNormRect: RectF? = null
    )

    private fun evaluateVisionText(
        visionText: Text,
        uprightWidth: Int,
        uprightHeight: Int,
        centerRatio: Float,
        config: ExtConfig
    ): FrameEvaluation {
        val minY = (uprightHeight * (centerRatio - 0.26f).coerceAtLeast(0.04f)).toInt()
        val maxY = (uprightHeight * (centerRatio + 0.26f).coerceAtMost(0.96f)).toInt()
        val targetCenterY = (uprightHeight * centerRatio).toInt()

        val allLines = extractAllLines(visionText)
        val roiLines = allLines.filter { line ->
            val box = line.boundingBox ?: return@filter true
            box.centerY() in minY..maxY
        }

        // 严格按自然阅读顺序（从上到下、同行从左到右）拼接，彻底解决“转 + 换行分机号”顺序错乱问题
        val roiReadingText = buildReadingOrderText(roiLines)
        val fullReadingText = buildReadingOrderText(allLines)

        val roiAllNumbers = NumberParser.parseAll(roiReadingText, config)
        if (roiAllNumbers.size >= 2) {
            return FrameEvaluation(roiAllNumbers, ParseOutcome.Empty)
        }

        val centerSortedBlocks = visionText.textBlocks
            .filter { block ->
                val box = block.boundingBox ?: return@filter true
                box.centerY() in minY..maxY
            }
            .sortedBy { block ->
                val cy = block.boundingBox?.centerY() ?: targetCenterY
                kotlin.math.abs(cy - targetCenterY)
            }

        val centerOutcome = pickBestOutcomeFromBlocks(centerSortedBlocks.map { it.text }, config)
        val roiOutcome = NumberParser.analyze(roiReadingText, config)
        val fullOutcome = NumberParser.analyze(fullReadingText, config)

        val bestOutcome = when {
            roiOutcome is ParseOutcome.Success && roiOutcome.number.hasExtension -> roiOutcome
            centerOutcome is ParseOutcome.Success && centerOutcome.number.hasExtension -> centerOutcome
            fullOutcome is ParseOutcome.Success && fullOutcome.number.hasExtension -> fullOutcome
            roiOutcome is ParseOutcome.Diagnostic && roiOutcome.fallbackCandidate?.hasExtension == true -> roiOutcome
            fullOutcome is ParseOutcome.Diagnostic && fullOutcome.fallbackCandidate?.hasExtension == true -> fullOutcome
            centerOutcome is ParseOutcome.Success -> centerOutcome
            roiOutcome is ParseOutcome.Success -> roiOutcome
            fullOutcome is ParseOutcome.Success -> fullOutcome
            roiOutcome is ParseOutcome.Diagnostic -> roiOutcome
            else -> fullOutcome
        }

        val highlightRect = if (bestOutcome is ParseOutcome.Success && uprightWidth > 0 && uprightHeight > 0) {
            findHighlightRectForNumber(allLines, bestOutcome.number, uprightWidth, uprightHeight)
        } else {
            null
        }
        val confidence = if (bestOutcome is ParseOutcome.Success) {
            estimateConfidenceForNumber(allLines, bestOutcome.number)
        } else {
            0.80f
        }
        return FrameEvaluation(emptyList(), bestOutcome, confidence, highlightRect)
    }

    /**
     * 读取 ML Kit 匹配行的真实置信度（0f..1f），供加权投票与低置信度糊帧过滤使用。
     */
    private fun estimateConfidenceForNumber(lines: List<Text.Line>, number: ParsedNumber): Float {
        val phoneTail = number.phone.takeLast(6)
        val ext = number.ext
        val confs = lines.mapNotNull { line ->
            val digitsOnly = line.text.filter { it.isDigit() }
            val matched = digitsOnly.contains(phoneTail) || (ext != null && digitsOnly.contains(ext))
            if (matched && line.confidence > 0.01f) line.confidence else null
        }
        if (confs.isEmpty()) return 0.82f
        return confs.average().toFloat().coerceIn(0f, 1f)
    }

    private fun findHighlightRectForNumber(
        lines: List<Text.Line>,
        number: ParsedNumber,
        imgW: Int,
        imgH: Int
    ): RectF? {
        val phoneTail = number.phone.takeLast(6)
        val ext = number.ext
        val matchedBoxes = lines.mapNotNull { line ->
            val digitsOnly = line.text.filter { it.isDigit() }
            val matchPhone = digitsOnly.contains(phoneTail)
            val matchExt = ext != null && digitsOnly.contains(ext)
            if (matchPhone || matchExt) line.boundingBox else null
        }
        if (matchedBoxes.isEmpty()) return null
        val unionLeft = matchedBoxes.minOf { it.left }.toFloat() / imgW
        val unionTop = matchedBoxes.minOf { it.top }.toFloat() / imgH
        val unionRight = matchedBoxes.maxOf { it.right }.toFloat() / imgW
        val unionBottom = matchedBoxes.maxOf { it.bottom }.toFloat() / imgH
        return RectF(
            unionLeft.coerceIn(0f, 1f),
            unionTop.coerceIn(0f, 1f),
            unionRight.coerceIn(0f, 1f),
            unionBottom.coerceIn(0f, 1f)
        )
    }

    private fun extractAllLines(visionText: Text): List<Text.Line> {
        val lines = ArrayList<Text.Line>()
        for (block in visionText.textBlocks) {
            lines.addAll(block.lines)
        }
        return lines
    }

    /**
     * 按几何坐标把 OCR 行严格排成自然阅读顺序：
     * 垂直中心差小于平均行高 50% 的归为同一行（按 left 从左到右），不同行按 top 从上到下。
     */
    private fun buildReadingOrderText(lines: List<Text.Line>): String {
        if (lines.isEmpty()) return ""
        val validLines = lines.sortedBy { it.boundingBox?.top ?: 0 }
        val avgHeight = validLines
            .mapNotNull { it.boundingBox?.height()?.takeIf { h -> h > 0 } }
            .average()
            .takeIf { !it.isNaN() && it > 0.0 } ?: 32.0
        val sameRowThreshold = avgHeight * 0.5

        val rows = mutableListOf<MutableList<Text.Line>>()
        for (line in validLines) {
            val cy = line.boundingBox?.centerY()?.toDouble()
            val targetRow = if (cy != null) {
                rows.firstOrNull { row ->
                    val refCy = row.first().boundingBox?.centerY()?.toDouble() ?: return@firstOrNull false
                    kotlin.math.abs(cy - refCy) <= sameRowThreshold
                }
            } else {
                null
            }
            if (targetRow != null) {
                targetRow.add(line)
            } else {
                rows.add(mutableListOf(line))
            }
        }

        return rows
            .sortedBy { row -> row.minOf { it.boundingBox?.top ?: 0 } }
            .joinToString("\n") { row ->
                row.sortedBy { it.boundingBox?.left ?: 0 }
                    .joinToString(" ") { it.text }
            }
    }

    private fun chooseBetterOutcome(first: ParseOutcome, second: ParseOutcome): ParseOutcome {
        return when {
            second is ParseOutcome.Success && second.number.hasExtension -> second
            first is ParseOutcome.Success && first.number.hasExtension -> first
            second is ParseOutcome.Success -> second
            first is ParseOutcome.Success -> first
            second is ParseOutcome.Diagnostic && second.fallbackCandidate != null -> second
            first is ParseOutcome.Diagnostic && first.fallbackCandidate != null -> first
            second is ParseOutcome.Diagnostic -> second
            else -> first
        }
    }

    private fun dispatchSingleOutcome(
        outcome: ParseOutcome,
        confidence: Float = 0.80f,
        highlightRect: RectF? = null
    ) {
        when (outcome) {
            is ParseOutcome.Success -> onCandidateDetected(outcome.number, confidence, highlightRect)
            is ParseOutcome.Diagnostic -> onDiagnosticHint(
                reason = outcome.reason,
                fallback = outcome.fallbackCandidate
            )
            is ParseOutcome.Empty -> onDiagnosticHint(reason = null, fallback = null)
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
                playScanSuccessBeep()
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
                binding.scanOverlay.setState(ScanState.SCANNING)
                updateResultUi()
            }
        }
    }

    private fun onCandidateDetected(
        candidate: ParsedNumber,
        confidence: Float = 0.80f,
        highlightRect: RectF? = null
    ) {
        val now = System.currentTimeMillis()
        if (!candidate.hasExtension) {
            fallbackDialCandidate = candidate
            if (now - lastDiagnosticTimeMs >= 300L) {
                lastDiagnosticTimeMs = now
                currentDiagnostic = "已识别主号 ${candidate.phone}，等待确认有无分机（可直接点拨打）"
                runOnUiThread { if (!isLocked) updateResultUi() }
            }
        }

        val consensusNumber = voteConsensus.submit(candidate, confidence, now) ?: return
        if (isLocked) return

        val lastDialTime = historyStore.findLastDialTimestamp(consensusNumber)
        val elapsedMs = if (lastDialTime != null) now - lastDialTime else null
        val isRecentRepeat = elapsedMs != null && elapsedMs < REPEAT_COOLDOWN_MS

        if (isRecentRepeat && elapsedMs != null) {
            // 非阻塞重复提醒：绝不弹窗、绝不锁死相机！直接移开扫下一张单即可继续，想重拨点底部浮条即可
            val agoText = formatElapsed(elapsedMs)
            voteConsensus.reset()
            runOnUiThread {
                if (!isLocked) {
                    showNonBlockingRepeatHint(consensusNumber, agoText, highlightRect)
                }
            }
            return
        }

        // 正常新号码锁定
        isLocked = true
        lockedNumber = consensusNumber
        fallbackDialCandidate = null
        currentDiagnostic = null
        activeRepeatBannerNumber = null
        voteConsensus.reset()

        runOnUiThread {
            vibrateShort()
            playScanSuccessBeep()
            binding.scanOverlay.setState(ScanState.LOCKED)
            binding.scanOverlay.setHighlightRect(highlightRect)
            updateResultUi()
            updateLastDialedBanner()
            if (autoDialEnabled) {
                dialNumber(consensusNumber)
            }
        }
    }

    /**
     * 非阻塞式重复号码提醒：不锁死相机、不弹模态框。
     * 用户移开镜头扫新单即可无缝继续；如果确实要重拨，点浮条上的「仍要重拨」即可。
     */
    private fun showNonBlockingRepeatHint(
        number: ParsedNumber,
        agoText: String,
        highlightRect: RectF?
    ) {
        val now = System.currentTimeMillis()
        if (now - lastRepeatVibrateMs >= REPEAT_VIBRATE_COOLDOWN_MS) {
            lastRepeatVibrateMs = now
            vibrateDoubleWarning()
        }
        activeRepeatBannerNumber = number
        lastDialBannerDismissed = false
        binding.tvLastDialLabel.text = "⚠ 刚打过($agoText)"
        binding.tvLastDialLabel.setTextColor(ContextCompat.getColor(this, R.color.status_warning))
        binding.tvLastDialNumber.text = number.displayText()
        binding.btnLastRedial.text = "仍要重拨"
        binding.cardLastDialed.visibility = View.VISIBLE

        binding.tvStatusLabel.text = "已跳过刚拨过的号码 · 对准新单继续扫"
        binding.tvStatusLabel.setTextColor(ContextCompat.getColor(this, R.color.status_warning))
        binding.scanOverlay.setState(ScanState.DUPLICATE_WARNING)
        binding.scanOverlay.setHighlightRect(highlightRect)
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
                binding.tvResultPhone.text = formatPhoneGrouped(fallback.phone)
                binding.tvResultPhone.textSize = 18f
                binding.tvResultPhone.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
                binding.tvResultExt.text = fallback.badgeText()
                binding.tvResultExt.textSize = 14f
                binding.tvResultExt.visibility = View.VISIBLE
                binding.layoutBottomActions.visibility = View.VISIBLE
                binding.btnRescan.visibility = View.GONE
                binding.btnDial.isEnabled = true
            } else {
                binding.tvResultPhone.setText(R.string.status_scanning)
                binding.tvResultPhone.textSize = 15f
                binding.tvResultPhone.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
                binding.tvResultExt.visibility = View.GONE
                binding.layoutBottomActions.visibility = View.GONE
                binding.btnDial.isEnabled = false
            }

            val diag = currentDiagnostic
            if (diag != null) {
                binding.tvDialPreview.text = "分析：$diag"
                binding.tvDialPreview.setTextColor(ContextCompat.getColor(this, R.color.status_warning))
                binding.tvDialPreview.visibility = View.VISIBLE
            } else {
                binding.tvDialPreview.visibility = View.GONE
            }
        } else {
            // 识别锁定：底部号码自动放大为 21sp 3-4-4 分段大字 + 醒目分机徽章，大拇指按钮紧贴底边展开
            binding.tvResultPhone.text = formatPhoneGrouped(number.phone)
            binding.tvResultPhone.textSize = 21f
            binding.tvResultPhone.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
            binding.tvResultExt.text = number.badgeText()
            binding.tvResultExt.textSize = 16f
            binding.tvResultExt.visibility = View.VISIBLE

            binding.tvStatusLabel.text = if (number.hasExtension) "✓ 已识别分机号码" else "✓ 已识别普通手机号"
            binding.tvStatusLabel.setTextColor(ContextCompat.getColor(this, R.color.status_green))
            binding.tvDialPreview.text = "点号码去拨号盘修改 · 点画面空白处重扫"
            binding.tvDialPreview.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            binding.tvDialPreview.visibility = View.VISIBLE

            binding.layoutBottomActions.visibility = View.VISIBLE
            binding.btnRescan.visibility = View.VISIBLE
            binding.btnDial.isEnabled = true
        }
    }

    private fun formatPhoneGrouped(phone: String): String {
        val digits = phone.filter { it.isDigit() }
        return if (digits.length == 11) {
            "${digits.substring(0, 3)} ${digits.substring(3, 7)} ${digits.substring(7, 11)}"
        } else {
            digits
        }
    }

    /**
     * 扫码枪式清脆“滴”一声提示音（仅在手机非静音/非纯震动模式时播放）。
     */
    private fun playScanSuccessBeep() {
        try {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (audioManager != null && audioManager.ringerMode != AudioManager.RINGER_MODE_NORMAL) {
                return
            }
            if (toneGenerator == null) {
                toneGenerator = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 85)
            }
            toneGenerator?.startTone(ToneGenerator.TONE_PROP_BEEP, 90)
        } catch (_: Exception) {
            // 某些设备音频占用时静默忽略，不影响震动与拨号
        }
    }

    private fun resetScan(bufferMs: Long = 0L) {
        isLocked = false
        lockedNumber = null
        fallbackDialCandidate = null
        activeRepeatBannerNumber = null
        currentDiagnostic = null
        voteConsensus.reset()
        lastMultiCandidates = emptyList()
        consecutiveMultiHits = 0
        scanPausedUntilMs = if (bufferMs > 0L) System.currentTimeMillis() + bufferMs else 0L
        binding.scanOverlay.setState(ScanState.SCANNING)
        updateResultUi()
        updateLastDialedBanner()
    }

    /**
     * 构造跨品牌兼容的 tel: URI：保留 , ; + * 原样，严格将 # 编码为 %23 防止截断。
     */
    private fun buildCompatibleTelUri(number: ParsedNumber, mode: DialMode): Uri {
        val readable = number.dialReadable(mode)
        return Uri.parse("tel:" + Uri.encode(readable, ",;+*"))
    }

    /**
     * 仅跳转到系统原生拨号盘并填入号码，方便用户自行修改个别数字后再拨打。
     */
    private fun openInSystemDialer(number: ParsedNumber, mode: DialMode = currentMode) {
        launchSystemDialerWithFallback(number, mode)
    }

    /**
     * 拉起系统拨号盘（带多重兜底：若极少数魔改 ROM 拒绝带分机的 tel: URI，则自动复制号码并拉起空拨号盘）。
     */
    private fun launchSystemDialerWithFallback(number: ParsedNumber, mode: DialMode) {
        val uri = buildCompatibleTelUri(number, mode)
        try {
            val dialIntent = Intent(Intent.ACTION_DIAL, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(dialIntent)
            return
        } catch (_: Exception) {
            // 降级尝试不带分机特殊符号的纯主号或空拨号盘 + 剪贴板
        }

        val readable = number.dialReadable(mode)
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("AEON-Call", readable))
            startActivity(Intent(Intent.ACTION_DIAL).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
            Toast.makeText(this, "已复制 $readable，请在拨号盘粘贴拨打", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(this, "无法打开系统拨号盘：${e.localizedMessage}", Toast.LENGTH_LONG).show()
        }
    }

    private fun dialNumber(number: ParsedNumber, mode: DialMode = currentMode) {
        historyStore.addRecord(number, mode)
        lastDialBannerDismissed = false
        updateHistoryButtonBadge()
        justDialed = true
        idleHandler.removeCallbacks(callFallbackRunnable)

        // 拨打后立即清空当前扫描状态，避免二次打开还停留在上一个号码
        resetScan(bufferMs = RESUME_BUFFER_MS)

        val hasCallPermission = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CALL_PHONE
        ) == PackageManager.PERMISSION_GRANTED

        // 1. 用户开启“仅跳转拨号盘”或无直接通话权限：直接稳定跳转系统拨号盘（双卡/ColorOS/realme UI 100% 兼容）
        if (preferDialerOnly || !hasCallPermission) {
            minimizeOnStop = false
            launchSystemDialerWithFallback(number, mode)
            return
        }

        // 2. 智能直拨模式：尝试 ACTION_CALL，并启动 650ms 静默拦截检测
        val uri = buildCompatibleTelUri(number, mode)
        pendingDirectCallCheck = true
        pendingCallNumber = number
        pendingCallMode = mode
        minimizeOnStop = true

        try {
            val callIntent = Intent(Intent.ACTION_CALL, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(callIntent)
            // 若 650ms 内未触发 onPause()/失焦，说明被 realme UI / ColorOS 等安全策略静默拦截，自动降级跳拨号盘
            idleHandler.postDelayed(callFallbackRunnable, CALL_FALLBACK_TIMEOUT_MS)
        } catch (_: Exception) {
            pendingDirectCallCheck = false
            pendingCallNumber = null
            minimizeOnStop = false
            launchSystemDialerWithFallback(number, mode)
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
        try {
            val vibrator = getVibrator()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createOneShot(60, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(60)
            }
        } catch (_: Exception) {
            // 兼容无震动马达设备
        }
    }

    private fun vibrateDoubleWarning() {
        try {
            val vibrator = getVibrator()
            val pattern = longArrayOf(0, 70, 80, 70)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(pattern, -1)
            }
        } catch (_: Exception) {
            // 兼容无震动马达设备
        }
    }
}
