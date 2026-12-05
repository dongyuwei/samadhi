#!/usr/bin/env python3
"""End-to-end test of samādhi on an Android emulator, through the real UI.

It uses a debug build in password-only test mode (the fingerprint share is
replaced by a fixed software key, design.md §5.6) and proves:

  * the setup wizard shows the recovery key, and stores nothing before that;
  * a folder lock encrypts every file, names included;
  * after the deadline nothing is released by itself: the folder stays
    encrypted, the app stays suspended and the network stays off, until the
    owner unlocks each one with the password;
  * the network watchdog switches Wi-Fi and mobile data back off.

Prerequisites:
  * a booted emulator (API 30+) that adb can see; ANDROID_SERIAL picks one;
  * android/app/build/outputs/apk/debug/app-debug.apk
    (cd android && ./gradlew :app:assembleDebug);
  * for the app and network parts, the Shizuku manager: point SHIZUKU_APK at
    its APK, or have it installed on the emulator. It is started through adb,
    the way a user without root starts it.

Usage:
  python3 scripts/e2e.py [--skip-shizuku]
Takes about seven minutes, most of it waiting for the locks to expire.
Exits 0 only if every step passed.
"""

import argparse
import datetime
import os
import re
import shlex
import shutil
import subprocess
import sys
import time

PKG = "io.github.dongyuwei.samadhi.debug"  # debug builds install next to the release app
BASE_PACKAGE = "io.github.dongyuwei.samadhi"  # the code's package: activities, the test-mode action
ACTIVITY = f"{BASE_PACKAGE}.MainActivity"
# How the node list names the app: the last segment of the package name as installed.
APP = PKG.rsplit(".", 1)[-1]
SHIZUKU_PKG = "moe.shizuku.privileged.api"
FOLDER = "/sdcard/Download/SamadhiTest"
PASSWORD = "testpass123"
WRONG_PASSWORD = "wrongpass"
LOCK_MINUTES = 6  # every lock is made to expire this long after the folder was chosen
FILE_COUNT = 4  # note.txt, empty.txt, blob.bin, sub/build.prop
RECOVERY_KEY = re.compile(r"^[A-Z2-7]{4}( [A-Z2-7]{4}){12}$")
UI_DUMP_TRIES = 8
# The first bytes of every container, as hex: magic "SAMADHI\x1a", version 1, reserved
# flags, and the high byte of the header length (headers are far below 256 KiB).
CONTAINER_HEAD = "53 41 4d 41 44 48 49 1a 01 00 00".split()
SEARCH = {
    "com.android.chrome": "chrom",
    "com.android.browser": "browser",
    "com.google.android.calculator": "calc",
}

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
APK = os.path.join(ROOT, "android", "app", "build", "outputs", "apk", "debug", "app-debug.apk")
OUT = os.path.join(ROOT, "android", "build", "e2e")
DUMP = "/sdcard/samadhi-ui.xml"
NODE = re.compile(r"<node ([^>]*?)/?>")
ATTR = re.compile(r'([\w-]+)="([^"]*)"')


class Fail(Exception):
    pass


def log(message):
    print(message, flush=True)


def check(condition, what):
    if not condition:
        raise Fail(what)


def until(predicate, timeout, what, interval=1.0):
    """Waits at most [timeout] seconds for [predicate] to return something truthy."""
    deadline = time.time() + timeout
    while True:
        value = predicate()
        if value:
            return value
        if time.time() > deadline:
            raise Fail(f"timed out after {timeout:.0f}s waiting for {what}")
        time.sleep(interval)


class Node:
    def __init__(self, attrs):
        self.attrs = attrs
        self.text = attrs.get("text", "")
        self.desc = attrs.get("content-desc", "")
        self.cls = attrs.get("class", "").rsplit(".", 1)[-1]
        self.pkg = attrs.get("package", "").rsplit(".", 1)[-1]
        self.checked = attrs.get("checked") == "true"
        self.checkable = attrs.get("checkable") == "true"
        self.bounds = [int(v) for v in re.findall(r"\d+", attrs.get("bounds", ""))]

    @property
    def center(self):
        x1, y1, x2, y2 = self.bounds
        return (x1 + x2) // 2, (y1 + y2) // 2

    def contains(self, other):
        x, y = other.center
        x1, y1, x2, y2 = self.bounds
        return x1 <= x <= x2 and y1 <= y <= y2

    def __repr__(self):
        return f"<{self.cls} {self.pkg} {self.text[:40]!r} {self.desc[:30]!r} {self.bounds}>"


