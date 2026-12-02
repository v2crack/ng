package com.v2ray.ang.ui

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.contracts.MainAdapterListener
import com.v2ray.ang.databinding.FragmentGroupServerBinding
import com.v2ray.ang.databinding.ItemQrcodeBinding
import com.v2ray.ang.dto.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.extension.toast
import com.v2ray.ang.extension.toastError
import com.v2ray.ang.extension.toastSuccess
import com.v2ray.ang.handler.AngConfigManager
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.WhoisManager
import com.v2ray.ang.helper.SimpleItemTouchHelperCallback
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.PanelBlurHelper
import com.v2ray.ang.viewmodel.MainViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class GroupServerFragment : BaseFragment<FragmentGroupServerBinding>(),
    SwipeRefreshLayout.OnRefreshListener {
    private val ownerActivity: MainActivity
        get() = requireActivity() as MainActivity
    private val mainViewModel: MainViewModel by activityViewModels()
    private lateinit var adapter: MainRecyclerAdapter
    private val headerLayoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        applyPanelPadding()
    }
    private var itemTouchHelper: ItemTouchHelper? = null
    private val subId: String by lazy { arguments?.getString(ARG_SUB_ID).orEmpty() }

    private val share_method: Array<out String> by lazy {
        ownerActivity.resources.getStringArray(R.array.share_method)
    }
    private val share_method_more: Array<out String> by lazy {
        ownerActivity.resources.getStringArray(R.array.share_method_more)
    }

    companion object {
        private const val ARG_SUB_ID = "subscriptionId"

        /** Breathing room between the outermost card and the panel above/below it. */
        private const val CARD_GAP_DP = 10f

        /**
         * Nominal height of the group tab strip.
         *
         * Only a fallback for the first layout pass, when the TabLayout exists but has not been
         * measured yet. 48dp is what Material gives the strip, and corrections happen on the next
         * layout pass anyway.
         */
        private const val TAB_STRIP_HEIGHT_DP = 48f

        fun newInstance(subId: String) = GroupServerFragment().apply {
            arguments = Bundle().apply { putString(ARG_SUB_ID, subId) }
        }
    }

    override fun inflateBinding(inflater: LayoutInflater, container: ViewGroup?) =
        FragmentGroupServerBinding.inflate(inflater, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {

        adapter = MainRecyclerAdapter(mainViewModel, ActivityAdapterListener())
        // Card height follows the remarks (one or two lines), so the list is not fixed-size.
        binding.recyclerView.setHasFixedSize(false)
        // Ping results arrive one row at a time. Change animations made every arriving result
        // cross-fade its card, so a batch ping looked like the list was blinking. Add/remove/move
        // animations stay enabled for refreshes and drag-and-drop.
        binding.recyclerView.itemAnimator = DefaultItemAnimator().apply {
            supportsChangeAnimations = false
            changeDuration = 0L
            addDuration = 180L
            removeDuration = 180L
            moveDuration = 200L
        }
        val doubleColumnDisplay = MmkvManager.decodeSettingsBool(
            AppConfig.PREF_DOUBLE_COLUMN_DISPLAY,
            true
        )
        val spanCount = if (doubleColumnDisplay) 2 else 1
        val layoutManager = GridLayoutManager(requireContext(), spanCount).apply {
            // The add-profile footer must occupy a complete row in the two-column grid.
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int =
                    if (adapter.getItemViewType(position) == MainRecyclerAdapter.VIEW_TYPE_FOOTER) {
                        spanCount
                    } else {
                        1
                    }
            }
        }
        binding.recyclerView.layoutManager = layoutManager
        binding.recyclerView.adapter = adapter

        // Cards of this list float over the blurred backdrop when panel blur is enabled.
        PanelBlurHelper.registerRecyclerView(binding.recyclerView)

        // The toolbar, the group tabs and the bottom status panel are drawn *over* the ViewPager,
        // and they are translucent, so anything the list scrolls underneath them stays visible
        // through the panel. Insetting the list by the height of that chrome is what fixes it: with
        // clipToPadding = true the RecyclerView clips its children to the padding box, so cards now
        // disappear at the panel edge instead of sliding under it.
        //
        // Padding rather than an ItemDecoration, because a decoration only moves the first and last
        // rows; the cards in between would still scroll beneath the panels. Measured from the real
        // views rather than fixed constants, since the tab strip is hidden when there is a single
        // subscription.
        binding.recyclerView.clipToPadding = true
        applyPanelPadding()
        activity?.findViewById<View>(R.id.main_header)?.addOnLayoutChangeListener(headerLayoutListener)
        binding.recyclerView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            applyPanelPadding()
        }

        // Cards float in only once this page is the visible one and the window has focus. The
        // adapter's pass is idempotent, so every entry point may race freely: window focus,
        // onResume when this tab is switched to, the first layout, and the moment the list is
        // populated.
        binding.recyclerView.post { maybeStartEntrance() }

        itemTouchHelper = ItemTouchHelper(SimpleItemTouchHelperCallback(adapter, allowSwipe = false))
        itemTouchHelper?.attachToRecyclerView(binding.recyclerView)

        binding.refreshLayout.isEnabled = true
        binding.refreshLayout.setOnRefreshListener(this)
        // Set the distance to trigger sync to 160dp
        binding.refreshLayout.setDistanceToTriggerSync((160 * resources.displayMetrics.density).toInt())

        mainViewModel.updateListAction.observe(viewLifecycleOwner) { index ->
            if (mainViewModel.subscriptionId != subId) {
                return@observe
            }
            // LogUtil.d(TAG, "GroupServerFragment updateListAction subId=$subId")
            adapter.setData(mainViewModel.serversCache, index)
            // The list can be populated after the window already gained focus (data is read off
            // MMKV), so a page that had nothing to animate at that moment gets its pass here.
            binding.recyclerView.post { maybeStartEntrance() }
        }

        // Country lookups arrive one row at a time, like ping results.
        mainViewModel.updateGeoAction.observe(viewLifecycleOwner) { index ->
            if (mainViewModel.subscriptionId != subId) {
                return@observe
            }
            adapter.refreshGeoAt(index)
        }

        // LogUtil.d(TAG, "GroupServerFragment onViewCreated: subId=$subId")
    }

    /**
     * Starts the entrance animation if this page is the one the user can actually see.
     *
     * Every entry point (window focus, resume, data load, first layout) funnels through here,
     * because they all race and the adapter's pass is idempotent. The guards matter: a page that is
     * still being measured, or one sitting in a hidden ViewPager tab, must not consume the pass - if
     * it did, the cards would be marked as done before the page was ever shown and the entrance
     * would never play.
     */
    private fun maybeStartEntrance() {
        if (!isAdded || !isResumed || !isVisible) return
        if (!ownerActivity.hasWindowFocus()) return

        val recycler = binding.recyclerView
        // Laid out but with no children yet means the first bind has not happened; starting now
        // would lock the pass with nothing to animate.
        if (recycler.width <= 0 || recycler.height <= 0 || recycler.childCount == 0) return

        adapter.startEntrancePass()
    }

    /** Called by the activity every time its window gains focus. */
    fun onWindowReady() {
        maybeStartEntrance()
    }

    /**
     * Insets the list so it stops where the chrome over it begins.
     *
     * The toolbar, the tab strip and the bottom status panel all sit on top of the ViewPager with a
     * translucent background, so the rows scrolling beneath them used to stay readable through the
     * panel. Clipping the list to the space between them is what removes them from view.
     *
     * The heights are read from the live views instead of being hard-coded: the tab strip is
     * collapsed when only one subscription exists, and a fixed inset would then leave a gap the
     * height of a tab bar above the first card.
     *
     * Safe to call repeatedly - it runs on every layout pass, so it tracks the tab strip appearing
     * or disappearing.
     */
    private fun applyPanelPadding() {
        val recycler = binding.recyclerView

        val toolbar = activity?.findViewById<View>(R.id.toolbar)
        val tabs = activity?.findViewById<View>(R.id.tab_group)
        val bottom = activity?.findViewById<View>(R.id.layout_test)

        val density = resources.displayMetrics.density

        val toolbarHeight = toolbar?.height?.takeIf { it > 0 }
            ?: resources.getDimensionPixelSize(
                androidx.appcompat.R.dimen.abc_action_bar_default_height_material
            )
        // The strip is laid out only once the tabs exist, so on the very first pass its height is
        // still zero. Falling back to the nominal height is what keeps the first frame correct -
        // with a zero here the list started under the panel and only snapped into place when the
        // user scrolled.
        val tabHeight = when {
            tabs == null || !tabs.isShown -> 0
            else -> tabs.height.takeIf { it > 0 } ?: (TAB_STRIP_HEIGHT_DP * density).toInt()
        }
        val bottomHeight = bottom?.height?.takeIf { it > 0 }
            ?: resources.getDimensionPixelSize(R.dimen.view_height_dp64)

        val gap = (CARD_GAP_DP * density).toInt()
        val splitBarHeight = activity?.findViewById<View>(R.id.byedpi_split_bar)
            ?.takeIf { it.isShown }?.height ?: 0
        val headerHeight = activity?.findViewById<View>(R.id.main_header)?.height?.takeIf { it > 0 }
            ?: (splitBarHeight + toolbarHeight + tabHeight)
        val top = headerHeight + gap
        val bottomInset = bottomHeight + gap

        if (recycler.paddingTop != top || recycler.paddingBottom != bottomInset) {
            recycler.setPadding(
                recycler.paddingLeft,
                top,
                recycler.paddingRight,
                bottomInset
            )
        }
    }

    override fun onResume() {
        super.onResume()
        applyPanelPadding()
        mainViewModel.subscriptionIdChanged(subId)
        // Re-apply the translucent card background after returning from settings. A payload keeps
        // this from rebinding (and cross-fading) every card in the list.
        adapter.refreshAppearance()
        // Pages created after the window already had focus animate on resume instead of on focus.
        binding.recyclerView.post { maybeStartEntrance() }
    }

    override fun onDestroyView() {
        activity?.findViewById<View>(R.id.main_header)?.removeOnLayoutChangeListener(headerLayoutListener)
        PanelBlurHelper.unregisterRecyclerView(binding.recyclerView)
        itemTouchHelper?.attachToRecyclerView(null)
        itemTouchHelper = null
        super.onDestroyView()
    }

    /**
     * Shares server configuration
     * Displays a dialog with sharing options and executes the selected action
     * @param guid The server unique identifier
     * @param profile The server configuration
     * @param position The position in the list
     * @param shareOptions The list of share options
     * @param skip The number of options to skip
     */
    private fun shareServer(guid: String, profile: ProfileItem, position: Int, shareOptions: List<String>, skip: Int) {
        AlertDialog.Builder(ownerActivity).setItems(shareOptions.toTypedArray()) { _, i ->
            try {
                when (i + skip) {
                    0 -> showQRCode(guid)
                    1 -> share2Clipboard(guid)
                    2 -> shareFullContent(guid)
                    3 -> editServer(guid, profile)
                    4 -> removeServer(guid, position)
                    else -> ownerActivity.toast("else")
                }
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "Error when sharing server", e)
            }
        }.show()
    }

    /**
     * Displays QR code for the server configuration
     * @param guid The server unique identifier
     */
    private fun showQRCode(guid: String) {
        val ivBinding = ItemQrcodeBinding.inflate(LayoutInflater.from(ownerActivity))
        ivBinding.ivQcode.setImageBitmap(AngConfigManager.share2QRCode(guid))
        if (share_method.isNotEmpty()) {
            ivBinding.ivQcode.contentDescription = share_method[0]
        } else {
            ivBinding.ivQcode.contentDescription = "QR Code"
        }
        AlertDialog.Builder(ownerActivity).setView(ivBinding.root).show()
    }

    /**
     * Shares server configuration to clipboard
     * @param guid The server unique identifier
     */
    private fun share2Clipboard(guid: String) {
        if (AngConfigManager.share2Clipboard(ownerActivity, guid) == 0) {
            ownerActivity.toastSuccess(R.string.toast_success)
        } else {
            ownerActivity.toastError(R.string.toast_failure)
        }
    }

    /**
     * Shares full server configuration content to clipboard
     * @param guid The server unique identifier
     */
    private fun shareFullContent(guid: String) {
        lifecycleScope.launch(Dispatchers.IO) {
            val result = AngConfigManager.shareFullContent2Clipboard(ownerActivity, guid)
            launch(Dispatchers.Main) {
                if (result == 0) {
                    ownerActivity.toastSuccess(R.string.toast_success)
                } else {
                    ownerActivity.toastError(R.string.toast_failure)
                }
            }
        }
    }

    /**
     * Edits server configuration
     * Opens appropriate editing interface based on configuration type
     * @param guid The server unique identifier
     * @param profile The server configuration
     */
    private fun editServer(guid: String, profile: ProfileItem) {
        val intent = Intent().putExtra("guid", guid)
            .putExtra("isRunning", mainViewModel.isRunning.value)
            .putExtra("createConfigType", profile.configType.value)
            .putExtra("subscriptionId", subId)
        when (profile.configType) {
            EConfigType.CUSTOM -> {
                ownerActivity.startActivity(intent.setClass(ownerActivity, ServerCustomConfigActivity::class.java))
            }

            EConfigType.POLICYGROUP -> {
                ownerActivity.startActivity(intent.setClass(ownerActivity, ServerGroupActivity::class.java))
            }

            else -> {
                ownerActivity.startActivity(intent.setClass(ownerActivity, ServerActivity::class.java))
            }
        }
    }

    /**
     * Removes server configuration
     * Handles confirmation dialog and related checks
     * @param guid The server unique identifier
     * @param position The position in the list
     */
    private fun removeServer(guid: String, position: Int) {
        if (guid == MmkvManager.getSelectServer()) {
            ownerActivity.toast(R.string.toast_action_not_allowed)
            return
        }

        if (MmkvManager.decodeSettingsBool(AppConfig.PREF_CONFIRM_REMOVE)) {
            AlertDialog.Builder(ownerActivity).setMessage(R.string.del_config_comfirm)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    removeServerSub(guid, position)
                }
                .setNegativeButton(android.R.string.cancel) { _, _ ->
                    //do noting
                }
                .show()
        } else {
            removeServerSub(guid, position)
        }
    }

    /**
     * Executes the actual server removal process
     * @param guid The server unique identifier
     * @param position The position in the list
     */
    private fun removeServerSub(guid: String, position: Int) {
        mainViewModel.removeServer(guid)
        adapter.removeServerSub(guid, position)
        // "Default" exists only while it holds profiles, so removing its last one removes the tab
        // too. Without this the page would stay on screen showing an empty list.
        if (subId == AppConfig.DEFAULT_SUBSCRIPTION_ID &&
            MmkvManager.decodeServerList(subId).isEmpty()
        ) {
            ownerActivity.rebuildGroupTabs()
        }
    }

    /**
     * Sets the selected server
     * Updates UI and restarts service if needed
     * @param guid The server unique identifier to select
     */
    private fun setSelectServer(guid: String) {
        val selected = MmkvManager.getSelectServer()
        if (guid != selected) {
            MmkvManager.setSelectServer(guid)
            val fromPosition = mainViewModel.getPosition(selected.orEmpty())
            val toPosition = mainViewModel.getPosition(guid)
            adapter.setSelectServer(fromPosition, toPosition)

            if (mainViewModel.isRunning.value == true) {
                ownerActivity.restartV2Ray()
            }
        }
    }

    private inner class ActivityAdapterListener : MainAdapterListener {
        override fun onEdit(guid: String, position: Int) {
        }

        override fun onShare(url: String) {
        }

        override fun onRefreshData() {
        }

        override fun onRemove(guid: String, position: Int) {
            removeServer(guid, position)
        }

        override fun onEdit(guid: String, position: Int, profile: ProfileItem) {
            editServer(guid, profile)
        }

        override fun onSelectServer(guid: String) {
            setSelectServer(guid)
        }

        override fun onShare(guid: String, profile: ProfileItem, position: Int, more: Boolean) {
            val isPermanent =
                MmkvManager.decodeSubscription(profile.subscriptionId)?.isPermanent == true ||
                    MmkvManager.decodeSubscription(subId)?.isPermanent == true ||
                    MmkvManager.decodeSubscription(mainViewModel.subscriptionId)?.isPermanent == true

            // Permanent/community: no share dialog from share button; more menu keeps edit/remove only
            if (isPermanent && !more) {
                return
            }

            val isCustom = profile.configType == EConfigType.CUSTOM || profile.configType == EConfigType.POLICYGROUP

            val (shareOptions, skip) = if (more) {
                // For permanent groups only expose edit/remove from the more menu
                val options = if (isPermanent || isCustom) {
                    share_method_more.asList().takeLast(2)
                } else {
                    share_method_more.asList()
                }
                options to if (isPermanent || isCustom) 3 else 0
            } else {
                val options = if (isCustom) share_method.asList().takeLast(1) else share_method.asList()
                options to if (isCustom) 2 else 0
            }

            shareServer(guid, profile, position, shareOptions, skip)
        }
        override fun onPin(guid: String, position: Int) {
            mainViewModel.pinServer(guid)
        }

        override fun onGeo(guid: String, position: Int) {
            val address = MmkvManager.decodeServerConfig(guid)?.server
            if (address.isNullOrBlank()) { ownerActivity.toast(R.string.toast_failure); return }
            viewLifecycleOwner.lifecycleScope.launch {
                val code = kotlinx.coroutines.withContext(Dispatchers.IO) {
                    try {
                        com.v2ray.ang.handler.GeoManager.lookupCountryCode(address, allowBuiltinFallback = true)
                    } catch (e: Exception) {
                        LogUtil.e(AppConfig.TAG, "Location lookup failed", e)
                        null
                    }
                }
                MmkvManager.encodeGeoCode(guid, code)
                adapter.refreshGeo()
                if (code == null) ownerActivity.toast(R.string.toast_failure)
            }
        }

        override fun onWhois(guid: String, position: Int) {
            showWhois(guid)
        }
    }

    /**
     * Whois of the profile's address: serves the cached answer when there is one, otherwise
     * queries the registries and caches the result.
     */
    private fun showWhois(guid: String) {
        val profile = MmkvManager.decodeServerConfig(guid)
        val address = profile?.server?.trim()
        if (address.isNullOrBlank()) {
            ownerActivity.toast(R.string.toast_failure)
            return
        }
        queryWhois(address, refresh = false)
    }

    /**
     * Runs the (possibly cached) lookup and opens the result dialog. The dialog's "refresh" button
     * re-queries the registry even when a cached answer exists.
     */
    private fun queryWhois(address: String, refresh: Boolean) {
        if (!refresh) {
            val cached = WhoisManager.getCached(address)
            if (cached != null) {
                showWhoisResult(cached, address)
                return
            }
        }

        ownerActivity.showLoading()
        lifecycleScope.launch(Dispatchers.IO) {
            val result = try {
                WhoisManager.whois(address, refresh)
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "Whois failed for $address", e)
                null
            }
            launch(Dispatchers.Main) {
                ownerActivity.hideLoading()
                if (result == null) {
                    ownerActivity.toast(R.string.toast_failure)
                } else {
                    showWhoisResult(result, address)
                }
            }
        }
    }

    /** Dialog with the whois text (monospace, scrollable). */
    private fun showWhoisResult(result: WhoisManager.WhoisResult, address: String) {
        val context = ownerActivity
        val scroll = android.widget.ScrollView(context)
        val text = android.widget.TextView(context).apply {
            textSize = 12f
            typeface = android.graphics.Typeface.MONOSPACE
            setPadding(32, 24, 32, 24)
            setTextIsSelectable(true)
            text = result.text
        }
        scroll.addView(text)

        AlertDialog.Builder(context)
            .setTitle("whois $address" + if (result.fromCache) "  ·  ${getString(R.string.toast_whois_cached)}" else "")
            .setView(scroll)
            .setNeutralButton(R.string.action_refresh) { _, _ -> queryWhois(address, refresh = true) }
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    /** Re-binds the list after the user changed which profile buttons are visible. */
    fun onButtonsChanged() {
        if (::adapter.isInitialized) {
            adapter.notifyDataSetChanged()
        }
    }

    override fun onRefresh() {
        // The list refresh goes through the same "update every subscription" path as the toolbar
        // action, so the permanent community/bypass groups are refreshed over the binary protocol
        // too. The spinner is held for a moment so a fast local refresh is still visible.
        binding.refreshLayout.isRefreshing = true
        ownerActivity.importConfigViaSub()
        binding.recyclerView.postDelayed({
            if (isAdded) binding.refreshLayout.isRefreshing = false
        }, 1200L)
    }

    /**
     * Scrolls to the currently selected server in the RecyclerView
     */
    fun scrollToSelectedServer() {
        val selectedGuid = MmkvManager.getSelectServer()
        if (selectedGuid.isNullOrEmpty()) {
            ownerActivity.toast(R.string.title_file_chooser)
            return
        }

        // Find the position of the selected server
        val serversCache = mainViewModel.serversCache
        val position = serversCache.indexOfFirst { it.guid == selectedGuid }
        val recyclerView = binding.recyclerView

        if (position >= 0) {
            // Get the layout manager
            val layoutManager = recyclerView.layoutManager as? GridLayoutManager

            if (layoutManager != null) {
                // Scroll to position with offset to center it on screen
                // First scroll to position, then adjust to center
                recyclerView.post {
                    layoutManager.scrollToPositionWithOffset(position, recyclerView.height / 3)
                }
            } else {
                // Fallback to smooth scroll if layout manager is not GridLayoutManager
                recyclerView.smoothScrollToPosition(position)
            }
        } else {
            ownerActivity.toast(R.string.toast_server_not_found_in_group)
        }
    }
}
