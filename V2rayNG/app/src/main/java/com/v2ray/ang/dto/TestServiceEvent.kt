package com.v2ray.ang.dto

import java.io.Serializable

/** Correlates every result/progress/terminal event with the request that produced it. */
data class TestServiceEvent(
    val requestId: String,
    val guid: String = "",
    val delay: Long = -1L,
    val remaining: Int = 0,
    val status: String = ""
) : Serializable
