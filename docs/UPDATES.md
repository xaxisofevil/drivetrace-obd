# App updates without adb

DriveTrace checks the ingest server for a newer build, downloads it, and installs it on a tap.

Publishing (on the machine that builds, ericpc):

    gradlew.bat assembleDebug
    python scripts/publish_apk.py

`publish_apk.py` copies the APK to `server/app_releases/` (or `DRIVETRACE_RELEASE_DIR`) and writes
`latest.json` (versionCode = git commit count, sha256, size). The server serves `GET /app/update` and
`GET /app/update/apk` behind the same bearer token as every other route.

In the app: it checks on open at most every 6 hours, downloads and verifies a newer build in the
background, and posts a notification. Settings > Updates shows the build and has Check now and
Install update. Install is refused while a logging session runs, because replacing the app ends the
process. The first install needs "Install unknown apps" allowed for DriveTrace, and Android asks for
one confirmation tap per update (Android 12+ may skip it when the app installed itself).

Every APK must be signed with the same key, so build only on ericpc, or the phone refuses the update.
The very first updater build still needs adb (or a manual install).
