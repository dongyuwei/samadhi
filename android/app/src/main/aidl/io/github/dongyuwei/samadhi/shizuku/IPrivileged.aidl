package io.github.dongyuwei.samadhi.shizuku;

// Runs inside the Shizuku server's process as uid 2000 (adb) or 0 (root).
// Every method returns a Bundle with "ok" (boolean), and on failure "error" (String).
interface IPrivileged {
    // Destroy method defined by the Shizuku server.
    void destroy() = 16777114;

    // Identity of the process we ended up in: "ok", "uid" (int).
    Bundle whoami() = 1;

    // Runs `/system/bin/sh -c cmd`. Returns "ok", "exit" (int), "out" (String), "err" (String).
    Bundle shell(String cmd) = 2;

    // Returns "ok", "suspended" (boolean). Does not fail when the package cannot be suspended;
    // "suspended" is then simply false.
    Bundle suspend(String pkg, int userId) = 3;

    // Returns "ok", "suspended" (boolean).
    Bundle unsuspend(String pkg, int userId) = 4;

    // Returns "ok", "suspended" (boolean), "exists" (boolean).
    Bundle isSuspended(String pkg, int userId) = 5;

    // Returns "ok".
    Bundle setWifiEnabled(boolean enable) = 6;

    // Returns "ok".
    Bundle setMobileDataEnabled(boolean enable) = 7;

    // Returns "ok", "enabled" (boolean).
    Bundle isWifiEnabled() = 8;

    // Returns "ok", "enabled" (boolean).
    Bundle isMobileDataEnabled() = 9;

    // Returns "ok", "value" (String; "null" when the setting is unset).
    Bundle getGlobalSetting(String key) = 10;

    // Returns "ok". A value of "null" deletes the setting.
    Bundle putGlobalSetting(String key, String value) = 11;
}
