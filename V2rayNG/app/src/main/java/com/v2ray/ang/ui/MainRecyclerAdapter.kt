package com.v2ray.ang.ui

import android.content.Context
import android.graphics.Color
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout
import android.content.res.ColorStateList
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.contracts.MainAdapterListener
import com.v2ray.ang.databinding.ItemRecyclerFooterBinding
import com.v2ray.ang.databinding.ItemRecyclerMainBinding
import com.v2ray.ang.dto.ProfileItem
import com.v2ray.ang.dto.ServersCache
import com.v2ray.ang.extension.nullIfBlank
import com.v2ray.ang.handler.AngConfigManager
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.helper.ItemTouchHelperAdapter
import com.v2ray.ang.helper.ItemTouchHelperViewHolder
import com.v2ray.ang.viewmodel.MainViewModel
import com.v2ray.ang.util.DynamicColorHelper
import com.v2ray.ang.util.PanelBlurHelper
import com.v2ray.ang.util.UiButtonsManager
import com.v2ray.ang.util.Utils
import java.util.Collections

class MainRecyclerAdapter(
    private val mainViewModel: MainViewModel,
    private val adapterListener: MainAdapterListener?
) : RecyclerView.Adapter<MainRecyclerAdapter.BaseViewHolder>(), ItemTouchHelperAdapter {
    companion object {
        const val VIEW_TYPE_ITEM = 1
        const val VIEW_TYPE_FOOTER = 2

        /** Payloads that let a single row update without rebinding (and animating) the whole card. */
        private const val PAYLOAD_PING = "payload_ping"
        private const val PAYLOAD_SELECTION = "payload_selection"
        private const val PAYLOAD_APPEARANCE = "payload_appearance"
        private const val PAYLOAD_GEO = "payload_geo"

        /**
         * How far a card travels while fading in.
         *
         * Deliberately small. Cards in a two-column grid sit only a few dp apart, so a long rise
         * made a row slide over the card above it and the list looked like it was tearing.
         */
        private const val APPEAR_RISE_DP = 10f

        /** Long enough to notice, short enough not to delay reading the row. */
        private const val APPEAR_DURATION_MS = 240L

        /**
         * Delay between consecutive *rows* of the entrance.
         *
         * Rows, not items: the two cards of a grid row are side by side, and staggering them
         * separately made the right card visibly lag behind the left one.
         */
        private const val APPEAR_STAGGER_MS = 26L

        /** The first screenful settles quickly instead of the last row starting noticeably late. */
        private const val APPEAR_MAX_STAGGER_MS = 130L

        /** Drag feedback: the card lifts a little instead of being painted flat grey. */
        private const val DRAG_SCALE = 1.02f
        private const val DRAG_ANIM_MS = 120L
        private const val DRAG_ELEVATION_DP = 8f

        /** Stable id of the add-profile row; profile ids start at 1. */
        private const val FOOTER_ID = -1L
    }

    private val doubleColumnDisplay =
        MmkvManager.decodeSettingsBool(AppConfig.PREF_DOUBLE_COLUMN_DISPLAY, true)
    private var data: MutableList<ServersCache> = mutableListOf()

    init {
        // Stable ids let ItemAnimator match a row before and after a move instead of treating the
        // moved card as a fresh one, which used to make drag-and-drop fade the whole list.
        setHasStableIds(true)
    }

    /**
     * Stable ids for [getItemId].
     *
     * Assigned from a counter instead of using a string hash: a 32-bit hash can collide, and two
     * rows with the same id make RecyclerView throw while it tries to match them.
     */
    private val stableIds = HashMap<String, Long>()
    private var nextStableId = 1L

    private fun stableIdFor(guid: String): Long = stableIds.getOrPut(guid) { nextStableId++ }

    /**
     * Plays the "float up" entrance: the card rises the last few dp and fades in.
     *
     * Only the first pass calls this, never a bind. Binding happens constantly - a ping result, a
     * selection change - and restarting (or cancelling) the animation there was what snapped cards
     * opaque mid-flight. Rows that scroll in afterwards simply appear, because fading them while
     * the list is moving read as the whole screen dimming.
     *
     * @param startDelayMs only used by the first screenful: rows start one after another instead of
     *        the whole list popping at once.
     */
    private fun playEntrance(view: View, startDelayMs: Long = 0L) {
        if (view.width <= 0 || view.height <= 0) return

        view.animate().cancel()
        view.alpha = 0f
        view.translationY = APPEAR_RISE_DP * view.resources.displayMetrics.density
        view.animate()
            .alpha(1f)
            .translationY(0f)
            .setStartDelay(startDelayMs)
            .setDuration(APPEAR_DURATION_MS)
            .setInterpolator(DecelerateInterpolator(1.8f))
            .start()
    }

    /**
     * Unlocks the entrance and plays it for every row currently on screen.
     *
     * Idempotent: it is called from [GroupServerFragment.onWindowReady], from `onResume` when the
     * user switches to a tab that was created after the window had already gained focus, and once
     * more after the first layout. All three paths race, and only the first may animate.
     *
     * Staggering is per grid row, not per item, and is capped: the first screenful settles in about
     * 130 ms even in a two-column layout with many visible rows.
     */
    fun startEntrancePass() {
        if (entranceUnlocked) return

        val recycler = recyclerView ?: return
        val spanCount = (recycler.layoutManager as? GridLayoutManager)?.spanCount?.coerceAtLeast(1) ?: 1

        val visible = ArrayList<Pair<View, Int>>(recycler.childCount)
        for (i in 0 until recycler.childCount) {
            val child = recycler.getChildAt(i) ?: continue
            val position = recycler.getChildAdapterPosition(child)
            if (position !in data.indices) continue
            visible.add(child to position / spanCount)
        }
        // Nothing to animate yet (first bind has not happened): stay locked = false so the next
        // call can still play the pass, otherwise the entrance would be silently lost.
        if (visible.isEmpty()) return

        entranceUnlocked = true

        val firstRow = visible.minOf { it.second }

        // The first population can still be mid "add" fade when the window gains focus. Ending those
        // first means the entrance below owns alpha/translation instead of fighting another
        // animator for the same properties.
        recycler.itemAnimator?.endAnimations()

        visible.sortedBy { it.second }.forEach { (child, row) ->
            val delay = ((row - firstRow) * APPEAR_STAGGER_MS)
                .coerceAtMost(APPEAR_MAX_STAGGER_MS)
            playEntrance(child, delay)
        }
    }

    /**
     * True once the entrance may play.
     *
     * Deliberately not "attached": rows come and go constantly, while the list is only worth
     * animating when it first becomes visible.
     */
    private var entranceUnlocked = false

    private var recyclerView: RecyclerView? = null

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        this.recyclerView = recyclerView
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        super.onDetachedFromRecyclerView(recyclerView)
        if (this.recyclerView === recyclerView) this.recyclerView = null
    }

    override fun onViewDetachedFromWindow(holder: BaseViewHolder) {
        super.onViewDetachedFromWindow(holder)
        // A row can leave the screen while its staggered entrance is still running; without this
        // the recycled card could be handed to another position half transparent and shifted.
        holder.itemView.animate().cancel()
        holder.itemView.alpha = 1f
        holder.itemView.translationY = 0f
    }

    fun setData(newData: MutableList<ServersCache>?, position: Int = -1) {
        val incoming = newData ?: mutableListOf()

        // A ping result updates exactly one row. Copying the whole list for every result ran on the
        // main thread once per profile and was a large part of why pinging made the list stutter.
        // Positions only line up while both lists describe the same rows; after a reload (added or
        // removed profiles) the row must be resolved by the diff instead.
        if (position in incoming.indices && data.size == incoming.size) {
            val current = data.getOrNull(position)
            val updated = incoming[position]
            if (current?.guid == updated.guid) {
                data[position] = updated
                notifyItemChanged(position, PAYLOAD_PING)
                return
            }
        }

        val old = data
        val oldSize = old.size
        val newDataCopy = incoming.toMutableList()

        // A full reload used to be notifyDataSetChanged: every card was rebound and the list could
        // not animate additions or removals. The diff turns the same event into granular updates,
        // which leaves untouched rows alone (the startup ping ends with one of these) and lets the
        // item animator move, fade and slide the rows that actually changed.
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize() = oldSize

            override fun getNewListSize() = newDataCopy.size

            override fun areItemsTheSame(oldPosition: Int, newPosition: Int) =
                old[oldPosition].guid == newDataCopy[newPosition].guid

            override fun areContentsTheSame(oldPosition: Int, newPosition: Int) =
                old[oldPosition] == newDataCopy[newPosition]
        }, true)

        data = newDataCopy
        diff.dispatchUpdatesTo(this)

        // The ping badge is not part of the cache - it lives in MMKV - so the diff cannot see that
        // the results were cleared. Repaint just that badge on every row after a reload.
        if (data.isNotEmpty()) {
            notifyItemRangeChanged(0, data.size, PAYLOAD_PING)
        }
    }

    override fun getItemCount() = data.size + 1

    override fun getItemId(position: Int): Long {
        // The footer has no profile; a sentinel keeps its id stable across rebinds.
        return if (position in data.indices) {
            stableIdFor(data[position].guid)
        } else {
            FOOTER_ID
        }
    }

    /** Repaints just the card background, without rebinding the row's contents. */
    fun refreshAppearance() {
        if (data.isEmpty()) return
        notifyItemRangeChanged(0, data.size, PAYLOAD_APPEARANCE)
    }

    /** Repaints just the geo badge of every row (after a locations check). */
    fun refreshGeo() {
        if (data.isEmpty()) return
        notifyItemRangeChanged(0, data.size, PAYLOAD_GEO)
    }

    /** Repaints the geo badge of a single row (a lookup for one profile has just finished). */
    fun refreshGeoAt(position: Int) {
        if (position in data.indices) {
            notifyItemChanged(position, PAYLOAD_GEO)
        }
    }

    override fun onBindViewHolder(holder: BaseViewHolder, position: Int) {
        onBindViewHolder(holder, position, mutableListOf())
    }

    override fun onBindViewHolder(holder: BaseViewHolder, position: Int, payloads: MutableList<Any>) {
        if (holder !is MainViewHolder) return
        val item = data.getOrNull(position) ?: return

        // Payloads only make sense on a row that already shows this profile. A holder that has just
        // been created (or recycled from another position) must get the full bind, otherwise a
        // payload-only update would leave its texts, icons and click listeners empty.
        if (payloads.isNotEmpty() && holder.boundGuid == item.guid) {
            when {
                payloads.contains(PAYLOAD_APPEARANCE) -> {
                    bindCardBackground(holder)
                    return
                }

                payloads.contains(PAYLOAD_PING) -> {
                    bindPing(holder, item.guid)
                    return
                }

                payloads.contains(PAYLOAD_SELECTION) -> {
                    bindSelection(holder, item.guid)
                    return
                }

                payloads.contains(PAYLOAD_GEO) -> {
                    bindGeo(holder, item.guid)
                    return
                }
            }
        }

        bindFull(holder, position, item)
    }

    private fun bindCardBackground(holder: MainViewHolder) {
        val context = holder.itemMainBinding.root.context
        // Translucent panel: the blurred backdrop is drawn behind the list, so the card itself
        // must stay transparent instead of painting its own surface colour.
        holder.itemMainBinding.itemBg.setCardBackgroundColor(
            if (PanelBlurHelper.isEnabled()) {
                Color.TRANSPARENT
            } else {
                DynamicColorHelper.cardColor(context, R.color.md_theme_surface_real)
            }
        )
    }

    private fun bindPing(holder: MainViewHolder, guid: String) {
        val view = holder.itemMainBinding.tvTestResult
        val profile = MmkvManager.decodeServerConfig(guid)
        if (AngConfigManager.isAmneziaGatewayProfile(profile)) {
            // Amnezia gateway deliberately has no ping, matching the official client.
            view.visibility = android.view.View.GONE
            view.text = ""
            view.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, 0, 0)
            return
        }
        val affiliation = MmkvManager.decodeServerAffiliationInfo(guid)
        val context = holder.itemMainBinding.root.context
        val delay = affiliation?.testDelayMillis ?: 0L
        // A failed measurement is a cross rather than "-1ms": the minus-one is an internal code and
        // reads as a number, which invites comparing it instead of ignoring it.
        if (delay == 0L) {
            // Nothing measured yet: an empty chip is just noise, so the field disappears until
            // there is a result to show.
            view.visibility = android.view.View.GONE
            view.text = ""
            view.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, 0, 0)
            return
        }
        view.visibility = android.view.View.VISIBLE
        if (delay < 0L) {
            view.text = ""
            // The disc is the same icon the bottom bar shows; the chip only frames a number.
            view.setBackgroundResource(0)
            view.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_not_connected_24dp, 0, 0, 0)
            view.compoundDrawableTintList =
                ColorStateList.valueOf(ContextCompat.getColor(context, R.color.colorStatusDisconnected))
            view.contentDescription = context.getString(R.string.toast_failure)
        } else {
            view.setBackgroundResource(R.drawable.bg_rounded)
            view.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, 0, 0)
            view.contentDescription = null
            view.text = affiliation?.getTestDelayString().orEmpty()
            view.setTextColor(pingColor(context, delay))
        }
    }

    /**
     * Country flag + two-letter code of the profile's server, shown left of the ping.
     * Filled by the "Проверить локации" action; hidden until a code is cached.
     */
    private fun bindGeo(holder: MainViewHolder, guid: String) {
        val code = MmkvManager.decodeGeoCode(guid)
        if (code.isNullOrBlank()) {
            holder.itemMainBinding.tvGeo.visibility = View.GONE
            holder.itemMainBinding.tvGeo.text = ""
        } else {
            holder.itemMainBinding.tvGeo.visibility = View.VISIBLE
            holder.itemMainBinding.tvGeo.text =
                "${Utils.countryCodeToEmoji(code)} ${code.uppercase()}"
        }
    }

    /** 0 ms is green (120°), 1000 ms and above is red (0°), through yellow in between. */
    private fun pingColor(context: Context, delay: Long): Int {
        if (delay < 0L) {
            return ContextCompat.getColor(context, R.color.colorPingRed)
        }
        val normalized = (delay / 1000f).coerceIn(0f, 1f)
        return Color.HSVToColor(floatArrayOf(120f * (1f - normalized), 1f, 1f))
    }

    private fun bindSelection(holder: MainViewHolder, guid: String) {
        holder.itemMainBinding.layoutIndicator.setBackgroundResource(
            if (guid == MmkvManager.getSelectServer()) R.color.colorIndicator else 0
        )
    }

    private fun bindTextSizes(holder: MainViewHolder) {
        val titleSize = UiButtonsManager.profileTitleTextSize().toFloat()
        val detailsSize = UiButtonsManager.profileDetailsTextSize().toFloat()
        val b = holder.itemMainBinding

        // Colours come from the theme, as before. What changes on a bright backdrop is only the
        // rim: it keeps the same palette while making the glyphs legible.
        // The title gets a slightly heavier rim than the small chip text, which would otherwise
        // close up: the rim is drawn centred on the glyph outline.
        b.tvName.outlineWidth = DynamicColorHelper.cardOutlineWidthPx(b.root.context, dp = 2.2f)
        val detailOutline = DynamicColorHelper.cardOutlineWidthPx(b.root.context, dp = 1.6f)
        b.tvType.outlineWidth = detailOutline
        b.tvStatistics.outlineWidth = detailOutline
        b.tvGeo.outlineWidth = detailOutline
        b.tvSubscription.outlineWidth = detailOutline
        // The ping is deliberately left plain: it already carries its own colour coding, and a rim
        // on a short coloured value only makes it noisy.

        holder.itemMainBinding.tvName.setTextSize(TypedValue.COMPLEX_UNIT_SP, titleSize)
        holder.itemMainBinding.tvType.setTextSize(TypedValue.COMPLEX_UNIT_SP, detailsSize)
        holder.itemMainBinding.tvStatistics.setTextSize(TypedValue.COMPLEX_UNIT_SP, detailsSize)
        holder.itemMainBinding.tvSubscription.setTextSize(TypedValue.COMPLEX_UNIT_SP, detailsSize)
        holder.itemMainBinding.tvGeo.setTextSize(TypedValue.COMPLEX_UNIT_SP, detailsSize)
        holder.itemMainBinding.tvTestResult.setTextSize(TypedValue.COMPLEX_UNIT_SP, detailsSize)
    }

    private fun bindCardHeight(holder: MainViewHolder) {
        val density = holder.itemView.resources.displayMetrics.density
        val vPad = (UiButtonsManager.profileCardHeight() * density).toInt()
        val hPad = (4 * density).toInt()
        holder.itemMainBinding.infoContainer.setPaddingRelative(hPad, vPad, hPad, vPad)
    }

    private fun setActionButtonsStyle(
        holder: MainViewHolder,
        density: Float,
        iconDp: Int,
        hPadDp: Int,
        vPadDp: Int
    ) {
        val b = holder.itemMainBinding
        val iconPx = (iconDp * density).toInt()
        val hPadPx = (hPadDp * density).toInt()
        val vPadPx = (vPadDp * density).toInt()

        val buttons = listOf(
            b.layoutPin to b.ivPin,
            b.layoutGeo to b.ivGeo,
            b.layoutWhois to b.ivWhois,
            b.layoutShare to b.ivShare,
            b.layoutEdit to b.ivEdit,
            b.layoutRemove to b.ivRemove,
            b.layoutMore to b.ivMore
        )

        for ((wrapper, iv) in buttons) {
            wrapper.setPadding(hPadPx, vPadPx, hPadPx, vPadPx)
            val lp = iv.layoutParams
            if (lp.width != iconPx || lp.height != iconPx) {
                lp.width = iconPx
                lp.height = iconPx
                iv.layoutParams = lp
            }
        }
    }

    /**
     * Positions profile action buttons:
     * - When 3 or fewer buttons are visible, places them vertically on the right side of the card.
     * - When more than 3 buttons are visible, places them horizontally.
     * - When 0 buttons are visible, hides the container.
     */
    private fun applyButtonLayout(holder: MainViewHolder, visibleCount: Int) {
        val binding = holder.itemMainBinding
        val btnLayout = binding.layoutButtons
        val infoContainer = binding.infoContainer
        val contentLayout = binding.layoutContent
        val titleRow = binding.layoutTitleRow
        val density = binding.root.resources.displayMetrics.density

        if (visibleCount == 0) {
            btnLayout.visibility = View.GONE
            if (btnLayout.parent != infoContainer) {
                (btnLayout.parent as? ViewGroup)?.removeView(btnLayout)
                infoContainer.addView(btnLayout)
            }
            return
        }

        btnLayout.visibility = View.VISIBLE

        if (visibleCount <= 3) {
            // Arrange vertically on the right side of infoContainer
            if (btnLayout.parent != infoContainer) {
                (btnLayout.parent as? ViewGroup)?.removeView(btnLayout)
                infoContainer.addView(btnLayout)
            }
            btnLayout.orientation = LinearLayout.VERTICAL
            val lp = btnLayout.layoutParams as? LinearLayout.LayoutParams ?: LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.width = LinearLayout.LayoutParams.WRAP_CONTENT
            lp.height = LinearLayout.LayoutParams.WRAP_CONTENT
            lp.gravity = Gravity.CENTER_VERTICAL or Gravity.END
            lp.topMargin = 0
            btnLayout.layoutParams = lp
            btnLayout.gravity = Gravity.CENTER

            when (visibleCount) {
                3 -> setActionButtonsStyle(holder, density, iconDp = 20, hPadDp = 4, vPadDp = 1)
                2 -> setActionButtonsStyle(holder, density, iconDp = 22, hPadDp = 4, vPadDp = 2)
                else -> setActionButtonsStyle(holder, density, iconDp = 24, hPadDp = 4, vPadDp = 4)
            }
        } else {
            // More than 3 buttons: horizontal layout
            btnLayout.orientation = LinearLayout.HORIZONTAL
            setActionButtonsStyle(holder, density, iconDp = 24, hPadDp = 4, vPadDp = 4)

            if (doubleColumnDisplay) {
                // In double column, place inside contentLayout between title (0) and details (1)
                if (btnLayout.parent != contentLayout) {
                    (btnLayout.parent as? ViewGroup)?.removeView(btnLayout)
                    contentLayout.addView(btnLayout, 1)
                }
                val lp = btnLayout.layoutParams as? LinearLayout.LayoutParams ?: LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.width = LinearLayout.LayoutParams.MATCH_PARENT
                lp.height = LinearLayout.LayoutParams.WRAP_CONTENT
                lp.gravity = Gravity.END
                lp.topMargin = (4 * density).toInt()
                btnLayout.layoutParams = lp
                btnLayout.gravity = Gravity.END or Gravity.CENTER_VERTICAL
            } else {
                // In single column, place inside titleRow to the right of tvName
                if (btnLayout.parent != titleRow) {
                    (btnLayout.parent as? ViewGroup)?.removeView(btnLayout)
                    titleRow.addView(btnLayout)
                }
                val lp = btnLayout.layoutParams as? LinearLayout.LayoutParams ?: LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.width = LinearLayout.LayoutParams.WRAP_CONTENT
                lp.height = LinearLayout.LayoutParams.WRAP_CONTENT
                lp.gravity = Gravity.CENTER_VERTICAL or Gravity.END
                lp.topMargin = 0
                btnLayout.layoutParams = lp
                btnLayout.gravity = Gravity.END or Gravity.CENTER_VERTICAL
            }
        }
    }

    private fun bindFull(holder: MainViewHolder, position: Int, item: ServersCache) {
        val guid = item.guid
        val profile = item.profile

        holder.boundGuid = guid

        // A recycled view may still carry the entrance transform. Reset it here, while the row is
        // detached; on an attached row (a ping rebind) the animation must keep running.
        if (!holder.itemView.isAttachedToWindow) {
            holder.itemView.animate().cancel()
            holder.itemView.alpha = 1f
            holder.itemView.translationY = 0f
        }

        bindCardBackground(holder)
        bindCardHeight(holder)
        bindTextSizes(holder)

        holder.itemMainBinding.tvName.text = profile.remarks
        holder.itemMainBinding.tvStatistics.text = getAddress(profile)
        holder.itemMainBinding.tvType.text = profile.configType.name

        bindPing(holder, guid)
        bindGeo(holder, guid)
        bindSelection(holder, guid)

        // Subscription remarks
        val subRemarks = getSubscriptionRemarks(profile)
        holder.itemMainBinding.tvSubscription.text = subRemarks
        holder.itemMainBinding.layoutSubscription.visibility =
            if (subRemarks.isEmpty()) View.GONE else View.VISIBLE

        // Pin (like) button
        holder.itemMainBinding.ivPin.setImageResource(
            if (mainViewModel.isPinned(guid)) {
                R.drawable.ic_favorite_24dp
            } else {
                R.drawable.ic_favorite_border_24dp
            }
        )
        holder.itemMainBinding.layoutPin.setOnClickListener {
            adapterListener?.onPin(guid, position)
        }

        // Which per-profile buttons exist at all is picked in settings ("Управление кнопками").
        val buttons = UiButtonsManager.profileButtons()
        val isPermanentProfile =
            MmkvManager.decodeSubscription(profile.subscriptionId)?.isPermanent == true ||
                MmkvManager.decodeSubscription(mainViewModel.subscriptionId)?.isPermanent == true

        val pinVisible = buttons.contains(AppConfig.PROFILE_BUTTON_PIN)
        val whoisVisible = buttons.contains(AppConfig.PROFILE_BUTTON_WHOIS)

        val geoVisible = buttons.contains(AppConfig.PROFILE_BUTTON_GEO)
        val shareVisible = !isPermanentProfile && buttons.contains(AppConfig.PROFILE_BUTTON_SHARE)
        val editVisible = buttons.contains(AppConfig.PROFILE_BUTTON_EDIT)
        val removeVisible = buttons.contains(AppConfig.PROFILE_BUTTON_REMOVE)
        val moreVisible = buttons.contains(AppConfig.PROFILE_BUTTON_MORE)

        holder.itemMainBinding.layoutGeo.setOnClickListener { adapterListener?.onGeo(guid, position) }
        holder.itemMainBinding.layoutShare.setOnClickListener { adapterListener?.onShare(guid, profile, position, false) }
        holder.itemMainBinding.layoutEdit.setOnClickListener { adapterListener?.onEdit(guid, position, profile) }
        holder.itemMainBinding.layoutRemove.setOnClickListener { adapterListener?.onRemove(guid, position) }
        holder.itemMainBinding.layoutWhois.setOnClickListener { adapterListener?.onWhois(guid, position) }
        holder.itemMainBinding.layoutMore.setOnClickListener { anchor ->
            androidx.appcompat.widget.PopupMenu(anchor.context, anchor).apply {
                setForceShowIcon(true)
                menu.add(0, 1, 0, R.string.menu_item_edit_config).setIcon(R.drawable.ic_edit_24dp)
                menu.add(0, 2, 1, R.string.menu_item_del_config).setIcon(R.drawable.ic_delete_24dp)
                menu.add(0, 3, 2, R.string.title_whois).setIcon(R.drawable.ic_globe_24dp)
                if (!isPermanentProfile) menu.add(0, 4, 3, R.string.title_configuration_share).setIcon(R.drawable.ic_share_24dp)
                setOnMenuItemClickListener { item ->
                    when (item.itemId) {
                        1 -> adapterListener?.onEdit(guid, position, profile)
                        2 -> adapterListener?.onRemove(guid, position)
                        3 -> adapterListener?.onWhois(guid, position)
                        4 -> adapterListener?.onShare(guid, profile, position, false)
                    }
                    true
                }
                show()
            }
        }
        holder.itemMainBinding.layoutPin.visibility = if (pinVisible) View.VISIBLE else View.GONE
        holder.itemMainBinding.layoutGeo.visibility = if (geoVisible) View.VISIBLE else View.GONE
        holder.itemMainBinding.layoutWhois.visibility = if (whoisVisible) View.VISIBLE else View.GONE
        holder.itemMainBinding.layoutShare.visibility = if (shareVisible) View.VISIBLE else View.GONE
        holder.itemMainBinding.layoutEdit.visibility = if (editVisible) View.VISIBLE else View.GONE
        holder.itemMainBinding.layoutRemove.visibility = if (removeVisible) View.VISIBLE else View.GONE
        holder.itemMainBinding.layoutMore.visibility = if (moreVisible) View.VISIBLE else View.GONE
        val visibleCount = listOf(pinVisible, geoVisible, whoisVisible, shareVisible, editVisible, removeVisible, moreVisible).count { it }

        applyButtonLayout(holder, visibleCount)

        holder.itemMainBinding.infoContainer.setOnClickListener {
            adapterListener?.onSelectServer(guid)
        }
    }

    /**
     * Gets the server address information
     * Hides part of IP or domain information for privacy protection
     * @param profile The server configuration
     * @return Formatted address string
     */
    private fun getAddress(profile: ProfileItem): String {
        return profile.description.nullIfBlank() ?: AngConfigManager.generateDescription(profile)
    }

    /**
     * Gets the subscription remarks information
     * @param profile The server configuration
     * @return Subscription remarks string, or empty string if none
     */
    private fun getSubscriptionRemarks(profile: ProfileItem): String {
        val subRemarks =
            if (mainViewModel.subscriptionId.isEmpty())
                MmkvManager.decodeSubscription(profile.subscriptionId)?.remarks?.firstOrNull()
            else
                null
        return subRemarks?.toString() ?: ""
    }

    fun removeServerSub(guid: String, position: Int) {
        val idx = data.indexOfFirst { it.guid == guid }
        if (idx >= 0) {
            data.removeAt(idx)
            notifyItemRemoved(idx)
        }
    }

    fun setSelectServer(fromPosition: Int, toPosition: Int) {
        if (fromPosition == toPosition) return
        // Only the selection bar changes; rebinding the whole card made both rows cross-fade.
        if (fromPosition in data.indices) {
            notifyItemChanged(fromPosition, PAYLOAD_SELECTION)
        }
        if (toPosition in data.indices) {
            notifyItemChanged(toPosition, PAYLOAD_SELECTION)
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): BaseViewHolder {
        return when (viewType) {
            VIEW_TYPE_ITEM ->
                MainViewHolder(ItemRecyclerMainBinding.inflate(LayoutInflater.from(parent.context), parent, false))

            else ->
                FooterViewHolder(ItemRecyclerFooterBinding.inflate(LayoutInflater.from(parent.context), parent, false))
        }
    }

    override fun getItemViewType(position: Int): Int {
        return if (position == data.size) {
            VIEW_TYPE_FOOTER
        } else {
            VIEW_TYPE_ITEM
        }
    }

    open class BaseViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        open fun onItemSelected() {}
        open fun onItemClear() {}
    }

    class MainViewHolder(val itemMainBinding: ItemRecyclerMainBinding) :
        BaseViewHolder(itemMainBinding.root), ItemTouchHelperViewHolder {

        /** Profile currently shown, so payload-only updates can tell a fresh row from a bound one. */
        var boundGuid: String? = null

        /**
         * Drag feedback: a small lift instead of the old flat grey fill.
         *
         * `setBackgroundColor` replaced the CardView's rounded background, so a card that had been
         * dragged once stayed square and lost its corners. Scale and elevation leave the card itself
         * untouched and read as the row floating over the list.
         */
        override fun onItemSelected() {
            itemView.animate()
                .scaleX(DRAG_SCALE)
                .scaleY(DRAG_SCALE)
                .setDuration(DRAG_ANIM_MS)
                .setInterpolator(DecelerateInterpolator())
                .start()
            itemMainBinding.itemBg.cardElevation =
                DRAG_ELEVATION_DP * itemView.resources.displayMetrics.density
        }

        override fun onItemClear() {
            itemView.animate()
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(DRAG_ANIM_MS)
                .setInterpolator(DecelerateInterpolator())
                .start()
            itemMainBinding.itemBg.cardElevation = 0f
            itemView.alpha = 1f
            // Restore the real card colour: opaque normally, transparent when the blurred backdrop
            // shows through. The old code always painted the opaque surface colour, which turned a
            // dragged card into a solid patch in blur mode.
            itemMainBinding.itemBg.setCardBackgroundColor(
                if (PanelBlurHelper.isEnabled()) {
                    Color.TRANSPARENT
                } else {
                    DynamicColorHelper.cardColor(
                        itemMainBinding.root.context,
                        R.color.md_theme_surface_real
                    )
                }
            )
        }
    }

    class FooterViewHolder(val itemFooterBinding: ItemRecyclerFooterBinding) :
        BaseViewHolder(itemFooterBinding.root)

    override fun onItemMove(fromPosition: Int, toPosition: Int): Boolean {
        // The system "all servers" group has no stored order to update: the card moved but the next
        // reload snapped it back. Refusing the move is honest and keeps the list still.
        if (mainViewModel.subscriptionId.isEmpty()) return false
        if (fromPosition !in data.indices || toPosition !in data.indices) return false

        mainViewModel.swapServer(fromPosition, toPosition)
        Collections.swap(data, fromPosition, toPosition)
        notifyItemMoved(fromPosition, toPosition)
        return true
    }

    override fun onItemMoveCompleted() {
        // do nothing
    }

    override fun onItemDismiss(position: Int) {
    }
}
