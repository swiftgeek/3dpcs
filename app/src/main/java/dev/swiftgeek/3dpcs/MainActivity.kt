package dev.swiftgeek.pcs

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.text.Editable
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.*
import android.graphics.drawable.GradientDrawable
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

private data class Printer(val name: String, val host: String, val port: Int, val bedX: Float, val bedY: Float, val zMax: Float)
private enum class Panel(val label: String) { CONSOLE("Console"), VIDEO("Video"), XY("X/Y"), TEMP("Temps"), ZGRAPH("Z graph"), EXTRUDER("Extruder"), GSENDER("G-code sender") }

class MainActivity : Activity() {
    private val prefs by lazy { getSharedPreferences("pcs", MODE_PRIVATE) }
    // Keep writes serialized, but do not let the blocking socket reader occupy this executor.
    private val io = Executors.newSingleThreadExecutor()
    private val connectionIo = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var socket: Socket? = null
    private var writer: BufferedWriter? = null
    private var connected = false
    private var selectedPrinter = 0
    private var printers = mutableListOf<Printer>()
    private var activePanel = Panel.CONSOLE
    private var step = 1f
    private var zPosition = 0f
    private var xPosition = 0f
    private var yPosition = 0f
    private var psuOn: Boolean? = null
    private var psuCommandPending = false
    private var psuSwitch: Switch? = null
    private var psuStateLabel: TextView? = null
    private var extruderCount = 1
    private var selectedExtruder = 0
    private var extruderPicker: NumberPicker? = null
    private var extruderTotalLabel: TextView? = null
    private val extruderTemps = mutableMapOf<Int, Float>()
    private val extruderTargets = mutableMapOf<Int, Float>()
    private var extruderTempLabel: TextView? = null
    private val consoleLines = mutableListOf<String>()
    private val gcodeHistory = mutableListOf<String>()
    private val tempHistory = mutableListOf<Float>()
    private val bedTempHistory = mutableListOf<Float>()
    private var nozzleTarget: Float? = null
    private var bedTarget: Float? = null
    private var temperatureTargetsLabel: TextView? = null
    private var temperatureGraph: TemperatureGraph? = null
    private val nozzleColor = 0xffe64a4a.toInt()
    private val bedColor = 0xff2196f3.toInt()
    private val zHistory = mutableListOf<Float>()
    private var accent = Color.rgb(0, 150, 136)
    private lateinit var root: LinearLayout
    private lateinit var status: TextView
    private lateinit var panelHost: FrameLayout
    private lateinit var zSlider: ZSlider
    private lateinit var consoleText: TextView
    private lateinit var commandInput: EditText
    private lateinit var historyButton: Button
    private var userScrolledUp = false
    private var isUpdatingText = false
    private lateinit var topPanel: LinearLayout
    private lateinit var controlsLayout: LinearLayout
    private lateinit var headerDivider: View
    private val panels = listOf(Panel.CONSOLE, Panel.VIDEO, Panel.XY, Panel.TEMP, Panel.ZGRAPH, Panel.EXTRUDER, Panel.GSENDER)
    private val colors = intArrayOf(0xfff44336.toInt(),0xffe91e63.toInt(),0xff9c27b0.toInt(),0xff673ab7.toInt(),0xff3f51b5.toInt(),0xff2196f3.toInt(),0xff03a9f4.toInt(),0xff00bcd4.toInt(),0xff009688.toInt(),0xff4caf50.toInt(),0xff8bc34a.toInt(),0xffcddc39.toInt(),0xffffeb3b.toInt(),0xffffc107.toInt(),0xffff9800.toInt(),0xffff5722.toInt())
    private val colorNames = arrayOf("Red","Pink","Purple","Deep purple","Indigo","Blue","Light blue","Cyan","Teal","Green","Light green","Lime","Yellow","Amber","Orange","Deep orange")
    
    private val isDark get() = prefs.getBoolean("darkMode", false)
    private val listenOnly get() = prefs.getBoolean("listenOnly", false)
    private val bgCol get() = if (isDark) 0xff121212.toInt() else 0xfff4f6f8.toInt()
    private val cardCol get() = if (isDark) 0xff1e1e1e.toInt() else Color.WHITE
    private val textCol get() = if (isDark) 0xffe0e0e0.toInt() else 0xff45515c.toInt()
    private val subTextCol get() = if (isDark) 0xff9e9e9e.toInt() else 0xff77818a.toInt()
    private val divCol get() = if (isDark) 0xff2c2c2c.toInt() else 0xffdce1e5.toInt()

    private var gcodeFileLines = mutableListOf<String>()
    private var gcodeFileName: String? = null
    private var gcodeFileIndex = 0
    private var isSendingFile = false
    private var isFilePaused = false
    private var useChecksums = true
    private var expectedSendLine = 1
    private var awaitingOk = false
    private var gcodeStatusLabel: TextView? = null
    private var gcodeLineLabel: TextView? = null
    private var startButton: Button? = null
    private var pauseButton: Button? = null
    private val PICK_GCODE_FILE = 1001

