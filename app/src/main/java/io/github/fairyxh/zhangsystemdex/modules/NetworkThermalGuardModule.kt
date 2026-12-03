package io.github.fairyxh.zhangsystemdex.modules

import io.github.fairyxh.zhangsystemdex.core.DaemonLoop
import io.github.fairyxh.zhangsystemdex.core.DexContext
import io.github.fairyxh.zhangsystemdex.core.Logger
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 网络层满速守护。
 *
 * 只处理网络相关的降温/限速通道，绝不触碰 CPU / GPU / DDR 任何节点：
 *
 * 1) thermal cooling_device：ColorOS 温控表在 tempGear>=10 时下发 modem="4"
 *    与 disWifiHotSpot="2~4"，落点就是这些 modem/PA/WLAN 的 cur_state。
 *    持续清零即可保持网络射频不受温控降档。
 *
 * 2) tether egress qdisc：热点下行接口被 netd 挂了 htb 根类且速率停留在
 *    10Mbit（实测 1.15MB/s，抬升后 10.7MB/s）。检测到 htb 且根类速率
 *    <= 100Mbit 时，用 class change 把根类抬到 10Gbit。
 *    刻意不删不改 qdisc 拓扑，保留 netd 对该 qdisc 的接管能力；
 *    onStop 时把根类速率还原为原值，绝不用 qdisc replace 重建。
 *
 * 刻意不做：不写 scaling_max_freq / msm_performance cpu_max_freq /
 * soft_limit_enable（CPU 降频按用户要求保留）；不碰 thermal_zone 的
 * policy 与 trip_point（内核固化）。
 */
class NetworkThermalGuardModule(ctx: DexContext) : DaemonLoop(ctx, INTERVAL_MS, pauseAware = false) {

    override val name = "NetThermalGuard"

    /** 网络侧降温装置白名单：显式枚举，杜绝模糊匹配误伤 CPU。 */
    private val coolingWhitelist = setOf(
        "wlan",
        "modem_bcl",
        "modem_bw_backoff",
        "modem_lte_dsc",
        "modem_lte_sub1_dsc",
        "modem_nr_dsc",
        "modem_nr_scg_dsc",
        "modem_nr_scg_sub1_dsc",
        "modem_nr_sub1_dsc",
        "modem_vdd",
        "pa_lte_sdr0_dsc",
        "pa_lte_sdr0_sub1_dsc",
        "pa_nr_sdr0_dsc",
        "pa_nr_sdr0_scg_dsc",
        "pa_nr_sdr0_scg_sub1_dsc",
        "pa_nr_sdr0_sub1_dsc",
        "sdr0_lte_dsc",
        "sdr0_nr_dsc",
    )

    /** 低于该速率的 htb 根类视为异常限速。 */
    private val lowRateThresholdKbit = 100_000L

    /** 需要处理的 tether 下行接口前缀。 */
    private val tetherPrefixes = listOf("wlan", "ap_br_", "softap", "swlan")

    private val clearedOnce = HashSet<String>()
    private var lastTcCheck = 0L
    private var lastTetherSet: List<String> = emptyList()

    /** iface -> 原始根类速率文本（如 "10Mbit"），用于 onStop 还原。 */
    private val originalRate = HashMap<String, String>()

    override fun onStart() {
        val devices = resolveCoolingDevices()
        Logger.i(name, "网络满速守护已启动；命中网络降温装置 ${devices.size} 个（CPU 节点不在范围内）")
        clampCooling(devices)
        val ifaces = tetherInterfaces()
        lastTetherSet = ifaces
        lastTcCheck = System.currentTimeMillis()
        clearTetherThrottle(ifaces)
    }

    override fun tick() {
        // 纯 sysfs 读写，无子进程，3s 一次开销可忽略
        clampCooling(resolveCoolingDevices())

        // tc 需要 fork；退避到 10s，并在热点接口集合变化时立即检查。
        val now = System.currentTimeMillis()
        val ifaces = tetherInterfaces()
        if (now - lastTcCheck >= TC_INTERVAL_MS || ifaces != lastTetherSet) {
            lastTcCheck = now
            lastTetherSet = ifaces
            clearTetherThrottle(ifaces)
        }
    }

    override fun onStop() {
        // 只把速率改回原值；绝不 qdisc replace，否则会重建 qdisc 并抹掉 netd 的类。
        for ((iface, rate) in originalRate) {
            if (File("/sys/class/net/$iface").exists()) {
                tc("class", "change", "dev", iface, "parent", "1:",
                    "classid", "1:1", "htb", "rate", rate, "ceil", rate)
            }
        }
        originalRate.clear()
        Logger.i(name, "网络满速守护已停止；已还原根类速率")
    }

    /** 扫描 cooling_device，按 type 精确匹配白名单。 */
    private fun resolveCoolingDevices(): List<Pair<String, File>> {
        val root = File("/sys/class/thermal")
        val dirs = root.listFiles { f -> f.isDirectory && f.name.startsWith("cooling_device") } ?: return emptyList()
        val result = ArrayList<Pair<String, File>>()
        for (dir in dirs) {
            val type = readText(File(dir, "type")) ?: continue
            if (type !in coolingWhitelist) continue
            result.add(type to File(dir, "cur_state"))
        }
        return result
    }

