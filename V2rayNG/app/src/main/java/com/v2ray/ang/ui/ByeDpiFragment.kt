package com.v2ray.ang.ui

import android.animation.ValueAnimator
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.cardview.widget.CardView
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.textfield.TextInputLayout
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.handler.ByeDpiArguments
import com.v2ray.ang.handler.ByeDpiProbeRunner
import com.v2ray.ang.handler.ByeDpiStrategy
import com.v2ray.ang.handler.ByeDpiStrategyStore
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.helper.SimpleItemTouchHelperCallback
import com.v2ray.ang.util.PanelBlurHelper
import kotlinx.coroutines.launch

/**
 * ByeDPI strategies, presented with the same list machinery a subscription uses.
 *
 * This is deliberately not a subscription: it never touches profiles, servers, routing or the
 * selected server. It reuses the profile list's *presentation* - a two-column grid, the blurred
 * panel backdrop, the panel insets - because a strategy list that ignored those settings felt like
 * a different, lesser screen.
 */
class ByeDpiFragment : Fragment(), ByeDpiRecyclerAdapter.Listener {
    private lateinit var recycler: RecyclerView
    private lateinit var adapter: ByeDpiRecyclerAdapter
    private lateinit var plusButton: PlusButton
    private lateinit var clipboardButton: CardView
    private var layoutListener: ViewTreeObserver.OnGlobalLayoutListener? = null
    private var itemTouchHelper: ItemTouchHelper? = null
    private var spanCount = 2

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    override fun onCreateView(inflater: android.view.LayoutInflater, container: ViewGroup?, state: Bundle?): View {
        val root = FrameLayout(requireContext())
        val context = requireContext()

        spanCount = if (MmkvManager.decodeSettingsBool(AppConfig.PREF_DOUBLE_COLUMN_DISPLAY, true)) 2 else 1
        recycler = RecyclerView(context).apply {
            clipToPadding = true
            setHasFixedSize(false)
            layoutManager = gridManager()
        }
        adapter = ByeDpiRecyclerAdapter(this)
        recycler.adapter = adapter
        root.addView(recycler, FrameLayout.LayoutParams(-1, -1))

        // Cards float over the blurred backdrop exactly like profile cards do.
        PanelBlurHelper.registerRecyclerView(recycler)

        itemTouchHelper = ItemTouchHelper(SimpleItemTouchHelperCallback(adapter, allowSwipe = false))
            .also { it.attachToRecyclerView(recycler) }

        // The add and paste controls belong to the page, not the Activity: the connection button
        // sits below them and must stay reachable.
        val actions = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
        }
        clipboardButton = circleButton(
            context = context,
            sizeDp = 44,
            icon = R.drawable.ic_clipboard_24dp,
            description = getString(R.string.bye_dpi_clipboard)
        ) { pasteFromClipboard() }
        actions.addView(clipboardButton, LinearLayout.LayoutParams(dp(44), dp(44)).apply { bottomMargin = dp(12) })

