package io.github.dongyuwei.samadhi.shizuku

import android.os.Binder
import android.os.Bundle
import android.os.Process
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/**
 * Runs inside a process that Shizuku starts with the adb shell's identity
 * (uid 2000) or root (uid 0). That process is not an Android app process:
 * there is no usable Context or ContentResolver, so everything goes through
 * the `cmd`, `svc`, `settings` and `dumpsys` system commands, which the OS
 * itself keeps stable across versions.
 *
 * Shizuku loads this class by name out of our APK, so it must stay
 * self-contained: no other app code, nothing that needs an Application.
 */
class PrivilegedService : IPrivileged.Stub() {

  override fun whoami(): Bundle = ok().apply { putInt("uid", Process.myUid()) }

  override fun shell(cmd: String): Bundle {
    val result = Shell.run(cmd, TIMEOUT_SECONDS)
    return ok(result.exit == 0).apply {
      putInt("exit", result.exit)
      putString("out", result.out)
      putString("err", result.err)
    }
  }

  override fun suspend(pkg: String, userId: Int): Bundle = run("suspend") {
    val result = Shell.run("cmd package suspend --user $userId ${shellQuote(requireSafePackage(pkg))}", TIMEOUT_SECONDS)
    // `pm suspend` exits 0 even for packages it refuses to suspend, so the
    // verdict is the state it reports, never the exit code.
    val suspended = newState(result.out)
    if (suspended == null) fail((result.err.ifBlank { result.out }).trim().ifBlank { "no state reported" })
    ok().apply { putBoolean("suspended", suspended == "true") }
  }

  override fun unsuspend(pkg: String, userId: Int): Bundle = run("unsuspend") {
    val result = Shell.run("cmd package unsuspend --user $userId ${shellQuote(requireSafePackage(pkg))}", TIMEOUT_SECONDS)
    if (newState(result.out) == null) fail((result.err.ifBlank { result.out }).trim().ifBlank { "no state reported" })
    // Trust the package manager, not the echo of our own command.
    val state = readSuspendedState(pkg, userId)
    ok().apply {
      putBoolean("suspended", state == true)
      putBoolean("exists", state != null)
    }
  }

  override fun isSuspended(pkg: String, userId: Int): Bundle = run("isSuspended") {
    val state = readSuspendedState(requireSafePackage(pkg), userId)
    ok().apply {
      putBoolean("suspended", state == true)
      putBoolean("exists", state != null)
    }
  }

  // `cmd` is a small native binary that calls straight into system_server; `svc`
  // would boot a whole Java VM. `svc` stays as the fallback for Android 11, where
  // the `cmd wifi` / `cmd phone` verbs do not exist yet.

  override fun setWifiEnabled(enable: Boolean): Bundle =
    run("wifi", "cmd wifi set-wifi-enabled ${if (enable) "enabled" else "disabled"}", "svc wifi ${if (enable) "enable" else "disable"}")

  override fun setMobileDataEnabled(enable: Boolean): Bundle =
    run("data", "cmd phone data ${if (enable) "enable" else "disable"}", "svc data ${if (enable) "enable" else "disable"}")

  override fun isWifiEnabled(): Bundle = ok().apply { putBoolean("enabled", readGlobal("wifi_on") == "1") }

  override fun isMobileDataEnabled(): Bundle = ok().apply { putBoolean("enabled", readGlobal("mobile_data") == "1") }

  override fun destroy() {
    Process.killProcess(Process.myPid())
  }

  // ---- internals -------------------------------------------------------------

  /** Runs [preferred]; when the OS does not know that command, falls back to [fallback]. */
  private fun run(what: String, preferred: String, fallback: String): Bundle = run(what) {
    var result = Shell.run(preferred, TIMEOUT_SECONDS)
    if (result.exit != 0) result = Shell.run(fallback, TIMEOUT_SECONDS)
    if (result.exit != 0) fail((result.err.ifBlank { result.out }).trim().ifBlank { "$what failed" })
    ok()
  }

