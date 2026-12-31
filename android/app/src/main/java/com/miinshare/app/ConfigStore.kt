package com.miinshare.app

import android.content.Context
import android.net.Uri

data class ServerConfig(
    val baseUrl: String,
    val token: String,
    val joinPin: String = "",
) {
    val fullUrl: String
        get() = "$baseUrl/?token=$token"
}

object ConfigStore {
    private const val PREF_NAME = "miinshare_pairing"
    private const val KEY_BASE_URL = "base_url"
    private const val KEY_TOKEN = "token"
    private const val KEY_JOIN_PIN = "join_pin"
    private const val KEY_FLOATING_ENABLED = "floating_enabled"

    fun isFloatingEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_FLOATING_ENABLED, false)
    }

    fun setFloatingEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_FLOATING_ENABLED, enabled)
            .apply()
    }

    fun load(context: Context): ServerConfig? {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val baseUrl = prefs.getString(KEY_BASE_URL, null)?.trim()
        val token = prefs.getString(KEY_TOKEN, null)?.trim()
        val joinPin = prefs.getString(KEY_JOIN_PIN, "")?.trim() ?: ""
        if (baseUrl.isNullOrEmpty() || token.isNullOrEmpty()) return null
        return ServerConfig(baseUrl, token, joinPin)
    }

    fun save(context: Context, config: ServerConfig) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_BASE_URL, config.baseUrl)
            .putString(KEY_TOKEN, config.token)
            .putString(KEY_JOIN_PIN, config.joinPin)
            .apply()
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .apply()
    }

    /** 解析类似 http://192.168.1.10:8765/?token=xxxx 的电脑端完整配对链接。 */
    fun parsePairingUrl(rawInput: String): ServerConfig? {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return null
        val uri = try {
            Uri.parse(trimmed)
        } catch (_: Exception) {
            return null
        }
        val scheme = uri.scheme?.lowercase()
        val host = uri.host
        val token = uri.getQueryParameter("token")?.trim()
        if ((scheme != "http" && scheme != "https") || host.isNullOrEmpty() || token.isNullOrEmpty()) {
            return null
        }
        val portPart = if (uri.port != -1) ":${uri.port}" else ""
        val pin = uri.getQueryParameter("pin")?.trim() ?: ""
        return ServerConfig(baseUrl = "$scheme://$host$portPart", token = token, joinPin = pin)
    }
}
