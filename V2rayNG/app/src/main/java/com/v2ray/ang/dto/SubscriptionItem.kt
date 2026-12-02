package com.v2ray.ang.dto

data class SubscriptionItem(
    var remarks: String = "",
    var url: String = "",
    var enabled: Boolean = true,
    val addedTime: Long = System.currentTimeMillis(),
    var lastUpdated: Long = -1,
    var autoUpdate: Boolean = false,
    val updateInterval: Int? = null,
    var prevProfile: String? = null,
    var nextProfile: String? = null,
    var filter: String? = null,
    var allowInsecureUrl: Boolean = false,
    var userAgent: String? = null,
    var isPermanent: Boolean = false,  // <- ЭТУ СТРОКУ

    // Amnezia Premium/Free gateway state. The original vpn:// key is stored in
    // url; these fields keep the device identity stable across updates.
    var amneziaPrivateKey: String? = null,
    var amneziaPublicKey: String? = null,
    var amneziaServiceType: String? = null,
    var amneziaServiceProtocol: String? = null,
    var amneziaUserCountryCode: String? = null,
)
