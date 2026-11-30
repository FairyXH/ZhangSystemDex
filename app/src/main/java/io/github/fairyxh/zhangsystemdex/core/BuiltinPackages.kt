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
    val CATEGORIES: Map<String, List<String>> = mapOf(
        "keepalive" to listOf(
            "app.operit",
            "app.operit.accessibility",
            "com.ai.assistance.operit",
            "com.ai.assistance.operit.accessibility",
            "com.catchingnow.np",
            "com.omarea.vtools",
            "li.songe.gkd",
            "moe.shizuku.privileged.api",
            "com.byyoung.setting",
        ),
        "doze" to listOf(
            "app.operit",
            "app.operit.accessibility",
            "com.ai.assistance.operit",
            "com.ai.assistance.operit.accessibility",
            "com.catchingnow.np",
            "com.omarea.vtools",
            "li.songe.gkd",
            "moe.shizuku.privileged.api",
            "com.byyoung.setting",
        ),
        "hma" to listOf(
            "app.operit",
            "app.operit.accessibility",
            "com.ai.assistance.operit",
            "com.ai.assistance.operit.accessibility",
            "com.byyoung.setting",
        ),
    )

    /**
     * 全部内置包名的并集（去重、保持首次出现顺序）。
     *
     * 这是「万能通用内置配置」：任何新用途若没有专门的类目，直接引用它即可。
     */
    val ALL: List<String> = run {
        val out = LinkedHashSet<String>()
        for (list in CATEGORIES.values) out.addAll(list)
        out.toList()
    }

    /** 取某类目的内置包名；未知类目回退到 [ALL]。 */
    fun of(category: String): List<String> = CATEGORIES[category] ?: ALL

    /** 是否为内置包（任意类目命中即为真）。 */
    fun isBuiltin(pkg: String): Boolean = pkg in ALL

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
