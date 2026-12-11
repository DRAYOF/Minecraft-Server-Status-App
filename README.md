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
