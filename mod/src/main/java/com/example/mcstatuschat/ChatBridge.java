package com.example.mcstatuschat;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.authlib.GameProfile;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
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
 * Read-only chat bridge: every chat line you see on a multiplayer server is sent to your
 * MC Status tracker (Cloudflare Worker), so the MC Status app can show it.
 * Nothing is ever typed or sent in game.
 */
public final class ChatBridge implements ClientModInitializer {
	private static final Logger LOG = LoggerFactory.getLogger("mcstatus-chat");
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final Pattern LEGACY_CODES = Pattern.compile("§[0-9a-fk-orx]", Pattern.CASE_INSENSITIVE);

	private static final long SEND_EVERY_MS = 2_000;     // batch new lines every 2 s
	private static final long HEARTBEAT_MS = 30_000;     // tell the app "game still open" this often
	private static final int MAX_QUEUE = 300;            // drop the oldest lines if the tracker is unreachable for long
	private static final int MAX_BATCH = 50;             // the tracker takes at most 50 lines per call
	private static final int MAX_TEXT = 1024;

	/** Settings file: .minecraft/config/mcstatus-chat.json */
	static final class Config {
		boolean enabled = true;
		String url = "https://your-tracker.workers.dev";
		String token = "paste the same token as in the app's Playtime tracker settings";
	}

	private record Line(long t, String from, String text) {}

	private final ConcurrentLinkedQueue<Line> queue = new ConcurrentLinkedQueue<>();
	private final AtomicInteger queued = new AtomicInteger();
	private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
	private Config config;
	private volatile String server;   // "host:port" while in a multiplayer server, else null
	private volatile String player;
	private volatile boolean leftServer;
	private long lastSent;
	private boolean warned;

	@Override
	public void onInitializeClient() {
		config = loadConfig();
		if (!config.enabled) {
			LOG.info("MC Status chat bridge is turned off in config/mcstatus-chat.json");
			return;
		}

		ClientPlayConnectionEvents.JOIN.register((listener, sender, client) -> {
			ServerData data = client.getCurrentServer();
			server = data == null ? null : data.ip;        // null = single player: never forwarded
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

		ScheduledExecutorService loop = Executors.newSingleThreadScheduledExecutor(r -> {
			Thread t = new Thread(r, "mcstatus-chat");
			t.setDaemon(true);
			return t;
		});
		loop.scheduleWithFixedDelay(this::tick, SEND_EVERY_MS, SEND_EVERY_MS, TimeUnit.MILLISECONDS);
		LOG.info("MC Status chat bridge on (read-only), sending to {}", config.url);
	}

	private void add(Component message, GameProfile sender) {
		if (server == null) return;
		String text = LEGACY_CODES.matcher(message.getString()).replaceAll("").strip();
		if (text.isEmpty()) return;
		if (text.length() > MAX_TEXT) text = text.substring(0, MAX_TEXT);
		queue.add(new Line(System.currentTimeMillis(), sender == null ? null : sender.name(), text));
		if (queued.incrementAndGet() > MAX_QUEUE && queue.poll() != null) queued.decrementAndGet();
	}

	/** Runs every 2 s on a background thread, never on the game thread. */
	private void tick() {
		try {
			boolean left = leftServer;
			String sv = server;
			long now = System.currentTimeMillis();
			boolean due = !queue.isEmpty() || left || (sv != null && now - lastSent >= HEARTBEAT_MS);
			if (!due) return;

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

			HttpRequest req = HttpRequest.newBuilder(URI.create(stripSlash(config.url) + "/api/chat"))
				.timeout(Duration.ofSeconds(15))
				.header("Authorization", "Bearer " + config.token)
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
				.build();
			HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
			if (res.statusCode() / 100 != 2) {
				warnOnce("tracker answered " + res.statusCode() + ": " + res.body());
				return;
			}
			for (int i = 0; i < batch.size(); i++) {      // remove only what was delivered
				if (queue.poll() != null) queued.decrementAndGet();
			}
			if (left && sv == null) leftServer = false;
			lastSent = now;
			warned = false;
		} catch (IOException | IllegalArgumentException e) {
			warnOnce(e.toString());
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		} catch (RuntimeException e) {
			warnOnce(e.toString());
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

	private static Config loadConfig() {
		Path file = FabricLoader.getInstance().getConfigDir().resolve("mcstatus-chat.json");
		try {
			if (Files.exists(file)) {
				Config c = GSON.fromJson(Files.readString(file), Config.class);
				if (c != null) return c;
			}
			Config c = new Config();
			c.enabled = false;  // off until you fill in url and token
			Files.createDirectories(file.getParent());
			Files.writeString(file, GSON.toJson(c));
			LOG.info("Created {}. Fill in url and token, set enabled to true, then restart Minecraft.", file);
			return c;
		} catch (IOException | RuntimeException e) {
			LOG.warn("Couldn't read {}: {}", file, e.toString());
			Config c = new Config();
			c.enabled = false;
			return c;
		}
	}
}
