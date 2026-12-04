package io.github.fairyxh.zhangsystemdex.core

import java.io.File

/**
 * 自读自检（Self-Read Verification）。
 *
 * 与 SelfTest 的区别：
 *  - SelfTest 是**一次性**主动探测（跑一遍模块方法，看有没有抛异常），供人工调试。
 *  - 本引擎是**周期性**校验：把模块「写入系统的意图」与实际「从系统读回的值」
 *    逐条比对，只校验**模块自己写入的那部分**，其他程序追加的内容不参与判定。
 *
 * 设计原则：
 *  1. **不伪造**。没跑过的检查不报 PASS；读不到就报 SKIP 并写明原因。
 *  2. **只比对自己写的**。例如 Doze 白名单，只校验模块名单内的包是否在
 *     `dumpsys deviceidle whitelist` 里，系统或用户另行添加的条目一概不管。
 *  3. **不产生副作用**。所有检查都是只读：读文件、读 sysfs、跑只读命令。
 *     绝不在自检里 re-apply 配置（SelfTest 那种做法会掩盖真实故障）。
 *  4. **可解释**。每条检查都有 id / 分组 / 期望 / 实际 / 结论，失败能直接定位。
 *
 * 周期：默认 30s 抽检一次，可在 switches.conf 用 `selftest_interval_seconds` 覆盖。
 */
object SelfCheck {

    /** 单条检查结果。 */
    data class Item(
        val id: String,
        val group: String,
        val label: String,
        val status: Status,
        val expect: String,
        val actual: String,
        val detail: String = "",
    )

    enum class Status { PASS, WARN, FAIL, SKIP }

    /** 一轮完整抽检的快照。 */
    data class Snapshot(
        val ts: Long,
        /** PASS + WARN（WARN 视为「可用但有偏差」） */
        val passed: Int,
        val warned: Int,
        val failed: Int,
        val skipped: Int,
        val items: List<Item>,
        val elapsedMs: Long,
    ) {
        val total: Int get() = items.size
        /**
         * 计分口径：
         *  - [scored] 是**已验证项**（PASS/WARN/FAIL），SKIP 不计入，
         *    避免「功能关着没跑」把正确率拉低；
         *  - 但 SKIP 绝不等于通过：覆盖率 [coverage] 单独暴露，
         *    结论 [verdict] 也必须写明还有多少项未验证，防止「100 分」误导。
         */
        val scored: Int get() = passed + warned + failed
        val score: Int
            get() = if (scored == 0) 0 else Math.round((passed + warned) * 100f / scored)
        val ok: Boolean get() = failed == 0

        /** 覆盖率（%）：已验证项占全部检查项的比例。 */
        val coverage: Int get() = if (total == 0) 0 else Math.round(scored * 100f / total)

        /** 一句话结论，用于 module.prop 展示。未验证项永远显式写出，不允许隐形。 */
        fun verdict(): String {
            if (total == 0) return "未抽检"
            val unverified = if (skipped > 0) "，$skipped 项未验证" else ""
            return when {
                failed > 2 -> "严重异常 $failed 项$unverified"
                failed > 0 -> "异常 $failed 项$unverified"
                warned > 0 -> "正常（$warned 项偏差）$unverified"
                else -> if (skipped > 0) "已验证项正常$unverified" else "全部正常"
            }
        }

        /** 状态灯：1=绿 2=黄 3=红 0=未知 */
        fun level(): Int = when {
            total == 0 -> 0
            failed > 0 -> 3
            warned > 0 -> 2
            // 全绿但有大量未验证 -> 黄，避免「绿点掩盖覆盖不足」
            skipped > 0 && coverage < 80 -> 2
            else -> 1
        }
    }

    @Volatile
    var last: Snapshot? = null
        private set

    /**
     * 上一轮「失败/偏差项」指纹，用于判断结果是否已稳定。
     *
     * 为什么需要：daemon 刚重启时第一轮抽检可能撞上其它模块尚未完成首轮写入、
     * 或系统服务未就绪，出现一次性 WARN，下一轮即恢复。若把每轮结果都写进
     * module.prop，用户会看到绿黄闪烁——那是采样时机问题，不是真实故障。
     *
     * 规则：连续两轮指纹一致才写入 module.prop；首轮不稳定时保持 ⚪ 初始态。
     * 注意：API（/api/selftest）始终返回最新真实读数，这里只影响对外展示。
     */
    @Volatile
    private var prevFingerprint: String? = null

    @Volatile
    private var stable: Snapshot? = null

    @Volatile
    var lastRunMs: Long = 0L
        private set

    @Volatile
    var lastError: String = ""
        private set

    /** 失败去重：同一 id 连续失败才记账，避免日志刷屏。 */
    private val failingOnce = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** —— 各分组当前开关是否开启 —— */
    private fun on(ctx: DexContext, key: String): Boolean = try {
        ctx.config.switch(key)
    } catch (_: Throwable) {
        false
    }

    // ======================================================================
    // 单个探针的结果封装：所有读取都走这里，保证异常不外泄
    // ======================================================================

    /** 读一个小文本文件（sysfs / proc / conf），失败返回 null。 */
    private fun readText(path: String): String? = try {
        val f = File(path)
        if (f.exists() && f.isFile && f.canRead()) f.readText().trim() else null
    } catch (_: Throwable) {
        null
    }

    /** 只读 shell（不修改系统）。 */
    private fun sh(cmd: String): String? = try {
        ShellExecutor.run(cmd, timeoutMs = 12000L)
    } catch (_: Throwable) {
        null
    }

    /** 读 switches.conf 某键的原始值。 */
    private fun cfg(ctx: DexContext, key: String): String? = try {
        ctx.config.getString(key, "").ifBlank { null }
    } catch (_: Throwable) {
        null
    }

    /**
     * 逐行读取一个「包名清单」类 conf 文件，过滤注释与空行。
     * 返回的集合就是**模块自己写的**那份名单——自检只认这份。
     */
    private fun readListFile(file: File): List<String> = try {
        if (!file.exists() || !file.canRead()) emptyList()
        else file.readLines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
    } catch (_: Throwable) {
        emptyList()
    }

