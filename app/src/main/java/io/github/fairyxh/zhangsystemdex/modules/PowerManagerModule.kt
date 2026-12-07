package io.github.fairyxh.zhangsystemdex.modules

import io.github.fairyxh.zhangsystemdex.core.AppListProvider
import io.github.fairyxh.zhangsystemdex.core.BuiltinApps
import io.github.fairyxh.zhangsystemdex.core.BuiltinConfig
import io.github.fairyxh.zhangsystemdex.core.BuiltinPackages
import io.github.fairyxh.zhangsystemdex.core.ConfigManager
import io.github.fairyxh.zhangsystemdex.core.DaemonLoop
import io.github.fairyxh.zhangsystemdex.core.DexContext
import io.github.fairyxh.zhangsystemdex.core.FrameworkOps
import io.github.fairyxh.zhangsystemdex.core.GameListProvider
import io.github.fairyxh.zhangsystemdex.core.Logger
import io.github.fairyxh.zhangsystemdex.core.SettingsLock
import io.github.fairyxh.zhangsystemdex.core.ProcessUtils
import io.github.fairyxh.zhangsystemdex.core.SettingsUtils
import io.github.fairyxh.zhangsystemdex.core.ShellExecutor
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Power management merged from DozeListChange.sh, LockedAppsAdd.sh and
 * nightsleep.sh. White-list maintenance and per-vendor locked-app writing are
 * exposed to SystemTuningModule; a nightly Doze loop runs here.
 */
class PowerManagerModule(ctx: DexContext) : DaemonLoop(ctx, 60_000L) {

    private var awake = false
    /** 上次尝试应用亮屏 Doze 策略的时间（配合 [AWARE_IDLE_COOLDOWN_MS] 防重放）。 */
    @Volatile private var lastAwakeIdleMs = 0L
    /** 上次 Doze 白名单周期审计的时间（见 [ensureDozeWhitelist]）。 */
    @Volatile private var lastDozeAuditMs = 0L
    private val requiredDozePackages = setOf("com.remoteenv.collector","org.localsend.localsend_app")

    override fun onStart() {
        Logger.i(name, "模块启动")
        // 重操作（Doze 白名单 / 多任务 Lock 写 settings）**延后到开机稳定后**在后台执行，
        // 避免与系统开机高峰争抢 system_server 的 Binder 线程池
        //（2026-10-06：曾观察到开机后短时间内大量 Binder 往返与 Watchdog 相关）。
        // 内置应用（system/app/）的 Doze 白名单与多任务 Lock **始终**生效，
        // 不听从 doze_enable / locked_apps_enable（用户要求）。
        // Doze 与多任务 Lock **分成两个线程**，互不阻塞。
        // 真机教训：applyDozeList() 对 146 个包逐个走 Binder，耗时可达数十秒，
        // 放在同一线程里会把 applyLockedApps() 堵死，导致多任务锁一直没写进去。
        Thread({
            try { Thread.sleep(STARTUP_DELAY_MS) } catch (_: InterruptedException) { return@Thread }
            try {
                val t0 = System.currentTimeMillis()
                if (ctx.config.switch("doze_enable")) {
                    applyDozeList()
                } else {
                    applyRequiredDozePackages()
                }
                Logger.i(name, "Doze 阶段耗时 ${System.currentTimeMillis() - t0}ms")
            } catch (t2: Throwable) {
                Logger.w(name, "启动期 Doze 应用失败: ${t2.message}")
            }
        }, "power-startup-doze").apply { isDaemon = true; priority = Thread.MIN_PRIORITY; start() }

        Thread({
            try { Thread.sleep(STARTUP_DELAY_MS) } catch (_: InterruptedException) { return@Thread }
            try {
                val t1 = System.currentTimeMillis()
                if (ctx.config.switch("locked_apps_enable")) {
                    applyLockedApps()
                } else {
                    applyBuiltinLockedApps()
                }
                Logger.i(name, "多任务 Lock 阶段耗时 ${System.currentTimeMillis() - t1}ms")
            } catch (t2: Throwable) {
                Logger.w(name, "启动期 Lock 应用失败: ${t2.message}")
            }
        }, "power-startup-lock").apply { isDaemon = true; priority = Thread.MIN_PRIORITY; start() }
    }

