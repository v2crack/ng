package com.v2ray.ang.viewmodel

import androidx.lifecycle.ViewModel
import com.v2ray.ang.dto.SubscriptionCache
import com.v2ray.ang.dto.SubscriptionItem
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsChangeManager
import com.v2ray.ang.handler.SettingsManager

class SubscriptionsViewModel : ViewModel() {
    private val subscriptions: MutableList<SubscriptionCache> =
        MmkvManager.decodeSubscriptions().toMutableList()

    fun getAll(): List<SubscriptionCache> = subscriptions.toList()

    fun reload() {
        subscriptions.clear()
        subscriptions.addAll(MmkvManager.decodeSubscriptions())
    }

    fun remove(subId: String): Boolean {
        val changed = subscriptions.removeAll { it.guid == subId }
        if (changed) {
            SettingsManager.removeSubscriptionWithDefault(subId)
            SettingsChangeManager.makeSetupGroupTab()
        }
        return changed
    }

    fun update(subId: String, item: SubscriptionItem) {
        val idx = subscriptions.indexOfFirst { it.guid == subId }
        if (idx >= 0) {
            subscriptions[idx] = SubscriptionCache(subId, item)
            MmkvManager.encodeSubscription(subId, item)
        }
    }

    /**
     * Moves a subscription to another position while it is being dragged.
     *
     * Mirrors what [SettingsManager.moveSubscription] does to the stored order: the in-memory list
     * and the persisted one have to change the same way, otherwise the list would snap back the
     * next time it is reloaded. Calling this on every crossed row is expected - that is how
     * `ItemTouchHelper` reports a drag.
     *
     * The stored order is written on each call so a drag that ends outside the list (or a process
     * death mid-drag) still leaves a consistent order behind.
     */
    fun move(fromPosition: Int, toPosition: Int) {
        if (fromPosition !in subscriptions.indices || toPosition !in subscriptions.indices) return
        if (fromPosition == toPosition) return

        val item = subscriptions.removeAt(fromPosition)
        subscriptions.add(toPosition, item)
        SettingsManager.moveSubscription(fromPosition, toPosition)
    }

    /**
     * Swaps two subscriptions.
     *
     * Kept for callers that need a swap; drag-and-drop uses [move].
     */
    fun swap(fromPosition: Int, toPosition: Int) {
        if (fromPosition in subscriptions.indices && toPosition in subscriptions.indices) {
            val item = subscriptions.removeAt(fromPosition)
            subscriptions.add(toPosition, item)
            SettingsManager.swapSubscriptions(fromPosition, toPosition)
            SettingsChangeManager.makeSetupGroupTab()
        }
    }
}

