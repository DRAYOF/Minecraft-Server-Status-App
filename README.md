# MC Status
Android app (Kotlin + Compose) for checking Java Edition Minecraft servers, with join/leave notifications.

Build files: `settings.gradle.kts` (plugin versions) and `app/app.gradle.kts` (the app module).
Build the APK with the "Build APK" GitHub Actions workflow, or open the folder in Android Studio.

## Merging usernames
Some servers let one person play under several nicknames. In a server's Player history, tap **Merge** on a member,
tick the other usernames that belong to the same person and pick a display name. Their sessions are combined into one
card, and time when two of their accounts were online together is counted once. Usernames you merge also count toward
that member in future sessions. Tap **Split** on a merged card to undo it; no sessions are deleted.

## Settings: Notifications and UI (v1.2)
**Notifications** lets you choose which alerts are sent for servers with Alerts on: Player joined, Player left, and
Player count changed (used for servers that hide player names). The persistent-notification shortcut also lives here.
**UI** holds display units. Time format switches every clock time in the app (last seen, here since, usually on,
the hour chart and quiet hours) between 24-hour (14:00) and 12-hour (2 PM). The default is 24-hour, as before.

## Quiet hours (v1.3)
Quiet hours now only silence alerts. The background watcher keeps checking servers and recording player history
during quiet hours, and it keeps the player list up to date so no old joins or leaves pop up when quiet hours end.
The Quiet hours switch has moved to the Notifications section of Settings.

## Updating without losing data (v1.4)
Android only installs a new version over the old one if both are signed with the same key and the new
versionCode is the same or higher. The "Build APK" workflow now signs every build with one fixed key, stored in two
repository secrets. One-time setup in GitHub: repository > Settings > Secrets and variables > Actions >
New repository secret, then add:
- `KEYSTORE_BASE64`: the long text from the signing-key file you were given
- `KEYSTORE_PASSWORD`: the password from the same file

The build stops with a clear error if these are missing, so you never get an APK that can't update.
Keep a safe copy of the key file: if it's lost, the next version will need one more uninstall.
Builds made in Android Studio on your own computer use a different key, so they also won't install over CI builds.

Settings > Backup can save servers, settings and player history to a file and restore them, as a safety net.

## Deep sleep (v1.6)
Checks and player history now keep running when the screen is off and the phone goes into deep sleep (Doze):
- An alarm that Android allows during Doze wakes the phone for each check, a short wake lock keeps it awake only while the servers are checked, then the phone sleeps again.
- The watcher restarts by itself after a reboot, after an app update, and if Android kills it while the phone sleeps.
- The first time you turn on alerts or history, the app asks to run unrestricted. Settings > Background restrictions shows the status, an "Allow alarms & reminders" button (Android 12+, for on-time checks), and steps for your phone brand.

What Android can't guarantee: without unrestricted battery use or the alarms permission, checks during deep sleep may be spaced 10 to 15 minutes apart. Even with both, Android limits these wake-ups to roughly one a minute, so a 10 or 30 second interval stretches while the phone sleeps. Some brands (Samsung, Xiaomi, Huawei and others) add their own app killers; follow the brand tip in Settings, and don't swipe the app away in Recents.

## Playtime tracker on Cloudflare (v1.7, optional)
The phone can only record playtime while the app is running. If Android or you force-stop it, those hours are lost.
The tracker fixes that: a small program on Cloudflare's free plan checks your servers every minute, all day,
and the app downloads its sessions when you open it. Time that both the phone and the tracker saw is counted once,
and merged usernames still work.

What it is: `worker/` in this repo (a Cloudflare Worker with a once-a-minute timer and built-in SQLite storage),
deployed by the "Deploy playtime tracker" workflow.

### One-time setup (about 10 minutes)
1. **Cloudflare account.** Sign up free at dash.cloudflare.com. Open **Workers & Pages** once so Cloudflare
   gives you a `workers.dev` address (pick a name if asked).
2. **Account ID.** On the Workers & Pages page, find the **Account Details** box and copy **Account ID**.
3. **API token.** Cloudflare > profile icon > My Profile > API Tokens > Create Token > **Edit Cloudflare Workers** >
   Use template. Account Resources: pick your account. Zone Resources: All zones. Continue to summary >
   Create Token. Copy it (it is shown only once).