    companion object {
        /** 开机后延迟多久再执行 Doze/Lock 重操作（毫秒）。 */
        private const val STARTUP_DELAY_MS = 20_000L

        /**
         * 亮屏 Doze 策略的失败重试冷却窗（毫秒）。
         *
         * 若上一轮 `awakeIdle()` 未成功（`awake` 仍为 false），至少要等这么久才允许
         * 再发起一次整批重命令，避免每 60s 的 tick 反复占住 ShellExecutor 全局闸门
         * 导致 WebUI 无响应。取值 30min：Doze 策略本身不需要秒级收敛。
         */
        private const val AWARE_IDLE_COOLDOWN_MS = 30L * 60L * 1000L

        /**
         * Doze 白名单周期审计间隔（毫秒）。
         *
         * 10 分钟：与 [SettingsLock.Tier.LOW] 同档——白名单是静态偏好，
         * 漂移几分钟不影响主流程，但必须有周期补偿兜住开机那轮的失败。
         */
        private const val DOZE_AUDIT_INTERVAL_MS = 10L * 60L * 1000L
    }

    /** 内置应用（system/app/）中**启用内置守护**的部分，来源见 [BuiltinConfig]。 */
    private fun builtinPackages(): List<String> = try {
        BuiltinConfig.guardPackages(File(ctx.config.rootDir))
    } catch (t: Throwable) {
        Logger.w(name, "枚举内置应用失败: ${t.message}")
        emptyList()
    }

    /**
     * 必要 Doze 白名单 + **启用内置守护的内置应用**（可按应用独立关闭）。
     * 在 `doze_enable=false` 时调用。
     */
    private fun applyRequiredDozePackages() {
        val pkgs = LinkedHashSet(requiredDozePackages)
        pkgs.addAll(builtinPackages())
        for (pkg in pkgs) {
            FrameworkOps.addPowerSaveWhitelist(pkg)
        }
        Logger.i(name, "必要 + 内置守护应用 Doze 白名单已应用: ${pkgs.size} 个包")
    }

    /**
     * 仅把「启用内置守护」的内置应用写入多任务 Lock（`locked_apps_enable=false` 时调用），
     * 保证「内置应用默认多任务锁定」在详情关闭时仍生效。
     */
    private fun applyBuiltinLockedApps() {
        val pkgs = builtinPackages()
        if (pkgs.isEmpty()) return
        writeLockedApps(pkgs)
        Logger.i(name, "内置守护应用多任务 Lock 已应用: ${pkgs.size} 个包（开关关闭仍生效）")
    }

    override fun tick() {
        // 多任务锁的「登记」也必须周期执行。
        //
        // 2026-12-04 修正：原实现用 `if (lockedAppsRegistered)` 门控 SettingsLock.tick()，
        // 而 lockedAppsRegistered 只在启动线程里 writeLockedApps() 成功后置位。
        // 一旦那次启动线程失败（applyDozeList 长期占 Binder 池时很常见），
        // 标志永远为 false，于是 SettingsLock.tick() 永远不跑，
        // unlocked_apps 就退化成「只写一次」。这正是用户禁止的形态。
        //
        // 现在：未登记则先补登记（applyLockedApps 内部幂等，set 后 lockedAppsRegistered=true），
        // 无论登记与否，SettingsLock.tick() 每轮都调（内部按 tier 节流）。
        runCatching {
            if (!lockedAppsRegistered && ctx.config.switch("locked_apps_enable")) {
                applyLockedApps()
            }
        }
        runCatching {
            val fixed = SettingsLock.tick()
            if (fixed > 0) Logger.i(name, "设置回写锁定：修正 $fixed 项")
        }

        // Doze 白名单周期审计：只补「内置 ∪ 必需」中已安装且缺失的包，不删不改其他条目。
        runCatching { ensureDozeWhitelist() }

        if (ctx.config.switch("doze_enable")) {
            nightlyDoze()
        }
    }

