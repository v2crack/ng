package com.v2ray.ang.ui

import android.graphics.Color
import android.text.TextUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import android.content.Context
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.contracts.BaseAdapterListener
import com.v2ray.ang.databinding.ItemRecyclerSubSettingBinding
import com.v2ray.ang.dto.SubscriptionCache
import com.v2ray.ang.fmt.AmneziaFmt
import com.v2ray.ang.handler.ByeDpiStrategyStore
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsChangeManager
import com.v2ray.ang.helper.ItemTouchHelperAdapter
import com.v2ray.ang.helper.ItemTouchHelperViewHolder
import com.v2ray.ang.util.Utils
import com.v2ray.ang.viewmodel.SubscriptionsViewModel

class SubSettingRecyclerAdapter(
    private val viewModel: SubscriptionsViewModel,
    private val adapterListener: BaseAdapterListener?
) : RecyclerView.Adapter<SubSettingRecyclerAdapter.MainViewHolder>(), ItemTouchHelperAdapter {

    /**
     * The ByeDPI page is listed here too, at its real position, so its tab can be moved relative to
     * the subscriptions. It is not a subscription: it has no URL, cannot be edited or deleted, and
     * only its position is stored.
     */
    /**
     * Subscriptions shown as rows here, in tab order.
     *
     * Mirrors what the tab strip shows: the empty "Default" group is not a tab, so it is not a row
     * either. Listing it here made the list order and the tab order differ by one, and a page set
     * second in the list appeared third among the tabs.
     */
    private fun rows(): List<SubscriptionCache> = viewModel.getAll().filterNot {
        it.guid == AppConfig.DEFAULT_SUBSCRIPTION_ID &&
            MmkvManager.decodeServerList(it.guid).isEmpty()
    }

    fun byeDpiIndex(): Int = MmkvManager
        .decodeSettingsInt(AppConfig.PREF_BYEDPI_PAGE_INDEX, Int.MAX_VALUE)
        .coerceIn(0, rows().size)

    private fun persistByeDpiIndex(index: Int) {
        MmkvManager.encodeSettings(AppConfig.PREF_BYEDPI_PAGE_INDEX, index)
    }

    override fun getItemCount() = rows().size + 1

    private fun isByeDpiRow(position: Int) = position == byeDpiIndex()

    /** Index into the subscription list for a row position. */
    /** Row position to subscription index, given the ByeDPI row position [byeDpiRow]. */
    private fun subIndex(position: Int, byeDpiRow: Int = byeDpiIndex()): Int =
        if (position > byeDpiRow) position - 1 else position

    override fun onBindViewHolder(holder: MainViewHolder, position: Int) {
        val subscriptions = rows()
    if (isByeDpiRow(position)) {
        bindByeDpiRow(holder)
        return
    }
    val subId = subscriptions[subIndex(position)].guid
    val subItem = subscriptions[subIndex(position)].subscription
    holder.itemSubSettingBinding.tvName.text = subItem.remarks
    holder.itemSubSettingBinding.tvUrl.text = if (AmneziaFmt.isVpnKey(subItem.url)) {
        holder.itemView.context.getString(R.string.sub_setting_amnezia_key)
    } else {
        subItem.url
    }
    holder.itemSubSettingBinding.chkEnable.isChecked = subItem.enabled
    holder.itemSubSettingBinding.tvLastUpdated.text = Utils.formatTimestamp(subItem.lastUpdated)
    holder.itemView.setBackgroundColor(Color.TRANSPARENT)

    // Для постоянной группы: скрываем URL и блокируем редактирование, но оставляем удаление
    if (subItem.isPermanent) {
        // Скрываем URL и связанные элементы
        holder.itemSubSettingBinding.layoutUrl.visibility = View.GONE
        holder.itemSubSettingBinding.layoutShare.visibility = View.GONE
        holder.itemSubSettingBinding.layoutLastUpdated.visibility = View.GONE
        holder.itemSubSettingBinding.chkEnable.visibility = View.GONE
        
        // Кнопка удаления - ВИДИМА!
        holder.itemSubSettingBinding.layoutRemove.visibility = View.VISIBLE
        
        // Редактирование - запрещено
        holder.itemSubSettingBinding.layoutEdit.isEnabled = false
        holder.itemSubSettingBinding.layoutEdit.alpha = 0.5f
        
        // Убираем возможность нажать на саму строку для редактирования
        holder.itemSubSettingBinding.layoutEdit.setOnClickListener(null)
    } else {
        // Обычные группы - всё как обычно
        holder.itemSubSettingBinding.layoutUrl.visibility = View.VISIBLE
        holder.itemSubSettingBinding.layoutShare.visibility = View.VISIBLE
        holder.itemSubSettingBinding.layoutLastUpdated.visibility = View.VISIBLE
        holder.itemSubSettingBinding.chkEnable.visibility = View.VISIBLE
        holder.itemSubSettingBinding.layoutRemove.visibility = View.VISIBLE
        holder.itemSubSettingBinding.layoutEdit.isEnabled = true
        holder.itemSubSettingBinding.layoutEdit.alpha = 1f
        
        holder.itemSubSettingBinding.layoutEdit.setOnClickListener {
            adapterListener?.onEdit(subId, position)
        }
    }

    // Кнопка удаления работает для всех (включая постоянные)
    holder.itemSubSettingBinding.layoutRemove.setOnClickListener {
        adapterListener?.onRemove(subId, position)
    }

    // Остальной код для URL и т.д. (только для непостоянных)
    if (!subItem.isPermanent && TextUtils.isEmpty(subItem.url)) {
        holder.itemSubSettingBinding.layoutUrl.visibility = View.GONE
        holder.itemSubSettingBinding.layoutShare.visibility = View.INVISIBLE
        holder.itemSubSettingBinding.chkEnable.visibility = View.INVISIBLE
        holder.itemSubSettingBinding.layoutLastUpdated.visibility = View.INVISIBLE
    } else if (!subItem.isPermanent) {
        holder.itemSubSettingBinding.layoutShare.setOnClickListener {
            adapterListener?.onShare(subItem.url)
        }
    }
}

    /**
     * Renders the ByeDPI row as a read-only entry: name, strategy count, and nothing to edit.
     *
     * Every control that would act on a subscription is hidden rather than disabled, because a
     * greyed-out "delete" on a page that cannot be deleted only invites doubt.
     */
    private fun bindByeDpiRow(holder: MainViewHolder) {
        val b = holder.itemSubSettingBinding
        val context: Context = holder.itemView.context
        b.tvName.text = context.getString(R.string.bye_dpi_title)
        val count = try { ByeDpiStrategyStore.count() } catch (_: Exception) { 0 }
        b.tvUrl.text = context.getString(R.string.bye_dpi_sub_row_summary, count)
        b.layoutUrl.visibility = View.VISIBLE
        b.layoutLastUpdated.visibility = View.GONE
        b.layoutShare.visibility = View.GONE
        b.layoutRemove.visibility = View.GONE
        b.chkEnable.visibility = View.GONE
        b.layoutEdit.isEnabled = false
        b.layoutEdit.alpha = 1f
        b.layoutEdit.setOnClickListener(null)
        holder.itemView.setBackgroundColor(Color.TRANSPARENT)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): MainViewHolder {
        return MainViewHolder(
            ItemRecyclerSubSettingBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false
            )
        )
    }

    class MainViewHolder(val itemSubSettingBinding: ItemRecyclerSubSettingBinding) :
        BaseViewHolder(itemSubSettingBinding.root), ItemTouchHelperViewHolder

    open class BaseViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        /**
         * Lift the row while it is being dragged.
         *
         * A subtle scale and elevation rather than the old flat light-grey fill: the grey flush
         * looked like a rendering glitch on the dark theme, and it also hid the fact that the row
         * is *floating* over the others. Elevation makes the shadow do the work.
         */
        fun onItemSelected() {
            itemView.animate()
                .scaleX(1.02f)
                .scaleY(1.02f)
                .setDuration(120L)
                .start()
            itemView.elevation = 12f * itemView.resources.displayMetrics.density
            itemView.alpha = 0.95f
        }

        fun onItemClear() {
            itemView.animate()
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(120L)
                .start()
            itemView.elevation = 0f
            itemView.alpha = 1f
        }
    }

    /**
     * Called by `ItemTouchHelper` for every row the dragged item crosses.
     *
     * This fires many times per drag, so both the adapter and the storage have to apply the same
     * *move* (remove + insert) rather than a swap - a swap would undo the previous crossing and the
     * order would end up scrambled.
     */
    override fun onItemMove(fromPosition: Int, toPosition: Int): Boolean {
        val b = byeDpiIndex()
        if (fromPosition == toPosition) return false

        if (fromPosition == b) {
            // Dragging ByeDPI itself only changes where its page sits.
            persistByeDpiIndex(toPosition.coerceIn(0, rows().size))
            notifyItemMoved(fromPosition, toPosition)
            return true
        }
        // Both indices are computed against the ByeDPI row position as it is *now*. Moving that
        // row first and then asking for the indices shifted the mapping by one, so the wrong pair
        // of subscriptions was swapped and the stored order did not match what was dropped.
        // The ByeDPI row is not a subscription, so a drop onto or past it maps outside the list;
        // clamping turns that into "move to the end" instead of a silent no-op.
        val visible = rows()
        val all = viewModel.getAll()
        val lastVisible = visible.size - 1
        val fromRow = subIndex(fromPosition, b).coerceIn(0, lastVisible)
        val toRow = subIndex(toPosition, b).coerceIn(0, lastVisible)
        // Map by id: the visible list can be shorter than the stored one, so positions differ.
        val fromSub = all.indexOfFirst { it.guid == visible[fromRow].guid }
        val toSub = all.indexOfFirst { it.guid == visible[toRow].guid }

        // A subscription crossed the ByeDPI row, so the row shifts by one to keep its place.
        var newByeDpi = b
        if (fromPosition < b && toPosition >= b) newByeDpi = b - 1
        if (fromPosition > b && toPosition <= b) newByeDpi = b + 1

        viewModel.move(fromSub, toSub)
        if (newByeDpi != b) persistByeDpiIndex(newByeDpi)
        notifyItemMoved(fromPosition, toPosition)
        return true
    }

    /**
     * Called once the item is dropped.
     *
     * The full `notifyDataSetChanged()` that used to happen here is deliberately gone: rebinding
     * every row mid-gesture made the list flash and, worse, could reorder it again while the
     * animation was still running. The order is already persisted by [onItemMove].
     *
     * The main screen is only told to rebuild its tabs here, once, rather than on every crossed row.
     */
    override fun onItemMoveCompleted() {
        SettingsChangeManager.makeSetupGroupTab()
    }

    override fun onItemDismiss(position: Int) {
    }
}
