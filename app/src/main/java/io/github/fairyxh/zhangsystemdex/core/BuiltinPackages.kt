package io.github.fairyxh.zhangsystemdex.core

/**
 * 内置包名唯一权威名单（Universal Builtin List）。
 *
 * ## 为什么需要这个对象
 *
 * 历史上同一批内置包名被抄写了 4 份，格式还不一致：
 *   - [KeepAliveList.DEFAULT_PACKAGES]       纯包名
 *   - [OomProtectList.DEFAULT_PACKAGES]      纯包名
 *   - [ConfigManager.DEFAULT_DOZE_CONF]      `+pkg` 前缀
 *   - [ConfigManager.DEFAULT_HMA_MORE_BLACK] 纯包名
 *
 * 结果：加一个包要改四处，漏一处就出现「保活了但没进 Doze」这类割裂状态。
 * 本对象把「内置包名的唯一真源」收敛到一处，其余位置只做格式适配。
 *
 * ## 语义（2026-11-30 起，用户明确要求）
 *
 * **内置名单无条件参与执行**：外部用户配置（`*.conf`）只能决定「额外增加什么」，
 * **不能决定内置项是否生效**。即：
 *   - 用户把某个内置包从 `notif_keepalive.conf` 里删掉 → 它**依然**被保活；
 *   - 用户清空 `oom_protect.conf` → 内置项**依然**受 OOM 保护；
 *   - `builtin_guard.conf` 的 `guard` 列已在 2026-11-30 整体移除，
 *     内置守护恒为开，不存在任何关闭入口。
 *
 * 这一语义变更的直接动因：`builtin_guard.conf` 的 `guard=0` 曾让内置应用
 * （含 Operit 自身）从 Doze/多任务锁/保活中整体脱落，而这套模块的核心价值
 * 就是「保证这些应用活着」。内置名单不应该被一个用户可编辑的文件关掉。
 *
 * 仍然保留的自定义位：各位置可以继续**追加**自己的条目（见各对象的
 * `DEFAULT_*` 常量与外部 `.conf` 文件），只是无法**移除**内置项。
 */
object BuiltinPackages {

    /**
     * 逐类内置包名。
     *
     * 键即用途，值即该用途下**无条件生效**的包名。未列出的用途回退到
     * [ALL]（保守：宁可多保护，不可漏保护）。
     */
    /**
     * 唯一重点保护名单（Universal Core List）——整份 dex 只有这一份。
     *
     * ## 硬约定（2026-12-01 用户明确要求）
     *
     * 整份 dex **有且只有一份**重点保护名单，它必须作用于**全部**功能：
     * HMA 黑名单、OOM 保护、无障碍保活、通知使用权保活、多任务锁、Doze 白名单……
     * 任何模块都不得自己另立名单或按用途裁剪。
     *
     * 两个自动扩展源：
     *   1. `universal_extra.conf`（用户手动追加，一行一个包名）；
     *   2. LSPosed 扫描结果（运行期自动并入，无需人工维护）。
     *
     * 因此新增一个需要保护的应用，只需改本列表一处，或写进 extra 配置，
     * 或让 LSPosed 扫到它——**不需要**去改 HMA / OOM / Doze 各自的文件。
     */
    val CORE: List<String> = listOf(
        // —— Operit 两代（新旧可共存，必须全部覆盖）——
        "app.operit",
        "app.operit.accessibility",
        "com.ai.assistance.operit",
        "com.ai.assistance.operit.accessibility",
        // —— 保活/守护类工具 ——
        "com.clipbridge.app",
        "com.clipbridge.app.debug",
        "com.catchingnow.np",
        "com.omarea.vtools",
        "li.songe.gkd",
        "moe.shizuku.privileged.api",
        "com.byyoung.setting",
    )

    /**
     * 全部内置包名的并集（去重、保持首次出现顺序）。
     *
     * 这是「万能通用内置配置」：任何新用途若没有专门的类目，直接引用它即可。
     */
    val ALL: List<String> = CORE

