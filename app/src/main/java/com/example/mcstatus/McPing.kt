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
    val queryWorks: Boolean = false, // the full-list query has answered before, so a miss is just a lost packet
    val ids: Map<String, String> = emptyMap(), // name -> UUID from the status list (up to ~12 players at a time)
    val bedrock: Boolean = false,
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
            val names = realNames(sample)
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
                ids = realIds(sample, names),
            )
        }
    }

    /** UUIDs of the [names] that passed [realNames]: name -> UUID. Fake all-zero ids are skipped. */
    internal fun realIds(sample: org.json.JSONArray?, names: List<String>): Map<String, String> {
        if (sample == null || names.isEmpty()) return emptyMap()
        val keep = names.toSet()
        val out = LinkedHashMap<String, String>()
        for (i in 0 until sample.length()) {
            val p = sample.optJSONObject(i) ?: continue
            val name = p.optString("name")
            if (name !in keep) continue
            cleanUuid(p.optString("id"))?.let { out[name] = it }
        }
        return out
    }

    /**
     * Names in the status sample that look like real players. Servers often put text, ads or
     * "and 12 more" lines there. Same rules as the Cloudflare tracker, so both see the same names.
     */
    internal fun realNames(sample: org.json.JSONArray?): List<String> {
        if (sample == null) return emptyList()
        val out = LinkedHashSet<String>()
        for (i in 0 until sample.length()) {
            val p = sample.optJSONObject(i) ?: continue
            val name = p.optString("name")
            val id = p.optString("id")
            if (name.isEmpty() || name.length > 32 || name.any { it.isWhitespace() || it == '§' }) continue
            if (id == "00000000-0000-0000-0000-000000000000") continue // fake entry
            if (name.equals("Anonymous Player", ignoreCase = true)) continue // hidden by the player's settings
            out.add(name)
        }
        return out.toList()
    }

    /** Checks a saved server the right way for its edition (Auto tries Java first, then Bedrock). */
    fun fetchServer(sv: Server, tryQuery: Boolean = true, withPing: Boolean = true): ServerStatus {
        val (h, p) = parseAddress(sv.address)
        val explicit = hasPort(sv.address)
        val bp = if (explicit) p else BEDROCK_PORT
        return when (sv.edition) {
            Edition.JAVA -> fetch(h, p, tryQuery, withPing)
            Edition.BEDROCK -> bedrock(h, bp, tryQuery)
            else -> {
                // Remember what answered, so later checks go straight to the right one.
                val k = sv.address.trim().lowercase()
                val first = detected[k] ?: if (explicit && p in BEDROCK_PORTS) Edition.BEDROCK else Edition.JAVA
                val order = if (first == Edition.BEDROCK) listOf(Edition.BEDROCK, Edition.JAVA) else listOf(Edition.JAVA, Edition.BEDROCK)
                var err: Throwable? = null
                for (e in order) {
                    val r = runCatching { if (e == Edition.JAVA) fetch(h, p, tryQuery, withPing) else bedrock(h, bp, tryQuery) }
                    r.onSuccess { detected[k] = e; return it }
                    err = err ?: r.exceptionOrNull()
                }
                throw err ?: IOException("No answer")
            }
        }
    }

    /** Which edition an Auto server answered as, or null if it hasn't answered yet. */
    fun detected(address: String): String? = detected[address.trim().lowercase()]
    private val detected = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** For the Add server dialog: which edition answers at this address, or null if neither does. */
    fun detect(address: String): String? {
        val probe = Server("", "", address, edition = Edition.AUTO)
        return runCatching { fetchServer(probe, tryQuery = false, withPing = false) }
            .getOrNull()?.let { if (it.bedrock) Edition.BEDROCK else Edition.JAVA }
    }

    const val BEDROCK_PORT = 19132
    private val BEDROCK_PORTS = setOf(19132, 19133)

    private fun hasPort(raw: String): Boolean {
        val t = raw.trim().removePrefix("minecraft://")
        val i = t.lastIndexOf(':')
        return i > 0 && i < t.length - 1 && t.substring(i + 1).all { it.isDigit() }
    }

    private val RAKNET_MAGIC = byteArrayOf(
        0x00, 0xFF.toByte(), 0xFF.toByte(), 0x00, 0xFE.toByte(), 0xFE.toByte(), 0xFE.toByte(), 0xFE.toByte(),
        0xFD.toByte(), 0xFD.toByte(), 0xFD.toByte(), 0xFD.toByte(), 0x12, 0x34, 0x56, 0x78,
    )

    /**
     * Bedrock Edition: RakNet "unconnected ping" over UDP. The answer has the MOTD, version and
     * player count, but no names. Some Bedrock servers (PocketMine, Nukkit) also answer the
     * GameSpy query on the same port, which gives the names.
     */
    private fun bedrock(host: String, port: Int, tryQuery: Boolean): ServerStatus {
        val addr = InetAddress.getByName(host)
        DatagramSocket().use { sock ->
            sock.soTimeout = 1500
            var reply: ByteArray? = null
            var latency = 0L
            for (attempt in 0 until 3) { // UDP: a lost packet is normal, so try a few times
                val t0 = System.currentTimeMillis()
                val req = java.nio.ByteBuffer.allocate(33)
                    .put(0x01).putLong(t0).put(RAKNET_MAGIC).putLong(java.util.Random().nextLong()).array()
                sock.send(DatagramPacket(req, req.size, addr, port))
                val deadline = t0 + 1500
                while (reply == null && System.currentTimeMillis() < deadline) {
                    val pk = DatagramPacket(ByteArray(2048), 2048)
                    try { sock.receive(pk) } catch (e: SocketTimeoutException) { break }
                    val b = pk.data.copyOf(pk.length)
                    if (b.size > 35 && b[0] == 0x1C.toByte()) { reply = b; latency = System.currentTimeMillis() - t0 }
                }
                if (reply != null) break
            }
            val b = reply ?: throw SocketTimeoutException("No answer")
            val len = ((b[33].toInt() and 0xFF) shl 8) or (b[34].toInt() and 0xFF)
            val text = String(b, 35, minOf(len, b.size - 35), Charsets.UTF_8)
            return parseBedrock(text, latency).let { base ->
                if (!tryQuery) base else queryFull(host, port)?.let { q ->
                    if (q.names.size >= base.online) base.copy(players = q.names, fullPlayerList = true, queryWorks = true) else base
                } ?: base
            }
        }
    }

    /** "MCPE;MOTD;protocol;version;online;max;serverId;sub MOTD;game mode;mode number;port4;port6;" */
    internal fun parseBedrock(text: String, latencyMs: Long?): ServerStatus {
        val f = text.split(';')
        fun at(i: Int) = f.getOrNull(i).orEmpty()
        val strip = Regex("§.")
        val extras = LinkedHashMap<String, String>()
        extras["edition"] = if (at(0) == "MCEE") "Education" else "Bedrock"
        at(8).takeIf { it.isNotBlank() }?.let { extras["game mode"] = it }
        at(7).replace(strip, "").takeIf { it.isNotBlank() }?.let { extras["world"] = it }
        return ServerStatus(
            motd = at(1).replace(strip, ""),
            version = at(3),
            protocol = at(2).toIntOrNull() ?: 0,
            online = at(4).toIntOrNull() ?: 0,
            max = at(5).toIntOrNull() ?: 0,
            players = emptyList(),
            fullPlayerList = false,
            latencyMs = latencyMs,
            favicon = null,
            extras = extras,
            bedrock = true,
        )
    }

    fun fetch(host: String, port: Int, tryQuery: Boolean = true, withPing: Boolean = true): ServerStatus {
        val base = ping(host, port, withPing)
        if (!tryQuery) return base
        // A server that has never answered the query is only retried once a minute (each try can
        // take a few seconds). One that answered before is always retried: a miss there is
        // usually just a lost packet.
        val k = "${host.lowercase()}:$port"
        val now = System.currentTimeMillis()
        val last = queryState[k]
        if (last != null && !last.everOk && now - last.at < 60_000L) return base
        val q = queryFull(host, port)
        val everOk = (last?.everOk ?: false) || q != null
        queryState[k] = QueryState(now, everOk)
        if (q == null) return base.copy(queryWorks = everOk)
        // The full list is only trusted when it accounts for everyone the server says is online.
        // A list that came back short (lost or cut packet) would make players look like they left.
        val count = q.stats["numplayers"]?.toIntOrNull() ?: q.names.size
        if (q.names.size < count || q.names.size < minOf(base.online, count)) return base.copy(queryWorks = true)
        return base.copy(
            queryWorks = true,
            players = q.names,
            fullPlayerList = true,
            extras = q.stats.filterKeys { it in setOf("map", "gametype", "plugins") }
                .filterValues { it.isNotBlank() },
        )
    }

    private class QueryState(val at: Long, val everOk: Boolean)
    private val queryState = java.util.concurrent.ConcurrentHashMap<String, QueryState>()

    private class Query(val stats: Map<String, String>, val names: List<String>)

    private val QUERY_MAGIC = byteArrayOf(0xFE.toByte(), 0xFD.toByte())
    private const val QUERY_TRIES = 3
    private const val QUERY_TIMEOUT_MS = 1500

    /**
     * GameSpy4 full query (needs enable-query=true on the server). It runs over UDP, which simply
     * drops packets on a weak connection, so each step is retried a few times and every reply is
     * checked (type, session id, layout) before it is believed. Returns null if it never worked.
     */
    private fun queryFull(host: String, port: Int): Query? = try {
        DatagramSocket().use { ds ->
            ds.soTimeout = QUERY_TIMEOUT_MS
            val addr = InetAddress.getByName(host)
            // A fresh session id each time, so a late reply from an earlier attempt is ignored.
            val sidInt = (System.nanoTime().toInt() and 0x0F0F0F0F)
            val sid = byteArrayOf((sidInt shr 24).toByte(), (sidInt shr 16).toByte(), (sidInt shr 8).toByte(), sidInt.toByte())

            /** Sends [req] and waits for a reply of [type] with our session id, retrying lost packets. */
            fun exchange(req: ByteArray, type: Int): ByteArray? {
                repeat(QUERY_TRIES) {
                    ds.send(DatagramPacket(req, req.size, addr, port))
                    val deadline = System.currentTimeMillis() + QUERY_TIMEOUT_MS
                    while (System.currentTimeMillis() < deadline) {
                        val p = DatagramPacket(ByteArray(16384), 16384)
                        try { ds.receive(p) } catch (e: SocketTimeoutException) { break }
                        val b = p.data.copyOf(p.length)
                        if (b.size >= 5 && b[0].toInt() == type && b.copyOfRange(1, 5).contentEquals(sid)) return b
                        // Anything else is stray or stale: keep listening.
                    }
                }
                return null
            }

            val hs = exchange(QUERY_MAGIC + byteArrayOf(9) + sid, 9) ?: return null
            val token = String(hs, 5, hs.size - 5, Charsets.ISO_8859_1).trim('\u0000', ' ').toIntOrNull() ?: return null
            val tb = byteArrayOf((token shr 24).toByte(), (token shr 16).toByte(), (token shr 8).toByte(), token.toByte())
            val r = exchange(QUERY_MAGIC + byteArrayOf(0) + sid + tb + byteArrayOf(0, 0, 0, 0), 0) ?: return null
            parseFull(r)
        }
    } catch (e: Exception) { null }

    /** Reads a full-stat reply: key/value pairs, then the player section. Null if the layout is wrong. */
    private fun parseFull(r: ByteArray): Query? {
        if (r.size < 16) return null
        val body = String(r, 16, r.size - 16, Charsets.UTF_8) // 5-byte header + 11 bytes of padding
        val marker = "\u0001player_\u0000\u0000"
        val at = body.indexOf(marker)
        if (at < 0) return null // cut short: the player section is missing
        val kv = body.substring(0, at).split('\u0000')
        val stats = LinkedHashMap<String, String>()
        var i = 0
        while (i + 1 < kv.size && kv[i].isNotEmpty()) { stats[kv[i]] = kv[i + 1]; i += 2 }
        if ("numplayers" !in stats) return null
        val names = body.substring(at + marker.length).split('\u0000').filter { it.isNotEmpty() }.distinct()
        return Query(stats, names)
    }
}
