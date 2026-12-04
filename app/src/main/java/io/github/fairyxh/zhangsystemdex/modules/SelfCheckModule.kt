package io.github.fairyxh.zhangsystemdex.modules

import io.github.fairyxh.zhangsystemdex.core.DaemonLoop
import io.github.fairyxh.zhangsystemdex.core.DexContext
import io.github.fairyxh.zhangsystemdex.core.Logger
import io.github.fairyxh.zhangsystemdex.core.RuntimeRegistry
import io.github.fairyxh.zhangsystemdex.core.SelfCheck

/**
 * 自读自检循环。
 *
 * 每 [intervalMs]（默认 30s）抽检一次：把模块写入系统的意图与系统实际值比对。
 * 检查项全部只读，不产生副作用；结果写入 RuntimeRegistry 与 module.prop。
 *
 * 为什么做成独立常驻循环而不是挂在某个业务模块里：
 *  - 自检要覆盖**全部功能**，不能依赖任何一个功能的开关；
 *  - 业务模块可能因为开关被关掉而停止，自检必须继续跑（此时会把对应项判为 SKIP）；
 *  - 独立线程崩溃不影响业务模块（DaemonLoop 已有异常隔离）。
 */
class SelfCheckModule(ctx: DexContext) : DaemonLoop(ctx, readIntervalMs(ctx), pauseAware = false) {

    override val name: String get() = "SelfCheck"

    private var rounds = 0L

    override fun onStart() {
        Logger.i(name, "自读自检已启动，周期=${intervalMs}ms")
        // 启动后立刻抽检一次，让 module.prop 尽快反映真实状态
        Thread {
            try {
                // 首次延迟 3s，等其它模块完成第一轮写入，否则会把「还没写」误判为失败
                Thread.sleep(3000)
                tick()
            } catch (_: Throwable) {
            }
        }.apply { isDaemon = true; start() }
    }

    override fun tick() {
        val t0 = System.currentTimeMillis()
        try {
            val snap = SelfCheck.runOnce(ctx)
            RuntimeRegistry.put("selftest", "lastRunMs", snap.ts)
            RuntimeRegistry.bump("selftest", "rounds")
            rounds++
            Logger.i(
                name,
                "抽检 #$rounds: 得分=${snap.score} 通过=${snap.passed} 偏差=${snap.warned} " +
                    "失败=${snap.failed} 跳过=${snap.skipped} 耗时=${System.currentTimeMillis() - t0}ms"
            )
        } catch (t: Throwable) {
            Logger.e(name, "抽检异常", t)
        }
    }

    companion object {
        /** 默认抽检周期：30 秒。 */
        const val DEFAULT_INTERVAL_MS = 30_000L

        /** 允许用 switches.conf 覆盖周期，钳制在 10~3600 秒，避免 0 导致忙循环。 */
        private fun readIntervalMs(ctx: DexContext): Long {
            val raw = try {
                ctx.config.getString("selftest_interval_seconds", "")
            } catch (_: Throwable) {
                ""
            }
            val sec = raw.trim().toLongOrNull() ?: return DEFAULT_INTERVAL_MS
            return sec.coerceIn(10L, 3600L) * 1000L
        }
    }
}
