package io.nekohasekai.sagernet.ui.tv
import android.view.ViewGroup
import androidx.leanback.widget.Presenter
import io.nekohasekai.sagernet.R
class GroupCardPresenter: Presenter() {
 private val delegate=ActionPresenter()
 override fun onCreateViewHolder(parent: ViewGroup)=delegate.onCreateViewHolder(parent)
 override fun onBindViewHolder(holder: ViewHolder,item: Any?) {
  val group=item as TvGroupCard;val context=holder.view.context
  val count=context.getString(if(group.collapsed)R.string.tv_group_row_count_collapsed else R.string.tv_group_row_count,group.count)
  val action=group.progressText ?: context.getString(if(group.selected)R.string.tv_group_row_selected else R.string.tv_group_row_choose)
  delegate.onBindViewHolder(holder,TvAction(group.id,group.name,count+"\n"+action,R.drawable.ic_remote_groups))
  holder.view.isActivated=group.selected
  holder.view.contentDescription=group.name+". "+count+". "+action
 }
 override fun onUnbindViewHolder(holder: ViewHolder){holder.view.isActivated=false;delegate.onUnbindViewHolder(holder)}
}
class FunctionCardPresenter: Presenter() {
 private val delegate=ActionPresenter()
 override fun onCreateViewHolder(parent: ViewGroup)=delegate.onCreateViewHolder(parent)
 override fun onBindViewHolder(holder: ViewHolder,item: Any?) {
  val entry=item as TvFunctionCard
  delegate.onBindViewHolder(holder,TvAction(entry.id.toLong(),entry.title,holder.view.context.getString(R.string.tv_function_direct),iconFor(entry.id)))
 }
 override fun onUnbindViewHolder(holder: ViewHolder)=delegate.onUnbindViewHolder(holder)
 companion object {
  internal fun iconFor(id: Int): Int = when (id) {
   R.id.nav_configuration -> R.drawable.ic_action_description
   R.id.nav_group -> R.drawable.ic_baseline_view_list_24
   R.id.nav_route -> R.drawable.ic_maps_directions
   R.id.nav_settings -> R.drawable.ic_action_settings
   R.id.nav_setup_wizard -> R.drawable.baseline_construction_24
   R.id.nav_logcat -> R.drawable.ic_baseline_bug_report_24
   R.id.nav_traffic -> R.drawable.ic_baseline_transform_24
   R.id.nav_lan_discovery -> R.drawable.ic_device_data_usage
   R.id.nav_tools -> R.drawable.baseline_construction_24
   R.id.nav_remote_diagnostics -> R.drawable.ic_baseline_bug_report_24
   R.id.nav_tuiguang -> R.drawable.ic_social_share
   R.id.nav_faq -> R.drawable.ic_device_data_usage
   R.id.nav_help_guide -> R.drawable.ic_action_description
   R.id.nav_app_updates -> R.drawable.ic_baseline_update_24
   R.id.nav_about -> R.drawable.ic_baseline_info_24
   else -> R.drawable.ic_baseline_more_vert_24
  }
 }
}
/** Separate namespaces avoid focus collisions between group IDs and profile IDs. */
object TvGroupRows {
 const val BASE=1_000_000_000_000L
 fun orderedGroupIds(ids: List<Long>,selected: Long)=ids.filter {it==selected}+ids.filter {it!=selected}
 fun row(group: Long)=BASE+group
 fun focus(item: Any?)=when(item) {
  is TvQualityCard -> item.id;is TvConnectionCard -> item.id
  is TvLanProxyCard -> item.id
  is TvAction -> item.id
  is TvProfileCard -> item.id
  is TvGroupCard -> -BASE-item.id
  is TvFunctionCard -> item.id.toLong()
  is TvEmptyHint -> Long.MIN_VALUE+item.groupId
  else -> -1L
 }
}