    /**
     * Doze 白名单周期审计（**只加不删**）。
     *
     * ## 为什么必须有（2026-12-08 真机事故）
     *
     * 刷入含 `com.clipbridge.app` 的 dex 并重启后，该包没有出现在
     * `dumpsys deviceidle whitelist` 里，而同轮 OOM / HMA / 多任务锁都已写入。
     * 根因不是名单没生效，而是 [applyDozeList] 只在 `onStart` 后 20 秒执行
     * **一次**：那一轮若 `dumpsys` 读取失败（开机 Binder 高峰下实测返回 null，
     * 函数直接 return）或某个包写入失败，没有任何重试路径，只能等下一次
     * 灭屏 heavyTick。老包早已在白名单里（deviceidle 白名单跨重启持久化），
     * 所以只有**新加的包**会暴露成缺口。
     *
     * 用户口径「所有设置类都必须周期回写」同样适用于这里。按 10 分钟粒度
     * 读一次白名单，只对「已安装 + 属于生效内置名单或必需包 + 当前缺失」
     * 的条目补写；**绝不删除**系统或用户自行添加的条目。
     */
    private fun ensureDozeWhitelist() {
        val now = System.currentTimeMillis()
        if (now - lastDozeAuditMs < DOZE_AUDIT_INTERVAL_MS) return
        lastDozeAuditMs = now

        val installed = installedPackages() ?: return
        val out = ShellExecutor.run("dumpsys deviceidle whitelist", 15000L) ?: return
        if (out.isBlank()) return // 读不到就当「无法判定」，跳过本轮，绝不据此补写

        val present = HashSet<String>()
        for (line in out.lineSequence()) {
            // 本 ROM 的行格式为 `user,<pkg>,<uid>`；也有 `system,<pkg>` 两段式。
            // 注意不能用 lastIndexOf(',')——那样取到的是 uid 不是包名。
            val rest = line.substringAfter(',', "")
            val pkg = rest.substringBefore(',').trim()
            if (pkg.isNotEmpty()) present.add(pkg)
        }
        if (present.isEmpty()) return

        val wanted = LinkedHashSet<String>()
        wanted.addAll(requiredDozePackages)
        wanted.addAll(BuiltinPackages.effectiveAll(ctx.config.rootDir))

        var added = 0
        for (pkg in wanted) {
            if (pkg in present) continue
            if (pkg !in installed) continue
            FrameworkOps.addPowerSaveWhitelist(pkg)
            added++
            if (added % 8 == 0) try { Thread.sleep(60) } catch (_: InterruptedException) { return }
        }
        if (added > 0) Logger.i(name, "Doze 白名单周期补偿：补入 $added 个包（目标 ${wanted.size}）")
    }

    /**
     * 已安装包集合，直读 `/data/system/packages.list`。
     *
     * 不用 `pm list packages`：daemon 刚启动时可能返回空串，被当成
     * 「没有已安装包」会让审计静默失效。读不到返回 null 表示无法判定。
     */
    private fun installedPackages(): Set<String>? = try {
        val f = File("/data/system/packages.list")
        if (!f.exists() || !f.canRead()) null
        else f.readLines().asSequence()
            .map { it.substringBefore(' ').trim() }
            .filter { it.isNotEmpty() }
            .toHashSet()
    } catch (_: Throwable) { null }

