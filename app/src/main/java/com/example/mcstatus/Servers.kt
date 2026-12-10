package com.example.mcstatus

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class Server(
    val id: String,
    val name: String,
    val address: String,
    val notify: Boolean = false,
    val record: Boolean = true,   // keep a history of who is online (new servers default to on)
)

object ServerStore {
    private const val KEY = "servers"

    fun load(ctx: Context): List<Server> = try {
        val a = JSONArray(ctx.getSharedPreferences("mc", 0).getString(KEY, "[]"))
        (0 until a.length()).map {
            val o = a.getJSONObject(it)
            Server(o.getString("id"), o.getString("name"), o.getString("address"), o.optBoolean("notify"), o.optBoolean("record", false))
        }
    } catch (e: Exception) { emptyList() }

    fun save(ctx: Context, list: List<Server>) {
        val a = JSONArray()
        list.forEach {
            a.put(JSONObject().put("id", it.id).put("name", it.name)
                .put("address", it.address).put("notify", it.notify).put("record", it.record))
        }
        ctx.getSharedPreferences("mc", 0).edit().putString(KEY, a.toString()).apply()
    }
}
