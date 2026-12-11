package com.extdial.scanner

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import com.extdial.scanner.NumberParser.DialMode
import com.extdial.scanner.NumberParser.ParsedNumber
import com.extdial.scanner.databinding.ActivityMainBinding
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var cameraExecutor: ExecutorService
    private lateinit var textRecognizer: TextRecognizer

    private var camera: Camera? = null
    private var torchEnabled = false

    // 扫描锁定与防抖状态（连续 2 帧一致才锁定，防止 OCR 单帧误读）
    @Volatile
    private var isLocked = false
    private var lastCandidate: ParsedNumber? = null
    private var consecutiveHits = 0
    private var lockedNumber: ParsedNumber? = null

    private var currentMode: DialMode = DialMode.AUTO_4S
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

        restorePreferences()
        setupUi()
        requestNeededPermissions()
    }

    override fun onResume() {
        super.onResume()
        // 拨号结束后回到 App，自动恢复扫描，方便连续扫下一张
        if (isLocked && autoDialEnabled) {
            resetScan()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
        textRecognizer.close()
    }

    private fun restorePreferences() {
        val savedModeName = prefs.getString("dial_mode", DialMode.AUTO_4S.name)
        currentMode = DialMode.entries.firstOrNull { it.name == savedModeName } ?: DialMode.AUTO_4S
        autoDialEnabled = prefs.getBoolean("auto_dial", false)
    }

    private fun setupUi() {
        binding.switchAutoDial.isChecked = autoDialEnabled
        binding.switchAutoDial.setOnCheckedChangeListener { _, isChecked ->
            autoDialEnabled = isChecked
            prefs.edit().putBoolean("auto_dial", isChecked).apply()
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
            resetScan()
        }

        binding.btnDial.setOnClickListener {
            lockedNumber?.let { dialNumber(it) }
        }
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

            val imageAnalysis = ImageAnalysis.Builder()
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
            } catch (e: Exception) {
                Toast.makeText(this, "相机启动失败：${e.localizedMessage}", Toast.LENGTH_LONG).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    @OptIn(ExperimentalGetImage::class)
    private fun processImageProxy(imageProxy: ImageProxy) {
        if (isLocked) {
            imageProxy.close()
            return
        }

        val mediaImage = imageProxy.image
        if (mediaImage == null) {
            imageProxy.close()
            return
        }

        val rotation = imageProxy.imageInfo.rotationDegrees
        val inputImage = InputImage.fromMediaImage(mediaImage, rotation)
        // 计算旋转后的画面高度，只优先关注画面中间扫描区域（22% ~ 68%）的文字，避免误扫上下杂乱数字
        val uprightHeight = if (rotation == 90 || rotation == 270) {
            imageProxy.width
        } else {
            imageProxy.height
        }

        textRecognizer.process(inputImage)
            .addOnSuccessListener { visionText ->
                val minY = (uprightHeight * 0.22f).toInt()
                val maxY = (uprightHeight * 0.68f).toInt()

                val roiText = visionText.textBlocks
                    .filter { block ->
                        val box = block.boundingBox ?: return@filter true
                        val centerY = box.centerY()
                        centerY in minY..maxY
                    }
                    .sortedBy { it.boundingBox?.top ?: 0 }
                    .joinToString(" ") { it.text }

                val parsed = NumberParser.parse(roiText) ?: NumberParser.parse(visionText.text)
                if (parsed != null) {
                    onCandidateDetected(parsed)
                }
            }
            .addOnCompleteListener {
                imageProxy.close()
            }
    }

    private fun onCandidateDetected(candidate: ParsedNumber) {
        if (candidate == lastCandidate) {
            consecutiveHits++
        } else {
            lastCandidate = candidate
            consecutiveHits = 1
        }

        // 连续 2 帧识别结果完全一致，锁定号码
        if (consecutiveHits >= 2 && !isLocked) {
            isLocked = true
            lockedNumber = candidate
            runOnUiThread {
                vibrateShort()
                binding.scanOverlay.setLocked(true)
                updateResultUi()
                if (autoDialEnabled) {
                    dialNumber(candidate)
                }
            }
        }
    }

    private fun updateResultUi() {
        val number = lockedNumber
        if (number == null) {
            binding.tvResult.setText(R.string.status_scanning)
            binding.tvDialPreview.visibility = View.GONE
            binding.btnRescan.visibility = View.GONE
            binding.btnDial.isEnabled = false
        } else {
            binding.tvResult.text = number.displayText()
            binding.tvDialPreview.text = "实际拨号：${number.dialReadable(currentMode)}"
            binding.tvDialPreview.visibility = View.VISIBLE
            binding.btnRescan.visibility = View.VISIBLE
            binding.btnDial.isEnabled = true
        }
    }

    private fun resetScan() {
        isLocked = false
        lockedNumber = null
        lastCandidate = null
        consecutiveHits = 0
        binding.scanOverlay.setLocked(false)
        updateResultUi()
    }

    private fun dialNumber(number: ParsedNumber) {
        val uri = Uri.parse(number.toTelUriString(currentMode))
        val hasCallPermission = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CALL_PHONE
        ) == PackageManager.PERMISSION_GRANTED

        val action = if (hasCallPermission) Intent.ACTION_CALL else Intent.ACTION_DIAL
        try {
            startActivity(Intent(action, uri))
        } catch (e: Exception) {
            Toast.makeText(this, "拨号失败：${e.localizedMessage}", Toast.LENGTH_LONG).show()
        }
    }

    private fun vibrateShort() {
        val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val manager = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            manager.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(VibrationEffect.createOneShot(60, VibrationEffect.DEFAULT_AMPLITUDE))
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(60)
        }
    }
}
