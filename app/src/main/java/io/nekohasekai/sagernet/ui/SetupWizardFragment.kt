package io.nekohasekai.sagernet.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.widget.ListListener

/**
 * Friendly Setup Wizard accessible from Phone drawer, Settings, and Android TV "All Tools".
 * Offers 1-click curated presets (defaulting to Russia Optimal) and a 4-question guided builder.
 */
class SetupWizardFragment : ToolbarFragment() {

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val ctx = requireContext()
        val dp = resources.displayMetrics.density
        val pad = (16 * dp).toInt()
        val gap = (10 * dp).toInt()

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        val appbar = inflater.inflate(R.layout.layout_appbar, root, false)
        root.addView(appbar)

        val scroll = ScrollView(ctx).apply {
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }

        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad * 2)
        }

        content.addView(
            TextView(ctx).apply {
                text = getString(R.string.wizard_subtitle)
                textSize = 15f
                setPadding(0, 0, 0, gap)
            },
        )

        content.addView(
            MaterialButton(ctx).apply {
                text = getString(R.string.wizard_start_guided_btn)
                isFocusable = true
                minimumHeight = (52 * dp).toInt()
                setOnClickListener {
                    SetupWizardUi.startGuidedWizard(requireActivity())
                }
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = gap
            },
        )

        content.addView(
            MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = getString(R.string.settings_help_catalog_title)
                isFocusable = true
                minimumHeight = (48 * dp).toInt()
                setOnClickListener {
                    SetupWizardUi.showSettingsHelpCatalogDialog(requireActivity()) {
                        SetupWizardUi.openMainWizardDialog(requireActivity())
                    }
                }
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = pad
            },
        )

        content.addView(
            TextView(ctx).apply {
                text = getString(R.string.wizard_section_presets)
                textSize = 17f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(0, gap / 2, 0, gap)
            },
        )

        for (preset in SetupPresetId.entries) {
            val card = MaterialCardView(ctx).apply {
                isClickable = true
                isFocusable = true
                cardElevation = 2 * dp
                radius = 12 * dp
                setContentPadding(pad, pad, pad, pad)
                setOnClickListener {
                    SetupWizardUi.confirmAndApplyPreset(requireActivity(), preset)
                }
            }
            val cardBody = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
            }
            cardBody.addView(
                TextView(ctx).apply {
                    text = SetupWizardUi.presetTitle(ctx, preset)
                    textSize = 16f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                },
            )
            cardBody.addView(
                TextView(ctx).apply {
                    text = SetupWizardUi.presetDescription(ctx, preset)
                    textSize = 13.5f
                    setPadding(0, (4 * dp).toInt(), 0, 0)
                },
            )
            card.addView(cardBody)
            content.addView(
                card,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    bottomMargin = gap
                },
            )
        }

        scroll.addView(content)
        root.addView(scroll)
        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        ViewCompat.setOnApplyWindowInsetsListener(view, ListListener)
        toolbar.setTitle(R.string.menu_setup_wizard)
    }
}
