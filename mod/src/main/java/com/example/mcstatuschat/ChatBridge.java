package com.example.mcstatuschat;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.authlib.GameProfile;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * Chat bridge: every chat line you see on a multiplayer server is sent to your MC Status tracker
 * (Cloudflare Worker), so the MC Status app can show it. If "allow_send" is true in the config
 * (and the owner allowed sending in the dashboard), chat lines and /commands typed in the app are
 * sent in game as you (one every 3 s at most). Nothing else is ever done in game: no movement, no clicking.
 *
 * In game: /mcserverstatus shows the status, /mcserverstatus key CODE links this PC, and
 * /mcserverstatus allowread|allowreply true|false turn sharing chat and replying from the app on or off.
 * These commands run only on your PC; nothing is sent to the Minecraft server.
 *
 * Access: type your access code (the same one used in the MC Status app) with /mcserverstatus key. The mod swaps
 * it for its own key (saved as "key"), and the code is cleared. Phone and mod show as one user in the
 * dashboard, which can pause the user or remove just this mod at any time. No tracker token or password is kept on the PC.
 */
public final class ChatBridge implements ClientModInitializer {
	private static final Logger LOG = LoggerFactory.getLogger("mcstatus-chat");
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final Pattern LEGACY_CODES = Pattern.compile("§[0-9a-fk-orx]", Pattern.CASE_INSENSITIVE);

	private static final long TICK_MS = 1_000;           // loop speed; how often we actually call depends on the case below
	private static final long FAST_MS = 1_000;           // the app's Chat screen is open: check in every second
	private static final long NORMAL_MS = 3_000;         // new chat lines, or sending allowed: every 3 s
	private static final long SEND_EVERY_MS = 3_000;     // at most one app message sent in game every 3 s
	private static final long HEARTBEAT_MS = 30_000;     // tell the app "game still open" this often
	private static final long QUIET_MS = 300_000;        // both switches off: check in every 5 min only (owner overrides)
	private static final int MAX_QUEUE = 300;            // drop the oldest lines if the tracker is unreachable for long
	private static final int MAX_BATCH = 50;             // the tracker takes at most 50 lines per call
	private static final int MAX_TEXT = 1024;
	private static final long CONFIG_RECHECK_MS = 10_000; // not connected yet: look for a pasted code this often
	static final String DEFAULT_URL = "https://mc-status-tracker.draydenler.workers.dev";

	/** Settings file: .minecraft/config/mcstatus-chat.json */
	static final class Config {
		boolean enabled = true;
		/** Share the chat you see with the app (/mcserverstatus allowread). */
		boolean allow_read = true;
		/** Let the app send chat and /commands as you (/mcserverstatus allowreply). Off unless you turn it on. */
		boolean allow_send = false;
		/** The tracker owner's overrides (from their dashboard), null = your own switch above decides. Set by the mod. */
		Boolean owner_read = null;
		Boolean owner_reply = null;
		String url = DEFAULT_URL;
		/** Paste your access code here (the same one as in the app; it works once in each). Cleared once used. */
		String access_code = "";
		/** Filled in by the mod after it used the code. Don't share it. Delete it to join with a new code. */
		String key = "";
		/** Old setup (tracker token). Only used if there is no key; removed once a code is used. */
		String token = null;
	}

	private record Line(long t, String from, String text) {}
	private record Done(long id, boolean ok, String note) {}

	private final ConcurrentLinkedQueue<Line> queue = new ConcurrentLinkedQueue<>();
	private final AtomicInteger queued = new AtomicInteger();
	private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
	private Config config;
	private volatile String server;   // "host:port" while in a multiplayer server, else null
	private volatile String player;
	private volatile boolean leftServer;
	private final ConcurrentLinkedQueue<Done> done = new ConcurrentLinkedQueue<>();
	private long lastSent;
	private long lastGameSend;
	private volatile boolean watching;   // tracker says the app's Chat screen is open
	private volatile long watchEvery = FAST_MS;  // how often the app asked us to check in (its Settings)
	/** App message ids already handled, so one is never sent twice. */
	private final java.util.Set<Long> handled = java.util.Collections.newSetFromMap(new java.util.LinkedHashMap<>() {
		@Override protected boolean removeEldestEntry(java.util.Map.Entry<Long, Boolean> e) { return size() > 200; }
	});
	private boolean warned;
	private ScheduledExecutorService loop;
	private long lastConfigCheck;

