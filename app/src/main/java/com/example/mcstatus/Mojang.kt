package com.example.mcstatus

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Looks up a player's current account name from their UUID. Only called when the user taps Refresh name. */
object Mojang {
    /** The account name for [uuid], or null if there is no Minecraft account with it. Throws if Mojang can't be reached. */
    fun nameOf(uuid: String): String? {
        val c = URL("https://sessionserver.mojang.com/session/minecraft/profile/" + uuid.replace("-", ""))
            .openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 10_000
            c.readTimeout = 10_000
            c.setRequestProperty("Accept", "application/json")
            return when (val code = c.responseCode) {
                200 -> JSONObject(c.inputStream.bufferedReader().use { it.readText() }).optString("name").ifBlank { null }
                204, 404 -> null // no such account (e.g. an offline-mode server's made-up UUID)
                else -> throw IllegalStateException("Mojang answered $code")
            }
        } finally {
            c.disconnect()
        }
    }
}