def find_adb():
    candidates = (
        shutil.which("adb"),
        os.path.join(os.environ.get("ANDROID_HOME", ""), "platform-tools", "adb"),
        os.path.join(os.environ.get("ANDROID_SDK_ROOT", ""), "platform-tools", "adb"),
        os.path.expanduser("~/Library/Android/sdk/platform-tools/adb"),
    )
    for candidate in candidates:
        if candidate and os.path.isfile(candidate):
            return candidate
    raise Fail("adb not found: install the Android platform tools or set ANDROID_HOME")


class Device:
    def __init__(self, serial=None):
        self.adb = [find_adb()] + (["-s", serial] if serial else [])

    def sh(self, command, timeout=60, check=True):
        """Runs a shell command on the device and returns its output as text."""
        return self.raw(command, timeout, check).decode("utf-8", errors="replace")

    def raw(self, command, timeout=60, check=True):
        # Bytes, not text: the output may be a file's contents, which need not be UTF-8.
        result = subprocess.run(self.adb + ["shell", command], capture_output=True, timeout=timeout)
        if check and result.returncode != 0:
            raise Fail(f"adb shell {command!r} exited {result.returncode}: {result.stderr.decode(errors='replace').strip()}")
        return result.stdout.replace(b"\r", b"").strip()

    def run(self, *args, timeout=300):
        result = subprocess.run(self.adb + list(args), capture_output=True, text=True, timeout=timeout)
        if result.returncode != 0:
            raise Fail(f"adb {' '.join(args[:2])} exited {result.returncode}: {result.stderr.strip()[-400:]}")
        return result.stdout

    # ---- state the test looks at directly ---------------------------------------------------------

    def setting(self, name):
        return self.sh(f"settings get global {name}")

    def network_off(self):
        return self.setting("wifi_on") == "0" and self.setting("mobile_data") == "0"

    def network_on(self):
        return self.setting("wifi_on") == "1" and self.setting("mobile_data") == "1"

    def suspended(self, package):
        return "suspended=true" in self.sh(f"dumpsys package {package}")

    def files(self):
        """Relative path → SHA-256, for every file under the test folder."""
        listing = self.sh(f"cd {FOLDER} && find . -type f | sort | xargs sha256sum", check=False)
        pairs = [line.split(None, 1) for line in listing.splitlines() if line.strip()]
        return {name.lstrip("./"): digest for digest, name in pairs}

    def now(self):
        return int(self.sh("date +%s"))


