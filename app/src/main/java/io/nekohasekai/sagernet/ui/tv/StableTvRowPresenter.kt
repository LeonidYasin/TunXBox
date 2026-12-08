package io.nekohasekai.sagernet.ui.tv

import androidx.leanback.widget.BaseGridView
import androidx.leanback.widget.FocusHighlight
import androidx.leanback.widget.ListRowPresenter
import androidx.leanback.widget.RowPresenter

/** Horizontal touch scroll must not resize/recenter every row under the user's finger. */
class StableTvRowPresenter(private val compact: Boolean) :
    ListRowPresenter(if (compact) FocusHighlight.ZOOM_FACTOR_NONE else FocusHighlight.ZOOM_FACTOR_SMALL) {
    init {
        // Leanback dims non-focused rows, adds shadow overlays, and cascades row activation
        // (SYNC_ACTIVATED_TO_EXPANDED) onto every child tile — giving unselected cards false cyan borders.
        selectEffectEnabled = false
        shadowEnabled = false
        syncActivatePolicy = SYNC_ACTIVATED_CUSTOM
    }
    override fun initializeRowViewHolder(holder: RowPresenter.ViewHolder) {
        super.initializeRowViewHolder(holder)
        stabilize(holder)
        if (compact) {
            val grid = (holder as ListRowPresenter.ViewHolder).gridView
            grid.setFocusScrollStrategy(BaseGridView.FOCUS_SCROLL_ITEM)
            grid.setWindowAlignment(BaseGridView.WINDOW_ALIGN_BOTH_EDGE)
        }
    }
    override fun onRowViewSelected(holder: RowPresenter.ViewHolder, selected: Boolean) {
        super.onRowViewSelected(holder, selected)
        stabilize(holder)
    }
    override fun onRowViewExpanded(holder: RowPresenter.ViewHolder, expanded: Boolean) {
        super.onRowViewExpanded(holder, expanded)
        stabilize(holder)
    }
    override fun freeze(holder: RowPresenter.ViewHolder, freeze: Boolean) {
        super.freeze(holder, freeze)
        stabilize(holder)
    }
    private fun stabilize(holder: RowPresenter.ViewHolder) {
        val grid = (holder as ListRowPresenter.ViewHolder).gridView
        grid.setAnimateChildLayout(false)
        if (compact) {
            val padding = (8 * grid.resources.displayMetrics.density).toInt()
            grid.setPadding(grid.paddingLeft, padding, grid.paddingRight, padding)
        }
    }
}
