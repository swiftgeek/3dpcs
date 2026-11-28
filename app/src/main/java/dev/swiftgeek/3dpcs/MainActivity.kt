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
private enum class Panel(val label: String) { CONSOLE("Console"), VIDEO("Video"), XY("X/Y"), TEMP("Temps"), ZGRAPH("Z graph") }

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
    private val consoleLines = mutableListOf<String>()
    private val tempHistory = mutableListOf<Float>()
    private val zHistory = mutableListOf<Float>()
    private var accent = Color.rgb(0, 150, 136)
    private lateinit var root: LinearLayout
    private lateinit var status: TextView
    private lateinit var panelHost: FrameLayout
    private lateinit var zSlider: ZSlider
    private lateinit var consoleText: TextView
    private lateinit var commandInput: EditText
    private val panels = listOf(Panel.CONSOLE, Panel.VIDEO, Panel.XY, Panel.TEMP, Panel.ZGRAPH)
    private val colors = intArrayOf(0xfff44336.toInt(),0xffe91e63.toInt(),0xff9c27b0.toInt(),0xff673ab7.toInt(),0xff3f51b5.toInt(),0xff2196f3.toInt(),0xff03a9f4.toInt(),0xff00bcd4.toInt(),0xff009688.toInt(),0xff4caf50.toInt(),0xff8bc34a.toInt(),0xffcddc39.toInt(),0xffffeb3b.toInt(),0xffffc107.toInt(),0xffff9800.toInt(),0xffff5722.toInt())
    private val colorNames = arrayOf("Red","Pink","Purple","Deep purple","Indigo","Blue","Light blue","Cyan","Teal","Green","Light green","Lime","Yellow","Amber","Orange","Deep orange")
    private val poller = object : Runnable {
        override fun run() {
            if (connected) { sendGcode("M105", false); sendGcode("M114", false); requestPsuState(); main.postDelayed(this, (prefs.getInt("rate", 5).coerceIn(1, 120) * 1000L)) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        loadPrinters()
        selectedPrinter = prefs.getInt("selected", 0).coerceIn(0, max(0, printers.size - 1))
        activePanel = panels.firstOrNull { it.name == prefs.getString("activePanel", Panel.CONSOLE.name) } ?: Panel.CONSOLE
        accent = colors[prefs.getInt("accent", 8).coerceIn(0, colors.lastIndex)]
        buildMain()
        if (prefs.getBoolean("awake", true) && connected) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun buildMain() {
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(8), dp(12), dp(8)); setBackgroundColor(0xfff4f6f8.toInt()) }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.TOP; background = rounded(Color.WHITE, 18); setPadding(dp(8), dp(8), dp(8), dp(8)) }
        val dpadColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.TOP }
        status = text(if (connected) "Connected" else "Disconnected", 14, 0xff45515c.toInt()).apply { setTypeface(null, android.graphics.Typeface.BOLD); gravity = Gravity.START or Gravity.CENTER_VERTICAL }
        val dpadHeader = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val menu = button("☰", accent) { showMainMenu(it) }
        dpadHeader.addView(menu, LinearLayout.LayoutParams(dp(48), dp(42)))
        dpadHeader.addView(status, LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginStart = dp(4) })
        dpadColumn.addView(dpadHeader, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42)))
        dpadColumn.addView(makeDpad(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        top.addView(dpadColumn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2.2f))
        val zBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(dp(4), 0, dp(4), 0) }
        val up = button("+", accent) { jog("Z", step) }
        zBox.addView(up, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)))
        zSlider = ZSlider(this).apply { onCommit = { value -> zPosition = value; sendGcode("G90\nG1 Z${fmt(value)} F600") } }
        zBox.addView(zSlider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        val down = button("−", accent) { jog("Z", -step) }
        zBox.addView(down, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)))
        top.addView(zBox, LinearLayout.LayoutParams(0, dp(210), 1.25f))
        root.addView(top, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(226)))
        val controls = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(6), 0, dp(6)) }
        controls.addView(text("Step", 14, Color.DKGRAY))
        val spinner = Spinner(this)
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, arrayOf("0.1 mm", "1 mm", "10 mm", "100 mm"))
        spinner.setSelection(1)
        spinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) { step = floatArrayOf(.1f, 1f, 10f, 100f)[position] }
        }
        controls.addView(spinner, LinearLayout.LayoutParams(dp(125), dp(48)))
        val home = button("⌂  Home", accent) { sendGcode("G28") }
        controls.addView(home, LinearLayout.LayoutParams(0, dp(44), 1f))
        root.addView(controls)
        val divider = View(this).apply { setBackgroundColor(0xffdce1e5.toInt()) }
        root.addView(divider, LinearLayout.LayoutParams(-1, dp(1)))
        panelHost = FrameLayout(this)
        root.addView(panelHost, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        showPanel(activePanel)
        refreshStatus()
    }

    private fun makeDpad(): View {
        val grid = android.widget.GridLayout(this).apply { rowCount = 3; columnCount = 3; useDefaultMargins = false; alignmentMode = android.widget.GridLayout.ALIGN_BOUNDS }
        val up = button("▲", accent) { jog("Y", step) }
        val left = button("◀", accent) { jog("X", -step) }
        val center = text("XY", 12, 0xff77818a.toInt()).apply { gravity = Gravity.CENTER }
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
        when (panel) {
            Panel.CONSOLE -> panelHost.addView(consolePanel())
            Panel.VIDEO -> panelHost.addView(TextView(this).apply { text = "Printer video stream\n\nNot configured"; gravity = Gravity.CENTER; textSize = 18f; setTextColor(0xff65717b.toInt()); background = rounded(Color.WHITE, 14) })
            Panel.XY -> panelHost.addView(XYPad(this))
            Panel.TEMP -> panelHost.addView(HistoryGraph(this, "Nozzle / bed temperature (°C)", tempHistory, accent))
            Panel.ZGRAPH -> panelHost.addView(HistoryGraph(this, "Z height (mm)", zHistory, accent))
        }
    }

    private fun consolePanel(): View {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = rounded(Color.WHITE, 14); setPadding(dp(10), dp(8), dp(10), dp(8)) }
        val scroll = ScrollView(this)
        consoleText = text(consoleLines.joinToString("\n"), 13, 0xff263238.toInt()).apply { typeface = android.graphics.Typeface.MONOSPACE; setPadding(dp(4), dp(4), dp(4), dp(4)) }
        scroll.addView(consoleText)
        box.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        commandInput = EditText(this).apply { hint = "Enter G-code"; setSingleLine(true); textSize = 14f; imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEND; setOnEditorActionListener { _, _, _ -> submitCommand(); true } }
        row.addView(commandInput, LinearLayout.LayoutParams(0, dp(48), 1f))
        row.addView(button("Send", accent) { submitCommand() }, LinearLayout.LayoutParams(dp(76), dp(42)))
        box.addView(row)
        return box
    }

    private fun submitCommand() { val line = commandInput.text.toString().trim(); if (line.isNotEmpty()) { sendGcode(line); commandInput.setText("") } }
    private var menuDialog: AlertDialog? = null

    private fun showMainMenu(anchor: View) {
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), dp(8)) }
        content.addView(text("Current view:", 14, 0xff45515c.toInt()).apply { setTypeface(null, android.graphics.Typeface.BOLD); setPadding(0, dp(4), 0, dp(4)) })
        val choices = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        loadPanelOrder().forEach { panel ->
            val radio = RadioButton(this).apply {
                id = View.generateViewId(); text = panel.label; isChecked = activePanel == panel; setPadding(0, dp(2), 0, dp(2))
                setOnClickListener { activePanel = panel; prefs.edit().putString("activePanel", panel.name).apply(); showPanel(panel); refreshStatus(); menuDialog?.dismiss() }
            }
            choices.addView(radio)
        }
        content.addView(choices)
        val separator = View(this).apply { setBackgroundColor(0xffdce1e5.toInt()) }
        content.addView(separator, LinearLayout.LayoutParams(-1, dp(1)).apply { setMargins(0, dp(8), 0, dp(8)) })
        val psuRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(4), dp(4), 0, dp(4)) }
        psuStateLabel = text("Power supply: ${psuStateText()}", 16, 0xff263238.toInt()).apply { gravity = Gravity.CENTER_VERTICAL }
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
        val item = TextView(this).apply { text = label; textSize = 16f; setTextColor(0xff263238.toInt()); gravity = Gravity.CENTER_VERTICAL; setPadding(dp(4), dp(12), dp(4), dp(12)); setOnClickListener { menuDialog?.dismiss(); action() } }
        parent.addView(item, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun showSettings() {
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), dp(4)) }
        val choose = button("Current printer: ${printers.getOrNull(selectedPrinter)?.name ?: "None selected"}  ›", accent) { showPrinterPicker() }
        content.addView(choose, LinearLayout.LayoutParams(-1, dp(52)))
        val colorButton = button("Accent color: ${colorNames[prefs.getInt("accent", 8).coerceIn(0, 15)]}  ●", accent) { chooseColor() }
        content.addView(colorButton, LinearLayout.LayoutParams(-1, dp(50)))
        val arrangeButton = button("Arrange bottom panels", accent) { arrangePanels() }
        content.addView(arrangeButton, LinearLayout.LayoutParams(-1, dp(50)))
        val rate = EditText(this).apply { hint = "Control pad auto-update rate (seconds)"; inputType = android.text.InputType.TYPE_CLASS_NUMBER; setText(prefs.getInt("rate", 5).toString()) }
        content.addView(rate)
        val awake = CheckBox(this).apply { text = "Keep screen awake while connected"; isChecked = prefs.getBoolean("awake", true) }
        content.addView(awake)
        val dialog = AlertDialog.Builder(this).setTitle("Settings").setView(content).setPositiveButton("Save", null).setNegativeButton("Close", null).create()
        dialog.setOnShowListener { dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            prefs.edit().putInt("rate", (rate.text.toString().toIntOrNull() ?: 5).coerceIn(1,120)).putBoolean("awake", awake.isChecked).apply()
            if (connected && awake.isChecked) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            dialog.dismiss()
        } }
        dialog.show()
    }

    private fun chooseColor() {
        val names = colorNames.mapIndexed { i, name -> "●  $name" }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Accent color · Material primary 500").setItems(names) { _, i -> prefs.edit().putInt("accent",i).apply(); accent = colors[i]; buildMain() }.show()
    }

    private fun showPrinterPicker() {
        val names = printers.map { "${it.name}  ·  ${it.host}:${it.port}" }.toMutableList()
        names.add("＋  Add printer")
        val dialog = AlertDialog.Builder(this).setTitle("Printers").setItems(names.toTypedArray()) { _, which ->
            if (which == printers.size) editPrinter(null) else { selectedPrinter = which; prefs.edit().putInt("selected", which).apply(); refreshStatus() }
        }.create()
        dialog.setOnShowListener { dialog.listView.setOnItemLongClickListener { _, _, position, _ -> if (position < printers.size) { dialog.dismiss(); printerActions(position) }; true } }
        dialog.show()
    }

    private fun printerActions(index: Int) {
        val options = arrayOf("Connect", "Forget", "Modify")
        AlertDialog.Builder(this).setTitle(printers[index].name).setItems(options) { _, which ->
            when (which) {
                0 -> { selectedPrinter = index; prefs.edit().putInt("selected",index).apply(); connect() }
                1 -> AlertDialog.Builder(this).setMessage("Forget ${printers[index].name}?").setPositiveButton("Forget") { _, _ -> printers.removeAt(index); savePrinters(); selectedPrinter = selectedPrinter.coerceIn(0,max(0,printers.size-1)); prefs.edit().putInt("selected",selectedPrinter).apply(); refreshStatus() }.setNegativeButton("Cancel", null).show()
                2 -> editPrinter(index)
            }
        }.show()
    }

    private fun editPrinter(index: Int?) {
        val old = index?.let { printers[it] }
        val form = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20),dp(4),dp(20),0) }
        fun field(label: String, value: String, number: Boolean = false): EditText = EditText(this).apply { hint = label; setText(value); if (number) inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL; setSingleLine(true) }
        val name = field("Name", old?.name ?: "Printer")
        val host = field("Printer IP address", old?.host ?: "192.168.1.100")
        val port = field("Printer port", old?.port?.toString() ?: "23", true)
        val bx = field("Bed X size (mm)", old?.bedX?.toString() ?: "220", true)
        val by = field("Bed Y size (mm)", old?.bedY?.toString() ?: "220", true)
        val z = field("Printer Z max height (mm)", old?.zMax?.toString() ?: "250", true)
        listOf(name,host,port,bx,by,z).forEach { form.addView(it) }
        AlertDialog.Builder(this).setTitle(if (old == null) "Add printer" else "Modify printer").setView(form).setPositiveButton("Save") { _, _ ->
            val p = Printer(name.text.toString().ifBlank { "Printer" }, host.text.toString().trim(), port.text.toString().toIntOrNull()?.coerceIn(1,65535) ?: 23, bx.text.toString().toFloatOrNull()?.coerceAtLeast(1f) ?: 220f, by.text.toString().toFloatOrNull()?.coerceAtLeast(1f) ?: 220f, z.text.toString().toFloatOrNull()?.coerceAtLeast(1f) ?: 250f)
            if (index == null) printers.add(p) else printers[index] = p
            savePrinters(); selectedPrinter = (index ?: printers.lastIndex).coerceIn(0,max(0,printers.lastIndex)); prefs.edit().putInt("selected",selectedPrinter).apply(); refreshStatus()
        }.setNegativeButton("Cancel",null).show()
    }

    private fun arrangePanels() {
        val order = loadPanelOrder().toMutableList()
        var selected = 0
        val dialog = AlertDialog.Builder(this).setTitle("Arrange bottom panels").setSingleChoiceItems(order.map { it.label }.toTypedArray(),0) { _, which -> selected = which }.setNegativeButton("Done",null).create()
        dialog.setButton(AlertDialog.BUTTON_NEUTRAL, "Move up", null as Message?)
        dialog.setButton(AlertDialog.BUTTON_POSITIVE, "Move down", null as Message?)
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { if (selected > 0) { java.util.Collections.swap(order,selected,selected-1); savePanelOrder(order); dialog.dismiss(); arrangePanels() } }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { if (selected < order.lastIndex) { java.util.Collections.swap(order,selected,selected+1); savePanelOrder(order); dialog.dismiss(); arrangePanels() } }
        }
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
                main.post { refreshStatus(); appendConsole("Connected to ${p.host}:${p.port}"); main.removeCallbacks(poller); main.postDelayed(poller,1000); requestPsuState(); if (prefs.getBoolean("awake",true)) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
                val reader = BufferedReader(InputStreamReader(s.getInputStream(),Charsets.UTF_8))
                while (connected && !s.isClosed) {
                    try { val line = reader.readLine() ?: break; main.post { parseReply(line) } } catch (_: java.net.SocketTimeoutException) { }
                }
                if (connected) main.post { disconnect(); appendConsole("Connection closed") }
            } catch (e: Exception) { main.post { connected = false; refreshStatus(); appendConsole("Connect failed: ${e.message ?: "network error"}") } }
        }
    }

    private fun disconnect() {
        connected = false; psuOn = null; psuCommandPending = false; updatePsuMenu(); main.removeCallbacks(poller)
        try { socket?.close() } catch (_: Exception) { }
        socket = null; synchronized(this) { writer = null }; window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); refreshStatus(); appendConsole("Disconnected")
    }

    private fun sendGcode(command: String, echo: Boolean = true) {
        val lines = command.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        if (echo) lines.forEach { appendConsole("> $it") }
        if (!connected) { if (echo) appendConsole("Not connected"); return }
        io.execute { try { synchronized(this) { lines.forEach { line -> writer?.apply { write(line); write("\n"); flush() } } } } catch (e: Exception) { main.post { appendConsole("Send failed: ${e.message}"); disconnect() } } }
    }

    private fun parseReply(line: String) {
        appendConsole(line)
        val psuState = Regex("(?i)(?:power\\s+supply(?:\\s+state)?|psu)\\s*(?:is|:|=)\\s*(on|off)\\b").find(line)?.groupValues?.get(1)
        if (psuState != null) {
            psuOn = psuState.equals("on", ignoreCase = true)
            psuCommandPending = false
            updatePsuMenu()
        }
        val temp = Regex("(?:T:|T0:)([0-9]+(?:\\.[0-9]+)?)").find(line)?.groupValues?.get(1)?.toFloatOrNull()
        if (temp != null) { tempHistory.add(temp); if (tempHistory.size > 80) tempHistory.removeAt(0); if (activePanel == Panel.TEMP) showPanel(activePanel) }
        val z = Regex("Z:([+-]?[0-9]+(?:\\.[0-9]+)?)").find(line)?.groupValues?.get(1)?.toFloatOrNull()
        if (z != null) { zPosition = z; zHistory.add(z); if (zHistory.size > 80) zHistory.removeAt(0); zSlider.invalidate(); if (activePanel == Panel.ZGRAPH) showPanel(activePanel) }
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
        status.setTextColor(if (connected) accent else 0xff5d6872.toInt())
    }

    private fun appendConsole(line: String) {
        consoleLines.add(line); if (consoleLines.size > 300) consoleLines.removeAt(0)
        if (::consoleText.isInitialized) { consoleText.text = consoleLines.joinToString("\n"); (consoleText.parent as? ScrollView)?.post { (consoleText.parent as? ScrollView)?.fullScroll(View.FOCUS_DOWN) } }
    }

    private fun loadPrinters() {
        printers.clear()
        val raw = prefs.getString("printers", "") ?: ""
        if (raw.isNotBlank()) try { val arr = org.json.JSONArray(raw); for (i in 0 until arr.length()) { val o=arr.getJSONObject(i); printers.add(Printer(o.optString("name"),o.optString("host"),o.optInt("port",23),o.optDouble("x",220.0).toFloat(),o.optDouble("y",220.0).toFloat(),o.optDouble("z",250.0).toFloat())) } } catch (_: Exception) { }
    }
    private fun savePrinters() { val arr=org.json.JSONArray(); printers.forEach { p -> arr.put(org.json.JSONObject().put("name",p.name).put("host",p.host).put("port",p.port).put("x",p.bedX.toDouble()).put("y",p.bedY.toDouble()).put("z",p.zMax.toDouble())) }; prefs.edit().putString("printers",arr.toString()).apply() }
    private fun loadPanelOrder(): List<Panel> { val saved=prefs.getString("panelOrder","") ?: ""; val parsed=saved.split(',').mapNotNull { n -> panels.firstOrNull { it.name == n } }; return (parsed + panels.filterNot { parsed.contains(it) }) }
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
            paint.color=Color.WHITE; c.drawRoundRect(0f,0f,w,h,dp(14).toFloat(),dp(14).toFloat(),paint)
            paint.color=0xffe9eef1.toInt(); c.drawRoundRect(l,t,l+rw,t+rh,dp(8).toFloat(),dp(8).toFloat(),paint)
            paint.color=0xffc4cdd3.toInt(); paint.style=Paint.Style.STROKE; paint.strokeWidth=dp(1).toFloat(); c.drawRoundRect(l,t,l+rw,t+rh,dp(8).toFloat(),dp(8).toFloat(),paint); paint.style=Paint.Style.FILL
            paint.color=accent; c.drawCircle(l+(xPosition/(p?.bedX ?: 220f)).coerceIn(0f,1f)*rw,t+rh-(yPosition/(p?.bedY ?: 220f)).coerceIn(0f,1f)*rh,dp(8).toFloat(),paint)
            paint.color=0xff4c5961.toInt(); paint.textSize=dp(12).toFloat(); c.drawText("Touch bed to move X/Y",l,t+rh+dp(22),paint)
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
                    // ACTION_UP must be handled separately from DOWN/MOVE; otherwise tap moves
                    // update the target visually but never send the move command.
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
        override fun onDraw(c: Canvas) { super.onDraw(c); val cx=width/2f; val top=dp(12).toFloat(); val bottom=height-dp(12).toFloat(); val range=(printers.getOrNull(selectedPrinter)?.zMax ?: 250f).coerceAtLeast(1f); val displayedPosition=if(tracking) value else zPosition; val y=bottom-(displayedPosition/range).coerceIn(0f,1f)*(bottom-top); paint.color=if(tracking&&canceled)0xffc6cbd0.toInt() else 0xffd7e2e4.toInt(); paint.strokeWidth=dp(10).toFloat(); paint.strokeCap=Paint.Cap.ROUND;c.drawLine(cx,top,cx,bottom,paint); paint.color=if(tracking&&canceled)0xff9ea5aa.toInt() else accent;c.drawLine(cx,bottom,cx,y,paint);paint.color=Color.WHITE;c.drawCircle(cx,y,dp(14).toFloat(),paint);paint.color=if(tracking&&canceled)0xff9ea5aa.toInt() else accent;c.drawCircle(cx,y,dp(10).toFloat(),paint);paint.color=0xff36434b.toInt();paint.textSize=dp(11).toFloat();val label="Z ${fmt(displayedPosition)}";c.drawText(label,cx-paint.measureText(label)/2,dp(10).toFloat(),paint) }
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
        override fun onDraw(c:Canvas){super.onDraw(c);p.color=Color.WHITE;c.drawRoundRect(0f,0f,width.toFloat(),height.toFloat(),dp(14).toFloat(),dp(14).toFloat(),p);p.color=0xff263238.toInt();p.textSize=dp(15).toFloat();c.drawText(title,dp(14).toFloat(),dp(26).toFloat(),p);val l=dp(36).toFloat();val r=width-dp(12).toFloat();val t=dp(44).toFloat();val b=height-dp(26).toFloat();p.color=0xffdfe5e8.toInt();p.strokeWidth=1f;for(i in 0..3)c.drawLine(l,t+(b-t)*i/3,r,t+(b-t)*i/3,p);if(values.isEmpty()){p.color=0xff77818a.toInt();p.textSize=dp(13).toFloat();c.drawText("Waiting for printer data…",l+dp(8), (t+b)/2,p);return};val lo=values.minOrNull() ?: 0f;val hi=values.maxOrNull() ?: 1f;val span=max(.1f,hi-lo);val path=Path();values.forEachIndexed{i,v->val x=l+(r-l)*i/max(1,values.size-1);val y=b-(v-lo)/span*(b-t);if(i==0)path.moveTo(x,y)else path.lineTo(x,y)};p.color=color;p.style=Paint.Style.STROKE;p.strokeWidth=dp(3).toFloat();c.drawPath(path,p);p.style=Paint.Style.FILL;p.textSize=dp(12).toFloat();c.drawText("${fmt(hi)}",dp(4).toFloat(),t+dp(4),p);c.drawText("${fmt(lo)}",dp(4).toFloat(),b,p)}
    }
}
