package com.garlictransfer.android.session

import android.content.Context
import java.math.BigInteger
import java.util.Base64

/** A PSN account is unsigned 64-bit. The console's local user ID is a separate field. */
object AccountIds {
    private const val PREFERENCES = "console_accounts"
    private val decimalDigits = Regex("[0-9]{1,20}")
    private val hexDigits = Regex("[0-9a-fA-F]{16}")
    private val groupedHex = Regex("[0-9a-fA-F]{4}(-[0-9a-fA-F]{4}){3}")
    private val base64 = Regex("[A-Za-z0-9+/]{11}=")

    data class Account(val decimal: String, val hex: String)

    fun parse(value: String): Account? {
        val text = value.trim().filterNot(Char::isWhitespace)
        val number = when {
            decimalDigits.matches(text) -> BigInteger(text)
            base64.matches(text) -> {
                // PSN ID finders encode exactly eight little-endian bytes. Require canonical padding.
                val bytes = Base64.getDecoder().decode(text)
                if (bytes.size != 8 || Base64.getEncoder().encodeToString(bytes) != text) return null
                BigInteger(1, bytes.reversedArray())
            }
            text.startsWith("0x", ignoreCase = true) -> {
                val hex = text.drop(2)
                if (!hex.matches(Regex("[0-9a-fA-F]{1,16}")) && !groupedHex.matches(hex)) return null
                BigInteger(hex.replace("-", ""), 16)
            }
            hexDigits.matches(text) || groupedHex.matches(text) -> BigInteger(text.replace("-", ""), 16)
            else -> return null
        }
        if (number.signum() <= 0 || number.bitLength() > 64) return null
        return Account(number.toString(), number.toString(16).padStart(16, '0'))
    }

    fun decimal(value: String): String? = parse(value)?.decimal

    // Older versions treated all 16 digits as hexadecimal. Preserve the saved identity.
    internal fun restore(value: String): String {
        val old = value.filterNot { it.isWhitespace() || it == '-' }
        return if (old.length == 16 && decimalDigits.matches(old)) "0x$old" else value
    }

    fun remembered(context: Context, hostId: String): String =
        restore(context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getString(hostId.uppercase(), "").orEmpty())

    fun remember(context: Context, hostId: String, value: String) {
        val account = parse(value) ?: return
        val saved = if (restore(value) != value) "0x${account.hex}" else value
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit().putString(hostId.uppercase(), saved).apply()
    }
}