    /** White-list maintenance, replacing DozeListChange.sh. */
    fun applyDozeList(xposedModules: List<String> = emptyList()) {
        try {
            // 内置应用 **无条件** 加入（不听从 only_base_enable / doze.conf 配置）。
            val white = LinkedHashSet(buildWhiteList(xposedModules))
            white.addAll(builtinPackages())
            val out = ShellExecutor.run("dumpsys deviceidle whitelist") ?: return
            // 当前已是 user 级白名单的包集合（一次 Binder 读取代替代 N 次写）。
            val currentUser = LinkedHashSet<String>()
            for (line in out.lineSequence()) {
                val idx = line.lastIndexOf(',')
                if (idx < 0) continue
                val entry = line.substring(0, idx).trim()
                val pkg = line.substring(idx + 1).trim()
                if (entry == "user" && pkg.isNotEmpty()) currentUser.add(pkg)
            }
            // 只移除「多余且非目标」的 user 白名单项。
            for (pkg in currentUser) {
                if (!white.contains(pkg)) FrameworkOps.removePowerSaveWhitelist(pkg)
            }
            // **只对差异项**写白名单（避免每次启动 N 次无用 Binder 往返）。
            // 2026-10-06：原实现无条件对全部包调用，在系统 Binder 紧张时会加剧
            // system_server 的 Binder 线程池压力（曾参与触发 Watchdog 软重启）。
            var added = 0
            for (pkg in white) {
                if (pkg in currentUser) continue
                FrameworkOps.addPowerSaveWhitelist(pkg)
                added++
                // 限速：每项之间让出 60ms，避免瞬间打满 system_server Binder 线程池。
                if (added % 8 == 0) try { Thread.sleep(60) } catch (_: InterruptedException) { return }
            }
            Logger.i(name, "Doze 白名单已更新: 目标 ${white.size} 个包，本次新增 $added 个")
        } catch (t: Throwable) {
            Logger.w(name, "Doze 白名单失败: ${t.message}")
        }
    }

    private fun buildWhiteList(xposedModules: List<String>): List<String> {
        val result = LinkedHashSet<String>()
        result.addAll(requiredDozePackages)
        if (ctx.config.switch("only_base_enable")) {
            result.addAll(parseWhiteList(ConfigManager.DEFAULT_DOZE_CONF))
        } else {
            val f = File(ctx.config.rootDir, "doze.conf")
            if (f.exists()) {
                result.addAll(parseWhiteList(f.readText()))
            } else {
                result.addAll(parseWhiteList(ConfigManager.DEFAULT_DOZE_CONF))
            }
        }
        if (ctx.config.switch("read_game_list_enable")) {
            result.addAll(GameListProvider.refresh(true))
        }
        result.addAll(xposedModules)
        // 内置项无条件生效：不因 doze.conf 内容或 only_base_enable 开关而缺失。
        result.addAll(BuiltinPackages.effectiveOf(ctx.config.rootDir, "doze"))
        return result.toList()
    }

    private fun parseWhiteList(text: String): List<String> =
        text.lineSequence()
            .map { it.trim().removePrefix("+") }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .toList()

    /** Locked-app writing for MIUI/ColorOS, replacing LockedAppsAdd.sh. */
    fun applyLockedApps() {
        // 内置应用 **无条件** 加入多任务锁定（不听从 locked_apps_enable 与 doze.conf）。
        val packages = LinkedHashSet(buildWhiteList(emptyList()))
        packages.addAll(builtinPackages())
        writeLockedApps(packages.toList())
    }

    /** 首次写入后登记到 SettingsLock，后续由 tick() 周期回写。 */
    @Volatile
    private var lockedAppsRegistered = false

    /** 实际写入 MIUI / ColorOS 的多任务锁定数据。 */
    private fun writeLockedApps(packages: List<String>) {
        try {
            // MIUI locked_apps JSON.
            val arr = JSONArray()
            for (pkg in packages) arr.put(pkg)
            val root = JSONObject().put("u", -100).put("pkgs", arr)
            val locked = JSONArray().put(root)
            // 登记进 SettingsLock：写一次只是个开头，之后由 tick() 每 30s 校验并改回。
            // 多任务锁会被 launcher / 系统在最近任务列表变化时重写，
            // 只写一次等于没写（与 tether_offload_disabled 同型问题）。
            SettingsLock.set(
                SettingsLock.NS.SYSTEM, "locked_apps", locked.toString(),
                tier = SettingsLock.Tier.NORMAL,
            )
            lockedAppsRegistered = true
            Logger.i(name, "已写入 MIUI 锁定应用（${arr.length()} 个）")

            // ColorOS launcher lock file.
            val launcherFile = File("/data/user_de/0/com.android.launcher/files/oplus/recenttask/app_lock_data_file_name")
            if (launcherFile.parentFile?.exists() == true) {
                val cArr = JSONArray()
                val mediaDirs = File("/data/media").listFiles { f -> f.isDirectory } ?: emptyArray()
                for (pkg in packages) {
                    for (user in mediaDirs) {
                        cArr.put(JSONObject()
                            .put("features", 0)
                            .put("packageNameUserId", "$pkg#${user.name}")
                            .put("scenes", 2))
                    }
                }
                launcherFile.writeText(cArr.toString())
                Logger.i(name, "已写入 ColorOS 锁定应用（${cArr.length()} 个）")
            }
        } catch (t: Throwable) {
            Logger.w(name, "锁定应用失败: ${t.message}")
        }
    }