class Ui:
    def __init__(self, device):
        self.d = device

    def nodes(self):
        """
        What is on the screen right now. uiautomator runs as a fresh process
        for every dump, and under memory pressure the system kills it (exit
        137) or it reports the UI as busy. Both pass; a failed dump must not
        hand back an earlier screen, so the file is removed first every time.
        """
        last = None
        for attempt in range(UI_DUMP_TRIES):
            try:
                self.d.sh(f"rm -f {DUMP}")
                self.d.run("shell", "uiautomator", "dump", DUMP, timeout=60)
                xml = self.d.sh(f"cat {DUMP} 2>/dev/null", check=False)
                if xml.startswith("<?xml"):
                    return [Node(dict(ATTR.findall(match.group(1)))) for match in NODE.finditer(xml)]
                last = "no UI description was written"
            except Fail as error:
                last = str(error)
            time.sleep(1 + attempt)
        raise Fail(f"could not read the screen after {UI_DUMP_TRIES} tries: {last}")

    def find(self, label, fragment=False, pattern=False, last=False):
        hit = None
        for node in self.nodes():
            haystacks = (node.text, node.desc)
            if pattern:
                matched = any(re.search(label, text) for text in haystacks)
            elif fragment:
                matched = any(label in text for text in haystacks)
            else:
                matched = label in haystacks
            if matched:
                hit = node
                if not last:
                    break
        return hit

    def wait(self, label, timeout=20, **how):
        return until(lambda: self.find(label, **how), timeout, f"{label!r} to appear")

    def gone(self, label, timeout=20, **how):
        until(lambda: self.find(label, **how) is None, timeout, f"{label!r} to disappear")

    def tap(self, node):
        x, y = node.center
        self.d.sh(f"input tap {x} {y}")
        time.sleep(0.8)

    def tap_label(self, label, timeout=20, **how):
        self.tap(self.wait(label, timeout, **how))

    def type(self, text):
        self.d.sh(f"input text {shlex.quote(text)}")
        time.sleep(0.4)

    def delete(self, times):
        self.d.sh("input keyevent " + " ".join(["KEYCODE_DEL"] * times))
        time.sleep(0.3)

    def press(self, digit):
        self.d.sh(f"input keyevent KEYCODE_{digit}")
        time.sleep(0.6)

    def keyboard_shown(self):
        return "mInputShown=true" in self.d.sh("dumpsys input_method")

    def hide_keyboard(self):
        if self.keyboard_shown():
            self.d.sh("input keyevent KEYCODE_BACK")
            time.sleep(0.8)

    def enter(self, label, text, timeout=20, replace=False):
        """Types into the field whose label is [label]; with [replace], whatever is in it goes first."""
        self.tap(self.wait(label, timeout))
        time.sleep(0.5)
        if replace:
            self.clear_field()
        self.type(text)
        self.hide_keyboard()

    def clear_field(self, limit=80):
        """Empties the field that has the focus. The cursor may be anywhere in the text."""
        self.d.sh("input keyevent KEYCODE_MOVE_END")
        # More deletes than any field holds; extra ones are harmless.
        self.d.sh("input keyevent " + " ".join(["KEYCODE_DEL"] * limit))
        time.sleep(0.5)

    def screenshot(self, path):
        with open(path, "wb") as out:
            out.write(subprocess.run(self.d.adb + ["exec-out", "screencap", "-p"], capture_output=True, timeout=60).stdout)


