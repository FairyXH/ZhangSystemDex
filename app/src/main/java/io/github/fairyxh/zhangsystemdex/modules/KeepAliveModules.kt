package io.github.fairyxh.zhangsystemdex.modules

import io.github.fairyxh.zhangsystemdex.core.AccessibilityGrant
import io.github.fairyxh.zhangsystemdex.core.DaemonLoop
import io.github.fairyxh.zhangsystemdex.core.DexContext
import io.github.fairyxh.zhangsystemdex.core.KeepAliveKind
import io.github.fairyxh.zhangsystemdex.core.KeepAliveList
import io.github.fairyxh.zhangsystemdex.core.Logger
import io.github.fairyxh.zhangsystemdex.core.NotificationGrant

/**
 * 已安装包集合，直读 `/data/system/packages.list`（每行首列即包名）。
 *
 * 为什么不走 `pm list packages`：那要 fork 子进程（重命令），而本函数会被
 * 两个 15 秒周期的保活模块每轮调用一次。读文件是纯 IO，且 daemon 刚启动时
 * 也能立即拿到准确结果。
 *
 * @return 包名集合；文件不存在/不可读时返回 null（调用方按"无法判定"保守处理）
 */
private fun installedPackages(): Set<String>? = try {
    val f = java.io.File("/data/system/packages.list")
    if (!f.exists() || !f.canRead()) null
    else f.readLines().asSequence()
        .map { it.substringBefore(' ').trim() }
        .filter { it.isNotEmpty() }
        .toHashSet()
} catch (_: Throwable) {
    null
}

/** POSIX sh 单引号字面量（`'` → `'\''`）。 */
private fun shq(s: String): String = "'" + s.replace("'", "'\\''") + "'"

/**
 * 执行一段 sh 脚本，**绕开 [io.github.fairyxh.zhangsystemdex.core.ShellExecutor]
 * 的全局闸门**。
 *
 * 保活模块批量恢复用的短命令（`cmd notification allow_listener`）不该和
 * `dumpsys` 之类重命令争同一把锁——那正是 tick 卡死的原因。
 * 这里用私有串行锁 + 直连 ProcessBuilder，只管住「不并发起太多子进程」。
 */
private fun runShScript(script: String, tag: String): Boolean {
    if (script.isBlank()) return true
    var p: Process? = null
    return try {
        val pb = ProcessBuilder("/system/bin/sh", "-c", script)
        pb.redirectErrorStream(true)
        p = pb.start()
        p.inputStream.bufferedReader().use { it.readText() }
        val ok = p.waitFor(8_000L, java.util.concurrent.TimeUnit.MILLISECONDS)
        if (!ok) {
            try { p.destroyForcibly() } catch (_: Throwable) { }
            Logger.w("KeepAlive", "$tag 超时")
            false
        } else {
            p.exitValue() == 0
        }
    } catch (t: Throwable) {
        Logger.w("KeepAlive", "$tag 失败: ${t.message}")
        false
    } finally {
        try { p?.destroy() } catch (_: Throwable) { }
    }
}

/**
 * 通知使用权保活。
 *
 * 名单来源：[KeepAliveKind.NOTIFICATION]（`notif_keepalive.conf`，WebUI「保活」页维护）。
 * 周期检查名单内每个包的通知使用权是否「真正在工作」，掉线则自动恢复。
 *
 * 判定分两层（关键）：
 *  1. **授权层**：包是否在 `enabled_notification_listeners` 里；
 *  2. **连接层**：其 listener 是否真的处于 live（binder 已连接）。
 *
 * 只检查第 1 层是不够的 —— NMS 在认为某 listener「状态已知」时不会
 * 主动重绑，会出现「settings 里有、但 binder 是死的」的僵尸态，应用侧
 * 表现即「Service has been disconnected」。此时必须走
 * [NotificationGrant.forceRebind]（disallow + allow），
 * 直接写 `settings put` 无效。
 *
 * 与 [AccessibilityKeepAliveModule] 对称，互不影响。
 */
class NotificationKeepAliveModule(ctx: DexContext) : DaemonLoop(ctx, 15_000L) {

    /** pkg -> 组件（学习到的，持久化到 notif_keepalive.paths）。 */
    private val learned = HashMap<String, String>()
    private var pathsLoaded = false
    private var liveProbeWarned = false
    private var lastLiveProbeAt = 0L
    private val liveProbeIntervalMs = 180_000L

