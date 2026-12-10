package io.xob0t.t2d.ui

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import io.xob0t.t2d.R
import io.xob0t.t2d.input.Action
import io.xob0t.t2d.input.ControlType
import io.xob0t.t2d.input.TouchControl
import io.xob0t.t2d.input.TouchEditorView
import io.xob0t.t2d.input.TouchLayout
import io.xob0t.t2d.input.TouchLayoutStore

/**
 * The touch-control editor: a live preview (drag/pinch/selection handled by [TouchEditorView])
 * next to a panel of properties, presets and structural actions. Edits work on a deep copy; only
 * Save writes it back, Cancel discards — the running game never sees a half-edited layout.
 */
class TouchEditorActivity : AppCompatActivity() {

    private lateinit var store: TouchLayoutStore
    private lateinit var editorView: TouchEditorView
    private lateinit var working: TouchLayout

    private lateinit var spinnerPreset: Spinner
    private lateinit var spinnerAction: Spinner
    private lateinit var editLabel: EditText
    private lateinit var seekSize: SeekBar
    private lateinit var seekOpacity: SeekBar
    private lateinit var seekSensitivity: SeekBar
    private lateinit var seekDeadZone: SeekBar
    private lateinit var textSize: TextView
    private lateinit var textOpacity: TextView
    private lateinit var textSensitivity: TextView
    private lateinit var textDeadZone: TextView
    private lateinit var checkSnap: CheckBox
    private lateinit var panelHint: TextView
    private lateinit var btnDuplicate: Button
    private lateinit var btnDelete: Button

    /** True while the panel pushes values into widgets (stops listener feedback loops). */
    private var suppress = false

    /** Spinners fire an initial callback with index 0 when their adapter lands — must not count as a user pick. */
    private var presetSeeded = false
    private var actionSeeded = false