    /**
     * 当前已安装应用的包名集合，直读 `/data/system/packages.list`（每行首列即包名）。
     *
     * 为什么不用 `pm list packages`：那要 fork 一个子进程，在 daemon 刚启动的
     * 窗口内可能返回空串；本引擎把它当「无法判定」而不是「没有已安装包」，
     * 读不到就返回空集合，由调用方降级为 SKIP。
     */
    /**
     * 直读 settings 数据库取某个 secure 键的值，绕开 shell。
     *
     * 为什么需要：`settings get secure xxx` 要 fork 子进程，在 daemon 繁忙时可能
     * 被闸门挡住或超时返回空。而这两个键（通知/无障碍授权）是自检的核心判据，
     * 读失败不能当成「功能关闭」吞掉（那会掩盖真实掉授权）。
     */
    /**
     * 从 settings 二进制数据库里取某个 secure 键的值，绕开 shell。
     *
     * 为什么需要：`settings get secure xxx` 要 fork 子进程，daemon 繁忙时可能被
     * 闸门挡住或超时返回空。而通知/无障碍授权是自检的核心判据，读失败不能当成
     * 「功能关闭」吞掉（那会掩盖真实的掉授权）。
     *
     * 实现注意：`/data/system/users/0/settings_secure.xml` 虽名为 xml，实际是
     * SettingsProvider 的**二进制序列化**格式。实测一个条目长这样：
     *
     *   <键名30字节> / 00 05 02 64 <100 字节的值>
     *                     │  │  └ 0x64 = 100，长度是 **1 字节**
     *                     │  └ 0x02 = String 类型
     *                     └ tag
     *
     * 用文本正则匹配 `name="..."` 必然落空。这里按字节扫描，定位键名后解析紧随其后的
     * 「tag + type + 长度 + 值」结构。
     */
    private fun readSecureSetting(key: String): String = try {
        val f = File("/data/system/users/0/settings_secure.xml")
        if (!f.exists() || !f.canRead()) {
            ""
        } else {
            val b = f.readBytes()
            val needle = key.toByteArray(Charsets.UTF_8)
            val at = indexOfBytes(b, needle)
            if (at < 0) "" else extractSettingValue(b, at + needle.size)
        }
    } catch (_: Throwable) {
        ""
    }

    /**
     * 从 [from] 开始向后找 `00 05 <type> <len> <value>` 结构并返回 value。
     *
     * 长度字节只有 1 位（0x64 = 100）。当值长度 > 255 时单字节长度不够用，
     * 此时退回「一直扫到不可打印字符为止」的保底路径。
     * 不把 type 写死成 0x02：只要长度与内容自洽就采纳，ROM 换版本时不至于静默失效。
     */
    private fun extractSettingValue(b: ByteArray, from: Int): String {
        var i = from
        val limit = minOf(b.size - 5, from + 40)
        while (i < limit) {
            val isHeader = (b[i].toInt() and 0xFF) == 0x00 &&
                (b[i + 1].toInt() and 0xFF) == 0x05
            if (isHeader) {
                // 值从 tag 之后第 4 个字节开始（跳过 type 与 len）。
                // 注意：**不能用 len 截断**——它只是首段长度；真实值是
                // 连续的 ASCII 串（通知 613 字节 / 无障碍 748 字节）。
                var k = i + 4
                val sb = StringBuilder()
                while (k < b.size) {
                    val c = b[k].toInt() and 0xFF
                    if (c < 0x20 || c > 0x7E) break
                    sb.append(c.toChar())
                    k++
                }
                val v = sb.toString()
                if (v.length >= 3 && v.contains(".")) return v
            }
            i++
        }
        return ""
    }