    /**
     * 本轮最多对多少个「没有学习路径」的包做完整授权探测。
     *
     * ## 为什么必须限流（2026-12-08 真机事故）
     *
     * 与无障碍侧同型：名单里 53 个内置包，绝大多数没有 NotificationListenerService。
     * 原实现对每个未授权包都 `NotificationGrant.grant()` → `probeComponents()`
     * → `dumpsys package`（重命令，20 秒超时）。实测 `notif_keepalive` 开机
     * 53 分钟 `tickCount` 仍为 0 —— 完全失效。
     *
     * 现在每轮只探测 2 个，按 [probeCursor] 轮转；有学习路径的包直接
     * `cmd notification allow_listener` 单条恢复，不做探测。
     */
    private val probeBudgetPerTick = 2

    /** 探测轮转游标。 */
    private var probeCursor = 0

    private fun rootDir() = java.io.File(ctx.config.rootDir)

    override fun onStart() {
        val root = rootDir()
        Logger.i(name, "配置: ${KeepAliveList.file(root, KeepAliveKind.NOTIFICATION).path}")
        Logger.i(name, "路径表: ${KeepAliveList.pathsFile(root, KeepAliveKind.NOTIFICATION).path}")
        // 首次启动确保配置文件存在（默认保活 com.catchingnow.np / com.ai.assistance.operit）
        KeepAliveList.ensureFile(root, KeepAliveKind.NOTIFICATION)
    }

    private fun loadPaths() {
        if (pathsLoaded) return
        learned.putAll(KeepAliveList.readPaths(rootDir(), KeepAliveKind.NOTIFICATION))
        pathsLoaded = true
        if (learned.isNotEmpty()) Logger.i(name, "已加载 ${learned.size} 条组件路径")
    }

    /**
     * 兜底存活判断：解析 `dumpsys activity services <pkg>` 里目标 listener 的
     * ServiceRecord 是否真的绑定到了进程（`app=` 非 null）。
     *
     * 比解析 `dumpsys notification` 的 Live 段更稳：后者在部分 ROM 上段名/格式不同。
     *
     * @return true=已绑定，false=未绑定（僵尸态），null=无法判定
     */
    private fun isBoundViaAms(pkg: String, comp: String): Boolean? {
        val dump = io.github.fairyxh.zhangsystemdex.core.ShellExecutor
            .run("dumpsys activity services $pkg", 20_000L) ?: return null
        val cls = comp.substringAfter('/', "").substringAfterLast('.')
        if (cls.isEmpty()) return null
        val marker = ".$cls"
        val i = dump.indexOf(marker)
        if (i < 0) return null
        val segEnd = dump.indexOf("* ServiceRecord", i + marker.length)
            .let { if (it < 0) dump.length else it }
        val seg = dump.substring(i, minOf(segEnd, i + 2000))
        val appLine = seg.lineSequence().firstOrNull { it.trim().startsWith("app=") }
            ?: return null
        val v = appLine.trim().removePrefix("app=").trim()
        return v.isNotEmpty() && v != "null"
    }

