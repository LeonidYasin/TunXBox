package io.nekohasekai.sagernet.ui

import android.os.Bundle
import android.view.MenuItem
import android.view.View
import androidx.core.view.ViewCompat
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.widget.ListListener

class SettingsFragment : ToolbarFragment(R.layout.layout_config_settings) {

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        ViewCompat.setOnApplyWindowInsetsListener(view, ListListener)
        toolbar.setTitle(R.string.settings)

        val prefFragment = SettingsPreferenceFragment()
        parentFragmentManager.beginTransaction()
            .replace(R.id.settings, prefFragment)
            .commitAllowingStateLoss()

        toolbar.menu.clear()
        toolbar.menu.add(0, MENU_WIZARD, 0, R.string.menu_setup_wizard).apply {
            setIcon(R.drawable.baseline_construction_24)
            setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
        }
        toolbar.menu.add(0, MENU_HELP, 1, R.string.settings_help_toolbar_btn).apply {
            setIcon(R.drawable.ic_baseline_info_24)
            setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        }
        toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_WIZARD -> {
                    SetupWizardUi.openMainWizardDialog(requireActivity()) {
                        prefFragment.reloadFromWizard()
                    }
                    true
                }
                MENU_HELP -> {
                    SetupWizardUi.showSettingsHelpCatalogDialog(requireActivity()) {
                        SetupWizardUi.openMainWizardDialog(requireActivity()) {
                            prefFragment.reloadFromWizard()
                        }
                    }
                    true
                }
                else -> false
            }
        }
    }

    companion object {
        private const val MENU_WIZARD = 1001
        private const val MENU_HELP = 1002
    }
}