    private val actions: List<Action> = Action.values().toList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_editor)
        immersive()

        store = TouchLayoutStore(this)
        working = store.load().deepCopy()

        editorView = findViewById(R.id.editor_view)
        spinnerPreset = findViewById(R.id.spinner_preset)
        spinnerAction = findViewById(R.id.spinner_action)
        editLabel = findViewById(R.id.edit_label)
        seekSize = findViewById(R.id.seek_size)
        seekOpacity = findViewById(R.id.seek_opacity)
        seekSensitivity = findViewById(R.id.seek_sensitivity)
        seekDeadZone = findViewById(R.id.seek_deadzone)
        textSize = findViewById(R.id.text_size)
        textOpacity = findViewById(R.id.text_opacity)
        textSensitivity = findViewById(R.id.text_sensitivity)
        textDeadZone = findViewById(R.id.text_deadzone)
        checkSnap = findViewById(R.id.check_snap)
        panelHint = findViewById(R.id.panel_hint)
        btnDuplicate = findViewById(R.id.btn_duplicate)
        btnDelete = findViewById(R.id.btn_delete)

        editorView.layout = working
        editorView.onSelectionChanged = { refreshPanel() }
        editorView.onLayoutChanged = { refreshValues() }

        setupTopBar()
        setupPresets()
        setupActions()
        setupStructuralButtons()
        setupSliders()
        setupLabel()
        setupSnap()

        refreshPanel()
    }

    private fun setupTopBar() {
        findViewById<MaterialButton>(R.id.btn_save).setOnClickListener {
            store.save(working)
            Toast.makeText(this, R.string.editor_saved, Toast.LENGTH_SHORT).show()
            finish()
        }
        findViewById<Button>(R.id.btn_cancel).setOnClickListener { finish() }
    }

    private fun setupPresets() {
        val names = listOf(
            getString(R.string.editor_preset_default),
            getString(R.string.editor_preset_left),
            getString(R.string.editor_preset_minimal)
        )
        val keys = listOf("default", "mirrored", "minimal")
        spinnerPreset.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, names
        )
        spinnerPreset.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>?, view: View?, position: Int, id: Long
            ) {
                if (suppress) return
                if (!presetSeeded) {
                    presetSeeded = true
                    return
                }
                working = TouchLayout.named(keys[position])
                editorView.layout = working
                refreshPanel()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    private fun setupActions() {
        val labels = actions.map { labelRes(it) }.map { getString(it) }
        spinnerAction.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, labels
        )
        spinnerAction.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>?, view: View?, position: Int, id: Long
            ) {
                if (suppress) return
                if (!actionSeeded) {
                    actionSeeded = true
                    return
                }
                val c = editorView.selected() ?: return
                c.action = actions[position]
                editorView.invalidate()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    private fun setupStructuralButtons() {
        findViewById<Button>(R.id.btn_add_stick).setOnClickListener {
            addControl(ControlType.STICK, Action.MOVE)
        }
        findViewById<Button>(R.id.btn_add_button).setOnClickListener {
            addControl(ControlType.BUTTON, Action.FIRE)
        }
        btnDuplicate.setOnClickListener {
            val c = editorView.selected() ?: return@setOnClickListener
            val copy = c.copy(id = working.newId())
            copy.cx = (copy.cx + 0.05f).coerceIn(0f, 1f)
            copy.cy = (copy.cy + 0.07f).coerceIn(0f, 1f)
            working.controls.add(copy)
            editorView.select(copy.id)
            refreshPanel()
        }
        btnDelete.setOnClickListener {
            val c = editorView.selected() ?: return@setOnClickListener
            working.removeById(c.id)
            editorView.select(null)
            refreshPanel()
        }
        findViewById<Button>(R.id.btn_reset).setOnClickListener {
            working = TouchLayout.default()
            editorView.layout = working
            refreshPanel()
        }
    }

    private fun addControl(type: ControlType, action: Action) {
        val c = TouchControl(
            id = working.newId(),
            type = type,
            action = action,
            label = if (type == ControlType.BUTTON) "GO" else "",
            cx = 0.5f,
            cy = 0.45f,
            size = if (type == ControlType.STICK) 0.28f else 0.15f
        )
        working.controls.add(c)
        editorView.select(c.id)
        refreshPanel()
    }

    private fun setupSliders() {
        seekSize.max = 1000
        seekOpacity.max = 100
        seekSensitivity.max = 180  // 0.20 .. 2.00
        seekDeadZone.max = 60

        seekSize.onProgress(listener = listener@{ _, p, _ ->
            val c = editorView.selected() ?: return@listener
            c.size = TouchControl.MIN_SIZE +
                (TouchControl.MAX_SIZE - TouchControl.MIN_SIZE) * (p / 1000f)
            refreshValues()
            editorView.invalidate()
        })
        seekOpacity.onProgress(listener = listener@{ _, p, _ ->
            val c = editorView.selected() ?: return@listener
            c.opacity = (p / 100f).coerceAtLeast(TouchControl.MIN_OPACITY)
            refreshValues()
        })
        seekSensitivity.onProgress(listener = listener@{ _, p, _ ->
            val c = editorView.selected() ?: return@listener
            c.sensitivity = 0.2f + p / 100f
            refreshValues()
        })
        seekDeadZone.onProgress(listener = listener@{ _, p, _ ->
            val c = editorView.selected() ?: return@listener
            c.deadZone = p / 100f
            refreshValues()
        })
    }

    private fun SeekBar.onProgress(listener: (SeekBar, Int, Boolean) -> Unit) {
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (suppress) return
                listener(sb, progress, fromUser)
            }

            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })
    }

    private fun setupLabel() {
        editLabel.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (suppress) return
                val c = editorView.selected() ?: return
                c.label = s?.toString()?.take(TouchControl.LABEL_MAX) ?: ""
                editorView.invalidate()
            }
        })
    }

    private fun setupSnap() {
        checkSnap.setOnCheckedChangeListener { _, checked ->
            editorView.snapToGrid = checked
        }
        editorView.snapToGrid = checkSnap.isChecked
    }

    /** Pushes the selection into every widget (guarded against listener feedback). */
    private fun refreshPanel() {
        val c = editorView.selected()
        suppress = true
        try {
            val panelViews = listOf<View>(
                spinnerAction, editLabel, seekSize, seekOpacity,
                seekSensitivity, seekDeadZone
            )
            for (v in panelViews) v.alpha = if (c == null) 0.35f else 1f
            btnDuplicate.isEnabled = c != null
            btnDelete.isEnabled = c != null
            panelHint.visibility = if (c == null) View.VISIBLE else View.GONE

            if (c != null) {
                spinnerAction.setSelection(actions.indexOf(c.action).coerceAtLeast(0))
                if (editLabel.text.toString() != c.label) editLabel.setText(c.label)
            }
            refreshValues()
        } finally {
            suppress = false
        }
    }

    /** Slider positions + value captions for the current selection. */
    private fun refreshValues() {
        val c = editorView.selected()
        suppress = true
        try {
            if (c != null) {
                val sizeP = (((c.size - TouchControl.MIN_SIZE) /
                    (TouchControl.MAX_SIZE - TouchControl.MIN_SIZE)) * 1000).toInt()
                    .coerceIn(0, 1000)
                seekSize.progress = sizeP
                seekOpacity.progress = (c.opacity * 100).toInt().coerceIn(0, 100)
                seekSensitivity.progress = ((c.sensitivity - 0.2f) * 100).toInt().coerceIn(0, 180)
                seekDeadZone.progress = (c.deadZone * 100).toInt().coerceIn(0, 60)
            }
            textSize.value(getString(R.string.editor_size), c?.let { pct(it.size, TouchControl.MIN_SIZE, TouchControl.MAX_SIZE) })
            textOpacity.value(getString(R.string.editor_opacity), c?.let { (it.opacity * 100).toInt() })
            textSensitivity.value(getString(R.string.editor_sensitivity), c?.let { (it.sensitivity * 100).toInt() })
            textDeadZone.value(getString(R.string.editor_deadzone), c?.let { (it.deadZone * 100).toInt() })
        } finally {
            suppress = false
        }
    }

    private fun pct(v: Float, min: Float, max: Float): Int =
        (((v - min) / (max - min)) * 100).toInt().coerceIn(0, 100)

    private fun TextView.value(label: String, v: Int?) {
        text = if (v == null) label else "$label · $v%"
    }

    private fun labelRes(action: Action): Int = when (action) {
        Action.NONE -> R.string.action_none
        Action.MOVE -> R.string.action_move
        Action.JUMP -> R.string.action_jump
        Action.FIRE -> R.string.action_fire
        Action.INTERACT -> R.string.action_interact
        Action.PAUSE -> R.string.action_pause
    }
}