    override fun tick() {
        loadPaths()
        val root = rootDir()
        // 文件不存在时按内置默认处理
        val pkgs = KeepAliveList.read(root, KeepAliveKind.NOTIFICATION)
        if (pkgs.isEmpty()) return

        val enabled = NotificationGrant.listListeners()
        // live 状态：优先解析 dumpsys notification 的 Live 段；
        // 解析不到时（部分 ROM 段名不同）逐个用 AMS ServiceRecord 兜底。
        val probeLive = System.currentTimeMillis() - lastLiveProbeAt >= liveProbeIntervalMs
        val live = if (probeLive) {
            lastLiveProbeAt = System.currentTimeMillis()
            NotificationGrant.liveListeners()
        } else null
        if (probeLive && live == null && !liveProbeWarned) {
            Logger.w(name, "无法解析 live listener 列表，改用 AMS ServiceRecord 兜底判断")
            liveProbeWarned = true
        }

        var probesLeft = probeBudgetPerTick
        val list = pkgs.toList()
        val n = list.size
        // 已卸载的包跳过：避免把不存在的 listener 反复 allow_listener。
        val installed = installedPackages()

        // 【批量恢复】汇总所有「有学习路径但当前未授权」的 listener，
        // 用一条 sh 命令写完（内部 && 串联），避免 N 次进程启动。
        val toGrant = LinkedHashMap<String, String>()
        for (pkg in list) {
            if (installed != null && pkg !in installed) continue
            if (enabled.any { it.startsWith("$pkg/") }) continue
            val path = learned[pkg]
            if (!path.isNullOrEmpty()) toGrant[pkg] = path
        }
        if (toGrant.isNotEmpty()) {
            val script = StringBuilder()
            for ((_, path) in toGrant) {
                if (script.isNotEmpty()) script.append(" && ")
                script.append("cmd notification allow_listener ").append(shq(path))
            }
            val ok = runShScript(script.toString(), "批量恢复通知使用权")
            if (ok) Logger.i(name, "批量恢复通知使用权 ${toGrant.size} 项")
        }

        for (i in 0 until n) {
            val idx = (probeCursor + i) % n
            val pkg = list[idx]
            if (installed != null && pkg !in installed) continue
            try {
                val authorized = enabled.firstOrNull { it.startsWith("$pkg/") }

                // 未授权：走完整授权流程
                if (authorized == null) {
                    // 有学习路径的已在本轮批量恢复里处理过，这里不再重复
                    if (!learned[pkg].isNullOrEmpty()) continue
                    // 无学习路径：限流探测（见 probeBudgetPerTick 注释）
                    if (probesLeft <= 0) continue
                    probesLeft--
                    probeCursor = (idx + 1) % n
                    if (NotificationGrant.grant(pkg, background = false).ok) {
                        NotificationGrant.listenersOf(pkg).firstOrNull()?.let {
                            learned[pkg] = it
                            KeepAliveList.savePath(root, KeepAliveKind.NOTIFICATION, pkg, it)
                        }
                        Logger.i(name, "已重新启用通知使用权 $pkg")
                    } else {
                        Logger.w(name, "$pkg 的通知使用权恢复失败（可能组件不存在或已被禁用）")
                    }
                    continue
                }

                // 已授权：学习组件路径
                if (learned[pkg] != authorized) {
                    learned[pkg] = authorized
                    KeepAliveList.savePath(root, KeepAliveKind.NOTIFICATION, pkg, authorized)
                    Logger.i(name, "已学习 $pkg 的监听组件 -> $authorized")
                }

                // 已授权但 binder 未连接（僵尸态）→ 强制重绑
                val isLiveNow = if (probeLive) {
                    live?.any { it.startsWith("$pkg/") } ?: isBoundViaAms(pkg, authorized)
                } else null
                if (isLiveNow == false) {
                    Logger.w(name, "$pkg 已授权但未连接（僵尸态），强制重绑")
                    if (NotificationGrant.forceRebind(authorized)) {
                        Logger.i(name, "已强制重绑 $pkg -> $authorized")
                    } else {
                        Logger.w(name, "强制重绑 $pkg 失败: $authorized")
                    }
                }
            } catch (t: Throwable) {
                Logger.w(name, "保活 $pkg 失败: ${t.message}")
            }
        }
    }
}

/**
 * 无障碍服务保活。
 *
 * 名单来源：[KeepAliveKind.ACCESSIBILITY]（`a11y_keepalive.conf`，WebUI「保活」页维护）。
 * 周期检查名单内每个包的无障碍服务是否仍在
 * `enabled_accessibility_services` 中；若掉线则自动重新启用。
 *
 * 同时兼容旧的 `asguard.conf`（包名列表）以便平滑迁移。
 */
class AccessibilityKeepAliveModule(ctx: DexContext) : DaemonLoop(ctx, 15_000L) {

    private val learned = HashMap<String, String>()
    private var pathsLoaded = false

    /**
     * 本轮最多对多少个「没有学习路径」的包做现场探测。
     *
     * ## 为什么必须限流（2026-12-08 真机事故）
     *
     * 名单里 53 个内置包，其中绝大多数根本没有无障碍服务。原实现对每个
     * 掉线/未启用的包都 `probeComponents()` → `cmd package dump`（重命令，
     * 8 秒超时），一轮的总耗时超过 20 分钟。实测开机 53 分钟后
     * `tickCount` 仍是 0，线程卡在 ShellExecutor 闸门 —— 保活完全失效。
     *
     * 现在每轮只探测 2 个，按 [probeCursor] 轮转，保证所有包最终都会轮到；
     * 已有学习路径的包不再探测（直接 `settings put` 恢复，毫秒级）。
     */
    private val probeBudgetPerTick = 2

    /** 探测轮转游标（从上次停下的位置继续，避免总是探测名单头部）。 */
    private var probeCursor = 0

    private fun rootDir() = java.io.File(ctx.config.rootDir)

    override fun onStart() {
        val root = rootDir()
        Logger.i(name, "配置: ${KeepAliveList.file(root, KeepAliveKind.ACCESSIBILITY).path}")
        Logger.i(name, "路径表: ${KeepAliveList.pathsFile(root, KeepAliveKind.ACCESSIBILITY).path}")
        KeepAliveList.ensureFile(root, KeepAliveKind.ACCESSIBILITY)
    }