    /** 在字节数组里查找子串，返回首次出现的下标，找不到返回 -1。 */
    private fun indexOfBytes(hay: ByteArray, needle: ByteArray): Int {
        if (needle.isEmpty() || needle.size > hay.size) return -1
        outer@ for (i in 0..(hay.size - needle.size)) {
            for (j in needle.indices) {
                if (hay[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private fun readInstalledPackages(): Set<String> = try {
        val f = File("/data/system/packages.list")
        if (!f.exists() || !f.canRead()) emptySet()
        else f.readLines()
            .asSequence()
            .map { it.substringBefore(' ').trim() }
            .filter { it.isNotEmpty() }
            .toSet()
    } catch (_: Throwable) {
        emptySet()
    }

    // ======================================================================
    // 主入口
    // ======================================================================

    fun runOnce(ctx: DexContext): Snapshot {
        val t0 = System.currentTimeMillis()
        val items = mutableListOf<Item>()
        lastError = ""

        // 每个分组独立 try/catch：任何一组炸了都不影响其它组出结果。
        val groups: List<Pair<String, (MutableList<Item>) -> Unit>> = listOf(
            "内核与运行时" to { o -> checkRuntime(ctx, o) },
            "网络加速" to { o -> checkNetTurbo(ctx, o) },
            "省电与电源" to { o -> checkPower(ctx, o) },
            "应用守护" to { o -> checkKeepAlive(ctx, o) },
            "OOM 保护" to { o -> checkOom(ctx, o) },
            "垃圾清理" to { o -> checkRubbish(ctx, o) },
            "网络与存储" to { o -> checkNetworkStorage(ctx, o) },
            "配置与名单" to { o -> checkConfigIntegrity(ctx, o) },
            "模块产物" to { o -> checkArtifacts(ctx, o) },
            "守护与自愈" to { o -> checkGuards(ctx, o) },
        )

        for ((name, fn) in groups) {
            try {
                fn(items)
            } catch (t: Throwable) {
                items.add(
                    Item(
                        id = "group.$name",
                        group = name,
                        label = "分组执行",
                        status = Status.FAIL,
                        expect = "正常完成",
                        actual = t.javaClass.simpleName + ": " + (t.message ?: ""),
                    )
                )
            }
        }

        val snap = Snapshot(
            ts = System.currentTimeMillis(),
            passed = items.count { it.status == Status.PASS },
            warned = items.count { it.status == Status.WARN },
            failed = items.count { it.status == Status.FAIL },
            skipped = items.count { it.status == Status.SKIP },
            items = items,
            elapsedMs = System.currentTimeMillis() - t0,
        )
        last = snap
        lastRunMs = snap.ts

        publishToRegistry(snap)

        // 稳定判定：连续两轮「失败/偏差项指纹」一致才写 module.prop，
        // 防止启动竞态把模块简介刷成假黄/假红。首轮不稳定则保持 ⚪ 初始态。
        val fp = snap.items
            .filter { it.status == Status.FAIL || it.status == Status.WARN }
            .joinToString("|") { "${it.id}:${it.status}" }
        if (fp == prevFingerprint) {
            stable = snap
            writeModuleProp(ctx, snap)
        } else {
            prevFingerprint = fp
            val keep = stable
            if (keep != null) {
                writeModuleProp(ctx, keep)
            } else {
                Logger.i("SelfCheck", "结果尚未稳定（指纹变化），module.prop 保持初始态")
            }
        }
        logDelta(ctx, snap)
        return snap
    }

    /** 把自检结论发布到 RuntimeRegistry，WebUI 概览页可直接读取。 */
    private fun publishToRegistry(s: Snapshot) {
        try {
            val st = RuntimeRegistry.get("selftest") ?: RuntimeRegistry.register(
                "selftest", "自读自检", "周期校验模块写入与系统实际值是否一致"
            )
            st.extras["score"] = s.score
            st.extras["passed"] = s.passed
            st.extras["failed"] = s.failed
            st.extras["warned"] = s.warned
            st.extras["skipped"] = s.skipped
            st.extras["total"] = s.total
            st.extras["level"] = s.level()
            st.extras["verdict"] = s.verdict()
            st.extras["lastRunMs"] = s.ts
            st.extras["elapsedMs"] = s.elapsedMs
        } catch (_: Throwable) {
        }
    }

    /**
     * 把结论写进 module.prop 的 description。
     *
     * 格式刻意保持单行、简短——管理器列表里只会显示一行。
     * 初始状态（首次运行前）由母版 module.prop 自带，见：
     *   description=⚪ ZhangProtect｜自检未运行
     */
    private fun writeModuleProp(ctx: DexContext, s: Snapshot) {
        try {
            val prop = File(ctx.config.moduleDir, "module.prop")
            if (!prop.exists() || !prop.canWrite()) return

            // 灯：🟢 全部正常 / 🟡 有偏差 / 🔴 有失败 / ⚪ 未运行
            val lamp = when (s.level()) {
                1 -> "\uD83D\uDFE2"
                2 -> "\uD83D\uDFE1"
                3 -> "\uD83D\uDD34"
                else -> "\u26AA"
            }
            val text = "$lamp ZhangProtect｜自检 ${s.passed}/${s.scored} 通过" +
            " · ${s.verdict()} · 覆盖 ${s.coverage}%"
            val single = text.replace("\n", " ")

            val lines = prop.readLines()
            var changed = false
            val out = lines.map { line ->
                if (line.startsWith("description=")) {
                    if (line != "description=$single") changed = true
                    "description=$single"
                } else line
            }
            if (changed) {
                prop.writeText(out.joinToString("\n") + "\n")
                Logger.i("SelfCheck", "module.prop 已更新: $single")
            }
        } catch (t: Throwable) {
            Logger.w("SelfCheck", "module.prop 写入失败: ${t.message}")
        }
    }

    /** 只在结果变化时记日志，避免每 30s 刷屏。 */
    private fun logDelta(ctx: DexContext, s: Snapshot) {
        val summary = "得分 ${s.score} 通过 ${s.passed} 偏差 ${s.warned} 失败 ${s.failed} 跳过 ${s.skipped} 耗时 ${s.elapsedMs}ms"
        Logger.i("SelfCheck", "抽检完成: $summary")
        for (i in s.items) {
            if (i.status == Status.FAIL || i.status == Status.WARN) {
                val prev = failingOnce.put(i.id, s.ts)
                // 首次失败 / 每 20 轮（约 10 分钟）重报一次
                if (prev == null || s.ts - prev > 600_000L) {
                    val line = "[${i.status}] ${i.group}/${i.label} 期望=${i.expect} 实际=${i.actual} ${i.detail}"
                    if (i.status == Status.FAIL) Logger.e("SelfCheck", line) else Logger.w("SelfCheck", line)
                }
            } else {
                failingOnce.remove(i.id)
            }
        }
    }

    // ======================================================================
    // 分组 1：内核与运行时
    // ======================================================================

    private fun checkRuntime(ctx: DexContext, out: MutableList<Item>) {
        val g = "内核与运行时"

        // --- 1.1 守护进程自身存活（这是所有功能的前提）---
        out.add(
            Item(
                "runtime.pid", g, "守护进程",
                Status.PASS, "进程存在", "pid=${android.os.Process.myPid()}",
            )
        )

        // --- 1.2 自检周期配置是否合法 ---
        val raw = cfg(ctx, "selftest_interval_seconds")
        if (raw == null) {
            // 未显式配置不是异常：生效值就是默认 30s，判 PASS 而不是 SKIP
            out.add(Item("runtime.interval", g, "抽检周期", Status.PASS, ">= 10s", "默认 30s（未显式配置）"))
        } else {
            val sec = raw.toIntOrNull()
            val ok = sec != null && sec in 10..3600
            out.add(
                Item(
                    "runtime.interval", g, "抽检周期",
                    if (ok) Status.PASS else Status.WARN,
                    "10~3600 秒", "${raw}s",
                )
            )
        }

        // --- 1.3 SystemCapabilities 动态推导值必须有值（去硬编码前提）---
        try {
            val mem = SystemCapabilities.totalMemoryBytes()
            val cpus = SystemCapabilities.onlineCpus()
            val ok = mem > 0 && cpus.isNotEmpty()
            out.add(
                Item(
                    "runtime.caps", g, "系统能力探测",
                    if (ok) Status.PASS else Status.FAIL,
                    "内存>0 且 CPU 列表非空",
                    "mem=${mem / 1024 / 1024}MB cpus=${cpus.size}",
                )
            )
        } catch (t: Throwable) {
            out.add(Item("runtime.caps", g, "系统能力探测", Status.FAIL, "可读取", t.message ?: "异常"))
        }
    }

    // ======================================================================
    // 分组 2：网络加速（NetTurbo）
    // ======================================================================

    private fun checkNetTurbo(ctx: DexContext, out: MutableList<Item>) {
        val g = "网络加速"
        if (!on(ctx, "net_turbo_enable")) {
            out.add(Item("net.enabled", g, "网络加速开关", Status.SKIP, "已开启", "关闭"))
            return
        }

        // 期望值必须来自 SystemCapabilities 的动态推导，而不是写死常量。
        val memBytes = try {
            SystemCapabilities.totalMemoryBytes()
        } catch (_: Throwable) {
            0L
        }
        if (memBytes <= 0) {
            out.add(Item("net.caps", g, "内存能力", Status.SKIP, "可读取", "读取失败"))
            return
        }
        val expectBuf = SystemCapabilities.scaleByMemory(0.03125, 1024L * 1024, 64L * 1024 * 1024)

        val probes = listOf(
            Triple("/proc/sys/net/core/rmem_max", "rmem_max", expectBuf),
            Triple("/proc/sys/net/core/wmem_max", "wmem_max", expectBuf),
            Triple("/proc/sys/net/core/netdev_max_backlog", "netdev_max_backlog", 30000L),
            Triple("/proc/sys/net/core/rps_sock_flow_entries", "rps_sock_flow_entries", 32768L),
        )
        for ((path, name, expect) in probes) {
            val v = readText(path)?.toLongOrNull()
            when {
                v == null -> out.add(
                    Item("net.$name", g, name, Status.SKIP, ">= $expect", "不可读")
                )
                v >= expect -> out.add(
                    Item("net.$name", g, name, Status.PASS, ">= $expect", "$v")
                )
                else -> out.add(
                    Item("net.$name", g, name, Status.FAIL, ">= $expect", "$v（被回退）")
                )
            }
        }

        // RPS/XPS：必须有非零掩码，否则中断全压在单核
        try {
            val dir = File("/sys/class/net")
            // 只统计**真正承载流量**的接口：dummy/gre/ifb/erspan/vti/lo 等虚拟设备的
            // rps_cpus 恒为 00，本就不该被改写；把它们计入分母会制造假偏差（曾误报 5/7）。
            val ifaces = dir.listFiles { f -> f.isDirectory && f.name != "lo" }
                ?.map { it.name }
                ?.filter { n ->
                    n.startsWith("wlan") || n.startsWith("rmnet") ||
                        n.startsWith("p2p") || n.startsWith("ccmni")
                }
                ?.sorted()
                ?: emptyList()
            var covered = 0
            var total = 0
            for (n in ifaces) {
                val rpsDir = File("/sys/class/net/$n/queues")
                val qs = (rpsDir.listFiles { f -> f.isDirectory && f.name.startsWith("rx-") } ?: emptyArray())
                for (q in qs) {
                    total++
                    val mask = readText(File(q, "rps_cpus").path) ?: continue
                    if (mask.replace(",", "").any { it != '0' }) covered++
                }
            }
            if (total == 0) {
                out.add(Item("net.rps", g, "RPS 中断亲和", Status.SKIP, "有队列", "未发现 rx 队列"))
            } else {
                out.add(
                    Item(
                        "net.rps", g, "RPS 中断亲和",
                        if (covered == total) Status.PASS else if (covered > 0) Status.WARN else Status.FAIL,
                        "$total 队列全部非零", "$covered/$total 已铺",
                    )
                )
            }
        } catch (_: Throwable) {
        }

        // 网络降温档：本模块会把指定 cooling_device 清零
        val netDevices = listOf(
            "wlan", "modem_bw_backoff", "modem_nr_dsc", "modem_lte_dsc",
            "pa_therm0", "pa_therm1", "sdr0_pa", "sdr0",
        )
        var cleared = 0
        var seen = 0
        for (d in netDevices) {
            val v = readText("/sys/class/thermal/cooling_device${
                coolingIndex(d)
            }/cur_state") ?: continue
            seen++
            if (v.toIntOrNull() == 0) cleared++
        }
        if (seen > 0) {
            out.add(
                Item(
                    "net.cooling", g, "网络降温档",
                    if (cleared == seen) Status.PASS else Status.WARN,
                    "$seen 项全部为 0", "$cleared/$seen 已清零",
                )
            )
        }
    }

    /** 按 type 精确匹配 cooling_device（零通配符，避免误伤 CPU 档）。 */
    private fun coolingIndex(type: String): Int {
        return try {
            val base = File("/sys/class/thermal")
            val dirs = base.listFiles { f -> f.isDirectory && f.name.startsWith("cooling_device") } ?: return -1
            for (d in dirs) {
                val t = readText(File(d, "type").path) ?: continue
                if (t == type) return d.name.removePrefix("cooling_device").toIntOrNull() ?: -1
            }
            -1
        } catch (_: Throwable) {
            -1
        }
    }

    // ======================================================================
    // 分组 3：省电与电源
    // ======================================================================

    private fun checkPower(ctx: DexContext, out: MutableList<Item>) {
        val g = "省电与电源"
        // 开关关闭时只把「总开关」标为 SKIP，子项照常检查——
        // 否则该组整体消失，与「全功能覆盖」相悖（用户明确要求全功能都要检）。
        val powerOn = on(ctx, "power_optimize_enable")
        out.add(
            Item(
                "power.enabled", g, "省电子系统",
                if (powerOn) Status.PASS else Status.SKIP,
                "已开启", if (powerOn) "开启" else "关闭",
                if (powerOn) "" else "开关关闭，以下为其写入结果的只读校验",
            )
        )

        // --- 3.1 CPU 频率：区分「主动锁频」与「热控压缩上限」 ---
        //
        // 判据不能只看 min==max。真机取证（2026-12-04）：
        //   本机硬件上限 2265600/3148800/2956800/3302400，
        //   但 scaling_max 常态只有 1689600/1612800/1363200；
        //   /sys/kernel/msm_performance/parameters/cpu_max_freq 里正是后一组值，
        //   说明 perf HAL 常驻下发上限。高温时内核把 scaling_min 自动 clamp 到
        //   scaling_max，出现 min==max —— 没有人抬高 min，是 max 被压低的结果。
        //   旧判据在此场景必报 FAIL，把 ROM 热控误判成模块越界（实测 5.8% 采样命中）。
        try {
            val base = File("/sys/devices/system/cpu")
            val cpus = (base.listFiles { f -> f.isDirectory && f.name.matches(Regex("cpu\\d+")) }
                ?: emptyArray()).sortedBy { it.name.removePrefix("cpu").toIntOrNull() ?: 999 }
            var checked = 0
            var realLock = 0      // 真锁频：min 被抬到硬件满频
            var thermalCap = 0     // 热控压缩：max 低于硬件上限，min 被 clamp
            val samples = ArrayList<String>()
            for (c in cpus) {
                val dir = File(c, "cpufreq")
                if (!dir.isDirectory) continue
                val mn = readText(File(dir, "scaling_min_freq").path)?.toLongOrNull() ?: continue
                val mx = readText(File(dir, "scaling_max_freq").path)?.toLongOrNull() ?: continue
                val hwMax = readText(File(dir, "cpuinfo_max_freq").path)?.toLongOrNull() ?: 0L
                checked++
                if (mn > 0 && mn == mx) {
                    // min==max：看 max 是不是硬件满频
                    if (hwMax > 0 && mx >= hwMax) realLock++ else thermalCap++
                    if (samples.size < 3) samples.add("${c.name}=${mn / 1000}MHz")
                }
            }
            // perf HAL 下发的上限，作为佐证放在 detail 里
            val perfCap = readText("/sys/kernel/msm_performance/parameters/cpu_max_freq")
            val capNote = if (perfCap.isNullOrBlank()) "" else "perfHAL: " + perfCap.trim().take(60)

            if (checked == 0) {
                out.add(Item("power.freq", g, "CPU 调频策略", Status.SKIP, "有 policy", "不可读"))
            } else {
                val status = when {
                    realLock > 0 -> Status.FAIL
                    thermalCap > 0 -> Status.WARN
                    else -> Status.PASS
                }
                val actual = when {
                    realLock > 0 -> "$realLock/$checked 个被拉到满频（主动锁频）" +
                        (if (samples.isNotEmpty()) " " + samples.joinToString(",") else "")
                    thermalCap > 0 -> "min==max $thermalCap/$checked 个（热控压低上限，非模块行为）"
                    else -> "0/$checked 出现锁频"
                }
                out.add(
                    Item(
                        "power.freq", g, "CPU 调频",
                        status,
                        "min 不得被抬到硬件满频",
                        actual,
                        buildString {
                            if (realLock > 0) append("锁频属越界，必须解开。")
                            if (capNote.isNotEmpty()) append(capNote)
                        },
                    )
                )
            }
        } catch (_: Throwable) {
        }

        // --- 3.2 Doze 白名单：只校验模块名单内的包 ---
        val dozeFile = File(ctx.config.rootDir, "doze.conf")
        val mine = readListFile(dozeFile).map { it.removePrefix("+").removePrefix("-") }
        if (mine.isEmpty()) {
            out.add(Item("power.doze", g, "Doze 白名单", Status.SKIP, "名单非空", "模块名单为空"))
        } else {
            val dump = sh("dumpsys deviceidle whitelist") ?: ""
            if (dump.isBlank()) {
                out.add(Item("power.doze", g, "Doze 白名单", Status.SKIP, "可读", "dumpsys 无输出"))
            } else {
                // 只校验**当前已安装**的包：名单里留着未安装的包是正常的（换机/卸载后
                // 仍保留意图），它们本来就不可能出现在系统白名单里，拿它们当分母会
                // 制造假偏差（曾把 35/76 报成偏差，实际已安装项 100% 命中）。
                //
                // 已安装集合**直读 /data/system/packages.list**，不走 `pm list packages`：
                // 后者在 daemon 刚启动的窗口内可能返回空串，一旦被当成「没有已安装包」
                // 就会退回校验全部名单项，制造假偏差，且该偏差每轮跳变会让稳定判定
                // 永远无法收敛（module.prop 卡在 ⚪ 不更新）。
                val installed = readInstalledPackages()
                val target = if (installed.isEmpty()) emptyList() else mine.filter { it in installed }
                val hit = target.count { dump.contains(it) }
                val missList = target.filter { !dump.contains(it) }
                out.add(
                    Item(
                        "power.doze", g, "Doze 白名单",
                        when {
                            target.isEmpty() -> Status.SKIP
                            missList.isEmpty() -> Status.PASS
                            hit > 0 -> Status.WARN
                            else -> Status.FAIL
                        },
                        "已安装的 ${target.size} 项全部在列",
                        "$hit/${target.size} 命中（名单共 ${mine.size} 项，未安装 ${mine.size - target.size} 项不计）",
                        if (missList.isEmpty()) "只比对模块自己的名单，系统追加项不计"
                        else "缺失: " + missList.take(5).joinToString(",") +
                            (if (missList.size > 5) " 等 ${missList.size} 项" else ""),
                    )
                )
            }
        }

        // --- 3.3 后台限制名单文件可读且内容合法 ---
        val bg = File(ctx.config.rootDir, "power_bg_stop_list.conf")
        if (!bg.exists()) {
            out.add(Item("power.bglist", g, "后台限制名单", Status.SKIP, "文件存在", "不存在"))
        } else {
            val list = readListFile(bg)
            val bad = list.filter { !it.matches(Regex("[A-Za-z0-9_.]+")) }
            out.add(
                Item(
                    "power.bglist", g, "后台限制名单",
                    if (bad.isEmpty()) Status.PASS else Status.WARN,
                    "全部为合法包名", "${list.size} 项，非法 ${bad.size}",
                )
            )
        }
    }

    // ======================================================================
    // 分组 4：应用守护（通知使用权 / 无障碍 / 多任务锁）
    // ======================================================================

    private fun checkKeepAlive(ctx: DexContext, out: MutableList<Item>) {
        val g = "应用守护"

        // --- 4.1 通知使用权：只校验模块名单 ---
        checkGrantList(
            ctx, out, g,
            switchKey = "notif_keepalive_enable",
            fileName = "notif_keepalive.conf",
            label = "通知使用权",
            dumpCmd = "settings get secure enabled_notification_listeners",
        )

        // --- 4.2 无障碍服务：只校验模块名单 ---
        checkGrantList(
            ctx, out, g,
            switchKey = "a11y_keepalive_enable",
            fileName = "a11y_keepalive.conf",
            label = "无障碍服务",
            dumpCmd = "settings get secure enabled_accessibility_services",
        )

        // --- 4.3 多任务锁（ColorOS 走 launcher 文件，不是 settings）---
        val lockFile = File(
            "/data/user_de/0/com.android.launcher/files/oplus/recenttask/app_lock_data_file_name"
        )
        // 模块**没有**独立的多任务锁配置文件：锁定来源是 doze.conf 名单 + 内置应用，
        // 落点是 ColorOS launcher 文件，MIUI 则走 settings system locked_apps。
        val dozeCfg = File(ctx.config.rootDir, "doze.conf")
        val mine = if (dozeCfg.exists()) {
            readListFile(dozeCfg).filter { it.startsWith("+") }.map { it.drop(1) }
        } else {
            emptyList()
        }
        when {
            !on(ctx, "locked_apps_enable") ->
                out.add(Item("keep.locked", g, "多任务锁", Status.SKIP, "已开启", "开关关闭"))
            mine.isEmpty() ->
                out.add(Item("keep.locked", g, "多任务锁", Status.SKIP, "名单非空", "doze.conf 无 + 名单"))
            lockFile.exists() -> {
                val content = readText(lockFile.path) ?: ""
                val hit = mine.count { content.contains(it) }
                out.add(
                    Item(
                        "keep.locked", g, "多任务锁",
                        if (hit == mine.size) Status.PASS else if (hit > 0) Status.WARN else Status.FAIL,
                        "本模块 ${mine.size} 项已锁", "$hit/${mine.size} 命中",
                        "ColorOS 锁存于 launcher 文件，非 settings",
                    )
                )
            }
            else -> {
                val v = sh("settings get system locked_apps") ?: ""
                val hit = mine.count { v.contains(it) }
                out.add(
                    Item(
                        "keep.locked", g, "多任务锁",
                        if (hit == mine.size) Status.PASS else if (hit > 0) Status.WARN else Status.FAIL,
                        "本模块 ${mine.size} 项已锁", "$hit/${mine.size} 命中（settings）",
                        "launcher 文件缺失，回退 settings system locked_apps",
                    )
                )
            }
        }
    }

    private fun checkGrantList(
        ctx: DexContext,
        out: MutableList<Item>,
        g: String,
        switchKey: String,
        fileName: String,
        label: String,
        dumpCmd: String,
    ) {
        val id = "keep.$switchKey"
        if (!on(ctx, switchKey)) {
            out.add(Item(id, g, "${label}保活", Status.SKIP, "已开启", "关闭"))
            return
        }
        val f = File(ctx.config.rootDir, fileName)
        if (!f.exists()) {
            out.add(Item(id, g, "${label}保活", Status.SKIP, "名单存在", "文件缺失"))
            return
        }
        val mine = readListFile(f)
        if (mine.isEmpty()) {
            out.add(Item(id, g, "${label}保活", Status.SKIP, "名单非空", "空"))
            return
        }
        // 读授权列表。**直读 settings 二进制库优先**：不 fork 子进程，不受
        // ShellExecutor 闸门限流影响。实测 daemon 内 `settings get` 偶发超时/截断，
        // 若把它当权威来源会报出浮动的假 FAIL（6 轮采样中 3 轮复现）。
        val settingKey = if (dumpCmd.contains("enabled_accessibility_services")) {
            "enabled_accessibility_services"
        } else {
            "enabled_notification_listeners"
        }
        var dump = readSecureSetting(settingKey)
        if (dump.isBlank()) {
            // 文件读失败才退回 shell，并重试一次
            dump = sh(dumpCmd) ?: ""
            if (dump.isBlank() || dump == "null") {
                try {
                    Thread.sleep(300)
                } catch (_: InterruptedException) {
                }
                dump = sh(dumpCmd) ?: ""
            }
        }
        if (dump.isBlank() || dump == "null") {
            out.add(
                Item(
                    id, g, "${label}保活", Status.SKIP,
                    "可读", "读取失败（settings 库与 shell 均未返回）",
                )
            )
            return
        }
        val hit = mine.count { dump.contains(it) }
        val missingList = mine.filter { !dump.contains(it) }
        out.add(
            Item(
                id, g, "${label}保活",
                if (hit == mine.size) Status.PASS else if (hit > 0) Status.WARN else Status.FAIL,
                "本模块 ${mine.size} 项已授权", "$hit/${mine.size} 命中",
                // 点出具体缺哪些包：笼统的 3/5 没法让人定位该改哪一行
                if (missingList.isEmpty()) "只比对模块自己的名单"
                else "缺授权: " + missingList.take(5).joinToString(",") +
                    (if (missingList.size > 5) " 等 ${missingList.size} 项" else ""),
            )
        )
    }

    // ======================================================================
    // 分组 5：OOM 保护
    // ======================================================================

    private fun checkOom(ctx: DexContext, out: MutableList<Item>) {
        val g = "OOM 保护"
        val oomOn = on(ctx, "oom_protect_enable")
        out.add(
            Item(
                "oom.enabled", g, "OOM 总开关",
                if (oomOn) Status.PASS else Status.SKIP,
                "已开启", if (oomOn) "开启" else "关闭",
                if (oomOn) "" else "开关关闭，以下为名单与既有进程的只读校验",
            )
        )

        val listFile = File(ctx.config.rootDir, "oom_protect.conf")
        if (!listFile.exists()) {
            out.add(Item("oom.list", g, "保护名单", Status.SKIP, "名单存在", "文件缺失"))
            return
        }
        val mine = readListFile(listFile)
        if (mine.isEmpty()) {
            out.add(Item("oom.list", g, "保护名单", Status.SKIP, "名单非空", "空"))
            return
        }

        // 逐包校验 oom_score_adj：模块把目标钳制到 -500 / -450。
        // 只对**正在运行的进程**判定，没起来的不算失败。
        var running = 0
        var applied = 0
        for (pkg in mine) {
            val pids = try {
                ProcessUtils.pidsOf(pkg)
            } catch (_: Throwable) {
                emptyList()
            }
            if (pids.isEmpty()) continue
            running++
            val adj = readText("/proc/${pids.first()}/oom_score_adj")?.toIntOrNull()
            if (adj != null && adj <= -450) applied++
        }

        if (running == 0) {
            out.add(Item("oom.adj", g, "oom_score_adj", Status.SKIP, "有进程在跑", "名单内无运行进程"))
        } else {
            out.add(
                Item(
                    "oom.adj", g, "oom_score_adj",
                    if (applied == running) Status.PASS else if (applied > 0) Status.WARN else Status.FAIL,
                    "$running 个进程 adj<=-450", "$applied/$running 已生效",
                )
            )
        }
    }

    // ======================================================================
    // 分组 6：垃圾清理
    // ======================================================================

    private fun checkRubbish(ctx: DexContext, out: MutableList<Item>) {
        val g = "垃圾清理"
        val cleanOn = on(ctx, "rubbish_clean_enable")
        out.add(
            Item(
                "clean.enabled", g, "清理总开关",
                if (cleanOn) Status.PASS else Status.SKIP,
                "已开启", if (cleanOn) "开启" else "关闭",
                if (cleanOn) "" else "开关关闭，以下为其配置/历史文件的只读校验",
            )
        )

        // 用户规则文件必须是合法 JSON（写入后能被读回来）
        val ruleFile = File(ctx.config.rootDir, "rubbish_rules.json")
        if (!ruleFile.exists()) {
            out.add(Item("clean.rules", g, "用户规则", Status.SKIP, "文件存在", "不存在"))
        } else {
            try {
                val txt = ruleFile.readText()
                org.json.JSONObject(txt)
                out.add(Item("clean.rules", g, "用户规则 JSON", Status.PASS, "可解析", "${txt.length} 字节"))
            } catch (t: Throwable) {
                out.add(
                    Item("clean.rules", g, "用户规则 JSON", Status.FAIL, "可解析", "解析失败: ${t.message}")
                )
            }
        }

        // 清理历史能被读取
        val hist = File(ctx.config.rootDir, "rubbish_history.log")
        out.add(
            Item(
                "clean.history", g, "清理历史",
                if (hist.exists() && hist.canRead()) Status.PASS else Status.SKIP,
                "可读", if (hist.exists()) "${hist.length()} 字节" else "尚无历史",
            )
        )
    }

    // ======================================================================
    // 分组 7：网络与存储（IPv6 / 存储隔离）
    // ======================================================================

    private fun checkNetworkStorage(ctx: DexContext, out: MutableList<Item>) {
        val g = "网络与存储"

        // --- 7.1 IPv6 禁用：读回每个接口的 disable_ipv6 ---
        if (!on(ctx, "network_ipv6_disable_enable")) {
            out.add(Item("net.ipv6", g, "禁用 IPv6", Status.SKIP, "已开启", "关闭"))
        } else {
            val base = File("/proc/sys/net/ipv6/conf")
            val dirs = (base.listFiles { f -> f.isDirectory } ?: emptyArray())
            var total = 0
            var off = 0
            for (d in dirs) {
                val v = readText(File(d, "disable_ipv6").path) ?: continue
                total++
                if (v == "1") off++
            }
            if (total == 0) {
                out.add(Item("net.ipv6", g, "禁用 IPv6", Status.SKIP, "有接口", "不可读"))
            } else {
                out.add(
                    Item(
                        "net.ipv6", g, "禁用 IPv6",
                        if (off == total) Status.PASS else Status.WARN,
                        "$total 个接口 disable_ipv6=1", "$off/$total 已禁用",
                    )
                )
            }
        }

        // --- 7.2 存储隔离守护进程 ---
        if (!on(ctx, "storage_isolation_enable")) {
            out.add(Item("net.storage", g, "存储隔离", Status.SKIP, "已开启", "关闭"))
        } else {
            val dir = File("/data/adb/storage-isolation")
            val bin = File(dir, "bin/daemon")
            out.add(
                Item(
                    "net.storage", g, "存储隔离",
                    if (dir.isDirectory && bin.exists()) Status.PASS else Status.WARN,
                    "目录与 daemon 存在",
                    "dir=${dir.isDirectory} daemon=${bin.exists()}",
                )
            )
        }
    }

    // ======================================================================
    // 分组 8：配置完整性
    // ======================================================================

    private fun checkConfigIntegrity(ctx: DexContext, out: MutableList<Item>) {
        val g = "配置与名单"

        // --- 8.1 switches.conf 可读且条目数合理 ---
        val sw = File(ctx.config.rootDir, "switches.conf")
        if (!sw.exists()) {
            out.add(Item("cfg.switches", g, "switches.conf", Status.FAIL, "文件存在", "缺失"))
        } else {
            val lines = try {
                sw.readLines().filter { it.isNotBlank() && !it.trim().startsWith("#") }
            } catch (_: Throwable) {
                emptyList()
            }
            val bad = lines.filter { !it.contains("=") }
            out.add(
                Item(
                    "cfg.switches", g, "switches.conf",
                    if (bad.isEmpty() && lines.isNotEmpty()) Status.PASS else Status.WARN,
                    "全部为 key=value", "${lines.size} 条，异常 ${bad.size}",
                )
            )
        }

        // --- 8.2 各名单文件格式合法性 ---
        val lists = listOf(
            "doze.conf", "power_bg_stop_list.conf", "oom_protect.conf",
            "notif_keepalive.conf", "a11y_keepalive.conf", "locked_apps.conf",
        )
        var okCount = 0
        var existCount = 0
        for (n in lists) {
            val f = File(ctx.config.rootDir, n)
            if (!f.exists()) continue
            existCount++
            val bad = readListFile(f).filter { !it.removePrefix("+").removePrefix("-").matches(Regex("[A-Za-z0-9_.]+")) }
            if (bad.isEmpty()) okCount++
        }
        out.add(
            Item(
                "cfg.lists", g, "名单文件格式",
                if (existCount > 0 && okCount == existCount) Status.PASS else if (existCount == 0) Status.SKIP else Status.WARN,
                "全部名单格式合法", "$okCount/$existCount 合法",
            )
        )

        // --- 8.3 配置根目录可写（不然所有写入都会静默失败）---
        out.add(
            Item(
                "cfg.root", g, "配置根可写",
                if (File(ctx.config.rootDir).canWrite()) Status.PASS else Status.FAIL,
                "可写", ctx.config.rootDir,
            )
        )
    }

// ======================================================================
    // 分组 9：模块产物（HMA / hmspush / tricky_store / appops / 统一名单）
    // ======================================================================

    /**
     * 校验 ConfigGenModule 生成给第三方模块的产物是否「写进去 = 读得回」。
     *
     * 这些产物由本模块**生成**、由别人的模块**消费**（HMA / hmspush /
     * tricky_store）。判据不是「包在不在系统列表里」，而是产物文件存在、
     * 可解析、且模块自己的名单关键内容确实在里面。
     */
    private fun checkArtifacts(ctx: DexContext, out: MutableList<Item>) {
        val g = "模块产物"
        val root = ctx.config.rootDir

        // --- 9.1 HMA 配置：daemon 每次开机直写 HMA 私有目录 ---
        val hmaLive = File("/data/data/com.tsng.hidemyapplist/files/config.json")
        val hmaCopy = File(ctx.modDir, "ZhangSetting/config.json")
        if (hmaLive.exists() && hmaLive.canRead()) {
            val txt = readText(hmaLive.path) ?: ""
            val ver = Regex("\"configVersion\"\\s*:\\s*(\\d+)").find(txt)?.groupValues?.get(1)
            // 真实结构：templates["Zhang-Protect-BlackList"] / ["Zhang-Protect-WhiteList"]
            val hasBlack = txt.contains("Zhang-Protect-BlackList")
            val hasWhite = txt.contains("Zhang-Protect-WhiteList")
            out.add(
                Item(
                    "artifact.hma", g, "HMA 配置",
                    if (txt.isNotEmpty() && hasBlack) Status.PASS else Status.WARN,
                    "可解析且含黑白名单模板",
                    "${txt.length} 字节，configVersion=${ver ?: "?"}，" +
                        "黑名单=${if (hasBlack) "在" else "缺"}，白名单=${if (hasWhite) "在" else "缺"}",
                    hmaLive.path,
                )
            )
        } else if (hmaCopy.exists()) {
            out.add(
                Item(
                    "artifact.hma", g, "HMA 配置", Status.SKIP,
                    "HMA 数据目录可读",
                    "系统侧不可读，母版副本 ${hmaCopy.length()} 字节",
                    "HMA 跑在独立 mount namespace，ksu shell 看不到属正常",
                )
            )
        } else {
            out.add(Item("artifact.hma", g, "HMA 配置", Status.SKIP, "产物存在", "两份都不存在"))
        }

        // --- 9.2 / 9.3 第三方目标表（hmspush / tricky_store） ---
        checkTargetTable(out, g, "artifact.hmspush", "hmspush 目标表", "/data/adb/hmspush/app.conf", "hmspush")
        checkTargetTable(out, g, "artifact.tricky", "tricky_store 目标表", "/data/adb/tricky_store/target.txt", "tricky_store")

        // --- 9.4 统一名单：CORE ∪ universal_extra ∪ LSPosed 快照 ---
        try {
            val all = BuiltinPackages.effectiveAll(root)
            val core = BuiltinPackages.CORE
            val missing = core.filter { it !in all }
            val extra = File(root, "universal_extra.conf")
            val extraCount = if (extra.exists()) readListFile(extra).size else 0
            out.add(
                Item(
                    "artifact.universal", g, "统一名单合并",
                    if (missing.isEmpty() && all.isNotEmpty()) Status.PASS else Status.FAIL,
                    "CORE 全部在合并结果内",
                    "CORE=${core.size}，合并后=${all.size}，缺失=${missing.size}，追加=${extraCount}",
                    "CORE ∪ universal_extra.conf ∪ LSPosed 扫描快照",
                )
            )
        } catch (t: Throwable) {
            out.add(
                Item(
                    "artifact.universal", g, "统一名单合并", Status.FAIL,
                    "可计算", t.javaClass.simpleName + ": " + (t.message ?: ""),
                )
            )
        }

        // --- 9.5 appops 目标名单 ---
        val appops = File(root, "appops_packages.conf")
        if (!appops.exists()) {
            out.add(Item("artifact.appops", g, "appops 目标名单", Status.SKIP, "文件存在", "不存在"))
        } else {
            val list = readListFile(appops)
            val bad = list.filter { !it.matches(Regex("[A-Za-z0-9_.]+")) }
            out.add(
                Item(
                    "artifact.appops", g, "appops 目标名单",
                    if (bad.isEmpty()) Status.PASS else Status.WARN,
                    "全部为合法包名", "${list.size} 项，非法 ${bad.size}",
                )
            )
        }

        // --- 9.6 内置应用清单（system/app 扫描结果） ---
        try {
            val pkgs = BuiltinApps.packages(BuiltinApps.effectiveModuleDir(File(root), ctx.modDir))
            out.add(
                Item(
                    "artifact.builtin", g, "内置应用清单",
                    if (pkgs.isNotEmpty()) Status.PASS else Status.SKIP,
                    "system/app 下有可识别应用",
                    "${pkgs.size} 个",
                    if (pkgs.isEmpty()) "未挂载或目录为空" else pkgs.take(3).joinToString(","),
                )
            )
        } catch (t: Throwable) {
            out.add(Item("artifact.builtin", g, "内置应用清单", Status.WARN, "可扫描", t.javaClass.simpleName))
        }
    }

    /** 第三方模块的目标表：存在则校验格式，未安装则 SKIP（不是失败）。 */
    private fun checkTargetTable(
        out: MutableList<Item>,
        g: String,
        id: String,
        label: String,
        path: String,
        owner: String,
    ) {
        val f = File(path)
        if (!f.exists()) {
            out.add(Item(id, g, label, Status.SKIP, "文件存在", "未安装 $owner"))
            return
        }
        val list = readListFile(f)
        val bad = list.filter { !it.matches(Regex("[A-Za-z0-9_.]+")) }
        out.add(
            Item(
                id, g, label,
                if (bad.isEmpty() && list.isNotEmpty()) Status.PASS else Status.WARN,
                "非空且全为合法包名",
                "${list.size} 项，非法 ${bad.size}",
                path,
            )
        )
    }

    // ======================================================================
    // 分组 10：守护与自愈
    // ======================================================================

    /**
     * 校验「守护类」功能：产物不是配置，而是可观测的运行状态。
     * 注意：这里**一律不起子进程**（不用 pidof），守护进程存活靠 /proc 直读。
     */
    private fun checkGuards(ctx: DexContext, out: MutableList<Item>) {
        val g = "守护与自愈"

        // --- 10.1 DexGuard 守护脚本 ---
        val guard = File(ctx.modDir, "dexguard.sh")
        out.add(
            Item(
                "guard.dex", g, "DexGuard 守护",
                if (guard.exists() && guard.canRead() && guard.length() > 0) Status.PASS else Status.WARN,
                "脚本存在且可读",
                if (guard.exists()) "${guard.length()} 字节" else "缺失",
                if (guard.exists()) guard.path else "进程被杀后无法自动拉起",
            )
        )

        // --- 10.2 守护进程存活：读 pid 文件 + /proc 校验，零 fork ---
        val pidFile = File(ctx.config.rootDir, "dexguard.pid")
        if (!pidFile.exists()) {
            out.add(Item("guard.pid", g, "守护进程", Status.SKIP, "pid 文件存在", "无 pid 文件"))
        } else {
            val pid = readText(pidFile.path)?.trim()?.toIntOrNull() ?: -1
            val alive = pid > 0 && File("/proc/$pid").exists()
            out.add(
                Item(
                    "guard.pid", g, "守护进程",
                    if (alive) Status.PASS else Status.FAIL,
                    "pid 对应进程存在",
                    "pid=$pid ${if (alive) "存活" else "已死（守护失效）"}",
                    pidFile.path,
                )
            )
        }

        // --- 10.3 事故哨兵产物（IncidentWatchModule 写 incidents.log / incidents.state） ---
        val log = File(ctx.config.rootDir, "incidents.log")
        val state = File(ctx.config.rootDir, "incidents.state")
        when {
            !log.exists() && !state.exists() ->
                out.add(Item("guard.incident", g, "事故哨兵", Status.SKIP, "有采集产物", "尚无记录（新装或未发生事故）"))
            !log.exists() && state.exists() ->
                out.add(Item("guard.incident", g, "事故哨兵", Status.WARN, "日志与状态同时存在", "只有 state 缺 log"))
            else -> {
                val txt = readText(log.path) ?: ""
                val lines = txt.lines().count { it.isNotBlank() }
                val badJson = txt.lines().filter { it.isNotBlank() }.count {
                    try { org.json.JSONObject(it); false } catch (_: Throwable) { true }
                }
                out.add(
                    Item(
                        "guard.incident", g, "事故哨兵",
                        if (badJson == 0) Status.PASS else Status.WARN,
                        "每条为合法单行 JSON",
                        "$lines 条，非法 $badJson 条",
                        if (state.exists()) "state 存在" else "state 缺失",
                    )
                )
            }
        }

        // --- 10.4 服务守护是否已注册 ---
        val svc = RuntimeRegistry.get("service_guard")
        out.add(
            Item(
                "guard.service", g, "服务守护",
                if (svc != null) Status.PASS else Status.SKIP,
                "已注册运行期模块",
                if (svc != null) "已注册" else "未注册（开关可能关闭）",
            )
        )

        // --- 10.5 自身进程有效性（不 fork：直接用 myPid） ---
        val mine = android.os.Process.myPid()
        out.add(
            Item(
                "guard.alive", g, "进程自检",
                if (mine > 0) Status.PASS else Status.FAIL,
                "自身 pid 有效", "pid=$mine",
            )
        )
    }

}