4. **Two passwords.** Make up two different long passwords (16+ characters, letters and numbers):
   the *tracker token* (kept only in GitHub; nothing needs it since the chat mod joins with an access code) and
   the *admin password* (only the Access Dashboard app uses it, to make access codes). Keep both private.
   Neither is ever put into an app or the mod.
5. **GitHub secrets.** In this repo: Settings > Secrets and variables > Actions > New repository secret. Add:
   - `CLOUDFLARE_API_TOKEN`: the API token from step 3
   - `CLOUDFLARE_ACCOUNT_ID`: the account ID from step 2
   - `MC_TRACKER_TOKEN`: your tracker token from step 4
   - `MC_ADMIN_PASSWORD`: your admin password from step 4
6. **Deploy.** Actions > **Deploy playtime tracker** > Run workflow. When it turns green, opening the
   `workers.dev` address in a browser shows "Tracker is running."
7. **Make an access code.** In the Access Dashboard app (private repo), type the tracker address and the admin
   password, then tap Generate. Codes work once and expire after 7 days if unused.
8. **Connect the app.** App > Settings > Playtime tracker: type the access code, tap **Connect**. The tracker
   now watches every server that has history turned on (up to the max set for that phone).

## Access codes (v2.4)
The app holds no password or token. Each phone joins with a one-time access code made in the dashboard; the
tracker swaps it for that phone's own random key (stored encrypted on the phone with the Android Keystore,
never in backups). The tracker only stores a SHA-256 of each key.
- Levels per phone: **Playtime** (playtime only), **+ Read chat** (also reads game chat), **Full** (also sends chat).
- Per phone in the dashboard: max servers, daily request limit, pause, rename, reset count, revoke.
- The tracker counts requests per phone per day (sync, chat, other) for the dashboard's stats.
- Servers tracked by several phones are checked once and their data is shared; each phone only receives the
  servers it asked for. At most 16 servers in total.

It re-deploys by itself when files in `worker/` change on main. Disconnecting in the app forgets its key;
to stop the tracker itself, delete the `mc-status-tracker` Worker in the Cloudflare dashboard.

### Free plan limits (checked December 2026)
- Workers free plan: 100,000 requests a day, 5 timers (cron triggers) per account, 10 ms CPU per run. The tracker uses 1 timer and about 1,500 runs a day.
- SQLite Durable Objects on the free plan: 100,000 rows written and 5 million rows read a day, 5 GB stored.
  The tracker writes about 1,440 rows a day per server plus one per join or leave, so it stays far below.

### What it can't do
- It sees the same player list the app sees without "query": the server's sample of up to about 12 names.
  If more people are online than the sample shows, it keeps a player's session open for up to 10 minutes between
  sightings. If a server hides names completely, it can't record playtime (the app shows a note after syncing).
- Cloudflare blocks connections to servers that sit behind Cloudflare itself, and to port 25.
- The app still uses its own checks for alerts; the tracker is for playtime history only.
- Backups never include the access key. Restoring a backup from an older version drops any old tracker token.

## Cloud only in Battery Saver (v1.8)
Settings > Save battery > **Cloud only in Battery Saver** (on by default) replaces "Slow down in Battery Saver".
While Battery Saver is on and the Playtime tracker is set up, the phone stops checking servers in the background and
the Cloudflare tracker records playtime instead. Join and leave alerts pause until Battery Saver turns off; the
silent notification says "Battery Saver: Cloudflare only, alerts paused". While the app is open on screen it still
checks as usual. If the tracker isn't set up, Battery Saver falls back to checking 4x less often, as before.
Servers the tracker can't see (hidden names, more than 6 servers) aren't recorded while Battery Saver is on.

## Server offline = everyone left (v1.8.1)
If a server doesn't answer 2 pings in a row, it is treated as turned off: every player still marked online is
counted as having left at the last time they were seen. This applies to the phone's checks and the Cloudflare
tracker (about 2 minutes there). One retry stops a single dropped ping from splitting a session.

