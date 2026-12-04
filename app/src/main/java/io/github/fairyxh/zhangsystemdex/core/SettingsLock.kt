package io.github.fairyxh.zhangsystemdex.core

/**
 * 设置类写入的**周期锁定**（分级）。
 *
 * 为什么需要（用户定调 + 真机取证）：
 *  1. 所有设置类都必须周期回写锁定，**禁止只写一次**。
 *     ROM/系统服务会在热点启动、开机完成、Doze 切换等时机把值改回默认。
 *  2. `app_process` 的 ContentResolver 无法访问 settings provider
 *     （"Unable to find app for caller android.app.IApplicationThread$Stub$Proxy"），
 *     必须走 [SettingsUtils] 的 shell 回退通道，不能直接 `Settings.Global.putString`。
 *
 * 分级（用户指定）：
 *  - [Tier.HIGH]   10 秒 —— 热点/网络等一掉就影响很大的项
 *  - [Tier.NORMAL] 30 秒 —— 守护/权限类
 *  - [Tier.LOW]    10 分钟 —— 静态偏好，被改回也不影响主流程
 *
 * 语义：
 *  - [set] 登记「期望值」，立即写一次，纳入对应周期的回写；
 *  - [release] 取消登记（可选写回原值）；
 *  - [tick] 由任意模块循环驱动（幂等，按各自周期节流）。
 *
 * 所有写入都带回读校验，失败限流记日志，不静默。
 */
object SettingsLock {

    /** 命名空间：global / system / secure */
    enum class NS(val cmd: String) {
        GLOBAL("global"), SYSTEM("system"), SECURE("secure")
    }

    /** 回写周期分级。 */
    enum class Tier(val intervalMs: Long) {
        /** 10 秒：高敏感（热点/网络/临时开关），一掉就影响体感。 */
        HIGH(10_000L),
        /** 30 秒：重要但可容忍短暂漂移（守护、权限、对话框抑制）。 */
        NORMAL(30_000L),
        /** 10 分钟：静态偏好，漂移不影响主流程。 */
        LOW(600_000L),
    }

    private data class Entry(
        val ns: NS,
        val key: String,
        @Volatile var want: String,
        val tier: Tier,
        @Volatile var original: String? = null,
        @Volatile var lastAppliedMs: Long = 0L,
        @Volatile var lastFailMs: Long = 0L,
        @Volatile var failCount: Int = 0,
    )

    private val entries = java.util.concurrent.ConcurrentHashMap<String, Entry>()

    /** 每个 tier 上次整体 tick 的时间。 */
    private val lastTickByTier = java.util.concurrent.ConcurrentHashMap<Tier, Long>()

    private fun id(ns: NS, key: String) = "${ns.cmd}:$key"

    /**
     * 登记并立即写一次。
     *
     * 同一个 key 重复 set 只更新期望值与分级，**保留首次记录的原值**，
     * 这样 [release] 还能还原到真正的初始状态。
     *
     * @param captureOriginal 是否记录当时的值，供 [release] 还原
     * @return 本次写入是否成功（失败仍留在登记表里，下轮重试）
     */
    fun set(
        ns: NS,
        key: String,
        want: String,
        tier: Tier = Tier.NORMAL,
        captureOriginal: Boolean = true,
    ): Boolean {
        val k = id(ns, key)
        val existing = entries[k]
        val e = if (existing != null) {
            existing.want = want
            existing
        } else {
            Entry(
                ns = ns,
                key = key,
                want = want,
                tier = tier,
                original = if (captureOriginal) read(ns, key) else null,
            )
        }
        entries[k] = e
        val ok = write(ns, key, want)
        if (ok) {
            e.lastAppliedMs = System.currentTimeMillis()
            e.failCount = 0
        } else {
            recordFail(e)
        }
        return ok
    }

    /** 读取当前登记值（没有登记返回 null）。 */
    fun wanted(ns: NS, key: String): String? = entries[id(ns, key)]?.want

    /** 该 key 登记的分级（未登记返回 null）。 */
    fun tierOf(ns: NS, key: String): Tier? = entries[id(ns, key)]?.tier

    /**
     * 周期回写：把已登记但漂移的值改回去。
     *
     * 按 [Tier] 分别节流：HIGH 到 10s 就跑一次，NORMAL 30s，LOW 10min。
     * 调用方可以每轮都调（例如 10s 的模块循环），内部会自行判断。
     *
     * @return 本轮实际修正的条数
     */
    fun tick(now: Long = System.currentTimeMillis()): Int {
        if (entries.isEmpty()) return 0

        var fixed = 0
        for (tier in Tier.values()) {
            val last = lastTickByTier[tier] ?: 0L
            if (last != 0L && now - last < tier.intervalMs) continue
            lastTickByTier[tier] = now

            for (e in entries.values) {
                if (e.tier != tier) continue
                val cur = read(e.ns, e.key)
                if (cur == e.want) continue
                if (write(e.ns, e.key, e.want)) {
                    e.lastAppliedMs = now
                    e.failCount = 0
                    fixed++
                    Logger.i(
                        "SettingsLock",
                        "[${tier.name}] ${e.ns.cmd}/${e.key}: ${cur ?: "null"} -> ${e.want}（回写锁定）"
                    )
                } else {
                    recordFail(e)
                }
            }
        }
        return fixed
    }

    /**
     * 取消登记。若 [restore] 为真且记录过原值，则写回原值。
     */
    fun release(ns: NS, key: String, restore: Boolean = false) {
        val e = entries.remove(id(ns, key)) ?: return
        if (restore) {
            val orig = e.original
            if (orig != null) {
                write(ns, key, orig)
                Logger.i("SettingsLock", "${ns.cmd}/${e.key} 已还原为 $orig")
            }
        }
    }

    /** 清空全部登记（不还原）。 */
    fun clear() {
        entries.clear()
        lastTickByTier.clear()
    }

    /** 当前登记条数。 */
    fun size(): Int = entries.size

    /** 按分级统计，供诊断展示。 */
    fun countByTier(): Map<Tier, Int> =
        Tier.values().associateWith { t -> entries.values.count { it.tier == t } }

    /** 导出快照（ns:key -> 期望值），供自检比对。 */
    fun snapshot(): Map<String, String> =
        entries.entries.associate { (k, v) -> k to v.want }

    // ---------------------------------------------------------------- 内部

    private fun read(ns: NS, key: String): String? = when (ns) {
        NS.GLOBAL -> SettingsUtils.getGlobal(key)
        NS.SYSTEM -> SettingsUtils.getSystem(key)
        NS.SECURE -> SettingsUtils.getSecure(key)
    }

    private fun write(ns: NS, key: String, value: String): Boolean = when (ns) {
        // putGlobal/putSystem 自带「写入回读校验 + shell 回退」
        NS.GLOBAL -> SettingsUtils.putGlobal(key, value)
        NS.SYSTEM -> SettingsUtils.putSystem(key, value)
        // putSecure 没有返回值，写后单独校验
        NS.SECURE -> {
            SettingsUtils.putSecure(key, value)
            SettingsUtils.getSecure(key) == value
        }
    }

    /** 失败日志限流：同一 key 最多每 5 分钟记一次。 */
    private fun recordFail(e: Entry) {
        e.failCount++
        val now = System.currentTimeMillis()
        if (now - e.lastFailMs > 300_000L) {
            e.lastFailMs = now
            Logger.w(
                "SettingsLock",
                "回写失败 ${e.ns.cmd}/${e.key} -> ${e.want}（累计失败 ${e.failCount} 次）"
            )
        }
    }
}