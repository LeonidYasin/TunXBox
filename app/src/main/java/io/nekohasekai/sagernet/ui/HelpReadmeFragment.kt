package io.nekohasekai.sagernet.ui

import android.os.Bundle
import android.view.View
import androidx.core.view.ViewCompat
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.databinding.LayoutHelpReadmeBinding
import io.nekohasekai.sagernet.widget.ListListener

class HelpReadmeFragment : ToolbarFragment(R.layout.layout_help_readme) {

    private lateinit var binding: LayoutHelpReadmeBinding
    private var cachedReadmeAsset: String? = null
    private var cachedReadme: String? = null

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        ViewCompat.setOnApplyWindowInsetsListener(view, ListListener)
        toolbar.setTitle(R.string.menu_help_guide)
        binding = LayoutHelpReadmeBinding.bind(view)

        binding.helpTabGuide.setOnClickListener { showGuide() }
        binding.helpTabSettings.setOnClickListener { showSettingsReference() }
        binding.helpTabReadme.setOnClickListener { showReadme() }

        showGuide()
    }

    private fun showGuide() {
        binding.helpContentText.text = getString(R.string.help_user_guide_body)
        binding.helpScrollView.scrollTo(0, 0)
    }

    private fun showSettingsReference() {
        binding.helpContentText.text = SettingsHelpCatalog.formatFullReference(requireContext())
        binding.helpScrollView.scrollTo(0, 0)
    }

    private fun showReadme() {
        val assetName = io.nekohasekai.sagernet.utils.AppLanguage.readmeAssetForLocale(
            io.nekohasekai.sagernet.utils.AppLanguage.currentEffectiveLocale(requireContext()),
        )
        val readme = if (cachedReadmeAsset == assetName && cachedReadme != null) {
            cachedReadme!!
        } else {
            runCatching {
                requireContext().assets.open(assetName).bufferedReader(Charsets.UTF_8).use { it.readText() }
            }.recoverCatching {
                requireContext().assets.open("README.md").bufferedReader(Charsets.UTF_8).use { it.readText() }
            }.getOrElse {
                getString(R.string.help_user_guide_body)
            }.also {
                cachedReadmeAsset = assetName
                cachedReadme = it
            }
        }
        binding.helpContentText.text = readme
        binding.helpScrollView.scrollTo(0, 0)
    }
}
