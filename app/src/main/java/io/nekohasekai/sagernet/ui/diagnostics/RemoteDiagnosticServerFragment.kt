package io.nekohasekai.sagernet.ui.diagnostics

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.core.view.ViewCompat
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.databinding.LayoutRemoteDiagnosticsBinding
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import io.nekohasekai.sagernet.ktx.runOnMainDispatcher
import io.nekohasekai.sagernet.ktx.showAllowingStateLoss
import io.nekohasekai.sagernet.ui.ToolbarFragment
import io.nekohasekai.sagernet.widget.ListListener
import io.nekohasekai.sagernet.widget.QRCodeDialog

class RemoteDiagnosticServerFragment : ToolbarFragment(R.layout.layout_remote_diagnostics) {

    private var tokenVisible = false
    private var suppressSwitchCallbacks = false
    private lateinit var binding: LayoutRemoteDiagnosticsBinding

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        ViewCompat.setOnApplyWindowInsetsListener(view, ListListener)
        toolbar.setTitle(R.string.menu_remote_diagnostics)
        binding = LayoutRemoteDiagnosticsBinding.bind(view)

        binding.mcpEnabledSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitchCallbacks) return@setOnCheckedChangeListener
            val ctx = requireContext().applicationContext
            runOnDefaultDispatcher {
                if (isChecked) {
                    DiagnosticMcpController.start(ctx)
                } else {
                    DiagnosticMcpController.stop()
                }
                runOnMainDispatcher { refreshUi() }
            }
        }

        binding.mcpControlSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitchCallbacks) return@setOnCheckedChangeListener
            DiagnosticMcpPreferences.allowRemoteControl = isChecked
            refreshUi()
        }

        binding.mcpToggleTokenButton.setOnClickListener {
            tokenVisible = !tokenVisible
            renderToken()
        }

        binding.mcpCopyTokenButton.setOnClickListener {
            copyToClipboard("tunxbox-mcp-token", DiagnosticMcpPreferences.token())
            Toast.makeText(requireContext(), R.string.remote_diag_token_copied, Toast.LENGTH_SHORT).show()
        }

        binding.mcpCopyConfigButton.setOnClickListener {
            val primaryUrl = DiagnosticMcpConfigHelper.selectPrimaryBaseUrl(
                DiagnosticMcpController.lanUrls(),
                DiagnosticMcpPreferences.preferredPort,
            )
            val snippet = DiagnosticMcpConfigHelper.buildPrettyMcpConfigJson(
                primaryUrl,
                DiagnosticMcpPreferences.token(),
            )
            copyToClipboard("tunxbox-mcp-config", snippet)
            Toast.makeText(requireContext(), R.string.remote_diag_config_copied, Toast.LENGTH_SHORT).show()
        }

        binding.mcpShowQrButton.setOnClickListener {
            if (!DiagnosticMcpController.isRunning()) {
                Toast.makeText(requireContext(), R.string.remote_diag_qr_stopped, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val primaryUrl = DiagnosticMcpConfigHelper.selectPrimaryBaseUrl(
                DiagnosticMcpController.lanUrls(),
                DiagnosticMcpPreferences.preferredPort,
            )
            val compactJson = DiagnosticMcpConfigHelper.buildCompactMcpConfigJson(
                primaryUrl,
                DiagnosticMcpPreferences.token(),
            )
            QRCodeDialog(compactJson, "TunXBox MCP\n$primaryUrl/mcp")
                .showAllowingStateLoss(parentFragmentManager, "mcp_connect_qr")
        }

        binding.mcpRotateTokenButton.setOnClickListener {
            val ctx = requireContext().applicationContext
            runOnDefaultDispatcher {
                DiagnosticMcpPreferences.rotateToken()
                if (DiagnosticMcpPreferences.enabled) {
                    DiagnosticMcpController.restart(ctx)
                }
                runOnMainDispatcher {
                    refreshUi()
                    Toast.makeText(ctx, R.string.remote_diag_token_rotated, Toast.LENGTH_SHORT).show()
                }
            }
        }

        binding.mcpRefreshButton.setOnClickListener {
            refreshUi()
        }

        binding.mcpOpenCliButton.setOnClickListener {
            startActivity(Intent(requireContext(), CliConsoleActivity::class.java))
        }

        refreshUi()
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
    }

    private fun refreshUi() {
        if (!::binding.isInitialized) return
        suppressSwitchCallbacks = true
        binding.mcpEnabledSwitch.isChecked = DiagnosticMcpPreferences.enabled
        binding.mcpControlSwitch.isChecked = DiagnosticMcpPreferences.allowRemoteControl
        suppressSwitchCallbacks = false

        val port = DiagnosticMcpController.currentPort()
        val running = DiagnosticMcpController.isRunning() && port != null
        binding.mcpStatusBody.text = if (running) {
            getString(R.string.remote_diag_running, port, DiagnosticMcpController.requestCount())
        } else {
            getString(R.string.remote_diag_stopped)
        }

        val urls = DiagnosticMcpController.lanUrls()
        binding.mcpUrlsText.text = if (urls.isEmpty()) {
            "—"
        } else {
            urls.joinToString("\n") { base ->
                "$base/mcp  |  $base/api/v1/status"
            }
        }

        renderToken()

        runOnDefaultDispatcher {
            val snap = runCatching {
                DiagnosticMcpController.captureFullSnapshotJson(logLimit = 25)
            }.getOrElse { err ->
                err.message ?: err.javaClass.simpleName
            }
            runOnMainDispatcher {
                if (isAdded) {
                    binding.mcpSnapshotText.text = snap
                }
            }
        }
    }

    private fun renderToken() {
        val token = DiagnosticMcpPreferences.token()
        val shown = if (tokenVisible) token else "${token.take(6)}••••••••••••••••${token.takeLast(4)}"
        binding.mcpTokenText.text = "Bearer $shown"
        binding.mcpToggleTokenButton.setText(
            if (tokenVisible) R.string.remote_diag_hide_token else R.string.remote_diag_show_token
        )
        renderInlineQr(token)
    }

    private fun renderInlineQr(token: String) {
        val running = DiagnosticMcpController.isRunning()
        if (!tokenVisible || !running) {
            binding.mcpQrContainer.visibility = View.GONE
            return
        }
        val primaryUrl = DiagnosticMcpConfigHelper.selectPrimaryBaseUrl(
            DiagnosticMcpController.lanUrls(),
            DiagnosticMcpPreferences.preferredPort,
        )
        val payload = DiagnosticMcpConfigHelper.buildCompactMcpConfigJson(primaryUrl, token)
        val sizePx = (220 * resources.displayMetrics.density).toInt().coerceAtLeast(220)
        val bmp = runCatching { QRCodeDialog.encodeBitmap(payload, sizePx) }.getOrNull()
        if (bmp == null) {
            binding.mcpQrContainer.visibility = View.GONE
            return
        }
        binding.mcpQrImage.setImageBitmap(bmp)
        binding.mcpQrCaption.text = "$primaryUrl/mcp"
        binding.mcpQrContainer.visibility = View.VISIBLE
    }

    private fun copyToClipboard(label: String, text: String) {
        val cm = requireContext().getSystemService(ClipboardManager::class.java)
        cm?.setPrimaryClip(ClipData.newPlainText(label, text))
    }
}
