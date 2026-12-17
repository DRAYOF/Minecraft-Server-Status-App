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
    val edition: String = Edition.AUTO, // Java, Bedrock, or Auto (try Java, then Bedrock)
) {
    /** Bedrock for sure, or Auto that turned out to be Bedrock. The tracker can't watch these (no UDP in Workers). */
    val isBedrock: Boolean get() = edition == Edition.BEDROCK || (edition == Edition.AUTO && McPing.detected(address) == Edition.BEDROCK)
}

object Edition {
    const val AUTO = "auto"
    const val JAVA = "java"
    const val BEDROCK = "bedrock"
}

object ServerStore {
    private const val KEY = "servers"

    fun load(ctx: Context): List<Server> = try {
        val a = JSONArray(ctx.getSharedPreferences("mc", 0).getString(KEY, "[]"))
        (0 until a.length()).map {
            val o = a.getJSONObject(it)
            Server(o.getString("id"), o.getString("name"), o.getString("address"), o.optBoolean("notify"), o.optBoolean("record", false),
                // Servers saved before Bedrock support are all Java.
                o.optString("edition", Edition.JAVA))
        }
    } catch (e: Exception) { emptyList() }

    fun save(ctx: Context, list: List<Server>) {
        val a = JSONArray()
        list.forEach {
            a.put(JSONObject().put("id", it.id).put("name", it.name)
                .put("address", it.address).put("notify", it.notify).put("record", it.record).put("edition", it.edition))
        }
        ctx.getSharedPreferences("mc", 0).edit().putString(KEY, a.toString()).apply()
    }
}
