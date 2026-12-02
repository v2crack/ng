package com.v2ray.ang.handler

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.Settings
import com.v2ray.ang.util.LogUtil
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Client for the "Community" permanent subscriptions (community / bypass).
 *
 * Protocol (success = HTTP 418 on both endpoints, bodies are raw binary):
 *   1. counter = floor(unixSeconds / 30)
 *   2. keyId   = md5_hex( utf8("$counter" + PEPPER) )   // lowercase
 *   3. GET  {BASE_URL}/{keyId}  -> 418, body = exactly 128 raw bytes (the key)
 *   4. payload = utf8( {"android_id":"..","type":"wifi|lte","channel":".."} )
 *   5. xored   = XOR(payload, key)   // key repeated cyclically
 *   6. POST {BASE_URL}/{keyId}  body=xored, Content-Type: application/octet-stream
 *        -> 418, body = XOR(subscriptionBytes, key)
 *   7. subBody = utf8( XOR(respBody, key) )
 */
object CommunityClient {
    private const val TAG = "CommunityClient"

    // When nginx fronts it over https on 443, this stays as-is.
    private const val BASE_URL = "https://junify.fun:40404"

    private const val PEPPER = "куда полез?"
    private const val WINDOW_SEC = 30L
    private const val KEY_LEN = 128
    private const val HTTP_OK = 418

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    fun currentKeyId(): String {
        val counter = System.currentTimeMillis() / 1000L / WINDOW_SEC
        return md5Hex("$counter$PEPPER")
    }

    private fun md5Hex(s: String): String {
        val md = MessageDigest.getInstance("MD5")
        return md.digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    private fun getAndroidId(ctx: Context): String =
        Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID) ?: "unknown"

    private fun currentNetworkType(ctx: Context): String {
        return try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = cm.activeNetwork ?: return "lte"
            val caps = cm.getNetworkCapabilities(network) ?: return "lte"
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) "wifi" else "lte"
        } catch (e: Exception) {
            "lte"
        }
    }

    private fun fetchKey(keyId: String): ByteArray? {
        return try {
            val req = Request.Builder().url("$BASE_URL/$keyId").get().build()
            client.newCall(req).execute().use { resp ->
                if (resp.code != HTTP_OK) {
                    LogUtil.e(TAG, "fetchKey http ${resp.code}")
                    return null
                }
                val bytes = resp.body?.bytes()
                if (bytes == null || bytes.size != KEY_LEN) {
                    LogUtil.e(TAG, "fetchKey bad length: ${bytes?.size ?: -1}")
                    return null
                }
                bytes
            }
        } catch (e: Exception) {
            LogUtil.e(TAG, "fetchKey failed", e)
            null
        }
    }

    private fun xor(data: ByteArray, key: ByteArray): ByteArray {
        val out = ByteArray(data.size)
        for (i in data.indices) {
            out[i] = (data[i].toInt() xor key[i % key.size].toInt()).toByte()
        }
        return out
    }

    private fun buildPayload(ctx: Context, channel: String): ByteArray {
        val androidId = getAndroidId(ctx)
        val type = currentNetworkType(ctx)
        val json = "{\"android_id\":\"$androidId\",\"type\":\"$type\",\"channel\":\"$channel\"}"
        return json.toByteArray(Charsets.UTF_8)
    }

    private fun postPayload(keyId: String, body: ByteArray, key: ByteArray): String? {
        return try {
            val req = Request.Builder()
                .url("$BASE_URL/$keyId")
                .post(body.toRequestBody("application/octet-stream".toMediaType()))
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.code != HTTP_OK) {
                    LogUtil.e(TAG, "postPayload http ${resp.code}")
                    return null
                }
                val enc = resp.body?.bytes() ?: return null
                val dec = xor(enc, key)
                try {
                    String(dec, Charsets.UTF_8)
                } catch (e: Exception) {
                    LogUtil.e(TAG, "postPayload decode failed", e)
                    null
                }
            }
        } catch (e: Exception) {
            LogUtil.e(TAG, "postPayload failed", e)
            null
        }
    }

    /**
     * Full flow for a given channel ("community" or "bypass").
     */
    fun fetchSubscriptionBody(ctx: Context, channel: String): String? {
        val keyId = currentKeyId()
        val key = fetchKey(keyId) ?: return null
        val payload = buildPayload(ctx, channel)
        val xored = xor(payload, key)
        return postPayload(keyId, xored, key)
    }
}
