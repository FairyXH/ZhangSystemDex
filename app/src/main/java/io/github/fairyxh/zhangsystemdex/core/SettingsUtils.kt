package io.github.fairyxh.zhangsystemdex.core

import android.content.ContentResolver
import android.provider.Settings

/**
 * Settings database access. Prefers the system ContentResolver obtained from
 * SystemContext, falls back to the `settings` shell command.
 *
 * The app_process systemMain Context has a working PackageManager but its
 * ContentResolver cannot reach the settings provider ("Unable to find app for
 * caller") because the thread is not attached to ActivityManager. The first
 * failure is logged once, then every later call goes straight to shell so a
 * per-cycle loop does not spam WARN lines.
 *
 * ## 2026-12-04 修复：shell 回退必须给值加引号
 *
 * 原实现是 `ShellExecutor.run("settings put system $key $value")`，而
 * ShellExecutor 用 `ProcessBuilder("/system/bin/sh", "-c", cmd)` 执行，
 * 值会被 shell 重新分词。
 *
 * 真机证据（2026-12-04 11:57）：`PowerManagerModule` 把 146 个包的多任务锁
 * JSON（613 字节，形如 `[{"packageName":"app.operit",...}]`）写入
 * system/locked_apps 后，`settings get system locked_apps` 读回 `[]`，
 * 日志报「回写失败 system/locked_apps」。手工写 `{"test":1}` 成功、读回一致，
 * 差别只在长度（含空格后参数变多）。加单引号包裹后写入成功。
 *
 * 同样影响 NetTurbo 的 tether_offload_disabled 之外的任何含空格值。
 */
object SettingsUtils {
    @Volatile
    private var frameworkBroken = false

    private fun resolver(): ContentResolver? {
        if (frameworkBroken) return null
        return SystemContext.get()?.contentResolver
    }

    private fun frameworkFailed(op: String, t: Throwable) {
        if (!frameworkBroken) {
            frameworkBroken = true
            Logger.w("SettingsUtils", "$op 失败，降级 shell（仅记录一次）: ${t.message}")
        }
    }

    /**
     * 把任意字符串变成 sh 的单一字面量参数。
     *
     * 用单引号包裹，只转义单引号本身（`'` → `'\''`）。这是 POSIX sh 里
     * 唯一不会引入二次展开的写法：`"` 内的 `$`/`` ` ``/`\` 仍会被解释，
     * 所以不能直接用双引号。
     */
    private fun shq(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    /** 写入并回读校验。任一层失败返回 false；shell 兜底后再校验一次。 */
    fun putGlobal(key: String, value: String): Boolean {
        val cr = resolver()
        if (cr != null) {
            try {
                Settings.Global.putString(cr, key, value)
                if (Settings.Global.getString(cr, key) == value) return true
                Logger.w("SettingsUtils", "global put $key 回读不匹配，降级 shell")
            } catch (t: Throwable) {
                frameworkFailed("ContentResolver global put", t)
            }
        }
        ShellExecutor.run("settings put global $key ${shq(value)}")
        return getGlobal(key) == value
    }

    /** 写入并回读校验。任一层失败返回 false；shell 兜底后再校验一次。 */
    fun putSystem(key: String, value: String): Boolean {
        val cr = resolver()
        if (cr != null) {
            try {
                Settings.System.putString(cr, key, value)
                if (Settings.System.getString(cr, key) == value) return true
                Logger.w("SettingsUtils", "system put $key 回读不匹配，降级 shell")
            } catch (t: Throwable) {
                frameworkFailed("ContentResolver system put", t)
            }
        }
        ShellExecutor.run("settings put system $key ${shq(value)}")
        return getSystem(key) == value
    }

    fun getSystem(key: String): String? {
        val cr = resolver()
        if (cr != null) {
            try {
                return Settings.System.getString(cr, key)
            } catch (t: Throwable) {
                frameworkFailed("ContentResolver system get", t)
            }
        }
        return ShellExecutor.run("settings get system $key")?.trim()?.takeUnless { it == "null" }
    }

    fun putSecure(key: String, value: String) {
        val cr = resolver()
        if (cr != null) {
            try {
                Settings.Secure.putString(cr, key, value)
                return
            } catch (t: Throwable) {
                frameworkFailed("ContentResolver secure put", t)
            }
        }
        ShellExecutor.run("settings put secure $key ${shq(value)}")
    }

    fun getSecure(key: String): String? {
        val cr = resolver()
        if (cr != null) {
            try {
                return Settings.Secure.getString(cr, key)
            } catch (t: Throwable) {
                frameworkFailed("ContentResolver secure get", t)
            }
        }
        return ShellExecutor.run("settings get secure $key")
            ?.trim()
            ?.takeIf { it.isNotEmpty() && it != "null" }
    }

    /**
     * 删除一个 global 键（探针清理用）。
     *
     * `settings delete` 没有 ContentResolver 等价物，一律走 shell。
     * 返回该键是否已不存在（读回 null 视为成功）。
     */
    fun deleteGlobal(key: String): Boolean {
        ShellExecutor.run("settings delete global $key")
        return getGlobal(key) == null
    }

    fun getGlobal(key: String): String? {
        val cr = resolver()
        if (cr != null) {
            try {
                return Settings.Global.getString(cr, key)
            } catch (t: Throwable) {
                frameworkFailed("ContentResolver global get", t)
            }
        }
        return ShellExecutor.run("settings get global $key")
            ?.trim()
            ?.takeIf { it.isNotEmpty() && it != "null" }
    }
}
