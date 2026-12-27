package com.chess.overlay

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.chess.overlay.databinding.ActivityMainBinding
import com.chess.overlay.review.GameReviewActivity
import com.chess.overlay.review.RecentGamesActivity
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var engine: ChessEngine? = null

    private val requestNotificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ -> }

    private val requestScreenCapture =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val data = result.data
            if (result.resultCode == Activity.RESULT_OK && data != null) {
                val serviceIntent = Intent(this, OverlayService::class.java).apply {
                    putExtra(OverlayService.EXTRA_RESULT_CODE, result.resultCode)
                    putExtra(OverlayService.EXTRA_DATA, data)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(serviceIntent)
                } else {
                    startService(serviceIntent)
                }
                updateOverlayToggleButton(true)
                Toast.makeText(this, "Overlay started! Open any chess app", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Screen capture permission is required to read the board", Toast.LENGTH_SHORT).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySystemBarInsets()
        engine = ChessEngine(applicationContext)

        setupButtons()
        setupTimingMode()
        setupOpeningPicker()
        setupReviewOptions()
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
        OverlayService.onOpeningSelectionChanged = { _, _ ->
            runOnUiThread {
                updateOpeningSummary()
            }
        }
    }

    override fun onStop() {
        super.onStop()
        OverlayService.onServiceStateChanged = null
        OverlayService.onOpeningSelectionChanged = null
    }

    override fun onResume() {
        super.onResume()
        updatePermissionStates()
        updateOpeningSummary()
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
                stopService(Intent(this, OverlayService::class.java))
                updateOverlayToggleButton(false)
                Toast.makeText(this, "Overlay stopped", Toast.LENGTH_SHORT).show()
            } else {
                maybeRequestNotificationPermission()
                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                requestScreenCapture.launch(mpm.createScreenCaptureIntent())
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

            val msg = if (selectedMode == PreferencesManager.TimingMode.BEFORE_TURN) {
                "Set to: Before your turn (Hint mode)"
            } else {
                "Set to: After your turn (Review mode)"
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }

    private fun setupOpeningPicker() {
        updateOpeningSummary()
        binding.btnSelectOpening.setOnClickListener {
            val openings = OpeningBook.ensureLoaded(this)
            val labels = mutableListOf("Free play (Stockfish)")
            for (op in openings) {
                val side = if (op.isForWhite) "White" else "Black"
                labels.add("${op.name} ($side · ${op.variations.size} lines)")
            }

            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("Choose Opening")
                .setItems(labels.toTypedArray()) { _, which ->
                    if (which == 0) {
                        applyOpeningSelection(null, null)
                    } else {
                        val op = openings[which - 1]
                        showVariationPicker(op)
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun showVariationPicker(op: OpeningDefinition) {
        val varLabels = mutableListOf("Auto (Main line + sidelines)")
        for (v in op.variations) {
            val star = if (v.isMain) "★ " else ""
            varLabels.add("$star${v.name}")
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("${op.name} — Variation")
            .setItems(varLabels.toTypedArray()) { _, idx ->
                val variationId = if (idx == 0) null else op.variations[idx - 1].id
                applyOpeningSelection(op.id, variationId)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun applyOpeningSelection(openingId: String?, variationId: String?) {
        val svc = OverlayService.instance
        if (svc != null) {
            svc.setSelectedOpening(openingId, variationId)
        } else {
            PreferencesManager.setSelectedOpening(this, openingId, variationId)
        }
        updateOpeningSummary()
    }

    private fun updateOpeningSummary() {
        val opId = PreferencesManager.getSelectedOpeningId(this)
        val varId = PreferencesManager.getSelectedVariationId(this)
        binding.tvSelectedOpening.text = if (opId.isNullOrBlank()) {
            "Free play (Stockfish)"
        } else {
            val op = OpeningBook.findOpening(this, opId)
            val v = OpeningBook.findVariation(this, opId, varId)
            when {
                op != null && v != null -> "${op.name} · ${v.name}"
                op != null -> "${op.name} (Auto)"
                else -> "Free play (Stockfish)"
            }
        }
    }

    private fun setupReviewOptions() {
        val enabled = PreferencesManager.isReviewEnabled(this)
        binding.switchReviewEnabled.isChecked = enabled
        binding.layoutReviewOptions.visibility = if (enabled) View.VISIBLE else View.GONE

        binding.switchReviewEnabled.setOnCheckedChangeListener { _, isChecked ->
            PreferencesManager.setReviewEnabled(this, isChecked)
            binding.layoutReviewOptions.visibility = if (isChecked) View.VISIBLE else View.GONE
        }

        binding.etChessComUsername.setText(PreferencesManager.getChessComUsername(this))
        binding.etChessComUsername.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                PreferencesManager.setChessComUsername(this@MainActivity, s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        when (PreferencesManager.getReviewSpeed(this)) {
            PreferencesManager.ReviewSpeed.QUICK -> binding.rbSpeedQuick.isChecked = true
            PreferencesManager.ReviewSpeed.BALANCED -> binding.rbSpeedBalanced.isChecked = true
            PreferencesManager.ReviewSpeed.DEEP -> binding.rbSpeedDeep.isChecked = true
        }

        binding.rgReviewSpeed.setOnCheckedChangeListener { _, checkedId ->
            val speed = when (checkedId) {
                R.id.rbSpeedQuick -> PreferencesManager.ReviewSpeed.QUICK
                R.id.rbSpeedDeep -> PreferencesManager.ReviewSpeed.DEEP
                else -> PreferencesManager.ReviewSpeed.BALANCED
            }
            PreferencesManager.setReviewSpeed(this, speed)
        }

        binding.btnReviewLatest.setOnClickListener {
            val username = binding.etChessComUsername.text?.toString()?.trim().orEmpty()
            if (username.isEmpty()) {
                Toast.makeText(this, "Enter your Chess.com username first", Toast.LENGTH_SHORT).show()
                binding.etChessComUsername.requestFocus()
                return@setOnClickListener
            }
            PreferencesManager.setChessComUsername(this, username)
            GameReviewActivity.launchLatest(this, username)
        }

        binding.btnRecentGames.setOnClickListener {
            val username = binding.etChessComUsername.text?.toString()?.trim().orEmpty()
            if (username.isNotEmpty()) {
                PreferencesManager.setChessComUsername(this, username)
            }
            RecentGamesActivity.launch(this)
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

    override fun onDestroy() {
        super.onDestroy()
        engine?.stopEngine()
    }
}