## Server offline / back online alerts (v1.9)
Settings > Notifications > **Server offline / back online** (on by default). For servers with Alerts on, you get
"NAME went offline" after 2 missed pings in a row (shut down or restarting) and "NAME is back online" when it answers
again. A restart shows as these two alerts, unless it is faster than 2 checks. No alert is sent for a server that is
already down when watching starts. Quiet hours and Battery Saver cloud-only mode silence these like other alerts.

## Player cards show data right away (v2.0)
Player cards no longer wait for 3 sessions. From the first session each card shows, in this order: Today (playtime and
sessions), This week, the weekly bar chart (tap a day for its playtime and number of sessions), then All time (total,
sessions, days played, per day played, average session, usually on). Weekday averages (blue marks) still need 14 days.
For merged members, one username leaving and another joining within the check gap (at least 5 minutes) is an account
switch and counts as one session. Only time actually seen online is counted; the gap itself is not.

## Usually online per weekday (v2.1)
Player cards have a second chart, **Usually online**: one amber bar per weekday from the player's average start time
to average end time on that day of the week (sessions under 10 minutes are left out; start times are averaged around
the clock so late nights work; bars past midnight wrap to the top). Tap a day for "Usually on Saturdays 14:00–17:30"
and how many sessions it is based on. This replaces the single "Usually on" line.

## Game chat in the app (read and reply)

Read the in-game chat of a server on your phone. A small **client-side** Fabric mod (folder `mod/`, Minecraft 26.3)
copies every chat line you see to your Playtime tracker; the app's **Chat** screen reads it from there.
No server admin access or server plugin is needed.

**Replying (optional):** with `"allow_send": true` in the mod's config, chat lines and `/commands` typed in the
app's reply box are sent in game as you. Limits: one message every 3 seconds, 256 characters, only to the server
the game is on, and a message the game doesn't pick up within 1 minute is dropped. Nothing else is ever done
in game (no movement or clicking). Check your server's rules about chatting while away.

**Speed (Settings > Game chat):** while the Chat screen is open (and used recently) the app and the mod both check
at the chosen speed (1, 2, 3 or 5 s; default 1 s). After the chosen idle time the app slows to every 5 s. Otherwise the mod checks every 3 s (30 s when idle and
read-only) and the app slows to every 5 s.

It only works while Minecraft is open on your PC and joined to the server. The Chat screen says
"Game connected", "Minecraft open, not in a server" or "Game not running".

### Setup
1. The Playtime tracker must be set up (see above). After this update, run **Deploy playtime tracker** once.
   Use the **same access code** as the phone app: each code works once in the app and once in the mod, and the
   dashboard shows both as one user. The code needs chat access (**+ Read chat** = the mod only forwards chat,
   **Full** = it also sends replies from the app).
2. Download the mod: Actions > **Build chat mod** > latest run > Artifacts > `MC-Status-Chat-Mod-vX.Y` (a zip with `MC-Status-Chat-Mod-vX.Y.jar`, same version as the app).
3. Install Fabric Loader for 26.3, then put the `.jar` and **Fabric API** (for 26.3) into `.minecraft/mods`.
4. Start Minecraft, then in game type (these commands stay on your PC, nothing goes to the server):
   - `/mcserverstatus key ABCD-EFGH-JKLM`: links this PC with your access code. The mod swaps it for its own key.
     The dashboard then shows it on that user's page, where you can remove just the mod, or the whole user.
   - `/mcserverstatus allowread true|false`: share the chat you see with the app (on by default).
   - `/mcserverstatus allowreply true|false`: let the app send chat and `/commands` as you (off by default).
   - `/mcserverstatus`: shows whether it's linked and what's on.
5. Join the server. Open the app > **Chat**.

Replying needs both `allowreply true` on the PC and level **Full** in the dashboard.
Each user's chat is separate: an app only shows the chat its own user's mod shares, and only sends through that mod.
The tracker owner can read a user's shared chat, send through their mod, and override `allowread` / `allowreply`
from the dashboard; the mod always tells the player in chat when that happens.
The tracker keeps the newest 500 lines. Single-player chat is never sent. Settings and the key are saved in
`.minecraft/config/mcstatus-chat.json`; never share or commit it. If the key leaks, remove the mod in the
dashboard and link again with a new code. Pasting a code into that file as `"access_code"` still works too.
Older configs with `"token"` keep working until a code is used (the token is then removed from the file).