    /**
     * 用户追加名单的文件名（位于 `rootDir` 下）。
     *
     * 一行一个包名，`#` 开头为注释。它**只做加法**：文件里写的包会被视同内置包，
     * 享受与 [CORE] 完全相同的待遇（无条件保活 / 进 Doze / 进 HMA 黑名单池），
     * 但**不能**把已有内置项删掉。
     */
    const val USER_APPEND_FILE = "universal_extra.conf"

    /**
     * 读取用户追加名单；文件不存在或不可读时返回空列表。
     *
     * 容忍脏数据：去空行、去注释、去 `+` 前缀（复用 doze.conf 风格时不报错），
     * 并按首次出现顺序去重。
     */
    fun userAppend(rootDir: String): List<String> = userAppend(java.io.File(rootDir))

    fun userAppend(rootDir: java.io.File): List<String> {
        val f = java.io.File(rootDir, USER_APPEND_FILE)
        if (!f.exists() || !f.isFile) return emptyList()
        return try {
            val out = LinkedHashSet<String>()
            for (raw in f.readLines()) {
                val line = raw.substringBefore("#").trim().removePrefix("+").trim()
                if (line.isNotEmpty()) out.add(line)
            }
            out.toList()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /**
     * 内置名单 + 用户追加名单的并集（运行期唯一入口）。
     *
     * 所有需要“完整内置名单”的模块都应调用本方法，而不是直接读 [ALL]，
     * 否则用户追加项会在该模块中失效。
     */
    fun effectiveAll(rootDir: String?): List<String> =
        effectiveAll(if (rootDir.isNullOrBlank()) null else java.io.File(rootDir))

    /**
     * 最终生效的全量名单：CORE ∪ 用户追加 ∪ LSPosed 扫描结果。
     *
     * **所有需要重点保护名单的地方都必须调用本方法**，否则用户追加项和
     * LSPosed 模块会在该处失效（这正是历史 bug：HMA 的 blackPool 只认
     * 自己的 extraBlacklist，导致模块漏进 scope 被启用隐藏）。
     */
    fun effectiveAll(rootDir: java.io.File?): List<String> {
        val out = LinkedHashSet<String>(CORE)
        if (rootDir != null) out.addAll(userAppend(rootDir))
        out.addAll(lsposedPackages)
        return out.toList()
    }

    /** [effectiveAll] 的类目版：类目内置项 + 用户追加项。 */
    fun effectiveOf(rootDir: String?, category: String): List<String> =
        effectiveOf(if (rootDir.isNullOrBlank()) null else java.io.File(rootDir), category)

    fun effectiveOf(rootDir: java.io.File?, category: String): List<String> {
        if (rootDir == null) return of(category)
        val extra = userAppend(rootDir)
        if (extra.isEmpty()) return of(category)
        val out = LinkedHashSet<String>(of(category))
        out.addAll(extra)
        return out.toList()
    }

    /** 是否为生效内置包（内置 ∪ 用户追加）。 */
    fun isEffectiveBuiltin(rootDir: String?, pkg: String): Boolean =
        pkg in effectiveAll(rootDir)

    fun isEffectiveBuiltin(rootDir: java.io.File?, pkg: String): Boolean =
        pkg in effectiveAll(rootDir)

    /**
     * 取内置包名。
     *
     * **参数仅为兼容旧调用点而保留，返回值永远是 [CORE]**——整份 dex
     * 只有一份名单，不存在按用途裁剪。新代码请直接用 [CORE] 或 [effectiveAll]。
     */

    // ======================= LSPosed 扫描结果自动并入 =======================

    /**
     * 运行期由 LSPosedScannerModule 写入的扫描结果（全量 LSPosed 模块包名）。
     *
     * 为什么放在这里而不是让各模块自己扫：用户要求「所有 LSPosed 模块自动
     * 涵盖在内」，而这些模块在保活/OOM/Doze/HMA 里需要完全一致地生效。
     * 扫描只做一次，结果存本对象，任何模块读 [effectiveAll] 都能拿到。
     */
    @Volatile
    private var lsposedPackages: Set<String> = emptySet()

    /** 用最新一次扫描结果整体替换（Scanner 每轮扫描后调用）。 */
    fun updateLsposed(packages: Collection<String>) {
        lsposedPackages = packages.filter { it.isNotBlank() }.toHashSet()
    }

    /** 当前已知的 LSPosed 模块包名（可能为空，取决于扫描是否已跑过）。 */
    fun lsposed(): Set<String> = lsposedPackages
    @Suppress("UNUSED_PARAMETER")
    fun of(category: String): List<String> {
        if (lsposedPackages.isEmpty()) return CORE
        val out = LinkedHashSet<String>(CORE)
        out.addAll(lsposedPackages)
        return out.toList()
    }

    /**
     * 是否为内置包（CORE 或 LSPosed 扫描结果命中）。
     *
     * 这里把 LSPosed 也算进来，保证「Lsposed 模块自动涵盖」在 hmspush /
     * tricky_store / HMA 等所有调用本方法的地方同时生效。
     * 注意：本方法不含用户追加项（没有 rootDir 参数可读文件）；需要完整
     * 生效名单时请用 [effectiveAll]。
     */
    fun isBuiltin(pkg: String): Boolean = pkg in CORE || pkg in lsposedPackages

    /**
     * 是否为生效内置包（CORE ∪ 用户追加 ∪ LSPosed）。
     *
     * 有 rootDir 上下文时应优先用本重载，否则 `universal_extra.conf` 里的
     * 用户追加项在 hmspush / tricky_store 排除中会失效。
     */
    fun isBuiltin(rootDir: java.io.File?, pkg: String): Boolean {
        if (pkg in lsposedPackages || pkg in CORE) return true
        if (rootDir == null) return false
        return pkg in userAppend(rootDir)
    }

    /**
     * 渲染成 `doze.conf` 风格（每行 `+pkg`）。
     *
     * `+` 前缀是 ColorOS Doze 白名单的「强制加入」标记，
     * 解析见 `PowerOptimizer.parseWhitelist` / `PowerManagerModule.parseWhiteList`。
     */
    fun renderDoze(category: String = "doze"): String = buildString {
        for (p in of(category)) append('+').append(p).append('\n')
    }

    /** 渲染成纯包名列表（每行一个，无前缀）。 */
    fun renderPlain(category: String = "keepalive"): String = buildString {
        for (p in of(category)) append(p).append('\n')
    }

    /**
     * 把内置项并入任意用户名单，保证内置项不被外部配置剔除。
     *
     * 顺序：先用户项（保留其原有顺序），再补缺失的内置项。
     */
    fun merge(userList: List<String>, category: String = "keepalive"): List<String> {
        val out = LinkedHashSet<String>()
        out.addAll(userList)
        out.addAll(of(category))
        return out.toList()
    }

    /** 从任意文本（一行一个包名，支持 `+` 前缀与 `#` 注释）中补齐内置项。 */
    fun mergeIntoText(text: String, category: String = "doze"): String {
        // 保留原文，只在末尾补齐缺失的内置项，避免破坏用户注释与顺序。
        val existing = LinkedHashSet<String>()
        for (raw in text.lineSequence()) {
            val line = raw.substringBefore('#').trim().removePrefix("+")
            if (line.isNotEmpty()) existing.add(line)
        }
        val missing = of(category).filter { it !in existing }
        if (missing.isEmpty()) return text
        return buildString {
            append(text)
            if (!text.endsWith("\n")) append('\n')
            append("# 内置（无条件生效，不可移除）：\n")
            for (p in missing) append('+').append(p).append('\n')
        }
    }
}
