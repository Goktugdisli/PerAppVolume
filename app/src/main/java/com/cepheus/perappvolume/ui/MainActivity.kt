package com.cepheus.perappvolume.ui

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.res.ColorStateList
import android.database.ContentObserver
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.DynamicColors
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.cepheus.perappvolume.R
import com.cepheus.perappvolume.shared.SharedContract
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastSliderSendMs = 0L
    private var suppressUiEvents = false
    private var draggingOpacity = false
    private var activeSliderDrags = 0
    private var pendingRender = false
    private var observerRegistered = false
    private var lastRenderedRaw: String? = ""
    private val appInfoCache = LruCache<String, Pair<CharSequence, Drawable?>>(24)

    private lateinit var statusCard: MaterialCardView
    private lateinit var statusIcon: ImageView
    private lateinit var statusTitle: TextView
    private lateinit var statusSubtitle: TextView
    private lateinit var btnRefresh: ImageButton
    private lateinit var btnOpenVector: MaterialButton
    private lateinit var switchMultiFocus: MaterialSwitch
    private lateinit var switchAutoExpand: MaterialSwitch
    private lateinit var switchIgnoreSystem: MaterialSwitch
    private lateinit var scaleValueText: TextView
    private lateinit var scaleToggleGroup: MaterialButtonToggleGroup
    private lateinit var opacityValueText: TextView
    private lateinit var opacitySlider: Slider
    private lateinit var activeHeader: TextView
    private lateinit var activeEmpty: TextView
    private lateinit var activeContainer: LinearLayout
    private lateinit var presetsHeader: TextView
    private lateinit var presetsEmpty: TextView
    private lateinit var presetsContainer: LinearLayout

    private val stateObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) {
            renderState()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        DynamicColors.applyToActivityIfAvailable(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val mainContent = findViewById<LinearLayout>(R.id.mainContent)
        val maxWidthPx = (680f * resources.displayMetrics.density).roundToInt()
        if (resources.displayMetrics.widthPixels > maxWidthPx) {
            mainContent.layoutParams = mainContent.layoutParams.apply { width = maxWidthPx }
        }

        statusCard = findViewById(R.id.statusCard)
        statusIcon = findViewById(R.id.statusIcon)
        statusTitle = findViewById(R.id.statusTitle)
        statusSubtitle = findViewById(R.id.statusSubtitle)
        btnRefresh = findViewById(R.id.btnRefresh)
        btnOpenVector = findViewById(R.id.btnOpenVector)
        switchMultiFocus = findViewById(R.id.switchMultiFocus)
        switchAutoExpand = findViewById(R.id.switchAutoExpand)
        switchIgnoreSystem = findViewById(R.id.switchIgnoreSystem)
        scaleValueText = findViewById(R.id.scaleValueText)
        scaleToggleGroup = findViewById(R.id.scaleToggleGroup)
        opacityValueText = findViewById(R.id.opacityValueText)
        opacitySlider = findViewById(R.id.opacitySlider)
        activeHeader = findViewById(R.id.activeHeader)
        activeEmpty = findViewById(R.id.activeEmpty)
        activeContainer = findViewById(R.id.activeContainer)
        presetsHeader = findViewById(R.id.presetsHeader)
        presetsEmpty = findViewById(R.id.presetsEmpty)
        presetsContainer = findViewById(R.id.presetsContainer)

        btnRefresh.setOnClickListener {
            SharedContract.sendCmd(this, SharedContract.CMD_REFRESH)
            renderState()
        }

        findViewById<View>(R.id.rowMultiFocus).setOnClickListener { switchMultiFocus.toggle() }
        findViewById<View>(R.id.rowAutoExpand).setOnClickListener { switchAutoExpand.toggle() }
        findViewById<View>(R.id.rowIgnoreSystem).setOnClickListener { switchIgnoreSystem.toggle() }

        btnOpenVector.setOnClickListener {
            val managerPkgs = listOf(
                "org.matrix.vector.manager",
                "org.lsposed.manager",
                "io.github.lsposed.manager"
            )
            val launch = managerPkgs.firstNotNullOfOrNull { packageManager.getLaunchIntentForPackage(it) }
            if (launch != null) {
                startActivity(launch)
            } else {
                Toast.makeText(this, "LSPosed / Vector Manager not found", Toast.LENGTH_SHORT).show()
            }
        }

        switchMultiFocus.setOnCheckedChangeListener { _, isChecked ->
            if (suppressUiEvents) return@setOnCheckedChangeListener
            SharedContract.sendCmd(this, SharedContract.CMD_SET_MULTI_FOCUS) {
                putExtra(SharedContract.EXTRA_BOOL, isChecked)
            }
        }

        switchAutoExpand.setOnCheckedChangeListener { _, isChecked ->
            if (suppressUiEvents) return@setOnCheckedChangeListener
            SharedContract.sendCmd(this, SharedContract.CMD_SET_AUTO_EXPAND) {
                putExtra(SharedContract.EXTRA_BOOL, isChecked)
            }
        }

        switchIgnoreSystem.setOnCheckedChangeListener { _, isChecked ->
            if (suppressUiEvents) return@setOnCheckedChangeListener
            SharedContract.sendCmd(this, SharedContract.CMD_SET_IGNORE_SYSTEM) {
                putExtra(SharedContract.EXTRA_BOOL, isChecked)
            }
        }

        scaleToggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || suppressUiEvents) return@addOnButtonCheckedListener
            val scalePct = when (checkedId) {
                R.id.btnScale80 -> 80
                R.id.btnScale90 -> 90
                R.id.btnScale110 -> 110
                else -> 100
            }
            scaleValueText.text = "$scalePct%"
            SharedContract.sendCmdDirect(
                cmd = SharedContract.CMD_SET_OVERLAY_SCALE,
                vol = scalePct / 100f
            )
        }

        opacitySlider.addOnChangeListener { _, value, fromUser ->
            if (!fromUser || suppressUiEvents) return@addOnChangeListener
            val opacityPct = value.roundToInt().coerceIn(20, 100)
            opacityValueText.text = "$opacityPct%"
            val now = SystemClock.uptimeMillis()
            if (now - lastSliderSendMs >= 60L) {
                lastSliderSendMs = now
                SharedContract.sendCmdDirect(
                    cmd = SharedContract.CMD_SET_OVERLAY_OPACITY,
                    vol = opacityPct / 100f
                )
            }
        }

        opacitySlider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {
                draggingOpacity = true
                activeSliderDrags++
            }

            override fun onStopTrackingTouch(slider: Slider) {
                draggingOpacity = false
                activeSliderDrags = (activeSliderDrags - 1).coerceAtLeast(0)
                val opacityPct = slider.value.roundToInt().coerceIn(20, 100)
                opacityValueText.text = "$opacityPct%"
                SharedContract.sendCmdDirect(
                    cmd = SharedContract.CMD_SET_OVERLAY_OPACITY,
                    vol = opacityPct / 100f
                )
                if (activeSliderDrags == 0 && pendingRender) {
                    pendingRender = false
                    renderState()
                }
            }
        })

        findViewById<MaterialButton>(R.id.btnAddApp).setOnClickListener {
            showAddAppDialog()
        }

        findViewById<MaterialButton>(R.id.btnClearAll).setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle("Reset all saved volumes?")
                .setMessage("All apps will return to 100% volume.")
                .setPositiveButton("Reset") { _, _ ->
                    SharedContract.sendCmd(this, SharedContract.CMD_CLEAR_PRESETS)
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    override fun onStart() {
        super.onStart()
        if (!observerRegistered) {
            contentResolver.registerContentObserver(
                Settings.Global.getUriFor(SharedContract.SETTINGS_STATE_KEY),
                false,
                stateObserver
            )
            observerRegistered = true
        }
    }

    override fun onResume() {
        super.onResume()
        SharedContract.sendCmd(this, SharedContract.CMD_REFRESH)
        renderState()
    }

    override fun onStop() {
        super.onStop()
        if (observerRegistered) {
            contentResolver.unregisterContentObserver(stateObserver)
            observerRegistered = false
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        appInfoCache.evictAll()
    }

    private fun renderState() {
        if (activeSliderDrags > 0) {
            pendingRender = true
            return
        }
        val raw = Settings.Global.getString(contentResolver, SharedContract.SETTINGS_STATE_KEY)
        if (raw == lastRenderedRaw) {
            return
        }
        lastRenderedRaw = raw
        val state = SharedContract.ModuleState.fromJson(raw)

        if (state.hookAlive) {
            val bg = MaterialColors.getColor(statusCard, com.google.android.material.R.attr.colorSecondaryContainer)
            val fg = MaterialColors.getColor(statusCard, com.google.android.material.R.attr.colorOnSecondaryContainer)
            statusCard.setCardBackgroundColor(bg)
            statusIcon.setImageResource(R.drawable.ic_check_circle)
            statusIcon.imageTintList = ColorStateList.valueOf(fg)
            statusTitle.text = "Hook Active"
            statusTitle.setTextColor(fg)
            btnRefresh.imageTintList = ColorStateList.valueOf(fg)
            statusSubtitle.visibility = View.GONE
            btnOpenVector.visibility = View.GONE
        } else {
            val bg = MaterialColors.getColor(statusCard, com.google.android.material.R.attr.colorErrorContainer)
            val fg = MaterialColors.getColor(statusCard, com.google.android.material.R.attr.colorOnErrorContainer)
            statusCard.setCardBackgroundColor(bg)
            statusIcon.setImageResource(R.drawable.ic_error_outline)
            statusIcon.imageTintList = ColorStateList.valueOf(fg)
            statusTitle.text = "Module Not Active Yet"
            statusTitle.setTextColor(fg)
            statusSubtitle.text = "Enable Per-App Volume in LSPosed / Vector Manager (scope: System Framework + System UI) and reboot."
            statusSubtitle.setTextColor(fg)
            statusSubtitle.visibility = View.VISIBLE
            btnRefresh.imageTintList = ColorStateList.valueOf(fg)
            btnOpenVector.visibility = View.VISIBLE
        }

        suppressUiEvents = true
        switchMultiFocus.isChecked = state.multiFocus
        switchAutoExpand.isChecked = state.autoExpand
        switchIgnoreSystem.isChecked = state.ignoreSystem
        val scaleButtonId = when {
            state.overlayScalePct <= 85 -> R.id.btnScale80
            state.overlayScalePct <= 95 -> R.id.btnScale90
            state.overlayScalePct >= 105 -> R.id.btnScale110
            else -> R.id.btnScale100
        }
        val snappedScalePct = when (scaleButtonId) {
            R.id.btnScale80 -> 80
            R.id.btnScale90 -> 90
            R.id.btnScale110 -> 110
            else -> 100
        }
        if (scaleToggleGroup.checkedButtonId != scaleButtonId) {
            scaleToggleGroup.check(scaleButtonId)
        }
        scaleValueText.text = "$snappedScalePct%"
        if (!draggingOpacity) {
            val snappedOpacityPct = snapOpacityPct(state.overlayOpacityPct)
            opacitySlider.value = snappedOpacityPct.toFloat()
            opacityValueText.text = "$snappedOpacityPct%"
        }
        suppressUiEvents = false

        val visibleActive = if (state.ignoreSystem) {
            state.active.filter { !it.isSystemNoise }
        } else {
            state.active
        }

        activeHeader.text = "Active Audio Apps (${visibleActive.size})"
        activeContainer.removeAllViews()
        if (visibleActive.isEmpty()) {
            activeEmpty.visibility = View.VISIBLE
        } else {
            activeEmpty.visibility = View.GONE
            for (app in visibleActive) {
                activeContainer.addView(
                    buildAppRow(
                        pkg = app.pkg,
                        meta = "${app.types.joinToString(", ")} · ${app.count} stream(s)",
                        vol = app.vol,
                        muted = app.muted,
                        showRemove = false
                    )
                )
            }
        }

        presetsHeader.text = "Saved App Volumes (${state.presets.size})"
        presetsContainer.removeAllViews()
        if (state.presets.isEmpty()) {
            presetsEmpty.visibility = View.VISIBLE
        } else {
            presetsEmpty.visibility = View.GONE
            for (preset in state.presets) {
                presetsContainer.addView(
                    buildAppRow(
                        pkg = preset.pkg,
                        meta = preset.pkg,
                        vol = preset.vol,
                        muted = preset.muted,
                        showRemove = true
                    )
                )
            }
        }
    }

    private fun buildAppRow(
        pkg: String,
        meta: String,
        vol: Float,
        muted: Boolean,
        showRemove: Boolean
    ): View {
        val view = LayoutInflater.from(this).inflate(R.layout.item_app_volume, activeContainer, false)
        val iconView = view.findViewById<ImageView>(R.id.appIcon)
        val nameView = view.findViewById<TextView>(R.id.appName)
        val metaView = view.findViewById<TextView>(R.id.appMeta)
        val pctView = view.findViewById<TextView>(R.id.volumePercent)
        val btnMute = view.findViewById<ImageButton>(R.id.btnMute)
        val btnRemove = view.findViewById<ImageButton>(R.id.btnRemove)
        val slider = view.findViewById<Slider>(R.id.volumeSlider)

        val cachedInfo = appInfoCache.get(pkg) ?: try {
            val ai = packageManager.getApplicationInfo(pkg, 0)
            (packageManager.getApplicationLabel(ai) to packageManager.getApplicationIcon(ai)).also {
                appInfoCache.put(pkg, it)
            }
        } catch (_: Throwable) {
            null
        }
        if (cachedInfo != null) {
            nameView.text = cachedInfo.first
            iconView.setImageDrawable(cachedInfo.second)
        } else {
            nameView.text = pkg
        }
        metaView.text = meta

        val pct = if (muted) 0 else (vol * 100f).roundToInt().coerceIn(0, 100)
        pctView.text = if (muted) "Mute" else "$pct%"
        slider.value = pct.toFloat()
        btnMute.setImageResource(if (muted) R.drawable.ic_volume_off else R.drawable.ic_volume_up)

        btnMute.setOnClickListener {
            SharedContract.sendSetVolume(this, pkg, vol, !muted)
        }

        if (showRemove) {
            btnRemove.visibility = View.VISIBLE
            btnRemove.setOnClickListener {
                SharedContract.sendCmd(this, SharedContract.CMD_REMOVE_PRESET) {
                    putExtra(SharedContract.EXTRA_PKG, pkg)
                }
            }
        }

        slider.addOnChangeListener { _, value, fromUser ->
            if (!fromUser) return@addOnChangeListener
            val progress = value.roundToInt().coerceIn(0, 100)
            pctView.text = "$progress%"
            btnMute.setImageResource(if (progress == 0) R.drawable.ic_volume_off else R.drawable.ic_volume_up)
            val now = SystemClock.uptimeMillis()
            if (now - lastSliderSendMs >= 45L) {
                lastSliderSendMs = now
                SharedContract.sendSetVolume(this@MainActivity, pkg, progress / 100f, false)
            }
        }

        slider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(sb: Slider) {
                activeSliderDrags++
            }

            override fun onStopTrackingTouch(sb: Slider) {
                activeSliderDrags = (activeSliderDrags - 1).coerceAtLeast(0)
                val progress = sb.value.roundToInt().coerceIn(0, 100)
                SharedContract.sendSetVolume(this@MainActivity, pkg, progress / 100f, false)
                if (activeSliderDrags == 0 && pendingRender) {
                    pendingRender = false
                    renderState()
                }
            }
        })

        return view
    }

    private fun showAddAppDialog() {
        val pm = packageManager
        val installed = pm.getInstalledApplications(0)
            .filter { (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0 || pm.getLaunchIntentForPackage(it.packageName) != null }
            .map { ai ->
                val label = pm.getApplicationLabel(ai).toString()
                label to ai.packageName
            }
            .sortedBy { it.first.lowercase(Locale.getDefault()) }

        val density = resources.displayMetrics.density
        val pad = (16 * density).roundToInt()
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val searchBox = TextInputLayout(this).apply {
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
            val corner = 12f * density
            setBoxCornerRadii(corner, corner, corner, corner)
            hint = "Search app name or package"
        }
        val search = TextInputEditText(searchBox.context).apply {
            maxLines = 1
        }
        searchBox.addView(search)
        val listView = ListView(this).apply {
            divider = null
            setPadding(0, (8 * density).roundToInt(), 0, 0)
        }
        layout.addView(searchBox)
        layout.addView(listView)

        val dialogIconCache = HashMap<String, Drawable?>()
        val filtered = installed.toMutableList()
        val adapter = object : ArrayAdapter<Pair<String, String>>(
            this,
            R.layout.item_add_app,
            R.id.dialogAppName,
            filtered
        ) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = convertView ?: LayoutInflater.from(context).inflate(R.layout.item_add_app, parent, false)
                val item = getItem(position)
                val pkg = item?.second ?: ""
                row.findViewById<TextView>(R.id.dialogAppName)?.text = item?.first ?: ""
                row.findViewById<TextView>(R.id.dialogAppPkg)?.text = pkg
                val iconView = row.findViewById<ImageView>(R.id.dialogAppIcon)
                if (iconView != null) {
                    val icon = if (pkg.isNotEmpty()) {
                        dialogIconCache.getOrPut(pkg) {
                            try {
                                pm.getApplicationIcon(pkg)
                            } catch (_: Throwable) {
                                null
                            }
                        }
                    } else {
                        null
                    }
                    iconView.setImageDrawable(icon)
                }
                return row
            }
        }
        listView.adapter = adapter

        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val q = s?.toString()?.trim()?.lowercase(Locale.getDefault()) ?: ""
                filtered.clear()
                if (q.isEmpty()) {
                    filtered.addAll(installed)
                } else {
                    filtered.addAll(
                        installed.filter {
                            it.first.lowercase(Locale.getDefault()).contains(q) ||
                                it.second.lowercase(Locale.getDefault()).contains(q)
                        }
                    )
                }
                adapter.notifyDataSetChanged()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Add App Volume Preset")
            .setView(layout)
            .setNegativeButton("Cancel", null)
            .create()

        listView.setOnItemClickListener { _, _, position, _ ->
            val picked = filtered.getOrNull(position) ?: return@setOnItemClickListener
            SharedContract.sendSetVolume(this, picked.second, 0.5f, false)
            Toast.makeText(this, "Added ${picked.first} at 50%", Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        }

        dialog.show()
    }

    private fun snapOpacityPct(pct: Int): Int {
        return (((pct.coerceIn(20, 100) + 2) / 5) * 5).coerceIn(20, 100)
    }
}