    private fun nightlyDoze() {
        try {
            val screenOn = ProcessUtils.isScreenOn()
            if (screenOn) {
                awakeIdle()
                return
            }
            val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
            if (hour >= 23 || hour < 8) {
                forceIdle()
            } else {
                awakeIdle()
            }
        } catch (t: Throwable) {
            Logger.w(name, "夜间 Doze 失败: ${t.message}")
        }
    }

    private fun forceIdle() {
        cleanUserWhitelist()
        ShellExecutor.run("dumpsys deviceidle force-idle deep")
        awake = true
    }

    /**
     * 白天（亮屏）Doze 策略应用：解除强制 idle 并放行 light/deep，同时保证三个
     * 通信类应用在 Doze 白名单内。
     *
     * ## 2026-10-22 修复：必须带「冷却窗」，不能靠单个布尔位兜底
     *
     * 原实现只有 `if (!awake)` 一层判断，末尾才 `awake = true`。这段逻辑会连续
     * 发起 7 条**重命令**（5 条 `dumpsys deviceidle` + 3 次白名单写入，其中
     * `addPowerSaveWhitelist` 在 Binder 失败时会回落成 `dumpsys deviceidle whitelist +`），
     * 全部要走 [ShellExecutor] 的全局串行闸门。
     *
     * 问题在于：只要这套命令没有全部执行完，`awake` 就永远为 false，而 [tick]
     * 每 60s 就会再调一次 —— 于是每轮都重新排队 7 条重命令，长期占住 shell
     * 闸门，把 WebUI 的 `/api/overview`（需要 `dumpsys battery`）饿死。
     * 现场证据：`PowerManagerModule` 线程卡在 `ShellExecutor.throttle()` 持锁，
     * 9 个 `HttpConn` 线程永久等待信号量。
     *
     * 修复：即使本轮失败，也用 [AWARE_IDLE_COOLDOWN_MS] 冷却窗阻止立即重放，
     * 把「无限重放」降级为「最多每 30 分钟重试一次」。
     */
    private fun awakeIdle() {
        val now = System.currentTimeMillis()
        if (awake) return
        if (now - lastAwakeIdleMs < AWARE_IDLE_COOLDOWN_MS) return
        // 先占位再执行：即使本轮抛异常/被中断，也不会在下一个 tick 立刻重放。
        lastAwakeIdleMs = now
        ShellExecutor.run("dumpsys deviceidle disable all")
        ShellExecutor.run("dumpsys deviceidle enable light")
        ShellExecutor.run("dumpsys deviceidle enable deep")
        FrameworkOps.addPowerSaveWhitelist("com.tencent.mobileqq")
        FrameworkOps.addPowerSaveWhitelist("com.tencent.mm")
        FrameworkOps.addPowerSaveWhitelist("com.alibaba.android.rimet")
        ShellExecutor.run("dumpsys deviceidle motion")
        awake = true
        Logger.i(name, "亮屏 Doze 策略已应用（解除强制 idle / 放行 light+deep）")
    }

    private fun cleanUserWhitelist() {
        val out = ShellExecutor.run("dumpsys deviceidle whitelist | grep user") ?: return
        for (line in out.lineSequence()) {
            val pkg = line.substringAfterLast(',').trim()
            if (pkg.isNotEmpty()) FrameworkOps.removePowerSaveWhitelist(pkg)
        }
    }
}
