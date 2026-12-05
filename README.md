# samādhi

**Lock any Android app, folder or your network until a date you choose. Until then nothing opens it: not your fingerprint, not your password.**

- **Apps** — Chrome, Zhihu, a game… are suspended by the system. The icon greys out and every way into the app is blocked.
- **Folders** — every file inside is encrypted in place (AES-256-GCM) and given a hidden name, through the folder picker you already know.
- **Network** — Wi-Fi and mobile data are switched off. Turn them back on from quick settings and they go off again.
- **No root.** Privileged operations go through [Shizuku](https://github.com/RikkaApps/Shizuku), started from a computer with `adb`.

Seven, 15, 30, 90, 150 or 365 days, a few hours, or any date and time you pick. Locks can only be extended, never cancelled. When the time is up, nothing opens by itself: you unlock each lock yourself with your password and fingerprint.

[Design document](design.md)

## Install

1. Get the APK from [Releases](https://github.com/dongyuwei/samadhi/releases) — the newest stable one, or the newest `build-<commit>` pre-release — and install it. (Android 11 or newer.)
2. Install the [Shizuku manager](https://github.com/RikkaApps/Shizuku/releases) and start Shizuku — [through adb on a computer](https://shizuku.rikka.app/guide/setup/) (no root needed), or wirelessly. App and network locks need it; folder locks do not.
3. Open samādhi. Set a password, bind your fingerprint, and **write down the recovery key** it shows you.

Shizuku does not survive a reboot. Your locks stay in place regardless — apps stay suspended, files stay encrypted — but you cannot *unlock* app or network locks until Shizuku is running again.

> Pre-release builds are debug-signed. Installing a properly signed build later means uninstalling first, which deletes the vault: decrypt your folders before you do.

## How it works

### Two factors, one key

Your data is encrypted by a random master key. To reach it, two shares are needed:

- the **password share**, sealed with a key derived from your password (PBKDF2-HMAC-SHA256, 210 000 rounds);
- the **fingerprint share**, sealed with a key in the device's hardware-backed Keystore that can only be used after a successful fingerprint prompt.

Neither factor alone opens anything. The master key is *wrapped* by both shares together rather than derived from them, so if the fingerprint key is ever destroyed (every fingerprint re-enrolled), you can bind a new one without re-encrypting a single file — with the **recovery key** and your password. The recovery key is shown once, at setup, and samādhi is not stored until you confirm you saved it.

| To… | you need |
|---|---|
| see your locks and countdowns | nothing |
| create or extend a lock | password |
| unlock, decrypt a folder, change the password, show the recovery key | password **and** fingerprint |
| recover after the fingerprint key was destroyed | recovery key and password |
| reset (forgot the password) | recovery key; still-encrypted files are lost |

### Apps: suspension

A locked app is suspended by Android itself (`cmd package suspend`), the same mechanism device administrators use. The system enforces it: the icon is greyed out, and launching from a notification, a link or the recents screen is blocked. Enforcement lives in the OS, so it survives reboots and costs samādhi **no process and no battery**. Only unlocking needs Shizuku.

### Folders: envelope encryption

Each file is encrypted with its own random data key; that key is wrapped with the master key and stored in the file's header. The header — including the original file name and the lock's deadline — is authenticated as associated data, so the name is secret too and the deadline cannot be shortened by editing a file. A container is named `<16 hex>.samadhi`.

Before an original is deleted, the container is read back and decrypted completely. A failure at any point leaves the original untouched. Files are reached through the Storage Access Framework, so no "all files" permission is needed.

Files you add to the folder while it is locked stay plaintext until you open samādhi and tap **Encrypt now**. This is deliberate: encrypting them in the background would mean keeping the master key in memory all the time.

### Network: a watchdog that never sleeps (or wakes)

Switching Wi-Fi and data off is one command. Keeping them off needs someone watching. While a network lock exists, a foreground service listens for the two switches *changing* — a `ContentObserver`, plus a callback for when a radio comes back — and switches them off again within about a second. There are no timers, no wake locks and no polling: an untouched phone costs zero wakeups.

### Time you cannot argue with

The system clock is the obvious way out, so samādhi does not trust it. Within one boot it follows the monotonic clock only; changing the date does nothing. Across reboots it never lets trusted time go backwards. With network access, `Date` headers from a few well-known sites pull it back if the device runs ahead — never forward.

Lock records and time anchors are signed with a key in the Keystore. If a signature fails, samādhi refuses to unlock anything until it is reset. The deadline is also inside every encrypted file, so even a deleted lock record cannot shorten it.

### Shizuku

[Shizuku](https://github.com/RikkaApps/Shizuku) lets a normal app run with the privileges of the adb shell. samādhi starts a small **UserService** through it — a separate process running as the shell user — and sends it a handful of commands: suspend or unsuspend an app, switch Wi-Fi or mobile data, read and restore one global setting. Everything else stays in the unprivileged app.

## Security

**What it protects against**

- *You, in a weak moment.* Before the deadline the gate refuses, whatever you type or touch.
- *Turning the clock forward.* Trusted time ignores it; only a reboot re-anchors, and never backwards.
- *Editing the lock records.* They are signed; tampering locks everything down rather than opening anything.
- *Flipping Wi-Fi back on.* The watchdog switches it off again.
- *Guessing the password.* 210 000 KDF rounds and growing delays after five wrong attempts.

**What it does not protect against**

- **Someone with `adb` or root.** They can `pm unsuspend`, `svc wifi enable` or read the app's private files. This is the limit of any solution that does not own the device.
- **Uninstalling samādhi** (or clearing its data) while a folder is locked. The key is gone and those files can never be decrypted. Suspend the app, or decrypt first.
- **Airplane mode, a changed clock and a reboot together** — with the network down there is nothing to check the time against.
- **Sub-folder names** are not encrypted, only file contents and file names.

**Where things live**

| | |
|---|---|
| Master key | Never on disk in plaintext; in memory only during a session, wiped when samādhi leaves the screen |
| Fingerprint key | Android Keystore, hardware-backed where available, per-use authentication |
| Password | Never stored; only a slowly-derived key that seals the password share |
| Lock records, time anchors | App-private storage, signed with a Keystore key |
| Recovery key | With you. It is stored sealed under the master key, so reading it back needs a full unlock |
| Backups | Disabled (`allowBackup="false"`): keys and records never leave the device that way |

## Dev guide

### Build

```sh
cd android
./gradlew :app:assembleDebug          # app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:testDebugUnitTest      # 81 unit tests
./gradlew :app:assembleRelease        # debug-signed unless SAMADHI_KEYSTORE_* is set
```

You need JDK 17 and the Android SDK with platform 36. Release signing reads `SAMADHI_KEYSTORE_PATH`, `SAMADHI_KEYSTORE_PASSWORD`, `SAMADHI_KEY_ALIAS` and (optionally) `SAMADHI_KEY_PASSWORD` from the environment; without them the release build is signed with the debug key so it can always be installed.

### End-to-end test

The test drives the real UI on an emulator with `adb` and `uiautomator`, in password-only test mode: the fingerprint share is sealed with a fixed software key instead of a Keystore key, and everything else — KDF, shares, master key, file encryption — is the production code. It creates a folder lock, an app lock and a network lock, waits for them to expire, proves that nothing was released, then unlocks each one.

```sh
scripts/emulator.sh                        # boots a headless AVD (samadhi_test, API 36), once
cd android && ./gradlew :app:assembleDebug && cd ..
SHIZUKU_APK=/path/to/shizuku.apk python3 scripts/e2e.py     # about 7 minutes
adb -s emulator-5580 emu kill              # when done
```

Without Shizuku, `python3 scripts/e2e.py --skip-shizuku` covers setup and the folder lock. A failing step leaves a screenshot in `android/build/e2e/failure.png` and prints the crash log, if there was one.

**Password-only test mode** (debug builds only):

```sh
adb shell am broadcast -a io.github.dongyuwei.samadhi.debug.TEST_MODE --es mode password_only -p io.github.dongyuwei.samadhi
adb shell am force-stop io.github.dongyuwei.samadhi   # the mode applies to the next process
```

A vault created in this mode is marked `SOFTWARE_TEST`; a release build refuses to open it.

### Layout

```
android/app/src/main/kotlin/io/github/dongyuwei/samadhi/
  crypto/    primitives, HKDF/PBKDF2, the container format (FileCrypto)
  vault/     two-factor shares, the vault file, biometric key provider, recovery key
  time/      TrustedTime (monotonic, re-anchored across reboots), network time
  storage/   Keystore HMAC and SignedFile
  locks/     records, the signed store, app and network lockers
  gate/      UnlockGate: password first, then fingerprint; throttle
  folder/    DocumentStore (SAF and java.io), the encrypt/decrypt engine, the coordinator
  shizuku/   AIDL, the UserService, the client
  service/   WatchdogService (:guard), FileJobService, BootReceiver
  ui/        one Activity, one ViewModel, Compose screens
```

[design.md](design.md) is the authority on how everything fits together, and says *why* where the code cannot.

### Battery rules

Battery is a hard constraint and the code is written to it. When you change anything under `service/`, `time/` or `locks/`, keep to these:

- No `AlarmManager`, `WorkManager`, `JobScheduler`, and no timers that fire while idle. No wake locks.
- A foreground service exists only while a network lock exists, or while a folder job runs — and stops itself.
- The master key is never held in the background; that is why new files are encrypted only from the foreground.
- Nothing happens at a deadline. The UI clock wakes only when the text on screen can change.

### CI

`.github/workflows/android.yml` runs on every push and pull request: the unit tests, then a release build. The APK is only built and published when the tests pass. The end-to-end test is not run on CI — it needs a booted emulator and about eight minutes — so run it locally before pushing (see above).

- **One pre-release per commit**: every push to `master` publishes a GitHub pre-release tagged `build-<commit>`, titled with the commit's subject and listing the commits since the previous release. Find them under [Releases](https://github.com/dongyuwei/samadhi/releases).
- **A stable release is a pre-release you promote.** No rebuild, no tag to push: open that pre-release, click *Edit*, untick **Set as a pre-release**, tick **Set as the latest release**, and *Update release*. The APK is exactly the one CI built and tested from that commit. Rename the tag to `v1.2.0` in the same dialog if you want a version number in it.