    /** 把网络降温档压回 0；已是 0 则不重复写。 */
    private fun clampCooling(devices: List<Pair<String, File>>) {
        for ((type, state) in devices) {
            val current = readText(state) ?: continue
            if (current == "0") continue
            if (writeSysfs(state, "0") && clearedOnce.add(type)) {
                Logger.i(name, "已解除网络降温档: $type $current -> 0")
            }
        }
    }

    /**
     * 清除 tether 下行接口上的异常 htb 限速。
     * 只处理根 qdisc 是 htb 且根类速率 <= 100Mbit 的情况。
     */
    private fun clearTetherThrottle(ifaces: List<String>) {
        for (iface in ifaces) {
            val qdiscLine = tc("qdisc", "show", "dev", iface).second.lineSequence().firstOrNull().orEmpty()
            if (!qdiscLine.contains("htb")) continue

            val rateKbit = parseRootHtbRateKbit(tc("class", "show", "dev", iface).second) ?: continue
            if (rateKbit > lowRateThresholdKbit) continue

            // 并不删除 netd 的 htb 拓扑，而是把根类速率抬到硬件上限，
            // 保留后续 netd 对该 qdisc 的接管能力（避免破坏热点）。
            val raised = tc("class", "change", "dev", iface, "parent", "1:",
                "classid", "1:1", "htb", "rate", RAISE_RATE, "ceil", RAISE_RATE)
            if (originalRate.putIfAbsent(iface, formatRate(rateKbit)) == null) {
                Logger.i(name, "检测到 $iface 被 htb 限速 ${rateKbit / 1000}Mbit，尝试抬到 $RAISE_RATE（${textOf(raised)}）")
            }

            val verify = parseRootHtbRateKbit(tc("class", "show", "dev", iface).second)
            if (verify != null && verify > lowRateThresholdKbit && clearedOnce.add("cleared:$iface")) {
                Logger.i(name, "$iface 限速已抬升至 ${verify / 1000}Mbit")
            }
        }
    }

    /** Kbit 数值还原成 tc 可接受的速率串。 */
    private fun formatRate(kbit: Long): String = when {
        kbit >= 1_000_000L && kbit % 1_000_000L == 0L -> "${kbit / 1_000_000L}Gbit"
        kbit >= 1_000L && kbit % 1_000L == 0L -> "${kbit / 1_000L}Mbit"
        else -> "${kbit}Kbit"
    }

    private fun textOf(result: Pair<Boolean, String>): String =
        if (result.first) "ok" else result.second.lineSequence().firstOrNull().orEmpty().take(80)

    /** 只有 up 状态且名字像热点下行的接口才参与。 */
    private fun tetherInterfaces(): List<String> {
        val net = File("/sys/class/net")
        val names = net.list()?.toList() ?: return emptyList()
        return names.filter { name ->
            tetherPrefixes.any { name.startsWith(it) } && run {
                val state = readText(File(net, "$name/operstate"))
                state == "up" || state == "unknown"
            }
        }
    }

    /** 从 tc class show 输出里取第一个 htb 类的 rate（换算成 Kbit）。 */
    private fun parseRootHtbRateKbit(output: String): Long? {
        val line = output.lineSequence().firstOrNull { it.contains("htb") && it.contains("rate") } ?: return null
        val match = Regex("rate\\s+(\\d+)([KMG]?)bit", RegexOption.IGNORE_CASE).find(line) ?: return null
        val value = match.groupValues[1].toLongOrNull() ?: return null
        return when (match.groupValues[2].uppercase()) {
            "G" -> value * 1_000_000L
            "M" -> value * 1_000L
            else -> value
        }
    }

    /** 返回 (是否成功, 输出)。查看类命令的“成功”按“有输出”判定。 */
    private fun tc(vararg args: String): Pair<Boolean, String> = runCatching {
        val process = ProcessBuilder(listOf("/system/bin/tc") + args)
            .redirectErrorStream(true)
            .start()
        if (!process.waitFor(2, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            false to ""
        } else {
            val out = process.inputStream.bufferedReader().use { it.readText().take(8192) }
            val ok = process.exitValue() == 0 || out.isNotBlank()
            ok to out
        }
    }.getOrDefault(false to "")

    private fun readText(file: File): String? = runCatching {
        if (file.isFile) file.readText().trim() else null
    }.getOrNull()

    private fun writeSysfs(file: File, value: String): Boolean = runCatching {
        file.outputStream().use { it.write(value.toByteArray(Charsets.UTF_8)) }
        readText(file) == value
    }.getOrDefault(false)

    private companion object {
        const val INTERVAL_MS = 3_000L

        /** tc 子进程检查的最小间隔。 */
        const val TC_INTERVAL_MS = 10_000L

        /** 抬升后的根类速率：取一个远高于无线实际上限的值。 */
        const val RAISE_RATE = "10Gbit"
    }
}
