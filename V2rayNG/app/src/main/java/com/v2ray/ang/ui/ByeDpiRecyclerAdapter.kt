package com.v2ray.ang.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.cardview.widget.CardView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.color.MaterialColors
import com.v2ray.ang.R
import com.v2ray.ang.handler.ByeDpiStrategy
import com.v2ray.ang.helper.ItemTouchHelperAdapter
import com.v2ray.ang.service.ByeDpiProbeResult
import com.v2ray.ang.util.DynamicColorHelper
import com.v2ray.ang.util.PanelBlurHelper
import com.v2ray.ang.ui.widget.OutlinedTextView
import com.v2ray.ang.util.UiButtonsManager

/**
 * Renders saved strategies the way a subscription renders profiles.
 *
 * The cards deliberately mirror the profile grid: same card surface, same two-column span handling,
 * same footer row, and the same three size preferences. ByeDPI is not a subscription, so nothing
 * here touches profiles, servers or routing - it only draws strategies and forwards the five actions.
 */
class ByeDpiRecyclerAdapter(private val listener: Listener) :
    RecyclerView.Adapter<RecyclerView.ViewHolder>(), ItemTouchHelperAdapter {

    interface Listener {
        fun onSelect(strategy: ByeDpiStrategy)
        fun onFavorite(strategy: ByeDpiStrategy)
        fun onEdit(strategy: ByeDpiStrategy)
        fun onDelete(strategy: ByeDpiStrategy)
        fun onMove(from: Int, to: Int)
    }

    private var items: List<ByeDpiStrategy> = emptyList()
    private var selectedId: String? = null
    private var favorites: Set<String> = emptySet()
    private var results: Map<String, ByeDpiProbeResult> = emptyMap()

    fun submit(
        strategies: List<ByeDpiStrategy>,
        selected: String?,
        favoriteIds: Set<String>,
        probeResults: Map<String, ByeDpiProbeResult>
    ) {
        items = strategies
        selectedId = selected
        favorites = favoriteIds
        results = probeResults
        @Suppress("NotifyDataSetChanged")
        notifyDataSetChanged()
    }

    fun current(): List<ByeDpiStrategy> = items

    /**
     * Re-applies the card surface and sizes without changing the data.
     *
     * Turning panel blur on must make the cards transparent straight away, and the size sliders in
     * settings must be reflected on return; both are decided while binding, so a rebind is enough.
     */
    fun refreshAppearance() {
        @Suppress("NotifyDataSetChanged")
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val context = parent.context
        val density = context.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        val card = CardView(context).apply {
            radius = dp(10).toFloat()
            cardElevation = 0f
            setCardBackgroundColor(cardBackground(context))
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(dp(8), dp(4), dp(8), dp(4)) }
        }

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val strip = View(context)
        row.addView(strip, LinearLayout.LayoutParams(dp(4), ViewGroup.LayoutParams.MATCH_PARENT))

        // Padding is applied at bind time from the same "card height" slider profiles use, so a
        // strategy card is exactly as tall as a profile card at the same setting.
        val details = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            isFocusable = true
        }
        val name = OutlinedTextView(context).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        val titleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val wings = ImageView(context).apply {
            setImageResource(R.drawable.ic_byedpi_wings)
            scaleType = ImageView.ScaleType.FIT_CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        // The emblem is decorative, so it follows the title colour instead of introducing its own.
        val wingsWidth = dp(34)
        titleRow.addView(
            wings,
            LinearLayout.LayoutParams(wingsWidth, (wingsWidth * 176f / 512f).toInt()).apply {
                marginEnd = dp(6)
            }
        )
        titleRow.addView(name, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        details.addView(titleRow)
        val subtitle = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val engine = OutlinedTextView(context).apply {
            setText(R.string.bye_dpi_title)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setBackgroundResource(R.drawable.bg_rounded)
            setPadding(dp(6), dp(2), dp(6), dp(2))
        }
        subtitle.addView(engine)
        subtitle.setPadding(0, dp(2), 0, 0)
        // A weighted gap pushes the result to the right edge, like the ping on a profile card, so a
        // failure cross sits at the end of the row instead of drifting after the label.
        subtitle.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        val resultView = TextView(context).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setBackgroundResource(R.drawable.bg_rounded)
            setPadding(dp(6), dp(2), dp(6), dp(2))
        }
        subtitle.addView(resultView, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        details.addView(subtitle, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        row.addView(details, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        // Actions sit in a centred column on the right, exactly like a profile card's.
        val actions = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        val favorite = actionButton(context, R.drawable.ic_favorite_border_24dp)
        actions.addView(favorite.first)
        val edit = actionButton(context, R.drawable.ic_edit_24dp)
        actions.addView(edit.first)
        val delete = actionButton(context, R.drawable.ic_delete_24dp)
        actions.addView(delete.first)
        row.addView(actions, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        card.addView(row)
        return StrategyHolder(
            card, strip, details, name, wings, engine, resultView,
            favorite.first to favorite.second,
            edit.first to edit.second,
            delete.first to delete.second
        )
    }

    /** A profile-style action: a borderless ripple wrapper around a single icon. */
    private fun actionButton(context: Context, icon: Int): Pair<LinearLayout, ImageView> {
        val wrapper = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            val ripple = TypedValue()
            context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, ripple, true)
            setBackgroundResource(ripple.resourceId)
            isClickable = true
            isFocusable = true
        }
        val image = ImageView(context).apply {
            setImageResource(icon)
            imageTintList = ColorStateList.valueOf(
                MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface)
            )
        }
        wrapper.addView(image)
        return wrapper to image
    }

    /** Card surface: painted normally, transparent when the blurred backdrop shows through. */
    private fun cardBackground(context: Context): Int =
        if (PanelBlurHelper.isEnabled()) Color.TRANSPARENT
        else DynamicColorHelper.cardColor(context, R.color.md_theme_surface_real)

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        if (holder is StrategyHolder) {
            val strategy = items[position]
            holder.bind(
                strategy = strategy,
                selected = strategy.id == selectedId,
                favoriteState = strategy.id in favorites,
                result = results[strategy.id],
                listener = listener
            )
        }
    }

    /** Only strategy cards move; the footer stays at the end. */
    override fun onItemMove(fromPosition: Int, toPosition: Int): Boolean {
        if (fromPosition !in items.indices || toPosition !in items.indices) return false
        listener.onMove(fromPosition, toPosition)
        return true
    }

    override fun onItemDismiss(position: Int) = Unit

    /** The drop has settled; the store already holds the new order. */
    override fun onItemMoveCompleted() = Unit

    private class StrategyHolder(
        private val card: CardView,
        private val strip: View,
        private val details: LinearLayout,
        private val name: OutlinedTextView,
        private val wings: ImageView,
        private val engine: OutlinedTextView,
        private val resultView: TextView,
        private val favorite: Pair<LinearLayout, ImageView>,
        private val edit: Pair<LinearLayout, ImageView>,
        private val delete: Pair<LinearLayout, ImageView>
    ) : RecyclerView.ViewHolder(card) {

        fun bind(
            strategy: ByeDpiStrategy,
            selected: Boolean,
            favoriteState: Boolean,
            result: ByeDpiProbeResult?,
            listener: Listener
        ) {
            val context = itemView.context
            val density = card.resources.displayMetrics.density
            fun dp(value: Int) = (value * density).toInt()

            card.setCardBackgroundColor(
                if (PanelBlurHelper.isEnabled()) Color.TRANSPARENT
                else DynamicColorHelper.cardColor(context, R.color.md_theme_surface_real)
            )
            strip.setBackgroundColor(
                if (selected) ContextCompat.getColor(context, R.color.colorIndicator) else Color.TRANSPARENT
            )

            // The same three sliders that size a profile card size this one.
            val titleSize = UiButtonsManager.profileTitleTextSize().toFloat()
            val detailsSize = UiButtonsManager.profileDetailsTextSize().toFloat()
            val vPad = (UiButtonsManager.profileCardHeight() * density).toInt()
            name.setTextSize(TypedValue.COMPLEX_UNIT_SP, titleSize)
            engine.setTextSize(TypedValue.COMPLEX_UNIT_SP, detailsSize)
            resultView.setTextSize(TypedValue.COMPLEX_UNIT_SP, detailsSize)
            // Colours stay as they were; only a bright backdrop adds a dark rim around the glyphs.
            // The title gets a slightly heavier rim than the small chip text, which would otherwise
            // close up: the rim is drawn centred on the glyph outline.
            name.outlineWidth = DynamicColorHelper.cardOutlineWidthPx(context, dp = 2.2f)
            engine.outlineWidth = DynamicColorHelper.cardOutlineWidthPx(context, dp = 1.6f)
            details.setPadding(dp(4), vPad, dp(4), vPad)

            // Three buttons, so the compact profile geometry applies: 20dp icons, tight padding.
            listOf(favorite, edit, delete).forEach { (wrapper, image) ->
                wrapper.setPadding(dp(4), dp(1), dp(4), dp(1))
                val lp = image.layoutParams
                if (lp.width != dp(20) || lp.height != dp(20)) {
                    lp.width = dp(20)
                    lp.height = dp(20)
                    image.layoutParams = lp
                }
            }

            name.text = strategy.name
            wings.imageTintList = ColorStateList.valueOf(name.currentTextColor)
            details.contentDescription = strategy.name
            details.setOnClickListener { listener.onSelect(strategy) }

            when (result) {
                null -> {
                    resultView.text = ""
                    resultView.visibility = View.GONE
                }

                is ByeDpiProbeResult.Failure -> {
                    // A failed check shows the same red cross the bottom bar uses; the reason itself
                    // is repeated there in full, and a long sentence never fit this chip.
                    resultView.visibility = View.VISIBLE
                    resultView.text = ""
                    // The disc stands on its own, like the same icon in the bottom bar; the chip
                    // background only exists to frame a number.
                    resultView.setBackgroundResource(0)
                    resultView.setCompoundDrawablesRelativeWithIntrinsicBounds(
                        R.drawable.ic_not_connected_24dp, 0, 0, 0
                    )
                    // The drawable is a filled disc with the cross punched out, so it is tinted with
                    // the same red the bottom bar uses and reads identically.
                    resultView.compoundDrawableTintList = ColorStateList.valueOf(
                        ContextCompat.getColor(context, R.color.colorStatusDisconnected)
                    )
                    // The reason must still reach a screen reader.
                    resultView.contentDescription = describe(context, result)
                }

                is ByeDpiProbeResult.Latency -> {
                    resultView.visibility = View.VISIBLE
                    resultView.setBackgroundResource(R.drawable.bg_rounded)
                    resultView.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, 0, 0)
                    resultView.contentDescription = null
                    resultView.text = describe(context, result)
                    resultView.setTextColor(ContextCompat.getColor(context, R.color.colorStatusConnected))
                }
            }

            favorite.second.setImageResource(
                if (favoriteState) R.drawable.ic_favorite_24dp else R.drawable.ic_favorite_border_24dp
            )
            favorite.first.contentDescription = context.getString(
                R.string.bye_dpi_ui_action_description,
                context.getString(if (favoriteState) R.string.bye_dpi_ui_unfavorite else R.string.bye_dpi_ui_favorite),
                strategy.name
            )
            favorite.first.setOnClickListener { listener.onFavorite(strategy) }

            edit.first.contentDescription = context.getString(
                R.string.bye_dpi_ui_action_description,
                context.getString(R.string.bye_dpi_edit),
                strategy.name
            )
            edit.first.setOnClickListener { listener.onEdit(strategy) }

            delete.first.contentDescription = context.getString(
                R.string.bye_dpi_ui_action_description,
                context.getString(R.string.bye_dpi_delete),
                strategy.name
            )
            delete.first.setOnClickListener { listener.onDelete(strategy) }
        }

        companion object {
            /** One place turns a probe outcome into the short text shown beside the engine name. */
            fun describe(context: Context, result: ByeDpiProbeResult): String = when (result) {
                is ByeDpiProbeResult.Latency ->
                    context.getString(R.string.bye_dpi_ping_result_ok, result.milliseconds)

                is ByeDpiProbeResult.Failure -> context.getString(
                    when (result.code) {
                        "timeout" -> R.string.bye_dpi_ping_fail_timeout
                        "tls" -> R.string.bye_dpi_ping_fail_tls
                        "socks" -> R.string.bye_dpi_ping_fail_socks
                        "domain" -> R.string.bye_dpi_ping_fail_domain
                        "list" -> R.string.bye_dpi_ping_fail_list
                        "host" -> R.string.bye_dpi_ping_fail_host
                        "start" -> R.string.bye_dpi_ping_fail_start
                        "vpn" -> R.string.bye_dpi_ping_fail_vpn
                        "busy" -> R.string.bye_dpi_ping_fail_busy
                        "unavailable" -> R.string.bye_dpi_ping_fail_unavailable
                        else -> R.string.bye_dpi_ping_fail_internal
                    }
                )
            }
        }
    }
}
