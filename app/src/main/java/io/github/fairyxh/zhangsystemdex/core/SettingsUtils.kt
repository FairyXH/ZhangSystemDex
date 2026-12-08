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
     * 独立的 settings 执行通道——**不经过 [ShellExecutor] 的并发闸门**。
     *
     * ## 为什么必须拆出来（2026-12-08 真机事故）
     *
     * `AccessibilityKeepAliveModule` / `NotificationKeepAliveModule` 的 tick 实测
     * 卡在 `ShellExecutor.exec` 的 `Semaphore.tryAcquire` 上（thread dump 证实），
     * 开机 14 分钟 tick 仍为 0/1，保活完全失效。
     *
     * 根因不是 settings 慢，而是它和 `dumpsys` / `cmd package` 排在同一把闸门：
     * 重命令并发上限 1，单条最长 20s，还要叠加 300~1200ms 的启动间隙节流。
     * 只要有一个模块持锁跑长命令，所有 settings 写入就被拖死。
     *
     * 而 settings 本身是**轻量 Binder 调用**（实测单条 56ms），历史事故也证明
     * 「把 settings 当重命令」是错的（2026-12-04 熔断期间累计跳过 201 条）。
     *
     * 因此：settings 走自己的串行锁 + 直连 ProcessBuilder，只管住「不要并发
     * 发太多子进程」，不参与重命令排队、不受 PSI 熔断影响。
     */
    private val settingsLock = Any()
    private var lastSettingsLaunchMs = 0L

    /**
     * 最小发射间隔（毫秒）。
     *
     * 比 [ShellExecutor] 的 300ms 小一个量级：settings 不触碰 system_server
     * 的 Binder 线程池（走 provider 的独立进程），无需那么保守。
     */
    private const val SETTINGS_MIN_GAP_MS = 40L

    /** settings 单条命令超时（毫秒）。 */
    private const val SETTINGS_TIMEOUT_MS = 8_000L

    /**
     * 执行一条 `settings ...` 命令，绕开全局闸门。
     *
     * @return 进程输出（已 trim）；失败或超时返回 null
     */
    private fun runSettings(vararg args: String): String? {
        val wait: Long
        synchronized(settingsLock) {
            val now = System.currentTimeMillis()
            val next = lastSettingsLaunchMs + SETTINGS_MIN_GAP_MS
            wait = next - now
            lastSettingsLaunchMs = if (wait > 0) next else now
        }
        if (wait > 0) {
            // 与 ShellExecutor 一致：中断时不调用任何 Thread 实例方法
            // （历史 tombstone：catch 内 interrupt() 在 ART 上触发 SEGV）。
            try { Thread.sleep(wait) } catch (_: InterruptedException) { }
        }
        var p: Process? = null
        return try {
            val pb = ProcessBuilder("/system/bin/sh", "-c",
                "settings " + args.joinToString(" "))
            pb.redirectErrorStream(true)
            p = pb.start()
            val out = p.inputStream.bufferedReader().use { it.readText() }
            val ok = p.waitFor(SETTINGS_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (!ok) {
                try { p.destroyForcibly() } catch (_: Throwable) { }
                Logger.w("SettingsUtils", "settings 超时: ${args.firstOrNull()}")
                null
            } else {
                out.trim().takeIf { it != "null" }
            }
        } catch (t: Throwable) {
            Logger.w("SettingsUtils", "settings 执行失败: ${t.message}")
            null
        } finally {
            try { p?.destroy() } catch (_: Throwable) { }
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
        runSettings("put", "global", key, shq(value))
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
        runSettings("put", "system", key, shq(value))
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
        return runSettings("get", "system", key)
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
        runSettings("put", "secure", key, shq(value))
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
        return runSettings("get", "secure", key)
            ?.takeIf { it.isNotEmpty() }
    }

    /**
     * 删除一个 global 键（探针清理用）。
     *
     * `settings delete` 没有 ContentResolver 等价物，一律走 shell。
     * 返回该键是否已不存在（读回 null 视为成功）。
     */
    fun deleteGlobal(key: String): Boolean {
        runSettings("delete", "global", key)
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
        return runSettings("get", "global", key)
            ?.takeIf { it.isNotEmpty() }
    }

    /**
     * 批量写入 secure 键 —— **一次 shell 调用写多条**。
     *
     * ## 为什么需要（2026-12-08 保活模块失效事故）
     *
     * 保活 tick 原先对名单里每个「未启用」的包各发一条
     * `settings put secure enabled_accessibility_services ...`，
     * 53 个包就是 53 次进程启动 + 53 次 Binder 往返，一轮下来闸门被打满，
     * 模块永远跑不完一轮。
     *
     * 这里用 sh 的 `&&` 串成一条命令：只启动一个 `sh` 进程，内部顺序执行
     * 多条 `settings put`。执行次数从 N 降到 1。
     *
     * @param entries key -> value 的有序集合（**最后一项为准**，重复 key 会被合并）
     * @return 全部成功返回 true；任一条失败返回 false（调用方自行回读校验）
     */
    fun putSecureBatch(entries: Map<String, String>): Boolean {
        if (entries.isEmpty()) return true
        val one = StringBuilder()
        for ((key, value) in entries) {
            if (one.isNotEmpty()) one.append(" && ")
            one.append("settings put secure ").append(key).append(' ').append(shq(value))
        }
        val wait: Long
        synchronized(settingsLock) {
            val now = System.currentTimeMillis()
            val next = lastSettingsLaunchMs + SETTINGS_MIN_GAP_MS
            wait = next - now
            lastSettingsLaunchMs = if (wait > 0) next else now
        }
        if (wait > 0) {
            try { Thread.sleep(wait) } catch (_: InterruptedException) { }
        }
        var p: Process? = null
        return try {
            val pb = ProcessBuilder("/system/bin/sh", "-c", one.toString())
            pb.redirectErrorStream(true)
            p = pb.start()
            p.inputStream.bufferedReader().use { it.readText() }
            val ok = p.waitFor(SETTINGS_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (!ok) {
                try { p.destroyForcibly() } catch (_: Throwable) { }
                Logger.w("SettingsUtils", "批量 settings 超时（${entries.size} 条）")
                false
            } else {
                p.exitValue() == 0
            }
        } catch (t: Throwable) {
            Logger.w("SettingsUtils", "批量 settings 失败: ${t.message}")
            false
        } finally {
            try { p?.destroy() } catch (_: Throwable) { }
        }
    }
}
