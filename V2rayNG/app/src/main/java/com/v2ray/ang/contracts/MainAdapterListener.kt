package com.v2ray.ang.contracts

import com.v2ray.ang.dto.ProfileItem

interface MainAdapterListener : BaseAdapterListener {

    fun onEdit(guid: String, position: Int, profile: ProfileItem)

    fun onSelectServer(guid: String)

    fun onShare(guid: String, profile: ProfileItem, position: Int, more: Boolean)

    fun onPin(guid: String, position: Int) { }

    fun onGeo(guid: String, position: Int) { }

    fun onWhois(guid: String, position: Int) { }

}