class E2E:
    def __init__(self, device, ui, with_shizuku, shizuku_apk):
        self.d = device
        self.ui = ui
        self.with_shizuku = with_shizuku
        self.shizuku_apk = shizuku_apk
        self.deadline = None
        self.hashes = {}
        self.app_package = None
        self.app_label = None

    # ---- building blocks -----------------------------------------------------------------------------

    def home(self):
        self.ui.wait("Add lock")
        time.sleep(0.5)

    def start_flow(self, kind):
        self.ui.tap_label("Add lock")
        self.ui.tap_label(kind)
        time.sleep(0.8)

    def pick_custom_time(self):
        """The "Custom…" dialog, set to the run's deadline: minutes ahead, today or tomorrow."""
        ui = self.ui
        ui.tap_label("Custom…")
        ui.wait("Confirm")
        offset = self.d.sh("date +%z")
        zone = datetime.timezone(
            datetime.timedelta(hours=int(offset[1:3]), minutes=int(offset[3:5])) * (1 if offset[0] == "+" else -1)
        )
        local = datetime.datetime.fromtimestamp(self.deadline, zone)

        # The order of the date fields follows the locale; the field's label spells it out.
        pattern = "MM/DD/YYYY"
        for node in ui.nodes():
            found = re.search(r"Date, (\w+[/.-]\w+[/.-]\w+)", node.desc)
            if found:
                pattern = found.group(1).upper()
                break
        parts = {"Y": f"{local.year:04d}", "M": f"{local.month:02d}", "D": f"{local.day:02d}"}
        ui.tap(ui.wait("Date"))
        self.d.sh("input keyevent KEYCODE_MOVE_END")
        ui.delete(10)
        ui.type("".join(parts[token[0]] for token in re.split(r"[^A-Za-z]+", pattern)))

        # The time input replaces its text when typed into and moves from the
        # hour to the minutes by itself after two digits, so a person types
        # hour and minutes in one go. The accessibility labels change with the
        # focus, so the hour box is found by what it contains, not by name.
        # Typed as text: key events drop digits (12 becomes 02). A committed
        # field stops being an EditText and shows as a TextView, which is what
        # the checks below read back.
        self.ui.tap(self.time_field("hour"))
        self.ui.type(hour)
        self.ui.type(minutes)
        until(lambda: any(n.cls == "TextView" and n.text == hour and n.desc == f"{local.hour} hours" for n in self.ui.nodes()), 15, f"the hour to read {hour}")
        until(lambda: any(n.cls == "TextView" and n.text == minutes and n.desc == f"{local.minute} minutes" for n in self.ui.nodes()), 15, f"the minutes to read {minutes}")
        ui.hide_keyboard()
        ui.tap_label("Confirm")
        shown = ui.wait("Unlocks at", fragment=True).text
        check(
            f"{local.hour:02d}:{local.minute:02d}" in shown,
            f"the deadline reads {shown!r}, not {local.hour:02d}:{local.minute:02d}",
        )

    def time_field(self, part):
        """The hour or the minutes box of the time input; the hour is the left one.

        Only valid before the hour has been committed: then both are on screen.
        """
        boxes = [
            node
            for node in self.ui.nodes()
            if node.pkg == APP and node.cls in ("EditText", "RadioButton") and node.bounds[1] > 500
        ]
        # The date field is an EditText too; the two time boxes sit together on
        # the lowest row, and nothing else on that row is one of the two.
        row = max(box.bounds[1] for box in boxes)
        boxes = sorted((box for box in boxes if box.bounds[1] == row), key=lambda box: box.bounds[0])
        check(len(boxes) == 2, f"expected the hour and the minute box, found {boxes}")
        return boxes[0] if part == "hour" else boxes[1]

    def confirm_with_password(self):
        """The "Confirm with your password" dialog."""
        self.ui.enter("Password", PASSWORD)
        # The page behind the dialog has a "Lock" button too; the dialog's is the last one.
        self.ui.tap_label("Lock", last=True)

    def gate(self, password):
        """The unlock sheet: the password, then (outside test mode) a fingerprint."""
        self.ui.enter("Password", password)
        self.ui.tap_label("Continue")

    def lock_with_custom_time(self):
        self.ui.wait("Custom…")
        self.pick_custom_time()
        self.ui.tap_label("Lock")
        self.ui.wait("Password")
        self.confirm_with_password()

    def tap_on_card(self, anchor, label):
        """Taps [label] on the card whose title matches [anchor]: the last match before it."""
        nodes = self.ui.nodes()
        index = max(i for i, node in enumerate(nodes) if re.search(anchor, node.text))
        for node in nodes[index:]:
            if label in (node.text, node.desc):
                self.ui.tap(node)
                return
        raise Fail(f"no {label!r} on the card matching {anchor!r}")

    def encrypted_containers(self):
        files = self.d.files()
        if not files or not all(re.fullmatch(r"[0-9a-f]{16}\.samadhi", os.path.basename(name)) for name in files):
            return None
        return files

    def app_row(self):
        """The row of the locked app in the picker, with its label: (label node, row node)."""
        nodes = self.ui.nodes()
        label = next((node for node in nodes if node.text == self.app_package), None)
        if label is None:
            return None
        row = next((node for node in nodes if node.checkable and node.contains(label)), None)
        name = nodes[nodes.index(label) - 1] if row and row.contains(nodes[nodes.index(label) - 1]) else label
        return name, row

    # ---- scenarios -----------------------------------------------------------------------------------

    def prepare(self):
        d = self.d
        check(os.path.isfile(APK), f"no debug APK at {APK}; run ./gradlew :app:assembleDebug first")
        d.run("install", "-r", APK)
        d.sh(f"pm clear {PKG}")
        # One dialog fewer, a clock that is easy to type into, and a screen that stays on.
        d.sh(f"pm grant {PKG} android.permission.POST_NOTIFICATIONS")
        d.sh("settings put system time_12_24 24")
        d.sh("settings put system screen_off_timeout 1800000")
        d.sh("svc power stayon true")
        # Password-only test mode. The receiver itself starts an app process that
        # runs with the old mode, so that process has to go before the next launch.
        # The action is a constant in the code, so it keeps the base package name.
        # Checked, not assumed: the app refuses a fingerprint it does not have.
        reply = d.sh(f"am broadcast -a {BASE_PACKAGE}.debug.TEST_MODE --es mode password_only -p {PKG}")
        check("password_test_mode=true" in reply, f"could not switch on test mode: {reply.strip().splitlines()[-1]}")
        time.sleep(1)
        d.sh(f"am force-stop {PKG}")

        d.sh(
            f"rm -rf {FOLDER} && mkdir -p {FOLDER}/sub"
            f" && printf 'hello samadhi\\nline two\\n' > {FOLDER}/note.txt"
            f" && : > {FOLDER}/empty.txt"
            f" && dd if=/dev/urandom of={FOLDER}/blob.bin bs=1024 count=300 2>/dev/null"
            f" && dd if=/dev/urandom of={FOLDER}/sub/build.prop bs=100 count=57 2>/dev/null"
        )
        self.hashes = d.files()
        check(len(self.hashes) == FILE_COUNT, f"test files not in place: {sorted(self.hashes)}")

        # The network lock has to switch something off that is on.
        d.sh("cmd wifi set-wifi-enabled enabled")
        d.sh("cmd phone data enable")
        until(d.network_on, 60, "Wi-Fi and mobile data to be on")

        packages = d.sh("pm list packages").split()
        self.app_package = next((package for package in SEARCH if f"package:{package}" in packages), None)
        check(self.app_package, "none of the apps the test can lock is on this emulator")

    def setup_wizard(self):
        d, ui = self.d, self.ui
        d.sh(f"am start -n {PKG}/{ACTIVITY}")
        ui.tap_label("Get started")
        ui.wait("Confirm password")
        ui.enter("Password", PASSWORD)
        ui.enter("Confirm password", PASSWORD)
        ui.tap_label("Continue")
        ui.wait("Bind your fingerprint")
        ui.tap_label("Continue")  # password-only test mode: the fingerprint step is a plain "Continue"
        key = ui.wait(RECOVERY_KEY, pattern=True, timeout=30)
        check(len(key.text.split()) == 13, f"recovery key has the wrong shape: {key.text!r}")
        check("vault.json" not in d.sh(f"run-as {PKG} ls files", check=False), "the vault was stored before its key was confirmed")
        ui.tap_label("I have saved it")
        ui.wait("Nothing is locked")
        check("vault.json" in d.sh(f"run-as {PKG} ls files"), "the vault was not stored")

    def folder_lock(self):
        d, ui = self.d, self.ui
        self.deadline = d.now() + LOCK_MINUTES * 60
        self.start_flow("Folders")
        ui.tap_label("Choose folder")
        ui.wait("USE THIS FOLDER")  # the picker opens at the root, where that is refused
        if ui.find("Download"):
            ui.tap_label("Download")
        ui.tap_label("SamadhiTest")
        ui.wait("blob.bin")  # inside the folder
        ui.tap_label("USE THIS FOLDER")
        ui.tap_label("ALLOW")
        ui.wait("files to encrypt", fragment=True)
        check("4 files" in ui.find("files to encrypt", fragment=True).text, "the scan did not find four files")
        ui.tap_label("Next")
        self.pick_custom_time()
        ui.tap_label("Lock")
        ui.wait("Password")
        # A folder lock only becomes real once its files are encrypted, which needs the master key.
        self.confirm_with_password()
        ui.wait("Continue")
        self.gate(PASSWORD)
        self.home()
        containers = until(self.encrypted_containers, 120, "the folder to be encrypted")
        check(len(containers) == FILE_COUNT, f"expected {FILE_COUNT} containers, found {len(containers)}")
        # Each file starts with the container magic. Read as hex because the
        # header is binary and this goes through a text channel.
        for name in containers:
            head = d.sh(f"od -An -tx1 -N 11 {FOLDER}/{name}").split()
            check(head == CONTAINER_HEAD, f"{name} is not a samādhi container: {head}")

        check(
            b"hello samadhi" not in b"".join(d.raw(f"cat {FOLDER}/{name}", check=False) for name in containers),
            "plaintext readable in an encrypted container",
        )
        ui.wait("files encrypted.", fragment=True, timeout=60)
        ui.wait("SamadhiTest", fragment=True)
        check(not any(node.text == "Unlock" for node in ui.nodes()), "a lock can be unlocked before its deadline")

    def encrypt_new_file(self):
        """A file added while the lock runs is encrypted from the home screen, through the gate.

        This is the path the first version got wrong: it refused to encrypt
        because the lock had not expired, which is exactly when encrypting is
        what the button is for.
        """
        d, ui = self.d, self.ui
        name = "added-later.txt"
        d.sh(f"printf 'added while locked\\n' > {FOLDER}/{name}")
        self.hashes[name] = d.files()[name]
        ui.wait("still not encrypted", fragment=True, timeout=30)
        ui.tap_label("Encrypt now")
        ui.wait("Continue")
        self.gate(PASSWORD)
        until(lambda: self.encrypted_containers() and len(self.encrypted_containers()) == len(self.hashes), 120, "the new file to be encrypted")
        ui.wait(f"{len(self.hashes)} files encrypted.", fragment=True, timeout=60)
        ui.gone("still not encrypted", fragment=True, timeout=30)

    def start_shizuku(self):
        d, ui = self.d, self.ui
        if not d.sh(f"pm path {SHIZUKU_PKG}", check=False):
            check(self.shizuku_apk, "Shizuku is not installed; set SHIZUKU_APK to its APK, or pass --skip-shizuku")
            d.run("install", "-r", self.shizuku_apk)
        base = d.sh(f"pm path {SHIZUKU_PKG} | sed -n 's/^package://p' | head -1")
        starter = f"{os.path.dirname(base)}/lib/{d.sh('getprop ro.product.cpu.abi')}/libshizuku.so"
        d.sh(f"nohup {starter} --apk={base} >/data/local/tmp/shizuku-starter.log 2>&1 &")
        until(lambda: d.sh("pidof shizuku_server", check=False), 40, "the Shizuku server to start")

        d.sh(f"am start -n {PKG}/{ACTIVITY}")
        self.home()
        ui.tap_label("Settings")
        ui.wait("Shizuku", timeout=10)
        if ui.find("Allow"):
            ui.tap_label("Allow")
            ui.tap_label("Allow all the time")
        ui.wait("Shizuku is ready", timeout=30)
        d.sh("input keyevent KEYCODE_BACK")
        self.home()

    def app_lock(self):
        d, ui = self.d, self.ui
        self.start_flow("Apps")
        ui.wait("Choose apps")
        ui.enter("Search", SEARCH[self.app_package])
        name, row = until(self.app_row, 30, f"{self.app_package} in the app list")
        check(row is not None, f"the row of {self.app_package} cannot be selected")
        self.app_label = name.text
        ui.tap(name)
        ui.wait("Next (1)")
        check(self.app_row()[1].checked, "tapping the row did not select the app")
        ui.tap_label("Next (1)")
        self.lock_with_custom_time()
        ui.wait("apps locked.", fragment=True)
        until(lambda: d.suspended(self.app_package), 20, f"{self.app_package} to be suspended")

    def network_lock(self):
        d, ui = self.d, self.ui
        self.start_flow("Network")
        ui.wait("Lock the network")
        ui.tap_label("Next")
        self.lock_with_custom_time()
        ui.wait("Network locked.", fragment=True)
        until(d.network_off, 30, "Wi-Fi and mobile data to be switched off")
        # The watchdog lives in its own process; "dumpsys activity services <pkg>"
        # answers "(nothing)" for every other app, so look for the process.
        until(lambda: d.sh(f"pidof {PKG}:guard", check=False), 20, "the network watchdog to start")
        # Quick settings stay available to the user; the watchdog has to undo that.
        d.sh("cmd wifi set-wifi-enabled enabled")
        until(lambda: d.setting("wifi_on") == "0", 40, "the watchdog to switch Wi-Fi off again")
        d.sh("cmd phone data enable")
        until(lambda: d.setting("mobile_data") == "0", 40, "the watchdog to switch mobile data off again")

    def nothing_releases_itself(self):
        d, ui = self.d, self.ui
        remaining = self.deadline + 8 - d.now()
        if remaining > 0:
            log(f"   waiting {remaining}s for the locks to expire")
            time.sleep(remaining)

        def still_locked():
            check(self.encrypted_containers(), "the folder was released without an unlock")
            if self.with_shizuku:
                check(d.suspended(self.app_package), "the app was released without an unlock")
                check(d.network_off(), "the network came back without an unlock")

        still_locked()
        # Not even a cold start of the app changes that.
        d.sh(f"am force-stop {PKG}")
        d.sh(f"am start -n {PKG}/{ACTIVITY}")
        self.home()
        time.sleep(5)
        still_locked()
        nodes = ui.nodes()
        expired = [node for node in nodes if node.text == "Expired. You can unlock it now."]
        wanted = 3 if self.with_shizuku else 1
        check(len(expired) == wanted, f"expected {wanted} expired locks, found {len(expired)}")

    def manual_unlock(self):
        d, ui = self.d, self.ui
        if self.with_shizuku:
            # The app: a wrong password is refused, the right one releases it.
            self.tap_on_card(re.escape(self.app_label), "Unlock")
            ui.wait("Continue")
            self.gate(WRONG_PASSWORD)
            ui.wait("Wrong password.")
            ui.enter("Password", PASSWORD, replace=True)
            ui.tap_label("Continue")
            ui.wait("Unlocked.", fragment=True)
            until(lambda: not d.suspended(self.app_package), 30, "the app to be unsuspended")

        # The folder.
        self.tap_on_card("SamadhiTest", "Unlock")
        ui.wait("Continue")
        self.gate(PASSWORD)
        until(lambda: d.files() == self.hashes, 120, "the folder to be restored")
        ui.gone("SamadhiTest", fragment=True, timeout=30)

        if self.with_shizuku:
            # The network, back to how it was before the lock.
            self.tap_on_card("^Network$", "Unlock")
            ui.wait("Continue")
            self.gate(PASSWORD)
            until(d.network_on, 60, "the network to come back")
        ui.wait("Nothing is locked")


