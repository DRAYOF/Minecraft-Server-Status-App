# MC Status
Android app (Kotlin + Compose) for checking Java Edition Minecraft servers, with join/leave notifications.

Build files: `settings.gradle.kts` (plugin versions) and `app/app.gradle.kts` (the app module).
Build the APK with the "Build APK" GitHub Actions workflow, or open the folder in Android Studio.

## Merging usernames
Some servers let one person play under several nicknames. In a server's Player history, tap **Merge…** on a member,
tick the other usernames that belong to the same person and pick a display name. Their sessions are combined into one
card, and time when two of their accounts were online together is counted once. Usernames you merge also count toward
that member in future sessions. Tap **Split** on a merged card to undo it; no sessions are deleted.
