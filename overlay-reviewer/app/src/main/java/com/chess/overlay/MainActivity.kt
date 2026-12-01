package com.chess.overlay

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.chess.overlay.databinding.ActivityMainBinding
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var engine: ChessEngine? = null

    private val requestNotificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ ->
            // Foreground service works either way; notification just displays status if granted.
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySystemBarInsets()

        engine = ChessEngine(applicationContext)

        setupButtons()
        setupTimingMode()
        checkEngineAsync()
    }

    private fun applySystemBarInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootScrollView) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(insets.left, insets.top, insets.right, insets.bottom)
            windowInsets
        }
    }

    override fun onStart() {
        super.onStart()
        OverlayService.onServiceStateChanged = { running ->
            runOnUiThread {
                updateOverlayToggleButton(running)
            }
        }
    }

    override fun onStop() {
        super.onStop()
        OverlayService.onServiceStateChanged = null
    }

    override fun onResume() {
        super.onResume()
        updatePermissionStates()
    }

    private fun setupButtons() {
        binding.btnGrantOverlay.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
            } else {
                Toast.makeText(this, "Overlay permission already granted", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnGrantAccessibility.setOnClickListener {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            startActivity(intent)
        }

        binding.btnTestEngine.setOnClickListener {
            binding.tvEngineStatus.text = "Evaluating startpos with Stockfish..."
            lifecycleScope.launch {
                val eng = engine ?: return@launch
                val result = eng.findBestMove("rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1", 350)
                if (result != null) {
                    binding.tvEngineStatus.text = "Stockfish 19 ARM64 Ready!\nTest move: ${result.bestMoveUci} (from ${result.from} to ${result.to})"
                } else {
                    binding.tvEngineStatus.text = "Failed to evaluate position."
                }
            }
        }

        binding.btnToggleOverlay.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "Please grant Overlay permission first", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }

            if (OverlayService.instance != null) {
                val intent = Intent(this, OverlayService::class.java)
                stopService(intent)
                updateOverlayToggleButton(false)
                Toast.makeText(this, "Overlay stopped", Toast.LENGTH_SHORT).show()
            } else {
                maybeRequestNotificationPermission()
                val intent = Intent(this, OverlayService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(intent)
                } else {
                    startService(intent)
                }
                updateOverlayToggleButton(true)
                Toast.makeText(this, "Overlay started! Open Chess.com now", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun maybeRequestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun setupTimingMode() {
        val currentMode = PreferencesManager.getTimingMode(this)
        if (currentMode == PreferencesManager.TimingMode.BEFORE_TURN) {
            binding.rbBeforeTurn.isChecked = true
        } else {
            binding.rbAfterTurn.isChecked = true
        }

        binding.rgTimingMode.setOnCheckedChangeListener { _, checkedId ->
            val selectedMode = if (checkedId == R.id.rbBeforeTurn) {
                PreferencesManager.TimingMode.BEFORE_TURN
            } else {
                PreferencesManager.TimingMode.AFTER_TURN
            }

            PreferencesManager.setTimingMode(this, selectedMode)
            OverlayService.instance?.timingMode = selectedMode
            ChessAccessibilityService.instance?.timingMode = selectedMode

            val msg = if (selectedMode == PreferencesManager.TimingMode.BEFORE_TURN) {
                "Set to: Before your turn (Hint mode)"
            } else {
                "Set to: After your turn (Review mode)"
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }

    private fun updatePermissionStates() {
        val hasOverlay = Settings.canDrawOverlays(this)
        binding.tvOverlayStatus.text = if (hasOverlay) {
            "Display over other apps: Granted"
        } else {
            "Display over other apps: Not Granted"
        }
        binding.btnGrantOverlay.isEnabled = !hasOverlay

        val hasA11y = isAccessibilityServiceEnabled(this, ChessAccessibilityService::class.java)
        binding.tvAccessibilityStatus.text = if (hasA11y) {
            "Accessibility Service: Enabled"
        } else {
            "Accessibility Service: Disabled"
        }
        binding.btnGrantAccessibility.isEnabled = !hasA11y

        updateOverlayToggleButton(OverlayService.instance != null)
    }

    private fun updateOverlayToggleButton(running: Boolean) {
        binding.btnToggleOverlay.text = if (running) {
            "Stop Overlay Service"
        } else {
            "Start Overlay Service"
        }
    }

    private fun checkEngineAsync() {
        lifecycleScope.launch {
            val eng = engine ?: return@launch
            val started = eng.startEngine()
            if (started) {
                binding.tvEngineStatus.text = "Stockfish 19 ARM64 Ready (Embedded)"
            } else {
                binding.tvEngineStatus.text = "Stockfish engine could not be initialized."
            }
        }
    }

    private fun isAccessibilityServiceEnabled(context: Context, serviceClass: Class<*>): Boolean {
        val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        val enabledServices = am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_GENERIC)
        for (service in enabledServices) {
            if (service.resolveInfo.serviceInfo.packageName == context.packageName &&
                service.resolveInfo.serviceInfo.name == serviceClass.name
            ) {
                return true
            }
        }
        return false
    }

    override fun onDestroy() {
        super.onDestroy()
        engine?.stopEngine()
    }
}
