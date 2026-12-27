package com.chess.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class OpeningSelectorOverlay(
    private val context: Context,
    private val windowManager: WindowManager
) {
    private enum class ColorFilter { WHITE, BLACK, ALL }

    private var rootView: View? = null
    private var currentFilter: ColorFilter = ColorFilter.WHITE
    private var searchQuery: String = ""
    private val expandedOpeningIds = mutableSetOf<String>()

    @Volatile
    var isShowing: Boolean = false
        private set

    fun show(
        detectedUserIsWhite: Boolean,
        selectedOpeningId: String?,
        selectedVariationId: String?,
        isAssistanceActive: Boolean,
        onSelectOpening: (openingId: String?, variationId: String?) -> Unit,
        onToggleAssistance: () -> Unit,
        onReviewLastGame: (() -> Unit)? = null,
        onDismiss: () -> Unit = {}
    ) {
        dismiss()
        currentFilter = if (detectedUserIsWhite) ColorFilter.WHITE else ColorFilter.BLACK
        searchQuery = ""
        expandedOpeningIds.clear()
        if (!selectedOpeningId.isNullOrBlank()) {
            expandedOpeningIds.add(selectedOpeningId)
        } else if (detectedUserIsWhite) {
            expandedOpeningIds.add("london_system")
        }

        val openings = OpeningBook.ensureLoaded(context)
        val dm = context.resources.displayMetrics
        val density = dm.density
        fun dp(v: Int): Int = (v * density).toInt()

        // Dimmed backdrop
        val backdrop = FrameLayout(context).apply {
            setBackgroundColor(0x99000000.toInt())
            isClickable = true
            isFocusable = true
            setOnClickListener {
                dismiss()
                onDismiss()
            }
        }

        // Card container
        val cardBg = GradientDrawable().apply {
            setColor(0xF51A1F26.toInt())
            cornerRadius = dp(18).toFloat()
            setStroke(dp(1), 0xFF2E3744.toInt())
        }
        val cardWidth = (dm.widthPixels * 0.90f).toInt().coerceAtMost(dp(400))
        val cardMaxHeight = (dm.heightPixels * 0.78f).toInt()

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg
            setPadding(dp(16), dp(14), dp(16), dp(14))
            isClickable = true
        }
        val cardParams = FrameLayout.LayoutParams(
            cardWidth,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        )
        backdrop.addView(card, cardParams)

        // Header
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(context).apply {
            text = "Opening Repertoire"
            setTextColor(Color.WHITE)
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = TextView(context).apply {
            text = "✕"
            setTextColor(0xFF9AA5B4.toInt())
            textSize = 18f
            setPadding(dp(8), dp(4), dp(4), dp(4))
            setOnClickListener {
                dismiss()
                onDismiss()
            }
        }
        header.addView(title)
        header.addView(closeBtn)
        card.addView(header)

        // Subtle status subtitle
        val activeLabel = when {
            !isAssistanceActive -> "Paused — pick an opening or resume below"
            selectedOpeningId.isNullOrBlank() -> "Current: Free play (Stockfish)"
            else -> {
                val op = OpeningBook.findOpening(context, selectedOpeningId)
                val v = OpeningBook.findVariation(context, selectedOpeningId, selectedVariationId)
                if (op != null && v != null) "Current: ${op.name} · ${v.name}"
                else if (op != null) "Current: ${op.name} (Auto)"
                else "Current: Free play"
            }
        }
        val subtitle = TextView(context).apply {
            text = activeLabel
            setTextColor(if (selectedOpeningId != null && isAssistanceActive) 0xFF40C4FF.toInt() else 0xFF9AA5B4.toInt())
            textSize = 12f
            setPadding(0, dp(2), 0, dp(10))
        }
        card.addView(subtitle)

        // Color filter tabs
        val tabRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        val tabWhite = makeTab("White", ::dp)
        val tabBlack = makeTab("Black", ::dp)
        val tabAll = makeTab("All", ::dp)
        tabRow.addView(tabWhite)
        tabRow.addView(makeSpacer(dp(6)))
        tabRow.addView(tabBlack)
        tabRow.addView(makeSpacer(dp(6)))
        tabRow.addView(tabAll)
        card.addView(tabRow)

        // Search input
        val searchBg = GradientDrawable().apply {
            setColor(0xFF10141A.toInt())
            cornerRadius = dp(10).toFloat()
            setStroke(dp(1), 0xFF2E3744.toInt())
        }
        val searchInput = EditText(context).apply {
            hint = "Search openings or variations…"
            setHintTextColor(0xFF6B7785.toInt())
            setTextColor(Color.WHITE)
            textSize = 13f
            background = searchBg
            setPadding(dp(12), dp(8), dp(12), dp(8))
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        card.addView(searchInput)

        // Scrollable opening list
        val scroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (cardMaxHeight - dp(210)).coerceAtLeast(dp(160))
            )
        }
        val listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(listContainer)
        card.addView(scroll)

        fun updateTabs() {
            styleTab(tabWhite, currentFilter == ColorFilter.WHITE, ::dp)
            styleTab(tabBlack, currentFilter == ColorFilter.BLACK, ::dp)
            styleTab(tabAll, currentFilter == ColorFilter.ALL, ::dp)
        }

        fun rebuildList() {
            listContainer.removeAllViews()
            val q = searchQuery.trim().lowercase()

            val filtered = openings.filter { op ->
                val colorOk = when (currentFilter) {
                    ColorFilter.WHITE -> op.isForWhite
                    ColorFilter.BLACK -> !op.isForWhite
                    ColorFilter.ALL -> true
                }
                if (!colorOk) return@filter false
                if (q.isEmpty()) return@filter true
                op.name.lowercase().contains(q) ||
                    op.eco.lowercase().contains(q) ||
                    op.variations.any { it.name.lowercase().contains(q) }
            }

            if (filtered.isEmpty()) {
                val empty = TextView(context).apply {
                    text = "No matching openings"
                    setTextColor(0xFF6B7785.toInt())
                    textSize = 13f
                    gravity = Gravity.CENTER
                    setPadding(0, dp(24), 0, dp(24))
                }
                listContainer.addView(empty)
                return
            }

            for (op in filtered) {
                val isSelected = op.id == selectedOpeningId
                val isExpanded = q.isNotEmpty() || expandedOpeningIds.contains(op.id)

                val opBg = GradientDrawable().apply {
                    setColor(if (isSelected) 0xFF142A3A.toInt() else 0xFF222831.toInt())
                    cornerRadius = dp(12).toFloat()
                    setStroke(dp(1), if (isSelected) 0xFF00B0FF.toInt() else 0xFF2E3744.toInt())
                }
                val opBox = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    background = opBg
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(8) }
                }

                val opRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }

                val textCol = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    setOnClickListener {
                        onSelectOpening(op.id, null)
                        dismiss()
                    }
                }
                val colorTag = if (op.isForWhite) "White" else "Black"
                val opTitle = TextView(context).apply {
                    text = op.name
                    setTextColor(if (isSelected) 0xFF40C4FF.toInt() else Color.WHITE)
                    textSize = 14f
                    typeface = Typeface.DEFAULT_BOLD
                }
                val opMeta = TextView(context).apply {
                    text = "$colorTag · ${op.eco} · ${op.variations.size} variations"
                    setTextColor(0xFF9AA5B4.toInt())
                    textSize = 11f
                }
                textCol.addView(opTitle)
                textCol.addView(opMeta)

                val expandBtn = TextView(context).apply {
                    text = if (isExpanded) "▴" else "▾"
                    setTextColor(0xFF9AA5B4.toInt())
                    textSize = 16f
                    setPadding(dp(12), dp(4), dp(4), dp(4))
                    setOnClickListener {
                        if (expandedOpeningIds.contains(op.id)) {
                            expandedOpeningIds.remove(op.id)
                        } else {
                            expandedOpeningIds.add(op.id)
                        }
                        rebuildList()
                    }
                }
                opRow.addView(textCol)
                opRow.addView(expandBtn)
                opBox.addView(opRow)

                if (isExpanded) {
                    val divider = View(context).apply {
                        setBackgroundColor(0xFF2E3744.toInt())
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            1
                        ).apply {
                            topMargin = dp(8)
                            bottomMargin = dp(6)
                        }
                    }
                    opBox.addView(divider)

                    val varsToShow = if (q.isEmpty() || op.name.lowercase().contains(q)) {
                        op.variations
                    } else {
                        op.variations.filter { it.name.lowercase().contains(q) }
                    }

                    for (v in varsToShow) {
                        val isVarSelected = isSelected && selectedVariationId == v.id
                        val varRow = TextView(context).apply {
                            val prefix = when {
                                isVarSelected -> "● "
                                v.isMain -> "★ "
                                else -> "· "
                            }
                            text = "$prefix${v.name}"
                            setTextColor(if (isVarSelected) 0xFF40C4FF.toInt() else 0xFFD0D7DE.toInt())
                            textSize = 12f
                            setPadding(dp(6), dp(6), dp(6), dp(6))
                            if (isVarSelected) {
                                background = GradientDrawable().apply {
                                    setColor(0x3300B0FF)
                                    cornerRadius = dp(6).toFloat()
                                }
                            }
                            setOnClickListener {
                                onSelectOpening(op.id, v.id)
                                dismiss()
                            }
                        }
                        opBox.addView(varRow)
                    }
                }

                listContainer.addView(opBox)
            }
        }

        tabWhite.setOnClickListener {
            currentFilter = ColorFilter.WHITE
            updateTabs()
            rebuildList()
        }
        tabBlack.setOnClickListener {
            currentFilter = ColorFilter.BLACK
            updateTabs()
            rebuildList()
        }
        tabAll.setOnClickListener {
            currentFilter = ColorFilter.ALL
            updateTabs()
            rebuildList()
        }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchQuery = s?.toString().orEmpty()
                rebuildList()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        updateTabs()
        rebuildList()

        if (onReviewLastGame != null) {
            val reviewBtn = TextView(context).apply {
                text = "★ Review Last Game"
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = GradientDrawable().apply {
                    setColor(0xFF1F4B47.toInt())
                    cornerRadius = dp(10).toFloat()
                    setStroke(dp(1), 0xFF1BADA6.toInt())
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(10) }
                setOnClickListener {
                    dismiss()
                    onReviewLastGame()
                }
            }
            card.addView(reviewBtn)
        }

        // Bottom actions row: Free play + Disable/Resume
        val actions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }

        val freePlayBtn = TextView(context).apply {
            text = "Free play"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(if (selectedOpeningId == null && isAssistanceActive) 0xFF2E4D37.toInt() else 0xFF2A313C.toInt())
                cornerRadius = dp(10).toFloat()
                if (selectedOpeningId == null && isAssistanceActive) {
                    setStroke(dp(1), 0xFF00E676.toInt())
                }
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                onSelectOpening(null, null)
                dismiss()
            }
        }

        val disableBtn = TextView(context).apply {
            text = if (isAssistanceActive) "Disable" else "Turn on"
            gravity = Gravity.CENTER
            setTextColor(if (isAssistanceActive) 0xFFFF8A80.toInt() else 0xFF69F0AE.toInt())
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(if (isAssistanceActive) 0xFF3A2326.toInt() else 0xFF1E3A29.toInt())
                cornerRadius = dp(10).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                onToggleAssistance()
                dismiss()
            }
        }

        actions.addView(freePlayBtn)
        actions.addView(makeSpacer(dp(8)))
        actions.addView(disableBtn)
        card.addView(actions)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        try {
            windowManager.addView(backdrop, params)
            rootView = backdrop
            isShowing = true
        } catch (_: Exception) {
            rootView = null
            isShowing = false
        }
    }

    fun dismiss() {
        val view = rootView ?: return
        rootView = null
        isShowing = false
        try {
            windowManager.removeView(view)
        } catch (_: Exception) {}
    }

    private fun makeTab(label: String, dp: (Int) -> Int): TextView {
        return TextView(context).apply {
            text = label
            gravity = Gravity.CENTER
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(7), dp(10), dp(7))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
    }

    private fun styleTab(tab: TextView, active: Boolean, dp: (Int) -> Int) {
        tab.setTextColor(if (active) Color.WHITE else 0xFF9AA5B4.toInt())
        tab.background = GradientDrawable().apply {
            setColor(if (active) 0xFF0077B6.toInt() else 0xFF222831.toInt())
            cornerRadius = dp(8).toFloat()
        }
    }

    private fun makeSpacer(widthPx: Int): View {
        return View(context).apply {
            layoutParams = LinearLayout.LayoutParams(widthPx, 1)
        }
    }
}
