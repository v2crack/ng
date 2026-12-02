package com.v2ray.ang.ui

import android.annotation.SuppressLint
import androidx.fragment.app.FragmentActivity
import androidx.viewpager2.adapter.FragmentStateAdapter
import com.v2ray.ang.dto.GroupMapItem

/**
 * Pager adapter for subscription pages plus the ByeDPI page.
 *
 * ByeDPI is not a subscription, but it is a page in the same strip and the user can move it: its
 * position is stored as the number of subscription pages that come before it. Everything that maps
 * a page index to a group therefore goes through [groupAt] / [pageOfSubscription] instead of
 * assuming ByeDPI is always last.
 */
class GroupPagerAdapter(
    activity: FragmentActivity,
    groups: List<GroupMapItem>,
    byeDpiIndex: Int = groups.size,
    private val includeByeDpi: Boolean = true,
    private var showPrimeAd: Boolean = true
) : FragmentStateAdapter(activity) {
    private val byeDpiItemId = Long.MIN_VALUE
    private val primeItemId = Long.MIN_VALUE + 1

    fun isPrimePage(position: Int): Boolean = showPrimeAd && position == itemCount - 1

    var groups: List<GroupMapItem> = groups
        private set

    /** Number of subscription pages that precede the ByeDPI page (-1 when hidden). */
    var byeDpiIndex: Int = if (includeByeDpi) byeDpiIndex.coerceIn(0, groups.size) else -1
        private set

    fun isByeDpiPage(position: Int): Boolean = includeByeDpi && position == byeDpiIndex

    override fun getItemCount(): Int = groups.size + (if (includeByeDpi) 1 else 0) + (if (showPrimeAd) 1 else 0)

    /** The subscription shown at [position], or null when that page is ByeDPI. */
    fun groupAt(position: Int): GroupMapItem? {
        if (isPrimePage(position)) return null
        if (!includeByeDpi) return groups.getOrNull(position)
        if (isByeDpiPage(position)) return null
        val index = if (position > byeDpiIndex) position - 1 else position
        return groups.getOrNull(index)
    }

    /** Page index of a subscription, or -1 when it is not shown. */
    fun pageOfSubscription(subscriptionId: String): Int {
        val index = groups.indexOfFirst { it.id == subscriptionId }
        if (index < 0) return -1
        if (!includeByeDpi) return index
        return if (index >= byeDpiIndex) index + 1 else index
    }

    override fun createFragment(position: Int): androidx.fragment.app.Fragment =
        if (isPrimePage(position)) PrimeFragment()
        else if (isByeDpiPage(position)) ByeDpiFragment()
        else GroupServerFragment.newInstance(groupAt(position)!!.id)

    override fun getItemId(position: Int): Long =
        if (isPrimePage(position)) primeItemId
        else if (isByeDpiPage(position)) byeDpiItemId
        else groupAt(position)!!.id.hashCode().toLong()

    override fun containsItem(itemId: Long): Boolean =
        (showPrimeAd && itemId == primeItemId) || (includeByeDpi && itemId == byeDpiItemId) ||
            groups.any { it.id.hashCode().toLong() == itemId }

    @SuppressLint("NotifyDataSetChanged")
    fun update(groups: List<GroupMapItem>, byeDpiIndex: Int = this.byeDpiIndex, showPrimeAd: Boolean = this.showPrimeAd) {
        this.showPrimeAd = showPrimeAd
        this.groups = groups
        this.byeDpiIndex = if (includeByeDpi) byeDpiIndex.coerceIn(0, groups.size) else -1
        notifyDataSetChanged()
    }
}