    private fun loadPaths() {
        if (pathsLoaded) return
        learned.putAll(KeepAliveList.readPaths(rootDir(), KeepAliveKind.ACCESSIBILITY))
        // 兼容旧 asguard.paths
        try {
            val legacy = java.io.File(rootDir(), "asguard.paths")
            if (legacy.exists()) {
                legacy.readLines().forEach { raw ->
                    val line = raw.trim()
                    if (line.isNotEmpty() && !line.startsWith("#") && line.contains('=')) {
                        learned.putIfAbsent(line.substringBefore('=').trim(), line.substringAfter('=').trim())
                    }
                }
            }
        } catch (_: Throwable) {
        }
        pathsLoaded = true
        if (learned.isNotEmpty()) Logger.i(name, "已加载 ${learned.size} 条组件路径")
    }

    override fun tick() {
        loadPaths()
        val root = rootDir()
        val pkgs = LinkedHashSet<String>()
        pkgs.addAll(KeepAliveList.read(root, KeepAliveKind.ACCESSIBILITY))
        // 兼容旧 asguard.conf
        try {
            val legacy = java.io.File(root, "asguard.conf")
            if (legacy.exists()) {
                legacy.readLines().map { it.trim() }
                    .filter { it.isNotEmpty() && !it.startsWith("#") }
                    .forEach { if (io.github.fairyxh.zhangsystemdex.core.OomProtectList.isValidPackage(it)) pkgs.add(it) }
            }
        } catch (_: Throwable) {
        }
        if (pkgs.isEmpty()) return

        val enabled = AccessibilityGrant.listComponents()
        val list = pkgs.toList()
        val n = list.size
        // 已卸载的包跳过：否则会用「学习路径」把不存在的组件反复写进 settings。
        val installed = installedPackages()

        // 【批量恢复】先汇总所有「已启用但当前缺失」的已学习路径，
        // 一次写入完成。原实现逐包 writeServices，N 个包 = N 条 settings 命令，
        // 一轮就把 shell 闸门打满（thread dump 证实 tick 卡在 Semaphore.tryAcquire）。
        val toRestore = LinkedHashMap<String, String>()
        for (pkg in list) {
            if (installed != null && pkg !in installed) continue
            if (enabled.any { it.startsWith("$pkg/") }) continue
            val known = learned[pkg]
            if (!known.isNullOrEmpty()) toRestore[pkg] = known
        }
        var restoredNow = false
        if (toRestore.isNotEmpty()) {
            val added = try {
                AccessibilityGrant.restoreManyByKnownPath(toRestore)
            } catch (t: Throwable) {
                Logger.w(name, "批量恢复无障碍服务失败: ${t.message}")
                emptyList()
            }
            if (added.isNotEmpty()) {
                restoredNow = true
                Logger.i(name, "批量恢复无障碍服务 ${added.size} 项")
            }
        }

        // 批量写入后重新读一次当前状态，避免对已恢复的包再走下面的逻辑。
        val enabledNow = if (restoredNow) AccessibilityGrant.listComponents() else enabled

        var probesLeft = probeBudgetPerTick
        for (i in 0 until n) {
            val idx = (probeCursor + i) % n
            val pkg = list[idx]
            if (installed != null && pkg !in installed) continue
            try {
                val found = enabledNow.firstOrNull { it.startsWith("$pkg/") }
                if (found != null) {
                    if (learned[pkg] != found) {
                        learned[pkg] = found
                        KeepAliveList.savePath(root, KeepAliveKind.ACCESSIBILITY, pkg, found)
                        Logger.i(name, "已学习 $pkg 的无障碍组件 -> $found")
                    }
                    continue
                }
                // 仍有学习路径但上一步没恢复成功（例如组件已失效）：跳过，不在本轮重试
                if (!learned[pkg].isNullOrEmpty()) continue
                // 无学习路径：限流探测
                if (probesLeft <= 0) continue
                probesLeft--
                probeCursor = (idx + 1) % n
                if (AccessibilityGrant.enable(pkg)) {
                    AccessibilityGrant.servicesOf(pkg).firstOrNull()?.let {
                        learned[pkg] = it
                        KeepAliveList.savePath(root, KeepAliveKind.ACCESSIBILITY, pkg, it)
                    }
                    Logger.i(name, "已重新启用无障碍服务 $pkg")
                } else {
                    Logger.w(name, "$pkg 的无障碍服务恢复失败（可能组件不存在）")
                }
            } catch (t: Throwable) {
                Logger.w(name, "保活 $pkg 失败: ${t.message}")
            }
        }
    }
}
