package io.nekohasekai.sagernet.ui.diagnostics

import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.widget.LinearLayout
import com.google.android.material.button.MaterialButton
import io.nekohasekai.sagernet.databinding.ActivityCliConsoleBinding
import io.nekohasekai.sagernet.ktx.onMainDispatcher
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import io.nekohasekai.sagernet.ui.ThemedActivity
import org.json.JSONObject

/**
 * On-device CLI & script console supporting D-pad / TV remote quick actions, keyboard entry,
 * multi-line scripts, and live event/ByeDPI/core inspection.
 */
class CliConsoleActivity : ThemedActivity() {

    private lateinit var binding: ActivityCliConsoleBinding
    private val transcript = StringBuilder()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityCliConsoleBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val presets = listOf(
            "help",
            "status",
            "events 30",
            "logs byedpi 40",
            "byedpi status",
            "byedpi probe",
            "matrix",
            "failover status",
            "env",
            "test",
        )
        val density = resources.displayMetrics.density
        presets.forEach { cmd ->
            val btn = MaterialButton(this).apply {
                text = cmd
                isAllCaps = false
                isFocusable = true
                minHeight = (44 * density).toInt()
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    marginEnd = (6 * density).toInt()
                }
                setOnClickListener { runCommandText(cmd) }
            }
            binding.cliQuickBar.addView(btn)
        }

        binding.cliRunButton.setOnClickListener {
            val raw = binding.cliInputEdit.text?.toString().orEmpty().trim()
            if (raw.isNotEmpty()) {
                runCommandText(raw)
                binding.cliInputEdit.setText("")
            }
        }

        binding.cliClearButton.setOnClickListener {
            transcript.clear()
            binding.cliOutputText.text = ""
        }

        binding.cliInputEdit.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN && !event.isShiftPressed) {
                binding.cliRunButton.performClick()
                true
            } else {
                false
            }
        }

        appendOutput("TunXBox CLI ready. Enter 'help' or multi-line script.")
        runCommandText("status")
    }

    private fun runCommandText(text: String) {
        appendOutput("\n$ $text")
        binding.cliRunButton.isEnabled = false
        runOnDefaultDispatcher {
            val res = runCatching {
                DiagnosticMcpController.executeCli(JSONObject().put("script", text))
            }.getOrElse { err ->
                JSONObject().put("ok", false).put("output", "ERR: ${err.message ?: err.javaClass.simpleName}")
            }
            val outText = res.optString("output", "").ifBlank { res.toString(2) }
            onMainDispatcher {
                if (!isFinishing && !isDestroyed) {
                    appendOutput(outText)
                    binding.cliRunButton.isEnabled = true
                }
            }
        }
    }

    private fun appendOutput(line: String) {
        if (transcript.length > 24_000) {
            transcript.delete(0, transcript.length - 16_000)
        }
        if (transcript.isNotEmpty()) transcript.append('\n')
        transcript.append(line)
        binding.cliOutputText.text = transcript.toString()
        binding.cliScroll.post { binding.cliScroll.fullScroll(View.FOCUS_DOWN) }
    }
}