  override fun getGlobalSetting(key: String): Bundle = run("get global") {
    val value = readGlobal(requireSettingKey(key)) ?: return@run ok(false).apply { putString("error", "get global: no answer") }
    ok().apply { putString("value", value) }
  }

  override fun putGlobalSetting(key: String, value: String): Bundle = run("put global") {
    val command = if (value == "null") {
      "cmd settings delete global ${requireSettingKey(key)}"
    } else {
      "cmd settings put global ${requireSettingKey(key)} ${shellQuote(value)}"
    }
    val result = Shell.run(command, TIMEOUT_SECONDS)
    if (result.exit != 0) fail((result.err.ifBlank { result.out }).trim().ifBlank { "put global failed" })
    ok()
  }

  /**
   * Turns any failure into `ok=false` plus a message, so a problem inside the
   * privileged process reaches the app as data rather than as a remote
   * stack trace it would have to guess at.
   */
  private inline fun run(what: String, block: () -> Bundle): Bundle = try {
    block()
  } catch (e: Exception) {
    ok(false).apply { putString("error", "$what: ${e.message ?: e.javaClass.simpleName}") }
  }

  private fun ok(value: Boolean = true): Bundle = Bundle().apply { putBoolean(KEY_OK, value) }

  private fun fail(message: String): Nothing = throw IllegalStateException(message)

  /** `Package x new suspended state: true` → "true"; null when nothing was reported. */
  private fun newState(output: String): String? =
    Regex("new suspended state: (true|false)").find(output)?.groupValues?.get(1)

  /** Asks the package manager. Null when the package is not installed for that user. */
  private fun readSuspendedState(pkg: String, userId: Int): Boolean? {
    val result = Shell.run("dumpsys package ${shellQuote(pkg)}", TIMEOUT_SECONDS)
    if (result.exit != 0 || result.out.isBlank()) return null
    val section = Regex("User $userId:([^\\n]*)").find(result.out)?.groupValues?.get(1) ?: return null
    return Regex("suspended=(true|false)").find(section)?.groupValues?.get(1)?.toBoolean()
  }

  private fun readGlobal(key: String): String? = Shell.run("cmd settings get global $key", TIMEOUT_SECONDS).out.trim()

  /** Setting keys are plain identifiers. */
  private fun requireSettingKey(key: String): String {
    require(Regex("[A-Za-z0-9_]+").matches(key)) { "Invalid setting key" }
    return key
  }

  /** Package names are plain identifiers; anything else is rejected, which keeps the shell line injection-free. */
  private fun requireSafePackage(pkg: String): String {
    require(pkg.length in 1..255 && Regex("[A-Za-z0-9_.]+").matches(pkg)) { "Invalid package name" }
    return pkg
  }

  private fun shellQuote(value: String): String = "'${value.replace("'", "'\\''")}'"
  companion object {
    const val KEY_OK = "ok"
  }
}

private const val TIMEOUT_SECONDS = 20L

class ShellResult(val exit: Int, val out: String, val err: String)

/** Runs one shell line with both pipes drained concurrently and a hard timeout. */
object Shell {
  fun run(command: String, timeoutSeconds: Long): ShellResult {
    val process = ProcessBuilder("/system/bin/sh", "-c", command).start()
    val out = ByteArrayOutputStream()
    val err = ByteArrayOutputStream()
    // Both pipes must drain concurrently or a chatty command deadlocks on a full buffer.
    val outReader = Thread { process.inputStream.use { it.copyTo(out) } }.apply { isDaemon = true }
    val errReader = Thread { process.errorStream.use { it.copyTo(err) } }.apply { isDaemon = true }
    outReader.start()
    errReader.start()
    try {
      if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) throw IllegalStateException("command timed out")
    } finally {
      if (process.isAlive) process.destroyForcibly()
    }
    outReader.join(TimeUnit.SECONDS.toMillis(2))
    errReader.join(TimeUnit.SECONDS.toMillis(2))
    return ShellResult(process.exitValue(), out.toString("UTF-8"), err.toString("UTF-8"))
  }
}