	@Override
	public void onInitializeClient() {
		config = loadConfig();
		ClientCommandRegistrationCallback.EVENT.register((dispatcher, buildContext) -> dispatcher.register(
			ClientCommands.literal("mcserverstatus")
				.executes(this::cmdStatus)
				.then(ClientCommands.literal("allowread")
					.then(ClientCommands.argument("on", BoolArgumentType.bool()).executes(c -> cmdAllow(c, true))))
				.then(ClientCommands.literal("allowreply")
					.then(ClientCommands.argument("on", BoolArgumentType.bool()).executes(c -> cmdAllow(c, false))))
				.then(ClientCommands.literal("key")
					.then(ClientCommands.argument("code", StringArgumentType.greedyString()).executes(this::cmdKey)))));
		if (!config.enabled)   // still listens for /mcserverstatus, which turns it back on
			LOG.info("MC Status chat bridge is turned off in config/mcstatus-chat.json");
		else if (blank(config.key) && blank(config.access_code) && blank(config.token))
			LOG.info("MC Status chat bridge: in game, type /mcserverstatus key followed by your access code");

		ClientPlayConnectionEvents.JOIN.register((listener, sender, client) -> {
			ServerData data = client.getCurrentServer();
			server = data == null ? null : data.ip.strip().toLowerCase(java.util.Locale.ROOT); // null = single player: never forwarded
			player = client.getUser().getName();
		});
		ClientPlayConnectionEvents.DISCONNECT.register((listener, client) -> {
			server = null;
			leftServer = true;
		});

		// Player chat (signed or not). `message` is the line exactly as shown in your chat box.
		ClientReceiveMessageEvents.CHAT.register((message, signed, sender, bound, time) ->
			add(message, sender));
		// Server/plugin messages: joins, deaths, advancements, and chat that plugins re-format.
		ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
			if (!overlay) add(message, null);                // skip action-bar text
		});

		loop = Executors.newSingleThreadScheduledExecutor(r -> {
			Thread t = new Thread(r, "mcstatus-chat");
			t.setDaemon(true);
			return t;
		});
		loop.scheduleWithFixedDelay(this::tick, TICK_MS, TICK_MS, TimeUnit.MILLISECONDS);
		if (config.enabled) LOG.info("MC Status chat bridge on (read {}, reply {}), sending to {}",
			onOff(config.allow_read), onOff(config.allow_send), stripSlash(config.url));
	}

	private void add(Component message, GameProfile sender) {
		if (server == null || !config.enabled || !readOn()) return;
		String text = LEGACY_CODES.matcher(message.getString()).replaceAll("").strip();
		if (text.isEmpty()) return;
		if (text.length() > MAX_TEXT) text = text.substring(0, MAX_TEXT);
		queue.add(new Line(System.currentTimeMillis(), sender == null ? null : sender.name(), text));
		if (queued.incrementAndGet() > MAX_QUEUE && queue.poll() != null) queued.decrementAndGet();
	}

	/** Runs every 2 s on a background thread, never on the game thread. */
	private void tick() {
		try {
			if (!config.enabled) return;
			if (!connected()) return;
			boolean quiet = !readOn() && !replyOn();   // both off: only a rare check-in, for the owner's overrides
			boolean left = leftServer;
			String sv = server;
			long now = System.currentTimeMillis();
			long since = now - lastSent;
			boolean due;
			if (quiet) due = since >= QUIET_MS;
			else if (left || !done.isEmpty()) due = since >= FAST_MS - 100;
			else if (sv == null) due = !queue.isEmpty() && since >= NORMAL_MS;
			else if (watching) due = since >= watchEvery - 100;              // Chat screen open: the app's speed
			else if (!queue.isEmpty() || replyOn()) due = since >= NORMAL_MS - 100;
			else due = since >= HEARTBEAT_MS;
			if (!due) return;
			lastSent = now;   // also on failure, so an unreachable tracker isn't hammered

			List<Line> batch = new ArrayList<>();
			for (Line l : queue) {
				if (batch.size() >= MAX_BATCH) break;
				batch.add(l);
			}
			JsonObject body = new JsonObject();
			body.addProperty("server", sv);
			body.addProperty("player", player);
			JsonArray lines = new JsonArray();
			for (Line l : batch) {
				JsonObject o = new JsonObject();
				o.addProperty("t", l.t());
				o.addProperty("from", l.from());
				o.addProperty("text", l.text());
				lines.add(o);
			}
			body.add("lines", lines);
			List<Done> results = new ArrayList<>();
			for (Done d : done) results.add(d);
			JsonArray doneArr = new JsonArray();
			for (Done d : results) {
				JsonObject o = new JsonObject();
				o.addProperty("id", d.id());
				o.addProperty("ok", d.ok());
				o.addProperty("note", d.note());
				doneArr.add(o);
			}
			body.add("done", doneArr);

			HttpRequest req = HttpRequest.newBuilder(URI.create(stripSlash(config.url) + "/api/chat"))
				.timeout(Duration.ofSeconds(15))
				.header("Authorization", "Bearer " + credential())
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
				.build();
			HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
			if (res.statusCode() == 401 && !blank(config.key)) {
				// Access removed in the dashboard: stop, and forget the key so a new code can be pasted.
				config.key = "";
				lastConfigCheck = System.currentTimeMillis();
				saveConfig(config);
				LOG.warn("MC Status chat bridge: the owner removed this PC's access. Paste a new code into config/mcstatus-chat.json (no restart needed).");
				return;
			}
			if (res.statusCode() / 100 != 2) {
				warnOnce("tracker answered " + res.statusCode() + ": " + errorOf(res.body()));
				return;
			}
			for (int i = 0; i < batch.size(); i++) {      // remove only what was delivered
				if (queue.poll() != null) queued.decrementAndGet();
			}
			for (int i = 0; i < results.size(); i++) done.poll();
			handleOutbox(res.body(), sv);
			if (left && sv == null) leftServer = false;
			warned = false;
		} catch (IOException | IllegalArgumentException e) {
			warnOnce(e.toString());
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		} catch (RuntimeException e) {
			warnOnce(e.toString());
		}
	}

	/** The key (or the old token). If there is neither, swaps a pasted access code for a key first. */
	private boolean connected() throws IOException, InterruptedException {
		if (!blank(config.key)) return true;
		long now = System.currentTimeMillis();
		if (now - lastConfigCheck < CONFIG_RECHECK_MS) return !blank(config.token);
		lastConfigCheck = now;
		Config fresh = readConfig();                 // pick up a code pasted while the game is running
		if (fresh != null) {
			config.access_code = fresh.access_code;
			config.key = fresh.key;
			if (!blank(fresh.url)) config.url = fresh.url;
			config.allow_send = fresh.allow_send;
			config.allow_read = fresh.allow_read;
			config.owner_read = fresh.owner_read;
			config.owner_reply = fresh.owner_reply;
		}
		if (!blank(config.key)) return true;
		if (blank(config.access_code)) return !blank(config.token);
		return redeem();
	}

	private String credential() { return !blank(config.key) ? config.key : config.token; }

	/** Swaps the code pasted into the config file (older way) for a key. */
	private boolean redeem() throws IOException, InterruptedException {
		String why = redeemCode(config.access_code);
		if (why == null) return true;
		warnOnce("the access code didn't work: " + why);
		return !blank(config.token);
	}

	/**
	 * Swaps a one-time access code for this PC's own key, saves the key and clears the code (and old token).
	 * Returns null when it worked, else why not, in plain words. Runs on the mod's own thread.
	 * The old key (if any) is only replaced once the new code worked.
	 */
	private String redeemCode(String code) throws IOException, InterruptedException {
		JsonObject body = new JsonObject();
		body.addProperty("code", code.strip());
		body.addProperty("client", "mod");
		String version = FabricLoader.getInstance().getModContainer("mcstatus-chat")
			.map(m -> m.getMetadata().getVersion().getFriendlyString()).orElse("");
		HttpRequest req = HttpRequest.newBuilder(URI.create(stripSlash(config.url) + "/api/redeem"))
			.timeout(Duration.ofSeconds(15))
			.header("Content-Type", "application/json")
			.header("X-App-Version", ("mod " + version).strip())
			.POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
			.build();
		HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
		JsonObject r = null;
		try { r = GSON.fromJson(res.body(), JsonObject.class); } catch (RuntimeException ignored) { }
		if (res.statusCode() / 100 == 2 && r != null && r.has("key") && r.get("key").getAsString().startsWith("dk_")) {
			config.key = r.get("key").getAsString();
			config.access_code = "";
			config.token = null;
			saveConfig(config);
			warned = false;
			lastSendAllowed = r.has("send") && r.get("send").getAsBoolean();
			LOG.info("MC Status chat bridge: access code accepted ({}). This PC now has its own key.",
				lastSendAllowed ? "can read and send" : "chat only, no sending");
			return null;
		}
		if (res.statusCode() == 403) {                 // bad, used or expired code: don't keep trying it
			config.access_code = "";
			saveConfig(config);
		}
		String why = errorOf(res.body());
		return why.isBlank() ? "the tracker answered " + res.statusCode() : why;
	}

	private volatile boolean lastSendAllowed;

	// ---------- /mcserverstatus (runs on the game thread; changes are done on the mod's own thread) ----------

	private static Component msg(String text) {
		return Component.literal("[MC Status] " + text);
	}

	private int cmdStatus(CommandContext<FabricClientCommandSource> c) {
		FabricClientCommandSource src = c.getSource();
		loop.execute(() -> {
			boolean linked = !blank(config.key);
			String text = (linked ? "Linked to the tracker." : !blank(config.token) ? "Using the old tracker token." :
				"Not linked. Type /mcserverstatus key YOUR-CODE") +
				" Read: " + onOff(readOn()) + (config.owner_read != null ? " (set by the tracker owner)" : "") +
				". Reply: " + onOff(replyOn()) + (config.owner_reply != null ? " (set by the tracker owner)" : "") + ".";
			Minecraft.getInstance().execute(() -> src.sendFeedback(msg(text)));
		});
		return 1;
	}

	private static String onOff(boolean b) { return b ? "on" : "off"; }

	/** Sharing chat with the app: the owner's override if they set one, else your own allowread. */
	private boolean readOn() { return config.owner_read != null ? config.owner_read : config.allow_read; }
	/** Sending app messages in game: the owner's override if they set one, else your own allowreply. */
	private boolean replyOn() { return config.owner_reply != null ? config.owner_reply : config.allow_send; }

	/** A line in your own chat box only (never sent to the server). Safe from any thread. */
	private static void notice(String text) {
		Minecraft client = Minecraft.getInstance();
		client.execute(() -> client.gui.hud.getChat().addClientSystemMessage(msg(text)));
	}

	/** Applies the owner's overrides from the tracker's answer and tells you in chat when one changes. */
	private void applyForce(JsonObject r) {
		if (!r.has("force") || !r.get("force").isJsonObject()) return;
		JsonObject f = r.getAsJsonObject("force");
		Boolean read = f.has("read") && !f.get("read").isJsonNull() ? f.get("read").getAsBoolean() : null;
		Boolean reply = f.has("reply") && !f.get("reply").isJsonNull() ? f.get("reply").getAsBoolean() : null;
		if (java.util.Objects.equals(read, config.owner_read) && java.util.Objects.equals(reply, config.owner_reply)) return;
		if (!java.util.Objects.equals(read, config.owner_read))
			notice(read == null ? "The tracker owner handed chat sharing back to you (" + onOff(config.allow_read) + ")."
				: "The tracker owner turned chat sharing " + onOff(read) + " for this PC.");
		if (!java.util.Objects.equals(reply, config.owner_reply))
			notice(reply == null ? "The tracker owner handed replies back to you (" + onOff(config.allow_send) + ")."
				: "The tracker owner turned replies from the app " + onOff(reply) + " for this PC.");
		config.owner_read = read;
		config.owner_reply = reply;
		if (!readOn()) { queue.clear(); queued.set(0); }
		saveConfig(config);
	}

	/** read = allowread (share chat with the app), else allowreply (let the app send chat and commands as you). */
	private int cmdAllow(CommandContext<FabricClientCommandSource> c, boolean read) {
		boolean on = BoolArgumentType.getBool(c, "on");
		loop.execute(() -> {
			if (read) {
				config.allow_read = on;
				if (!on) { queue.clear(); queued.set(0); }   // drop lines not sent yet
			} else config.allow_send = on;
			config.enabled = true;
			saveConfig(config);
		});
		if ((read ? config.owner_read : config.owner_reply) != null) {   // saved, but the owner's setting wins for now
			c.getSource().sendFeedback(msg("Saved, but the tracker owner has set this for now. Yours applies when they hand it back."));
			return 1;
		}
		c.getSource().sendFeedback(msg(read
			? (on ? "Chat is shared with the app." : "Chat is no longer shared with the app.")
			: (on ? "The app can send chat and commands as you (if the owner allows it)." : "The app can no longer send as you.")));
		return 1;
	}

	private int cmdKey(CommandContext<FabricClientCommandSource> c) {
		FabricClientCommandSource src = c.getSource();
		String code = StringArgumentType.getString(c, "code").strip();
		if (code.replaceAll("[^A-Za-z0-9]", "").length() < 8) {
			src.sendError(msg("That doesn't look like an access code."));
			return 0;
		}
		src.sendFeedback(msg("Checking the code..."));
		loop.execute(() -> {
			String why;
			try {
				why = redeemCode(code);
			} catch (IOException | RuntimeException e) {
				why = "can't reach the tracker. Check your internet and try again.";
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return;
			}
			if (why == null) {
				config.enabled = true;
				saveConfig(config);
				lastConfigCheck = 0;
			}
			String done = why == null
				? "Linked. Chat " + (readOn() ? "is shared" : "sharing is off (/mcserverstatus allowread true)") +
					(lastSendAllowed ? ", and replies from the app are allowed by the owner." : ". Replies need Full access from the owner.")
				: "Code not accepted: " + why;
			boolean ok = why == null;
			Minecraft.getInstance().execute(() -> { if (ok) src.sendFeedback(msg(done)); else src.sendError(msg(done)); });
		});
		return 1;
	}

	private static String errorOf(String body) {
		try {
			JsonObject r = GSON.fromJson(body, JsonObject.class);
			if (r != null && r.has("error")) return r.get("error").getAsString();
		} catch (RuntimeException ignored) { }
		return body == null ? "" : body.length() > 200 ? body.substring(0, 200) : body;
	}

	private static boolean blank(String s) { return s == null || s.isBlank(); }

	/** Sends at most one app message per tick (so at most one every 3 s), on the game thread. */
	private void handleOutbox(String responseBody, String sv) {
		JsonObject r;
		try {
			r = GSON.fromJson(responseBody, JsonObject.class);
		} catch (RuntimeException e) {
			return;
		}
		if (r == null) return;
		applyForce(r);
		watching = r.has("watching") && r.get("watching").getAsBoolean();
		if (watching && r.has("every") && !r.get("every").isJsonNull())
			watchEvery = Math.max(1_000, Math.min(10_000, r.get("every").getAsLong()));
		if (!r.has("outbox") || !r.get("outbox").isJsonArray()) return;
		JsonArray out = r.getAsJsonArray("outbox");
		for (int i = 0; i < out.size(); i++) {
			JsonObject o = out.get(i).getAsJsonObject();
			long id = o.get("id").getAsLong();
			if (handled.contains(id)) continue;
			String text = o.has("text") ? o.get("text").getAsString() : "";
			String target = o.has("server") ? o.get("server").getAsString() : "";
			// Typed by the tracker owner in their dashboard (not in your own app): you get a note in chat.
			boolean byOwner = o.has("by") && !o.get("by").isJsonNull() && "owner".equals(o.get("by").getAsString());
			if (!replyOn()) {
				handled.add(id);
				done.add(new Done(id, false, "Replying is off on the PC. Type /mcserverstatus allowreply true in game"));
				continue;
			}
			if (sv == null || !sv.equals(target)) {
				handled.add(id);
				done.add(new Done(id, false, "The game isn't in that server"));
				continue;
			}
			if (System.currentTimeMillis() - lastGameSend < SEND_EVERY_MS - 200) return; // next tick
			lastGameSend = System.currentTimeMillis();
			handled.add(id);
			Minecraft client = Minecraft.getInstance();
			client.execute(() -> {
				ClientPacketListener conn = client.getConnection();
				if (conn == null || client.player == null) {
					done.add(new Done(id, false, "The game isn't in a server"));
					return;
				}
				String clean = text.replaceAll("§.", "").replaceAll("[\\p{Cntrl}§]", "").strip();
				if (clean.length() > 256) clean = clean.substring(0, 256);
				if (clean.isEmpty() || clean.equals("/")) {
					done.add(new Done(id, false, "Empty message"));
					return;
				}
				if (clean.startsWith("/")) conn.sendCommand(clean.substring(1));
				else conn.sendChat(clean);
				if (byOwner) client.gui.hud.getChat().addClientSystemMessage(msg("The tracker owner sent this as you: " + clean));
				done.add(new Done(id, true, null));
			});
			return; // one per tick
		}
	}

	private void warnOnce(String why) {
		if (warned) return;
		warned = true;
		LOG.warn("MC Status chat bridge can't reach the tracker ({}). Check config/mcstatus-chat.json", why);
	}

	private static String stripSlash(String u) {
		String s = u.strip();
		while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
		return s;
	}

	private static Path configFile() {
		return FabricLoader.getInstance().getConfigDir().resolve("mcstatus-chat.json");
	}

	/** The config file as it is now, or null if missing or unreadable. */
	private static Config readConfig() {
		try {
			Path file = configFile();
			return Files.exists(file) ? GSON.fromJson(Files.readString(file), Config.class) : null;
		} catch (IOException | RuntimeException e) {
			return null;
		}
	}

	private static void saveConfig(Config c) {
		try {
			Path file = configFile();
			Files.createDirectories(file.getParent());
			Files.writeString(file, GSON.toJson(c));
		} catch (IOException | RuntimeException e) {
			LOG.warn("Couldn't save config/mcstatus-chat.json: {}", e.toString());
		}
	}

	private static Config loadConfig() {
		Path file = configFile();
		try {
			if (Files.exists(file)) {
				Config c = GSON.fromJson(Files.readString(file), Config.class);
				if (c != null) {
					if (blank(c.url)) c.url = DEFAULT_URL;
					if (c.access_code == null) c.access_code = "";
					if (c.key == null) c.key = "";
					if (!blank(c.token) && c.token.startsWith("paste ")) c.token = null; // old placeholder text
					saveConfig(c);  // adds the new access_code field to older files
					return c;
				}
			}
			Config c = new Config();
			saveConfig(c);
			LOG.info("Created {}. Paste an access code from the dashboard into access_code.", file);
			return c;
		} catch (IOException | RuntimeException e) {
			LOG.warn("Couldn't read {}: {}", file, e.toString());
			Config c = new Config();
			c.enabled = false;
			return c;
		}
	}
}