def samadhi_crash(device):
    """The newest crash of the app itself, if there was one since the device started."""
    log_text = device.sh("logcat -d -b crash", check=False)
    blocks = re.split(r"(?=\d\d-\d\d \d\d:\d\d:\d\d\.\d{3} +\d+ +\d+ E AndroidRuntime: FATAL EXCEPTION)", log_text)
    for block in reversed(blocks):
        if f"Process: {PKG}" in block:
            return "\n".join(block.splitlines()[:25])
    return None


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--serial", default=os.environ.get("ANDROID_SERIAL"))
    parser.add_argument("--skip-shizuku", action="store_true", help="skip the app and network locks")
    args = parser.parse_args()

    device = Device(args.serial)
    check(device.sh("getprop sys.boot_completed") == "1", "the device is not booted")
    e2e = E2E(device, Ui(device), not args.skip_shizuku, os.environ.get("SHIZUKU_APK"))
    scenarios = [
        ("prepare the device", e2e.prepare),
        ("setup wizard", e2e.setup_wizard),
        ("folder lock", e2e.folder_lock),
        ("encrypt a file added later", e2e.encrypt_new_file),
    ]
    if not args.skip_shizuku:
        scenarios += [("Shizuku", e2e.start_shizuku), ("app lock", e2e.app_lock), ("network lock", e2e.network_lock)]
    scenarios += [("nothing releases itself", e2e.nothing_releases_itself), ("manual unlock", e2e.manual_unlock)]

    started = time.time()
    for index, (name, scenario) in enumerate(scenarios):
        log(f"\n== {name}")
        begin = time.time()
        try:
            scenario()
            log(f"PASS  {name} ({time.time() - begin:.0f}s)")
        except Fail as error:
            os.makedirs(OUT, exist_ok=True)
            e2e.ui.screenshot(os.path.join(OUT, "failure.png"))
            log(f"FAIL  {name}: {error}")
            log(f"Screenshot: {OUT}/failure.png")
            # Only this app's crashes: uiautomator itself crashes routinely on a busy screen.
            crash = samadhi_crash(device)
            if crash:
                log("The app crashed:\n" + crash)
            log(f"\n{index}/{len(scenarios)} steps passed in {time.time() - started:.0f}s")
            sys.exit(1)
    log(f"\nAll {len(scenarios)} steps passed in {time.time() - started:.0f}s")


if __name__ == "__main__":
    main()
