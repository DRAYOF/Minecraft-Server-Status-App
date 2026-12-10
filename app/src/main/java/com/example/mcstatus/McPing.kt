package com.example.mcstatus

import org.json.JSONObject
import java.io.*
import java.net.*

data class ServerStatus(
    val motd: String,
    val version: String,
    val protocol: Int,
    val online: Int,
    val max: Int,
    val players: List<String>,
    val fullPlayerList: Boolean,
    val latencyMs: Long?,
    val favicon: String?,
    val extras: Map<String, String>,
)

object McPing {
    private fun writeVarInt(o: OutputStream, v: Int) {
        var x = v
        while (true) {
            if ((x and 0x7F.inv()) == 0) { o.write(x); return }
            o.write((x and 0x7F) or 0x80)
            x = x ushr 7
        }
    }

    private fun readVarInt(i: InputStream): Int {
        var n = 0
        var shift = 0
        while (true) {
            val b = i.read()
            if (b < 0) throw EOFException("Connection closed")
            n = n or ((b and 0x7F) shl shift)
            if ((b and 0x80) == 0) return n
            shift += 7
            if (shift > 35) throw IOException("Bad VarInt")
        }
    }

    private fun send(out: OutputStream, body: ByteArray) {
        val framed = ByteArrayOutputStream()
        writeVarInt(framed, body.size)
        framed.write(body)
        out.write(framed.toByteArray())
        out.flush()
    }

    private fun motdText(o: Any?): String = when (o) {
        is String -> o
        is JSONObject -> {
            val extra = o.optJSONArray("extra")
            o.optString("text", "") +
                (if (extra == null) "" else (0 until extra.length()).joinToString("") { motdText(extra.get(it)) })
        }
        else -> ""
    }

    /** Java Edition Server List Ping. */
    private fun ping(host: String, port: Int, measureLatency: Boolean): ServerStatus {
        Socket().use { s ->
            s.connect(InetSocketAddress(host, port), 5000)
            s.soTimeout = 5000
            val out = s.getOutputStream()
            val inp = DataInputStream(s.getInputStream())

            val hs = ByteArrayOutputStream()
            writeVarInt(hs, 0x00)
            writeVarInt(hs, -1)
            val hb = host.toByteArray(Charsets.UTF_8)
            writeVarInt(hs, hb.size); hs.write(hb)
            hs.write(port shr 8); hs.write(port and 0xFF)
            writeVarInt(hs, 1)
            send(out, hs.toByteArray())
            send(out, byteArrayOf(0x00))

            readVarInt(inp)                 // packet length
            readVarInt(inp)                 // packet id
            val len = readVarInt(inp)
            val buf = ByteArray(len); inp.readFully(buf)
            val j = JSONObject(String(buf, Charsets.UTF_8))

            val players = j.optJSONObject("players")
            val sample = players?.optJSONArray("sample")
            val names = if (sample == null) emptyList()
            else (0 until sample.length()).map { sample.getJSONObject(it).optString("name") }
            val ver = j.optJSONObject("version")

            val latency = if (!measureLatency) null else try {
                val t0 = System.currentTimeMillis()
                val p = ByteArrayOutputStream().also { writeVarInt(it, 0x01) }
                DataOutputStream(p).writeLong(t0)
                send(out, p.toByteArray())
                readVarInt(inp); readVarInt(inp); inp.readLong()
                System.currentTimeMillis() - t0
            } catch (e: Exception) { null }

            return ServerStatus(
                motd = motdText(j.opt("description")).replace(Regex("§."), "").trim(),
                version = ver?.optString("name") ?: "?",
                protocol = ver?.optInt("protocol") ?: 0,
                online = players?.optInt("online") ?: 0,
                max = players?.optInt("max") ?: 0,
                players = names,
                fullPlayerList = false,
                latencyMs = latency,
                favicon = j.optString("favicon").ifEmpty { null },
                extras = emptyMap(),
            )
        }
    }

    fun fetch(host: String, port: Int, tryQuery: Boolean = true, withPing: Boolean = true): ServerStatus {
        val base = ping(host, port, withPing)
        if (!tryQuery) return base
        val q = queryFull(host, port) ?: return base
        val (stats, names) = q
        return base.copy(
            players = if (names.isNotEmpty() || base.online == 0) names else base.players,
            fullPlayerList = true,
            extras = stats.filterKeys { it in setOf("map", "gametype", "plugins") }
                .filterValues { it.isNotBlank() },
        )
    }

    /** GameSpy4 query (needs enable-query=true on the server). */
    private fun queryFull(host: String, port: Int): Pair<Map<String, String>, List<String>>? = try {
        DatagramSocket().use { ds ->
            ds.soTimeout = 2000
            val addr = InetAddress.getByName(host)
            fun tx(b: ByteArray) = ds.send(DatagramPacket(b, b.size, addr, port))
            fun rx(): ByteArray {
                val p = DatagramPacket(ByteArray(16384), 16384)
                ds.receive(p); return p.data.copyOf(p.length)
            }
            val sid = byteArrayOf(0, 0, 0, 1)
            val hdr = byteArrayOf(0xFE.toByte(), 0xFD.toByte())
            tx(hdr + byteArrayOf(9) + sid)
            val hsResp = rx()
            val token = String(hsResp, 5, hsResp.size - 6, Charsets.ISO_8859_1).trim().toInt()
            val tb = byteArrayOf((token shr 24).toByte(), (token shr 16).toByte(), (token shr 8).toByte(), token.toByte())
            tx(hdr + byteArrayOf(0) + sid + tb + byteArrayOf(0, 0, 0, 0))
            val r = rx()
            val parts = String(r, 16, r.size - 16, Charsets.UTF_8).split('\u0000')
            val stats = LinkedHashMap<String, String>()
            var i = 0
            while (i + 1 < parts.size && parts[i].isNotEmpty()) { stats[parts[i]] = parts[i + 1]; i += 2 }
            i += 3 // terminator, "\u0001player_", blank
            Pair(stats, parts.drop(i).filter { it.isNotEmpty() })
        }
    } catch (e: Exception) { null }
}