    private val poller = object : Runnable {
        override fun run() {
            if (connected) { sendGcode("M105", false); sendGcode("M114", false); requestPsuState(); main.postDelayed(this, (prefs.getInt("rate", 5).coerceIn(1, 120) * 1000L)) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val dark = getSharedPreferences("pcs", MODE_PRIVATE).getBoolean("darkMode", false)
        setTheme(if (dark) android.R.style.Theme_DeviceDefault_NoActionBar else android.R.style.Theme_DeviceDefault_Light_NoActionBar)
        super.onCreate(savedInstanceState)
        window.navigationBarColor = bgCol
        window.statusBarColor = bgCol
        loadPrinters()
        loadGcodeHistory()
        selectedPrinter = prefs.getInt("selected", 0).coerceIn(0, max(0, printers.size - 1))
        activePanel = panels.firstOrNull { it.name == prefs.getString("activePanel", Panel.CONSOLE.name) } ?: Panel.CONSOLE
        accent = colors[prefs.getInt("accent", 8).coerceIn(0, colors.lastIndex)]
        buildMain()
        if (prefs.getBoolean("awake", true) && connected) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun buildMain() {
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(8), dp(12), dp(8)); setBackgroundColor(bgCol) }
        topPanel = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.TOP; background = rounded(cardCol, 18); setPadding(dp(8), dp(8), dp(8), dp(8)) }
        val dpadColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.TOP }
        status = text(if (connected) "Connected" else "Disconnected", 14, textCol).apply { setTypeface(null, android.graphics.Typeface.BOLD); gravity = Gravity.START or Gravity.CENTER_VERTICAL }
        val dpadHeader = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val menu = button("☰", accent) { showMainMenu(it) }
        dpadHeader.addView(menu, LinearLayout.LayoutParams(dp(48), dp(42)))
        dpadHeader.addView(status, LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginStart = dp(4) })
        dpadColumn.addView(dpadHeader, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42)))
        dpadColumn.addView(makeDpad(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        topPanel.addView(dpadColumn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2.2f))
        val zBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(dp(4), 0, dp(4), 0) }
        val up = button("▲", accent) { jog("Z", step) }
        zBox.addView(up, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)))
        zSlider = ZSlider(this).apply { onCommit = { value -> zPosition = value; sendGcode("G90\nG1 Z${fmt(value)} F600") } }
        zBox.addView(zSlider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        val down = button("▼", accent) { jog("Z", -step) }
        zBox.addView(down, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)))
        topPanel.addView(zBox, LinearLayout.LayoutParams(0, dp(210), 1.25f))
        root.addView(topPanel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(226)))
        controlsLayout = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(6), 0, dp(6)) }
        controlsLayout.addView(text("Step", 14, subTextCol))
        val spinner = Spinner(this)
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, arrayOf("0.1 mm", "1 mm", "10 mm", "100 mm"))
        spinner.setSelection(1)
        spinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>, view: View?, position: Int, id: Long) { step = floatArrayOf(.1f, 1f, 10f, 100f)[position] }
        }
        controlsLayout.addView(spinner, LinearLayout.LayoutParams(dp(125), dp(48)))
        val home = button("⌂  Home", accent) { sendGcode("G28") }
        home.setOnLongClickListener {
            val options = arrayOf("Home X", "Home Y", "Home X/Y", "Home Z")
            AlertDialog.Builder(this)
                .setTitle("Homing")
                .setItems(options) { _, which ->
                    when (which) {
                        0 -> sendGcode("G28 X")
                        1 -> sendGcode("G28 Y")
                        2 -> sendGcode("G28 X Y")
                        3 -> sendGcode("G28 Z")
                    }
                }
                .show()
            true
        }
        controlsLayout.addView(home, LinearLayout.LayoutParams(0, dp(44), 1f))
        root.addView(controlsLayout)
        headerDivider = View(this).apply { setBackgroundColor(divCol) }
        root.addView(headerDivider, LinearLayout.LayoutParams(-1, dp(1)))
        panelHost = FrameLayout(this)
        root.addView(panelHost, LinearLayout.LayoutParams(-1, 0, 1f))
        
        root.viewTreeObserver.addOnGlobalLayoutListener {
            if (!::root.isInitialized) return@addOnGlobalLayoutListener
            val r = android.graphics.Rect()
            root.getWindowVisibleDisplayFrame(r)
            val screenHeight = root.rootView.height
            val keypadHeight = screenHeight - r.bottom
            val isKeyboardOpen = keypadHeight > screenHeight * 0.15
            val hide = isKeyboardOpen && activePanel == Panel.CONSOLE
            if (::topPanel.isInitialized) topPanel.visibility = if (hide) View.GONE else View.VISIBLE
            if (::controlsLayout.isInitialized) controlsLayout.visibility = if (hide) View.GONE else View.VISIBLE
            if (::headerDivider.isInitialized) headerDivider.visibility = if (hide) View.GONE else View.VISIBLE
        }

        setContentView(root)
        showPanel(activePanel)
        refreshStatus()
    }

    private fun makeDpad(): View {
        val grid = android.widget.GridLayout(this).apply { rowCount = 3; columnCount = 3; useDefaultMargins = false; alignmentMode = android.widget.GridLayout.ALIGN_BOUNDS }
        val up = button("▲", accent) { jog("Y", step) }
        val left = button("◀", accent) { jog("X", -step) }
        val center = text("XY", 12, subTextCol).apply { gravity = Gravity.CENTER }
        val right = button("▶", accent) { jog("X", step) }
        val down = button("▼", accent) { jog("Y", -step) }
        for (pair in listOf(0 to 0, 0 to 1, 0 to 2, 1 to 0, 1 to 1, 1 to 2, 2 to 0, 2 to 1, 2 to 2)) {
            val (r,c) = pair
            val v = when (r to c) { 0 to 1 -> up; 1 to 0 -> left; 1 to 1 -> center; 1 to 2 -> right; 2 to 1 -> down; else -> View(this) }
            val lp = android.widget.GridLayout.LayoutParams(android.widget.GridLayout.spec(r), android.widget.GridLayout.spec(c)).apply { width = dp(52); height = dp(52); setMargins(dp(2), dp(2), dp(2), dp(2)) }
            grid.addView(v, lp)
        }
        return grid
    }

    private fun showPanel(panel: Panel) {
        panelHost.removeAllViews()
        extruderPicker = null
        extruderTotalLabel = null
        extruderTempLabel = null
        if (::topPanel.isInitialized) topPanel.visibility = View.VISIBLE
        if (::controlsLayout.isInitialized) controlsLayout.visibility = View.VISIBLE
        if (::headerDivider.isInitialized) headerDivider.visibility = View.VISIBLE
        when (panel) {
            Panel.CONSOLE -> panelHost.addView(consolePanel())
            Panel.VIDEO -> panelHost.addView(TextView(this).apply { text = "Printer video stream\n\nNot configured"; gravity = Gravity.CENTER; textSize = 18f; setTextColor(subTextCol); background = rounded(cardCol, 14) })
            Panel.XY -> panelHost.addView(XYPad(this))
            Panel.TEMP -> panelHost.addView(temperaturePanel())
            Panel.ZGRAPH -> panelHost.addView(HistoryGraph(this, "Z height (mm)", zHistory, accent))
            Panel.EXTRUDER -> panelHost.addView(extruderPanel())
            Panel.GSENDER -> panelHost.addView(gcodeSenderPanel())
        }
    }

    private fun temperaturePanel(): View {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = rounded(cardCol, 14); setPadding(dp(10), dp(8), dp(10), dp(8)) }
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        header.addView(button("Set", accent) { showTemperatureDialog() }, LinearLayout.LayoutParams(dp(76), dp(40)))
        temperatureTargetsLabel = text("", 13, textCol).apply { setPadding(dp(8), 0, 0, 0) }
        header.addView(temperatureTargetsLabel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        box.addView(header, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))
        temperatureGraph = TemperatureGraph(this)
        box.addView(temperatureGraph, LinearLayout.LayoutParams(-1, 0, 1f))
        refreshTemperatureDisplay()
        return box
    }

    private fun showTemperatureDialog() {
        val form = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(4), dp(20), 0) }
        fun field(labelText: String, value: String): EditText {
            form.addView(TextView(this).apply { text = labelText; textSize = 12f; setTextColor(textCol); setPadding(0, dp(6), 0, dp(2)); setTypeface(null, android.graphics.Typeface.BOLD) })
            return EditText(this).apply {
                inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
                setSingleLine(true)
                setText(value)
                form.addView(this)
            }
        }
        val nozzleInput = field("Nozzle temperature (°C)", nozzleTarget?.let { fmt(it) } ?: "0")
        val bedInput = field("Bed temperature (°C)", bedTarget?.let { fmt(it) } ?: "0")
        val dialog = AlertDialog.Builder(this).setTitle("Set temperatures").setView(form)
            .setPositiveButton("Apply", null).setNegativeButton("Cancel", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val nozzle = nozzleInput.text.toString().toFloatOrNull()
                val bed = bedInput.text.toString().toFloatOrNull()
                if (nozzle == null || bed == null || nozzle !in 0f..500f || bed !in 0f..200f) {
                    Toast.makeText(this, "Enter nozzle 0–500°C and bed 0–200°C", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                sendGcode("M104 S${fmt(nozzle)}\nM140 S${fmt(bed)}")
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun refreshTemperatureDisplay() {
        val nozzleCurrent = tempHistory.lastOrNull()?.let { fmt(it) } ?: "—"
        val bedCurrent = bedTempHistory.lastOrNull()?.let { fmt(it) } ?: "—"
        val nozzleSetpoint = nozzleTarget?.let { fmt(it) } ?: "—"
        val bedSetpoint = bedTarget?.let { fmt(it) } ?: "—"
        temperatureTargetsLabel?.text = "Nozzle $nozzleCurrent / $nozzleSetpoint°C\nBed $bedCurrent / $bedSetpoint°C"
        temperatureGraph?.invalidate()
    }

    private fun refreshExtruderPicker() {
        extruderPicker?.apply {
            displayedValues = null
            minValue = 0
            maxValue = max(0, extruderCount - 1)
            displayedValues = Array(extruderCount) { "T$it" }
            value = selectedExtruder.coerceIn(0, maxValue)
            wrapSelectorWheel = false
            isEnabled = extruderCount > 1
        }
        extruderTotalLabel?.text = "Total: $extruderCount"
        
        val cur = extruderTemps[selectedExtruder]
        val tgt = extruderTargets[selectedExtruder]
        extruderTempLabel?.text = if (cur != null) {
            val tgtStr = if (tgt != null) " / ${fmt(tgt)}°C" else ""
            "Temp: ${fmt(cur)}°C$tgtStr"
        } else {
            "Temp: —"
        }
    }

    private fun extruderPanel(): View {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(cardCol, 14)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val scroll = ScrollView(this)
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // Extruder selector row (NumberPicker + total count from M115)
        val pickerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        pickerRow.addView(
            text("Extruder", 14, textCol).apply { setTypeface(null, android.graphics.Typeface.BOLD) },
            LinearLayout.LayoutParams(dp(96), ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        extruderPicker = NumberPicker(this).apply {
            descendantFocusability = NumberPicker.FOCUS_BLOCK_DESCENDANTS
            setOnValueChangedListener { _, _, newVal -> 
                selectedExtruder = newVal
                refreshExtruderPicker()
            }
        }
        pickerRow.addView(extruderPicker, LinearLayout.LayoutParams(dp(96), dp(96)))
        
        val infoCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), 0, 0, 0) }
        extruderTotalLabel = text("", 14, textCol)
        extruderTempLabel = text("", 14, textCol).apply { setPadding(0, dp(4), 0, 0) }
        infoCol.addView(extruderTotalLabel)
        infoCol.addView(extruderTempLabel)
        pickerRow.addView(infoCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        content.addView(pickerRow)
        refreshExtruderPicker()

        // Helper for Length / Speed rows with trailing ▲ / ▼ buttons
        fun numericRow(labelText: String, prefKey: String, defaultVal: Float, stepDelta: Float, minVal: Float): EditText {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(4), 0, dp(4))
            }
            row.addView(
                text(labelText, 14, textCol).apply { setTypeface(null, android.graphics.Typeface.BOLD) },
                LinearLayout.LayoutParams(dp(116), ViewGroup.LayoutParams.WRAP_CONTENT)
            )
            val input = EditText(this).apply {
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                setSingleLine(true)
                textSize = 14f
                setText(fmt(prefs.getFloat(prefKey, defaultVal).coerceAtLeast(minVal)))
            }
            fun adjust(delta: Float) {
                val current = input.text.toString().toFloatOrNull() ?: defaultVal
                val next = (current + delta).coerceAtLeast(minVal)
                input.setText(fmt(next))
                input.setSelection(input.text.length)
                prefs.edit().putFloat(prefKey, next).apply()
            }
            val upBtn = button("▲", accent) { adjust(stepDelta) }
            val downBtn = button("▼", accent) { adjust(-stepDelta) }
            row.addView(input, LinearLayout.LayoutParams(0, dp(48), 1f))
            row.addView(upBtn, LinearLayout.LayoutParams(dp(44), dp(42)).apply { marginStart = dp(4) })
            row.addView(downBtn, LinearLayout.LayoutParams(dp(44), dp(42)).apply { marginStart = dp(4) })
            content.addView(row)
            return input
        }

        val lengthInput = numericRow("Length (mm)", "extrudeLength", 10f, 1f, 0.1f)
        val speedInput = numericRow("Speed (mm/min)", "extrudeSpeed", 120f, 10f, 1f)

        // Extrude / Retract action buttons
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        actions.addView(
            button("Extrude", accent) { performExtrusion(false, lengthInput, speedInput) },
            LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(6) }
        )
        actions.addView(
            button("Retract", accent) { performExtrusion(true, lengthInput, speedInput) },
            LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginStart = dp(6) }
        )
        content.addView(actions)

        scroll.addView(content)
        container.addView(scroll, LinearLayout.LayoutParams(-1, -1))
        return container
    }

    private fun performExtrusion(retract: Boolean, lengthInput: EditText, speedInput: EditText) {
        val length = lengthInput.text.toString().toFloatOrNull()
        val speed = speedInput.text.toString().toFloatOrNull()
        if (length == null || speed == null || length <= 0f || speed <= 0f) {
            Toast.makeText(this, "Enter length > 0 mm and speed > 0 mm/min", Toast.LENGTH_SHORT).show()
            return
        }
        prefs.edit().putFloat("extrudeLength", length).putFloat("extrudeSpeed", speed).apply()
        val toolPrefix = if (extruderCount > 1) "T$selectedExtruder\n" else ""
        val delta = if (retract) -length else length
        sendGcode("${toolPrefix}M83\nG1 E${fmt(delta)} F${fmt(speed)}\nM82")
    }

    private fun gcodeSenderPanel(): View {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = rounded(cardCol, 14); setPadding(dp(12), dp(10), dp(12), dp(10)) }
        
        val loadBtn = button("Load G-code File", accent) {
            val intent = android.content.Intent(android.content.Intent.ACTION_GET_CONTENT).apply {
                type = "*/*"
                addCategory(android.content.Intent.CATEGORY_OPENABLE)
            }
            startActivityForResult(android.content.Intent.createChooser(intent, "Select G-code File"), PICK_GCODE_FILE)
        }
        box.addView(loadBtn, LinearLayout.LayoutParams(-1, dp(44)))

        gcodeStatusLabel = text(gcodeFileName?.let { "Loaded: $it (${gcodeFileLines.size} lines)" } ?: "No file loaded", 14, textCol).apply {
            setPadding(0, dp(12), 0, dp(2))
        }
        box.addView(gcodeStatusLabel)

        gcodeLineLabel = text("Last sent line: —", 14, textCol).apply {
            setPadding(0, 0, 0, dp(8))
        }
        box.addView(gcodeLineLabel)

        val checkRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(4), 0, dp(8)) }
        val checksumSwitch = Switch(this).apply {
            isChecked = useChecksums
            setOnCheckedChangeListener { _, checked -> useChecksums = checked }
        }
        checkRow.addView(checksumSwitch, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        checkRow.addView(text("Send line numbers & checksums", 14, textCol).apply { setPadding(dp(8), 0, 0, 0) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        box.addView(checkRow)

        val btnRow1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8), 0, dp(4)) }
        startButton = button("Start", accent) {
            if (gcodeFileIndex > 0 || isFilePaused || isSendingFile) {
                restartGcodeSend()
            } else {
                startGcodeSend()
            }
        }
        pauseButton = button("Pause", accent) { pauseGcodeSend() }
        btnRow1.addView(startButton, LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(4) })
        btnRow1.addView(pauseButton, LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginStart = dp(4) })
        box.addView(btnRow1)

        updateSenderButtons()
        return box
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == PICK_GCODE_FILE && resultCode == RESULT_OK) {
            data?.data?.let { uri ->
                try {
                    val cursor = contentResolver.query(uri, null, null, null, null)
                    var name = "gcode_file.gcode"
                    cursor?.use {
                        if (it.moveToFirst()) {
                            val nameIndex = it.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                            if (nameIndex != -1) name = it.getString(nameIndex)
                        }
                    }
                    val lines = mutableListOf<String>()
                    contentResolver.openInputStream(uri)?.use { inputStream ->
                        BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8)).use { reader ->
                            var line = reader.readLine()
                            while (line != null) {
                                val trimmed = line.substringBefore(';').trim()
                                if (trimmed.isNotEmpty()) lines.add(trimmed)
                                line = reader.readLine()
                            }
                        }
                    }
                    gcodeFileLines = lines
                    gcodeFileName = name
                    gcodeFileIndex = 0
                    isSendingFile = false
                    isFilePaused = false
                    gcodeStatusLabel?.text = "Loaded: $name (${lines.size} lines)"
                    gcodeLineLabel?.text = "Last sent line: —"
                    updateSenderButtons()
                    Toast.makeText(this, "Loaded ${lines.size} G-code lines", Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    Toast.makeText(this, "Failed to load file: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun updateSenderButtons() {
        val hasFile = gcodeFileLines.isNotEmpty()
        val canStart = hasFile && !isSendingFile && gcodeFileIndex == 0
        val canRestart = hasFile && (isFilePaused || isSendingFile || gcodeFileIndex > 0)
        
        startButton?.apply {
            text = if (gcodeFileIndex > 0 || isFilePaused || isSendingFile) "Restart" else "Start"
            background = rounded(if (canStart || canRestart) accent else 0xffb0bec5.toInt(), 12)
        }

        pauseButton?.apply {
            text = if (isFilePaused) "Resume" else "Pause"
            background = rounded(if (isSendingFile || isFilePaused) accent else 0xffb0bec5.toInt(), 12)
        }
    }

    private fun startGcodeSend() {
        if (gcodeFileLines.isEmpty() || !connected) return
        io.execute {
            isSendingFile = true
            isFilePaused = false
            expectedSendLine = 1
            awaitingOk = true
            main.post { updateSenderButtons() }
            sendGcode("M110 N1", false)
        }
    }

    private fun pauseGcodeSend() {
        io.execute {
            if (!isSendingFile && !isFilePaused) return@execute
            if (isFilePaused) {
                isFilePaused = false
                isSendingFile = true
                main.post { updateSenderButtons() }
                sendNextGcodeLine()
            } else {
                isFilePaused = true
                isSendingFile = false
                main.post { updateSenderButtons() }
            }
        }
    }

    private fun restartGcodeSend() {
        io.execute {
            gcodeFileIndex = 0
            expectedSendLine = 1
            isFilePaused = false
            isSendingFile = true
            awaitingOk = true
            main.post { 
                updateSenderButtons()
                gcodeLineLabel?.text = "Last sent line: —"
            }
            sendGcode("M110 N1", false)
        }
    }

    private fun sendNextGcodeLine() {
        if (!isSendingFile || isFilePaused || !connected) return
        io.execute {
            if (!isSendingFile || isFilePaused || !connected) return@execute
            if (gcodeFileIndex >= gcodeFileLines.size) {
                isSendingFile = false
                main.post { 
                    appendConsole("G-code file execution completed.")
                    updateSenderButtons()
                }
                return@execute
            }
            val rawLine = gcodeFileLines[gcodeFileIndex]
            gcodeFileIndex++
            val lineNum = expectedSendLine
            val finalCommand = if (useChecksums) {
                val cmdWithoutComment = rawLine.substringBefore(';')
                val base = "N$lineNum $cmdWithoutComment"
                var checksum = 0
                for (ch in base) {
                    checksum = checksum xor ch.code
                }
                expectedSendLine++
                "$base*$checksum"
            } else {
                expectedSendLine++
                rawLine
            }
            awaitingOk = true
            try {
                synchronized(this) {
                    writer?.apply {
                        write(finalCommand)
                        write("\n")
                        flush()
                    }
                }
                main.post { 
                    appendConsole("> $finalCommand")
                    val percent = if (gcodeFileLines.isNotEmpty()) (gcodeFileIndex.toFloat() / gcodeFileLines.size.toFloat() * 100f).coerceIn(0f, 100f) else 0f
                    gcodeLineLabel?.text = "Last sent line: $lineNum (${fmt(percent)}%)"
                }
            } catch (e: Exception) {
                main.post { 
                    appendConsole("Send failed: ${e.message}")
                    disconnect()
                }
            }
        }
    }

    private fun consolePanel(): View {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = rounded(cardCol, 14); setPadding(dp(10), dp(8), dp(10), dp(8)) }
        val scroll = ScrollView(this).apply {
            setOnScrollChangeListener { _, _, _, _, _ ->
                if (!isUpdatingText) {
                    userScrolledUp = canScrollVertically(1)
                }
            }
        }
        consoleText = text(consoleLines.joinToString("\n"), 13, if (isDark) 0xffcfd8dc.toInt() else 0xff263238.toInt()).apply { 
            typeface = android.graphics.Typeface.MONOSPACE
            setPadding(dp(4), dp(4), dp(4), dp(4))
            setTextIsSelectable(true)
        }
        scroll.addView(consoleText)
        box.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        commandInput = EditText(this).apply {
            hint = "Enter G-code"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine(true)
            textSize = 14f
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEND
            setOnEditorActionListener { _, _, _ -> submitCommand(); true }
        }
        historyButton = button("↺", accent) { showGcodeHistory() }.apply {
            textSize = 26f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            includeFontPadding = false
            setPadding(0, 0, 0, dp(6))
            minWidth = dp(48)
            minimumWidth = dp(48)
        }
        historyButton.contentDescription = "G-code history"
        historyButton.visibility = if (commandInput.text.isEmpty()) View.VISIBLE else View.GONE
        commandInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                historyButton.visibility = if (s.isNullOrEmpty()) View.VISIBLE else View.GONE
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        val sendButton = button("➢", accent) { submitCommand() }.apply {
            textSize = 26f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            includeFontPadding = false
            setPadding(0, 0, 0, dp(6))
            contentDescription = "Send G-code"
            minWidth = 0
            minimumWidth = dp(48)
        }
        row.addView(commandInput, LinearLayout.LayoutParams(0, dp(48), 1f))
        row.addView(historyButton, LinearLayout.LayoutParams(dp(48), dp(42)).apply { marginEnd = dp(4) })
        row.addView(sendButton, LinearLayout.LayoutParams(dp(48), dp(42)))
        box.addView(row)
        return box
    }

    private fun submitCommand() {
        val command = commandInput.text.toString().trim()
        if (command.isNotEmpty()) {
            val lines = command.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
            lines.forEach { addGcodeHistory(it) }
            sendGcode(command)
            commandInput.setText("")
        }
    }

    private fun loadGcodeHistory() {
        gcodeHistory.clear()
        val raw = prefs.getString("gcodeHistory", "") ?: ""
        if (raw.isNotBlank()) try {
            val items = org.json.JSONArray(raw)
            for (i in 0 until items.length()) items.optString(i).takeIf { it.isNotBlank() }?.let { gcodeHistory.add(it) }
        } catch (_: Exception) { }
    }

    private fun saveGcodeHistory() {
        val items = org.json.JSONArray()
        gcodeHistory.forEach { items.put(it) }
        prefs.edit().putString("gcodeHistory", items.toString()).apply()
    }

    private fun addGcodeHistory(line: String) {
        if (gcodeHistory.lastOrNull() == line) return
        gcodeHistory.add(line)
        saveGcodeHistory()
    }

    private fun showGcodeHistory() {
        if (gcodeHistory.isEmpty()) {
            Toast.makeText(this, "No G-code history", Toast.LENGTH_SHORT).show()
            return
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("G-code history")
            .setItems(gcodeHistory.toTypedArray()) { _, which ->
                commandInput.setText(gcodeHistory[which])
                commandInput.setSelection(commandInput.text.length)
            }
            .setNegativeButton("Close", null)
            .create()
        dialog.setOnShowListener {
            dialog.listView.post { dialog.listView.setSelection(gcodeHistory.lastIndex) }
        }
        dialog.show()
    }

    private fun clearGcodeHistory() {
        gcodeHistory.clear()
        saveGcodeHistory()
        Toast.makeText(this, "G-code history cleared", Toast.LENGTH_SHORT).show()
    }

    private var menuDialog: AlertDialog? = null

    private fun showMainMenu(anchor: View) {
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), dp(8)) }
        content.addView(text("Current view:", 14, textCol).apply { setTypeface(null, android.graphics.Typeface.BOLD); setPadding(0, dp(4), 0, dp(4)) })
        val choices = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        loadPanelOrder().forEach { panel ->
            val radio = RadioButton(this).apply {
                id = View.generateViewId(); text = panel.label; isChecked = activePanel == panel; setPadding(0, dp(2), 0, dp(2))
                setOnClickListener { activePanel = panel; prefs.edit().putString("activePanel", panel.name).apply(); showPanel(panel); refreshStatus(); menuDialog?.dismiss() }
            }
            choices.addView(radio)
        }
        content.addView(choices)
        val separator = View(this).apply { setBackgroundColor(divCol) }
        content.addView(separator, LinearLayout.LayoutParams(-1, dp(1)).apply { setMargins(0, dp(8), 0, dp(8)) })
        val psuRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(4), dp(4), 0, dp(4)) }
        psuStateLabel = text("Power supply: ${psuStateText()}", 16, textCol).apply { gravity = Gravity.CENTER_VERTICAL }
        psuRow.addView(psuStateLabel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        psuSwitch = Switch(this).apply {
            isChecked = psuOn == true
            isEnabled = connected && psuOn != null && !psuCommandPending
            setOnCheckedChangeListener { _, turnOn ->
                if (!connected || psuCommandPending) {
                    isChecked = psuOn == true
                } else {
                    psuCommandPending = true
                    updatePsuMenu()
                    sendGcode(if (turnOn) "M80" else "M81", false)
                    main.postDelayed({ if (psuCommandPending && connected) requestPsuState() }, 500)
                    main.postDelayed({
                        if (psuCommandPending) {
                            psuCommandPending = false
                            updatePsuMenu()
                        }
                    }, 5000)
                }
            }
        }
        psuRow.addView(psuSwitch, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        content.addView(psuRow, LinearLayout.LayoutParams(-1, dp(48)))
        if (connected && psuOn == null) requestPsuState()
        addMenuAction(content, if (connected) "Disconnect" else "Connect") { if (connected) disconnect() else connect() }
        
        val listenRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(4), dp(4), 0, dp(4)) }
        val listenLabel = text("Listen only", 16, textCol).apply { gravity = Gravity.CENTER_VERTICAL }
        listenRow.addView(listenLabel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val listenSwitch = Switch(this).apply {
            isChecked = listenOnly
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean("listenOnly", checked).apply()
            }
        }
        listenRow.addView(listenSwitch, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        content.addView(listenRow, LinearLayout.LayoutParams(-1, dp(48)))

        addMenuAction(content, "Settings") { showSettings() }
        menuDialog = AlertDialog.Builder(this).setTitle("Menu").setView(content).setNegativeButton("Close", null).create()
        menuDialog?.show()
    }

    private fun psuStateText(): String = when (psuOn) { true -> "On"; false -> "Off"; null -> "Unknown" }

    private fun updatePsuMenu() {
        psuStateLabel?.text = "Power supply: ${if (psuCommandPending) "Updating…" else psuStateText()}"
        psuSwitch?.apply {
            isEnabled = connected && psuOn != null && !psuCommandPending
            if (!psuCommandPending && isChecked != (psuOn == true)) isChecked = psuOn == true
        }
    }

    private fun requestPsuState() {
        if (connected) sendGcode("M80 S", false)
    }

    private fun addMenuAction(parent: LinearLayout, label: String, action: () -> Unit) {
        val item = TextView(this).apply { text = label; textSize = 16f; setTextColor(textCol); gravity = Gravity.CENTER_VERTICAL; setPadding(dp(4), dp(12), dp(4), dp(12)); setOnClickListener { menuDialog?.dismiss(); action() } }
        parent.addView(item, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun showSettings() {
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), dp(4)) }
        var dialog: AlertDialog? = null
        fun addRow(label: String, action: () -> Unit) {
            val item = TextView(this).apply { text = label; textSize = 16f; setTextColor(textCol); gravity = Gravity.CENTER_VERTICAL; setPadding(dp(4), dp(12), dp(4), dp(12)); setOnClickListener { dialog?.dismiss(); action() } }
            content.addView(item, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        addRow("Current printer: ${printers.getOrNull(selectedPrinter)?.name ?: "None selected"}  ›") { showPrinterPicker() }
        addRow("Accent color: ${colorNames[prefs.getInt("accent", 8).coerceIn(0, 15)]}") { chooseColor() }
        addRow("Polling rate (s): ${prefs.getInt("rate", 5)}") { showRatePicker() }
        addRow("Arrange bottom panels") { arrangePanels() }
        addRow("Clear G-code history") {
            AlertDialog.Builder(this)
                .setTitle("Clear G-code history?")
                .setMessage("This will remove all manually entered G-code lines from history.")
                .setPositiveButton("Clear") { _, _ -> clearGcodeHistory() }
                .setNegativeButton("Cancel", null)
                .show()
        }
        val awakeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(4), dp(4), 0, dp(4)) }
        val awakeLabel = text("Keep screen awake while connected", 16, textCol).apply { gravity = Gravity.CENTER_VERTICAL }
        awakeRow.addView(awakeLabel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val awakeSwitch = Switch(this).apply {
            isChecked = prefs.getBoolean("awake", true)
        }
        awakeRow.addView(awakeSwitch, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        content.addView(awakeRow, LinearLayout.LayoutParams(-1, dp(48)))

        val darkRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(4), dp(4), 0, dp(4)) }
        val darkLabel = text("Dark mode", 16, textCol).apply { gravity = Gravity.CENTER_VERTICAL }
        darkRow.addView(darkLabel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val darkSwitch = Switch(this).apply {
            isChecked = isDark
        }
        darkRow.addView(darkSwitch, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        content.addView(darkRow, LinearLayout.LayoutParams(-1, dp(48)))

        dialog = AlertDialog.Builder(this).setTitle("Settings").setView(content).setPositiveButton("Save", null).setNegativeButton("Close", null).create()
        dialog.setOnShowListener { dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val darkChanged = darkSwitch.isChecked != isDark
            prefs.edit()
                .putBoolean("awake", awakeSwitch.isChecked)
                .putBoolean("darkMode", darkSwitch.isChecked)
                .apply()
            if (connected && awakeSwitch.isChecked) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            dialog.dismiss()
            if (darkChanged) recreate()
        } }
        dialog.show()
    }

    private fun showRatePicker() {
        val input = EditText(this).apply {
            hint = "Polling rate (seconds)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(prefs.getInt("rate", 5).toString())
            setSelection(text.length)
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), 0)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("Polling rate (s)")
            .setView(container)
            .setPositiveButton("Save") { _, _ ->
                val rate = input.text.toString().toIntOrNull() ?: 5
                prefs.edit().putInt("rate", rate.coerceIn(1, 120)).apply()
                showSettings()
            }
            .setNegativeButton("Cancel") { _, _ ->
                showSettings()
            }
            .show()
    }

    private fun chooseColor() {
        var cancelled = true
        val items = colorNames.mapIndexed { i, name ->
            SpannableString("●  $name").apply {
                setSpan(ForegroundColorSpan(colors[i]), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Accent color")
            .setItems(items) { _, i ->
                cancelled = false
                prefs.edit().putInt("accent", i).apply()
                accent = colors[i]
                buildMain()
                showSettings()
            }
            .setNegativeButton("Cancel") { _, _ ->
                showSettings()
            }
            .setOnCancelListener {
                if (cancelled) {
                    showSettings()
                }
            }
            .show()
    }

    private fun showPrinterPicker() {
        var cancelled = true
        val names = printers.map { "${it.name}  ·  ${it.host}:${it.port}" }.toMutableList()
        names.add("＋  Add printer")
        val dialog = AlertDialog.Builder(this)
            .setTitle("Printers")
            .setItems(names.toTypedArray()) { _, which ->
                cancelled = false
                if (which == printers.size) editPrinter(null) else { selectedPrinter = which; prefs.edit().putInt("selected", which).apply(); refreshStatus(); showSettings() }
            }
            .setNegativeButton("Cancel") { _, _ ->
                showSettings()
            }
            .create()
        dialog.setOnShowListener {
            dialog.listView.setOnItemLongClickListener { _, _, position, _ ->
                if (position < printers.size) {
                    cancelled = false
                    dialog.dismiss()
                    printerActions(position)
                }
                true
            }
        }
        dialog.setOnCancelListener {
            if (cancelled) {
                showSettings()
            }
        }
        dialog.show()
    }

    private fun printerActions(index: Int) {
        val options = arrayOf("Connect", "Forget", "Modify")
        AlertDialog.Builder(this).setTitle(printers[index].name).setItems(options) { _, which ->
            when (which) {
                0 -> { selectedPrinter = index; prefs.edit().putInt("selected",index).apply(); connect(); showSettings() }
                1 -> AlertDialog.Builder(this).setMessage("Forget ${printers[index].name}?").setPositiveButton("Forget") { _, _ -> printers.removeAt(index); savePrinters(); selectedPrinter = selectedPrinter.coerceIn(0,max(0,printers.size-1)); prefs.edit().putInt("selected",selectedPrinter).apply(); refreshStatus(); showPrinterPicker() }.setNegativeButton("Cancel") { _, _ -> showPrinterPicker() }.show()
                2 -> editPrinter(index)
            }
        }.setNegativeButton("Cancel") { _, _ -> showPrinterPicker() }.show()
    }

    private fun editPrinter(index: Int?) {
        val old = index?.let { printers[it] }
        val form = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20),dp(4),dp(20),0) }
        fun field(labelText: String, value: String, number: Boolean = false): EditText {
            form.addView(TextView(this).apply { text = labelText; textSize = 12f; setTextColor(textCol); setPadding(0, dp(6), 0, dp(2)); setTypeface(null, android.graphics.Typeface.BOLD) })
            return EditText(this).apply {
                setText(value)
                if (number) inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
                setSingleLine(true)
                form.addView(this)
            }
        }
        val name = field("Name", old?.name ?: "Printer")
        val host = field("Printer IP address", old?.host ?: "192.168.1.100")
        val port = field("Printer port", old?.port?.toString() ?: "23", true)
        val bx = field("Bed X size (mm)", old?.bedX?.toString() ?: "220", true)
        val by = field("Bed Y size (mm)", old?.bedY?.toString() ?: "220", true)
        val z = field("Printer Z max height (mm)", old?.zMax?.toString() ?: "250", true)
        AlertDialog.Builder(this).setTitle(if (old == null) "Add printer" else "Modify printer").setView(form).setPositiveButton("Save") { _, _ ->
            val p = Printer(name.text.toString().ifBlank { "Printer" }, host.text.toString().trim(), port.text.toString().toIntOrNull()?.coerceIn(1,65535) ?: 23, bx.text.toString().toFloatOrNull()?.coerceAtLeast(1f) ?: 220f, by.text.toString().toFloatOrNull()?.coerceAtLeast(1f) ?: 220f, z.text.toString().toFloatOrNull()?.coerceAtLeast(1f) ?: 250f)
            if (index == null) printers.add(p) else printers[index] = p
            savePrinters(); selectedPrinter = (index ?: printers.lastIndex).coerceIn(0,max(0,printers.lastIndex)); prefs.edit().putInt("selected",selectedPrinter).apply(); refreshStatus(); showPrinterPicker()
        }.setNegativeButton("Cancel") { _, _ -> showPrinterPicker() }.show()
    }

    private fun arrangePanels() {
        val order = loadPanelOrder().toMutableList()
        var selected = 0
        val dialog = AlertDialog.Builder(this).setTitle("Arrange bottom panels").setSingleChoiceItems(order.map { it.label }.toTypedArray(),0) { _, which -> selected = which }.setNegativeButton("Done") { _, _ -> showSettings() }.create()
        dialog.setButton(AlertDialog.BUTTON_NEUTRAL, "Move up", null as Message?)
        dialog.setButton(AlertDialog.BUTTON_POSITIVE, "Move down", null as Message?)
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { if (selected > 0) { java.util.Collections.swap(order,selected,selected-1); savePanelOrder(order); dialog.dismiss(); arrangePanels() } }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { if (selected < order.lastIndex) { java.util.Collections.swap(order,selected,selected+1); savePanelOrder(order); dialog.dismiss(); arrangePanels() } }
        }
        dialog.setOnCancelListener { showSettings() }
        dialog.show()
    }

    private fun connect() {
        val p = printers.getOrNull(selectedPrinter)
        if (p == null) { showPrinterPicker(); return }
        status.text = "Connecting to ${p.name}…"
        connectionIo.execute {
            try {
                val s = Socket(); s.connect(InetSocketAddress(p.host,p.port),5000); s.soTimeout = 1000
                socket = s
                synchronized(this) { writer = BufferedWriter(OutputStreamWriter(s.getOutputStream(), Charsets.UTF_8)); connected = true }
                main.post { refreshStatus(); appendConsole("Connected to ${p.host}:${p.port}"); main.removeCallbacks(poller); main.postDelayed(poller,1000); requestPsuState(); sendGcode("M115", false); if (prefs.getBoolean("awake",true)) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
                val reader = BufferedReader(InputStreamReader(s.getInputStream(),Charsets.UTF_8))
                while (connected && !s.isClosed) {
                    try { val line = reader.readLine() ?: break; parseReply(line) } catch (_: java.net.SocketTimeoutException) { }
                }
                if (connected) main.post { disconnect(); appendConsole("Connection closed") }
            } catch (e: Exception) { main.post { connected = false; refreshStatus(); appendConsole("Connect failed: ${e.message ?: "network error"}") } }
        }
    }

    private fun disconnect() {
        connected = false; psuOn = null; psuCommandPending = false; updatePsuMenu(); main.removeCallbacks(poller)
        extruderCount = 1
        selectedExtruder = 0
        refreshExtruderPicker()
        try { socket?.close() } catch (_: Exception) { }
        socket = null; synchronized(this) { writer = null }; window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); refreshStatus(); appendConsole("Disconnected")
    }

    private fun sendGcode(command: String, echo: Boolean = true) {
        val lines = command.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        if (echo) lines.forEach { appendConsole("> $it") }
        if (!connected) { if (echo) appendConsole("Not connected"); return }
        if (listenOnly) return
        io.execute { try { synchronized(this) { lines.forEach { line -> writer?.apply { write(line); write("\n"); flush() } } } } catch (e: Exception) { main.post { appendConsole("Send failed: ${e.message}"); disconnect() } } }
    }

    private fun parseReply(line: String) {
        main.post { appendConsole(line) }
        
        val resendLine = Regex("(?i)\\bresend\\s*:\\s*([0-9]+)").find(line)?.groupValues?.get(1)?.toIntOrNull()
        if (resendLine != null && isSendingFile) {
            io.execute {
                expectedSendLine = resendLine
                gcodeFileIndex = (resendLine - 1).coerceIn(0, gcodeFileLines.size)
                awaitingOk = false
                sendNextGcodeLine()
            }
            return
        }

        if (line.startsWith("ok", ignoreCase = true) || line.contains("ok", ignoreCase = true)) {
            if (awaitingOk && isSendingFile) {
                awaitingOk = false
                sendNextGcodeLine()
            }
        }
        val psuState = Regex("(?i)\\bPS\\s*:\\s*([01])\\b").find(line)?.groupValues?.get(1)?.toIntOrNull()
        if (psuState != null) {
            psuOn = psuState == 1
            psuCommandPending = false
            main.post { updatePsuMenu() }
        }
        Regex("(?i)\\bEXTRUDER_COUNT\\s*:\\s*(\\d+)\\b").find(line)?.groupValues?.get(1)?.toIntOrNull()?.let { count ->
            extruderCount = max(1, count)
            selectedExtruder = selectedExtruder.coerceIn(0, extruderCount - 1)
            main.post { refreshExtruderPicker() }
        }
        val bed = Regex("(?i)\\bB\\s*:\\s*([0-9]+(?:\\.[0-9]+)?)(?:\\s*/\\s*([0-9]+(?:\\.[0-9]+)?))?").find(line)
        Regex("(?i)\\bT([0-9]+)?\\s*:\\s*([0-9]+(?:\\.[0-9]+)?)(?:\\s*/\\s*([0-9]+(?:\\.[0-9]+)?))?").findAll(line).forEach { match ->
            val tool = match.groupValues[1].toIntOrNull() ?: 0
            val cur = match.groupValues[2].toFloatOrNull()
            val tgt = match.groupValues[3].toFloatOrNull()
            if (cur != null) {
                extruderTemps[tool] = cur
                if (tool == 0) {
                    tempHistory.add(cur)
                    if (tempHistory.size > 80) tempHistory.removeAt(0)
                }
            }
            if (tgt != null) {
                extruderTargets[tool] = tgt
                if (tool == 0) nozzleTarget = tgt
            }
        }
        bed?.groupValues?.get(1)?.toFloatOrNull()?.let { bedTempHistory.add(it); if (bedTempHistory.size > 80) bedTempHistory.removeAt(0) }
        bed?.groupValues?.getOrNull(2)?.takeIf { it.isNotEmpty() }?.toFloatOrNull()?.let { bedTarget = it }
        if (extruderTemps.isNotEmpty() || bed != null) main.post { refreshTemperatureDisplay() }
        main.post { refreshExtruderPicker() }
        val z = Regex("Z:([+-]?[0-9]+(?:\\.[0-9]+)?)").find(line)?.groupValues?.get(1)?.toFloatOrNull()
        if (z != null) { 
            zPosition = z
            zHistory.add(z)
            if (zHistory.size > 80) zHistory.removeAt(0)
            main.post { 
                zSlider.invalidate()
                if (activePanel == Panel.ZGRAPH) showPanel(activePanel)
            } 
        }
    }

    private fun jog(axis: String, delta: Float) {
        val maxPos = printers.getOrNull(selectedPrinter)?.let { if (axis == "Z") it.zMax else if (axis == "X") it.bedX else it.bedY } ?: 250f
        val current = when(axis) { "X" -> xPosition; "Y" -> yPosition; else -> zPosition }
        val target = (current + delta).coerceIn(0f,maxPos)
        sendGcode("G91\nG1 $axis${fmt(delta)} F3000\nG90")
        when(axis) { "X" -> xPosition = target; "Y" -> yPosition = target; else -> zPosition = target }
        zSlider.invalidate()
    }

    private fun refreshStatus() {
        if (!::status.isInitialized) return
        status.text = if (connected) "● Connected · ${printers.getOrNull(selectedPrinter)?.name ?: "Printer"}" else "○ ${printers.getOrNull(selectedPrinter)?.name ?: "No printer selected"} · Disconnected"
        status.setTextColor(if (connected) accent else subTextCol)
    }

    private fun appendConsole(line: String) {
        consoleLines.add(line); if (consoleLines.size > 300) consoleLines.removeAt(0)
        if (::consoleText.isInitialized) {
            val scroll = consoleText.parent as? ScrollView
            isUpdatingText = true
            consoleText.text = consoleLines.joinToString("\n")
            isUpdatingText = false
            
            if (!userScrolledUp) {
                scroll?.post {
                    val child = scroll.getChildAt(0)
                    if (child != null) {
                        scroll.scrollTo(0, max(0, child.height - scroll.height))
                    }
                }
            }
        }
    }

    private fun loadPrinters() {
        printers.clear()
        val raw = prefs.getString("printers", "") ?: ""
        if (raw.isNotBlank()) try { val arr = org.json.JSONArray(raw); for (i in 0 until arr.length()) { val o=arr.getJSONObject(i); printers.add(Printer(o.optString("name"),o.optString("host"),o.optInt("port",23),o.optDouble("x",220.0).toFloat(),o.optDouble("y",220.0).toFloat(),o.optDouble("z",250.0).toFloat())) } } catch (_: Exception) { }
    }
    private fun savePrinters() { val arr=org.json.JSONArray(); printers.forEach { p -> arr.put(org.json.JSONObject().put("name",p.name).put("host",p.host).put("port",p.port).put("x",p.bedX.toDouble()).put("y",p.bedY.toDouble()).put("z",p.zMax.toDouble())) }; prefs.edit().putString("printers",arr.toString()).apply() }
    private fun loadPanelOrder(): List<Panel> { val saved=prefs.getString("panelOrder","") ?: ""; val parsed=saved.split(','.toString()).mapNotNull { n -> panels.firstOrNull { it.name == n } }; return (parsed + panels.filterNot { parsed.contains(it) }) }
    private fun savePanelOrder(order: List<Panel>) { prefs.edit().putString("panelOrder",order.joinToString(",") { it.name }).apply() }
    private fun fmt(value: Float) = String.format(java.util.Locale.US,"%.2f",value)
    private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()
    private fun text(value: String, size: Int, color: Int) = TextView(this).apply { text=value; textSize=size.toFloat(); setTextColor(color) }
    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply { setColor(color); cornerRadius=dp(radius).toFloat() }
    private fun button(label: String, color: Int, action: (View) -> Unit): Button = Button(this).apply { text=label; textSize=14f; isAllCaps=false; setTextColor(Color.WHITE); background=rounded(color,12); setOnClickListener(action) }

    override fun onDestroy() { disconnect(); io.shutdownNow(); connectionIo.shutdownNow(); super.onDestroy() }

    private inner class XYPad(ctx: android.content.Context) : View(ctx) {
        private val paint=Paint(Paint.ANTI_ALIAS_FLAG)
        private val printer get() = printers.getOrNull(selectedPrinter)
        override fun onDraw(c: Canvas) {
            super.onDraw(c); val p=printer; val ratio=if (p == null) 1f else p.bedX/p.bedY
            val w=width.toFloat(); val h=height.toFloat(); var rw=w*.9f; var rh=rw/ratio; if (rh>h*.88f) { rh=h*.88f; rw=rh*ratio }
            val l=(w-rw)/2; val t=(h-rh)/2
            paint.color=cardCol; c.drawRoundRect(0f,0f,w,h,dp(14).toFloat(),dp(14).toFloat(),paint)
            paint.color=if (isDark) 0xff252525.toInt() else 0xffe9eef1.toInt(); c.drawRoundRect(l,t,l+rw,t+rh,dp(8).toFloat(),dp(8).toFloat(),paint)
            paint.color=if (isDark) 0xff383838.toInt() else 0xffc4cdd3.toInt(); paint.style=Paint.Style.STROKE; paint.strokeWidth=dp(1).toFloat(); c.drawRoundRect(l,t,l+rw,t+rh,dp(8).toFloat(),dp(8).toFloat(),paint); paint.style=Paint.Style.FILL
            paint.color=accent; c.drawCircle(l+(xPosition/(p?.bedX ?: 220f)).coerceIn(0f,1f)*rw,t+rh-(yPosition/(p?.bedY ?: 220f)).coerceIn(0f,1f)*rh,dp(8).toFloat(),paint)
            paint.color=subTextCol; paint.textSize=dp(12).toFloat(); c.drawText("Touch bed to move X/Y",l,t+rh+dp(22),paint)
        }
        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    val p = printer
                    val ratio = (p?.bedX ?: 220f) / (p?.bedY ?: 220f)
                    var rw = width * .9f
                    var rh = rw / ratio
                    if (rh > height * .88f) { rh = height * .88f; rw = rh * ratio }
                    val l = (width - rw) / 2
                    val t = (height - rh) / 2
                    val xx = ((e.x - l) / rw).coerceIn(0f, 1f)
                    val yy = (1f - (e.y - t) / rh).coerceIn(0f, 1f)
                    val nx = xx * (p?.bedX ?: 220f)
                    val ny = yy * (p?.bedY ?: 220f)
                    xPosition = nx
                    yPosition = ny
                    parent?.requestDisallowInterceptTouchEvent(true)
                    invalidate()
                    if (e.actionMasked == MotionEvent.ACTION_UP) {
                        sendGcode("G90\nG1 X${fmt(nx)} Y${fmt(ny)} F3000")
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    val p = printer
                    val ratio = (p?.bedX ?: 220f) / (p?.bedY ?: 220f)
                    var rw = width * .9f
                    var rh = rw / ratio
                    if (rh > height * .88f) { rh = height * .88f; rw = rh * ratio }
                    val l = (width - rw) / 2
                    val t = (height - rh) / 2
                    val xx = ((e.x - l) / rw).coerceIn(0f, 1f)
                    val yy = (1f - (e.y - t) / rh).coerceIn(0f, 1f)
                    val nx = xx * (p?.bedX ?: 220f)
                    val ny = yy * (p?.bedY ?: 220f)
                    xPosition = nx
                    yPosition = ny
                    sendGcode("G90\nG1 X${fmt(nx)} Y${fmt(ny)} F3000")
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_CANCEL -> return true
            }
            return true
        }
    }

    private inner class ZSlider(ctx: android.content.Context) : View(ctx) {
        private val paint=Paint(Paint.ANTI_ALIAS_FLAG)
        private var value=0f
        private var tracking=false
        private var canceled=false
        var onCommit: ((Float)->Unit)?=null
        override fun onDraw(c: Canvas) { super.onDraw(c); val cx=width/2f; val top=dp(12).toFloat(); val bottom=height-dp(12).toFloat(); val range=(printers.getOrNull(selectedPrinter)?.zMax ?: 250f).coerceAtLeast(1f); val displayedPosition=if(tracking) value else zPosition; val y=bottom-(displayedPosition/range).coerceIn(0f,1f)*(bottom-top); paint.color=if(tracking&&canceled)0xffc6cbd0.toInt() else 0xffd7e2e4.toInt(); paint.strokeWidth=dp(10).toFloat(); paint.strokeCap=Paint.Cap.ROUND;c.drawLine(cx,top,cx,bottom,paint); paint.color=if(tracking&&canceled)0xff9ea5aa.toInt() else accent;c.drawLine(cx,bottom,cx,y,paint);paint.color=Color.WHITE;c.drawCircle(cx,y,dp(14).toFloat(),paint);paint.color=if(tracking&&canceled)0xff9ea5aa.toInt() else accent;c.drawCircle(cx,y,dp(10).toFloat(),paint);paint.color=textCol;paint.textSize=dp(11).toFloat();val label="Z ${fmt(displayedPosition)}";c.drawText(label,cx-paint.measureText(label)/2,dp(10).toFloat(),paint) }
        override fun onTouchEvent(e: MotionEvent): Boolean { val top=dp(12).toFloat();val bottom=height-dp(12).toFloat();val inside=e.x>=0&&e.x<=width&&e.y>=0&&e.y<=height
            when(e.action){ MotionEvent.ACTION_DOWN -> { tracking=true;canceled=false;update(e.y,top,bottom);parent.requestDisallowInterceptTouchEvent(true);invalidate();return true }
                MotionEvent.ACTION_MOVE -> { canceled=!inside;if(inside) update(e.y,top,bottom);invalidate();return true }
                MotionEvent.ACTION_UP -> { val commit=inside&&!canceled;tracking=false;if(commit){update(e.y,top,bottom);onCommit?.invoke(value)};invalidate();return true }
                MotionEvent.ACTION_CANCEL -> { tracking=false;canceled=true;invalidate();return true }
            };return true }
        private fun update(y:Float,top:Float,bottom:Float){ val range=printers.getOrNull(selectedPrinter)?.zMax ?: 250f;value=(1f-((y-top)/(bottom-top)).coerceIn(0f,1f))*range }
    }

    private inner class HistoryGraph(ctx: android.content.Context, private val title:String, private val values:List<Float>, private val color:Int) : View(ctx) {
        private val p=Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(c:Canvas){super.onDraw(c);p.color=cardCol;c.drawRoundRect(0f,0f,width.toFloat(),height.toFloat(),dp(14).toFloat(),dp(14).toFloat(),p);p.color=textCol;p.textSize=dp(15).toFloat();c.drawText(title,dp(14).toFloat(),dp(26).toFloat(),p);val l=dp(36).toFloat();val r=width-dp(12).toFloat();val t=dp(44).toFloat();val b=height-dp(26).toFloat();p.color=divCol;p.strokeWidth=1f;for(i in 0..3)c.drawLine(l,t+(b-t)*i/3,r,t+(b-t)*i/3,p);if(values.isEmpty()){p.color=subTextCol;p.textSize=dp(13).toFloat();c.drawText("Waiting for printer data…",l+dp(8), (t+b)/2,p);return};val lo=values.minOrNull() ?: 0f;val hi=values.maxOrNull() ?: 1f;val span=max(.1f,hi-lo);val path=Path();values.forEachIndexed{i,v->val x=l+(r-l)*i/max(1,values.size-1);val y=b-(v-lo)/span*(b-t);if(i==0)path.moveTo(x,y)else path.lineTo(x,y)};p.color=color;p.style=Paint.Style.STROKE;p.strokeWidth=dp(3).toFloat();c.drawPath(path,p);p.style=Paint.Style.FILL;p.textSize=dp(12).toFloat();c.drawText("${fmt(hi)}",dp(4).toFloat(),t+dp(4),p);c.drawText("${fmt(lo)}",dp(4).toFloat(),b,p)}
    }

    private inner class TemperatureGraph(ctx: android.content.Context) : View(ctx) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(c: Canvas) {
            super.onDraw(c)
            val left = dp(38).toFloat()
            val right = width - dp(12).toFloat()
            val top = dp(16).toFloat()
            val bottom = height - dp(28).toFloat()
            if (right <= left || bottom <= top) return
            paint.color = divCol
            paint.strokeWidth = dp(1).toFloat()
            for (i in 0..3) {
                val y = top + (bottom - top) * i / 3
                c.drawLine(left, y, right, y, paint)
            }
            val allValues = tempHistory + bedTempHistory + listOfNotNull(nozzleTarget, bedTarget)
            if (allValues.isEmpty()) {
                paint.color = subTextCol
                paint.textSize = dp(13).toFloat()
                c.drawText("Waiting for printer data…", left + dp(8), (top + bottom) / 2, paint)
                return
            }
            val low = min(0f, allValues.minOrNull() ?: 0f)
            val high = max(50f, allValues.maxOrNull() ?: 50f)
            val span = max(1f, high - low)
            fun yFor(value: Float) = bottom - (value - low) / span * (bottom - top)
            fun drawTarget(value: Float?, color: Int) {
                if (value == null) return
                val y = yFor(value)
                paint.color = color
                paint.alpha = 150
                paint.strokeWidth = dp(1).toFloat()
                c.drawLine(left, y, right, y, paint)
                paint.alpha = 255
            }
            drawTarget(nozzleTarget, nozzleColor)
            drawTarget(bedTarget, bedColor)
            fun drawSeries(values: List<Float>, color: Int) {
                if (values.isEmpty()) return
                val path = Path()
                values.forEachIndexed { index, value ->
                    val x = left + (right - left) * index / max(1, values.size - 1)
                    val y = yFor(value)
                    if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                paint.color = color
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = dp(3).toFloat()
                c.drawPath(path, paint)
                paint.style = Paint.Style.FILL
            }
            drawSeries(tempHistory, nozzleColor)
            drawSeries(bedTempHistory, bedColor)
            paint.textSize = dp(11).toFloat()
            paint.color = subTextCol
            c.drawText("${fmt(high)}°", dp(2).toFloat(), top + dp(4), paint)
            c.drawText("${fmt(low)}°", dp(2).toFloat(), bottom, paint)
            paint.color = nozzleColor
            c.drawCircle(left + dp(6), height - dp(10).toFloat(), dp(4).toFloat(), paint)
            c.drawText("Nozzle", left + dp(14), height - dp(6).toFloat(), paint)
            paint.color = bedColor
            val bedLegendX = left + dp(82)
            c.drawCircle(bedLegendX, height - dp(10).toFloat(), dp(4).toFloat(), paint)
            c.drawText("Bed", bedLegendX + dp(8), height - dp(6).toFloat(), paint)
        }
    }
}