        plusButton = PlusButton(context)
        plusButton.setOnClickListener { edit(null) }
        actions.addView(plusButton, LinearLayout.LayoutParams(dp(56), dp(56)))
        root.addView(actions, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END))

        layoutListener = ViewTreeObserver.OnGlobalLayoutListener { applyPanelInsets() }.also {
            root.viewTreeObserver.addOnGlobalLayoutListener(it)
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                ByeDpiProbeRunner.state.collect { render() }
            }
        }
        return root
    }

    private fun gridManager() = GridLayoutManager(requireContext(), spanCount).apply {
        val full = spanCount
        spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            // Every entry is a card, so each one takes a single span of the grid.
            override fun getSpanSize(position: Int): Int = 1
        }
    }

    /** A round button in the connect button's idle colour, used for paste and add. */
    private fun circleButton(
        context: Context,
        sizeDp: Int,
        icon: Int,
        description: String,
        onClick: () -> Unit
    ): CardView = CardView(context).apply {
        radius = (sizeDp / 2f) * context.resources.displayMetrics.density
        cardElevation = dp(4).toFloat()
        setCardBackgroundColor(context.getColor(R.color.colorConnectIdle))
        addView(ImageView(context).apply {
            setImageResource(icon)
            imageTintList = ColorStateList.valueOf(context.getColor(R.color.colorConnectIcon))
            scaleType = ImageView.ScaleType.CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, FrameLayout.LayoutParams(-1, -1))
        contentDescription = description
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    /**
     * The add control: a circle like the connect button that reports the outcome of the editor.
     *
     * Opening the editor shows a check on green, matching "this will be saved"; a cancelled editor
     * flashes a red cross, so a dismissal is visibly different from a save even though both close
     * the dialog.
     */
    private inner class PlusButton(context: Context) : CardView(context) {
        private val icon = ImageView(context).apply {
            setImageResource(R.drawable.ic_add_24dp)
            scaleType = ImageView.ScaleType.CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        private val idle = context.getColor(R.color.colorConnectIdle)
        private val active = context.getColor(R.color.colorConnectActive)
        private val error = context.getColor(R.color.colorConnectError)
        private val iconColor = ColorStateList.valueOf(context.getColor(R.color.colorConnectIcon))
        private var reset: Runnable? = null
        private var colorAnimator: ValueAnimator? = null
        /** Colour currently painted, tracked here because a CardView background is not a ColorDrawable. */
        private var fill = idle

        init {
            radius = (56 / 2f) * context.resources.displayMetrics.density
            cardElevation = dp(6).toFloat()
            setCardBackgroundColor(idle)
            addView(icon, FrameLayout.LayoutParams(-1, -1))
            icon.imageTintList = iconColor
            contentDescription = context.getString(R.string.bye_dpi_add)
            isClickable = true
            isFocusable = true
        }

        /** Nothing to report: the plain add sign. */
        fun showIdle() {
            cancelReset()
            icon.setImageResource(R.drawable.ic_add_24dp)
            contentDescription = getString(R.string.bye_dpi_add)
            animateColor(idle)
        }

        /**
         * The strategy was saved: a green check, then back to idle.
         *
         * The check belongs to the *result*, not to the press - a check while the editor is still
         * open would claim success before the arguments have been validated.
         */
        fun showSaved() {
            cancelReset()
            icon.setImageResource(R.drawable.ic_fab_check)
            contentDescription = getString(R.string.bye_dpi_add_confirm)
            animateColor(active)
            reset = Runnable { showIdle() }.also { postDelayed(it, SAVED_FLASH_MS) }
        }

        /** The editor was dismissed: a short red cross, then back to idle. */
        fun showCancelled() {
            cancelReset()
            icon.setImageResource(R.drawable.ic_close_24dp)
            contentDescription = getString(R.string.bye_dpi_add_cancelled)
            animateColor(error)
            reset = Runnable { showIdle() }.also { postDelayed(it, CANCELLED_FLASH_MS) }
        }

        /**
         * Fades the circle between two colours, the way the connect button does.
         *
         * Animating the fill instead of assigning it keeps the feedback continuous: a hard swap
         * between green and idle grey reads as a redraw, not as a state change.
         */
        private fun animateColor(target: Int) {
            colorAnimator?.cancel()
            colorAnimator = ValueAnimator.ofArgb(fill, target).apply {
                duration = COLOR_ANIM_MS
                addUpdateListener { animation ->
                    fill = animation.animatedValue as Int
                    setCardBackgroundColor(fill)
                }
                start()
            }
        }

        private fun cancelReset() {
            reset?.let { removeCallbacks(it) }
            reset = null
        }
    }

    /**
     * Insets the list so it stops where the toolbar, the tabs and the bottom panel begin.
     *
     * A global layout listener can fire one last time while the fragment is being torn down, when
     * [resources] is no longer reachable. Bailing out on a detached fragment is what keeps that
     * final pass from crashing the app.
     */
    private fun applyPanelInsets() {
        if (!isAdded || view == null || !::recycler.isInitialized) return
        val toolbar = activity?.findViewById<View>(R.id.toolbar)
        val tabs = activity?.findViewById<View>(R.id.tab_group)
        val bottom = activity?.findViewById<View>(R.id.layout_test)
        val toolbarHeight = toolbar?.height?.takeIf { it > 0 }
            ?: resources.getDimensionPixelSize(androidx.appcompat.R.dimen.abc_action_bar_default_height_material)
        val tabsHeight = if (tabs?.isShown == true) tabs.height.takeIf { it > 0 } ?: dp(48) else 0
        val bottomHeight = bottom?.height?.takeIf { it > 0 } ?: dp(64)
        val splitBarHeight = activity?.findViewById<View>(R.id.byedpi_split_bar)
            ?.takeIf { it.isShown }?.height ?: 0
        val top = splitBarHeight + toolbarHeight + tabsHeight + dp(10)
        val bottomInset = bottomHeight + dp(145)
        if (recycler.paddingTop != top || recycler.paddingBottom != bottomInset) {
            recycler.setPadding(recycler.paddingLeft, top, recycler.paddingRight, bottomInset)
        }
        val params = (clipboardButton.parent as? View)?.layoutParams as? FrameLayout.LayoutParams
        if (params != null) {
            val margin = bottomHeight + dp(80)
            if (params.bottomMargin != margin || params.marginEnd != dp(16)) {
                params.bottomMargin = margin
                params.marginEnd = dp(16)
                clipboardButton.parent.let { (it as View).layoutParams = params }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // The two-column setting can change while this page stays alive in the pager.
        val wanted = if (MmkvManager.decodeSettingsBool(AppConfig.PREF_DOUBLE_COLUMN_DISPLAY, true)) 2 else 1
        if (wanted != spanCount) {
            spanCount = wanted
            recycler.layoutManager = gridManager()
        }
        // Panel blur and transparency are settings, so the card surface is re-decided on every
        // return; render() then rebinds the text.
        if (::adapter.isInitialized) adapter.refreshAppearance()
        render()
    }

    override fun onDestroyView() {
        // The root view is used directly: requireView() itself throws once the fragment is detached,
        // and this runs precisely during that teardown.
        layoutListener?.let { listener ->
            val root = view
            if (root != null && root.viewTreeObserver.isAlive) {
                root.viewTreeObserver.removeOnGlobalLayoutListener(listener)
            }
        }
        layoutListener = null
        if (::recycler.isInitialized) PanelBlurHelper.unregisterRecyclerView(recycler)
        itemTouchHelper?.attachToRecyclerView(null)
        itemTouchHelper = null
        super.onDestroyView()
    }

    private fun render() {
        if (!::adapter.isInitialized) return
        val strategies: List<ByeDpiStrategy>
        val selected: String?
        try {
            strategies = ByeDpiStrategyStore.list()
            selected = ByeDpiStrategyStore.selectedId()
        } catch (_: Exception) {
            toastLong(R.string.bye_dpi_storage_error)
            return
        }
        val favorites = strategies.filter { favoriteKey(it) }
            .map { it.id }
            .toSet()
        adapter.submit(strategies, selected, favorites, ByeDpiProbeRunner.state.value.results)
    }

    private fun favoriteKey(strategy: ByeDpiStrategy): Boolean =
        MmkvManager.decodeSettingsBool("byedpi.favorite.v1.${strategy.id}", false)

    private fun toastLong(text: Int) = Toast.makeText(requireContext(), text, Toast.LENGTH_LONG).show()

    // ---- ByeDpiRecyclerAdapter.Listener ----

    override fun onSelect(strategy: ByeDpiStrategy) {
        mutate { ByeDpiStrategyStore.select(strategy.id) }
    }

    override fun onFavorite(strategy: ByeDpiStrategy) {
        try {
            MmkvManager.encodeSettings("byedpi.favorite.v1.${strategy.id}", !favoriteKey(strategy))
            render()
        } catch (_: Exception) {
            toastLong(R.string.bye_dpi_storage_error)
        }
    }

    override fun onEdit(strategy: ByeDpiStrategy) = edit(strategy)

    override fun onDelete(strategy: ByeDpiStrategy) {
        AlertDialog.Builder(requireContext())
            .setMessage(getString(R.string.bye_dpi_confirm_delete, strategy.name))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.bye_dpi_delete) { _, _ ->
                mutate { ByeDpiStrategyStore.delete(strategy.id) }
            }.show()
    }

    override fun onMove(from: Int, to: Int) {
        try {
            ByeDpiStrategyStore.move(from, to)
            render()
        } catch (_: Exception) {
            toastLong(R.string.bye_dpi_storage_error)
        }
    }

    private fun mutate(action: () -> Unit) {
        try {
            action()
            render()
            syncTabTitle()
        } catch (_: Exception) {
            toastLong(R.string.bye_dpi_storage_error)
        }
    }

    /** The tab title carries the strategy count, so it has to follow every save and delete. */
    private fun syncTabTitle() {
        (activity as? MainActivity)?.refreshByeDpiTabTitle()
    }

    // ---- Clipboard ----

    /**
     * Offers to save a strategy that is already on the clipboard.
     *
     * The clipboard is untrusted text, so it goes through the same parser the editor uses. Anything
     * that does not parse is reported as "no strategy", which also keeps a stray password or link
     * from being stored as a broken strategy.
     */
    private fun pasteFromClipboard() {
        val clipboard = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val raw = clipboard?.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(requireContext())?.toString()?.trim().orEmpty()
        if (raw.isEmpty()) {
            toastLong(R.string.bye_dpi_clipboard_empty)
            return
        }
        val parsed = try {
            ByeDpiArguments.parse(raw)
        } catch (_: IllegalArgumentException) {
            toastLong(R.string.bye_dpi_clipboard_empty)
            return
        }
        // A single bare word is not a strategy; a real one carries at least one option.
        if (parsed.none { it.startsWith("-") }) {
            toastLong(R.string.bye_dpi_clipboard_empty)
            return
        }
        if (ByeDpiArguments.unknownLists(requireContext(), parsed) != null) {
            toastLong(R.string.bye_dpi_clipboard_empty)
            return
        }

        AlertDialog.Builder(requireContext())
            .setTitle(R.string.bye_dpi_clipboard_title)
            .setMessage(getString(R.string.bye_dpi_clipboard_message, parsed.joinToString(" ").take(300)))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.bye_dpi_clipboard_add) { _, _ ->
                saveParsed(parsed)
            }.show()
    }

    private fun saveParsed(arguments: List<String>) {
        val saved = try {
            ByeDpiStrategyStore.save(
                ByeDpiStrategy(ByeDpiStrategyStore.newId(), ByeDpiStrategyStore.nextName(), arguments)
            )
            true
        } catch (_: Exception) {
            false
        }
        if (!saved) {
            toastLong(R.string.bye_dpi_storage_error)
            return
        }
        render()
        syncTabTitle()
        plusButton.showSaved()
        Toast.makeText(requireContext(), R.string.bye_dpi_clipboard_saved, Toast.LENGTH_SHORT).show()
    }

    // ---- Editor ----

    private fun edit(strategy: ByeDpiStrategy?) {
        val fields = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        val name = EditText(requireContext()).apply {
            setSingleLine()
            setText(strategy?.name.orEmpty())
            filters = arrayOf(android.text.InputFilter.LengthFilter(128))
        }
        val args = EditText(requireContext()).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            minLines = 3
            maxLines = 7
            gravity = Gravity.TOP or Gravity.START
            setText(strategy?.let { ByeDpiArguments.format(it.arguments) }.orEmpty())
        }
        fields.addView(TextInputLayout(requireContext()).apply {
            hint = getString(R.string.bye_dpi_name)
            addView(name)
        })
        val lists = ByeDpiArguments.bundledLists(requireContext())
        fields.addView(TextInputLayout(requireContext()).apply {
            hint = getString(R.string.bye_dpi_arguments)
            helperText = if (lists.isEmpty()) getString(R.string.bye_dpi_ui_arguments_help)
            else getString(R.string.bye_dpi_ui_arguments_help) + " " +
                getString(R.string.bye_dpi_ui_lists_help, lists.joinToString(", "))
            addView(args)
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })

        val dialog = AlertDialog.Builder(requireContext())
            .setTitle(if (strategy == null) R.string.bye_dpi_add else R.string.bye_dpi_edit)
            .setView(ScrollView(requireContext()).apply { addView(fields) })
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok, null)
            .create()

        // The button reports the outcome, not the open dialog: a check before validation would
        // claim success too early.
        var saved = false
        dialog.setOnDismissListener {
            if (saved) plusButton.showSaved() else plusButton.showCancelled()
        }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                // An unnamed strategy is saved under the next free number rather than rejected:
                // a name is a convenience, not a requirement for measuring a strategy.
                val title = name.text.toString().trim().ifEmpty { ByeDpiStrategyStore.nextName() }
                val parsed = try {
                    ByeDpiArguments.parse(args.text.toString())
                } catch (e: IllegalArgumentException) {
                    val reason = e.message.orEmpty()
                    args.error = when {
                        reason.startsWith("reserved:") ->
                            getString(R.string.bye_dpi_reserved, reason.substringAfter(':'))
                        reason.startsWith("bad_list:") ->
                            getString(R.string.bye_dpi_ui_unknown_list, reason.substringAfter(':'))
                        else -> getString(R.string.bye_dpi_invalid_arguments)
                    }
                    return@setOnClickListener
                }
                // Unknown list names are caught here, not at launch, so a typo cannot silently
                // become a strategy that applies to nothing.
                val unknown = ByeDpiArguments.unknownLists(requireContext(), parsed)
                if (unknown != null) {
                    args.error = getString(R.string.bye_dpi_ui_unknown_list, unknown)
                    return@setOnClickListener
                }
                try {
                    ByeDpiStrategyStore.save(
                        ByeDpiStrategy(strategy?.id ?: ByeDpiStrategyStore.newId(), title, parsed)
                    )
                    saved = true
                    dialog.dismiss()
                    render()
                    syncTabTitle()
                } catch (_: Exception) {
                    toastLong(R.string.bye_dpi_storage_error)
                }
            }
        }
        dialog.show()
    }

    private companion object {
        /** How long the red cross stays after a cancelled editor. */
        const val CANCELLED_FLASH_MS = 2000L
        /** How long the green check stays after a save. */
        const val SAVED_FLASH_MS = 2000L
        /** Colour fade, matching the connect button's transition. */
        const val COLOR_ANIM_MS = 220L
    }
}
