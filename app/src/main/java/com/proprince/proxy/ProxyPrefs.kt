package com.proprince.proxy

import android.content.Context

data class ProxyConfig(
    val httpEnabled: Boolean,
    val httpPort: Int,
    val socksEnabled: Boolean,
    val socksPort: Int,
    val authEnabled: Boolean,
    val username: String,
    val password: String,
    val pin: String = ProxyPrefs.DEFAULT_PIN
)

object ProxyPrefs {
    const val DEFAULT_PIN = "1234"

    private const val PREFS_NAME = "pro_prince_prefs"
    private const val KEY_HTTP_ENABLED = "http_enabled"
    private const val KEY_HTTP_PORT = "http_port"
    private const val KEY_SOCKS_ENABLED = "socks_enabled"
    private const val KEY_SOCKS_PORT = "socks_port"
    private const val KEY_AUTH_ENABLED = "auth_enabled"
    private const val KEY_USERNAME = "username"
    private const val KEY_PASSWORD = "password"
    private const val KEY_PIN = "security_pin"

    fun load(context: Context): ProxyConfig {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return ProxyConfig(
            httpEnabled = prefs.getBoolean(KEY_HTTP_ENABLED, true),
            httpPort = prefs.getInt(KEY_HTTP_PORT, 8080),
            socksEnabled = prefs.getBoolean(KEY_SOCKS_ENABLED, false),
            socksPort = prefs.getInt(KEY_SOCKS_PORT, 1080),
            authEnabled = prefs.getBoolean(KEY_AUTH_ENABLED, false),
            username = prefs.getString(KEY_USERNAME, "") ?: "",
            password = prefs.getString(KEY_PASSWORD, "") ?: "",
            pin = sanitizePin(prefs.getString(KEY_PIN, DEFAULT_PIN))
        )
    }

    fun save(context: Context, config: ProxyConfig) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_HTTP_ENABLED, config.httpEnabled)
            .putInt(KEY_HTTP_PORT, config.httpPort)
            .putBoolean(KEY_SOCKS_ENABLED, config.socksEnabled)
            .putInt(KEY_SOCKS_PORT, config.socksPort)
            .putBoolean(KEY_AUTH_ENABLED, config.authEnabled)
            .putString(KEY_USERNAME, config.username)
            .putString(KEY_PASSWORD, config.password)
            .putString(KEY_PIN, sanitizePin(config.pin))
            .apply()
    }

    fun loadPin(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return sanitizePin(prefs.getString(KEY_PIN, DEFAULT_PIN))
    }

    fun savePin(context: Context, pin: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PIN, sanitizePin(pin))
            .apply()
    }

    fun isValidPin(pin: String): Boolean {
        return pin.length == 4 && pin.all { it.isDigit() }
    }

    private fun sanitizePin(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        return if (isValidPin(trimmed)) trimmed else DEFAULT_PIN
    }
}
