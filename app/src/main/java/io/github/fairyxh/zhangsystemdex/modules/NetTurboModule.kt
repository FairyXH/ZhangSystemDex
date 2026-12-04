package io.github.fairyxh.zhangsystemdex.modules

import android.provider.Settings
import android.os.Process
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.telephony.TelephonyManager
import io.github.fairyxh.zhangsystemdex.core.DaemonLoop
import io.github.fairyxh.zhangsystemdex.core.DexContext
import io.github.fairyxh.zhangsystemdex.core.Logger
import io.github.fairyxh.zhangsystemdex.core.SettingsLock
import io.github.fairyxh.zhangsystemdex.core.ProcessUtils
import io.github.fairyxh.zhangsystemdex.core.SystemCapabilities
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 网络调优 + 网络满速守护（合并自 NetworkThermalGuardModule）。
 *
 * 调优部分：内核网络参数、队列、中断亲和、msm_performance 优先级、hostapd 配置。
 *
 * 满速守护部分（只碰网络，绝不触碰 CPU/GPU/DDR 节点）：
 * 1) thermal cooling_device：ColorOS 温控表在 tempGear>=10 时下发 modem="4"
 *    与 disWifiHotSpot="2~4"，落点就是这些 modem/PA/WLAN 的 cur_state。
 *    持续清零即可保持网络射频不受温控降档。
 * 2) tether egress qdisc：热点下行接口的 htb 根类被限到 10Mbit 时
 *    （实测 1.15MB/s，抬升后 10.7MB/s），用 class change 抬到 10Gbit。
 *    刻意不删 qdisc 拓扑，保留 netd 接管能力；onStop 只还原速率。
 */
class NetTurboModule(ctx: DexContext) : DaemonLoop(ctx, 10_000L, pauseAware = false) {
    override val name = "NetTurbo"
    private val originalFiles = LinkedHashMap<String, String>()
    private val ownedFiles = HashMap<String, String>()
    private val originalSettings = LinkedHashMap<String, String?>()
    private val ownedSettings = HashMap<String, String>()
    private val originalProps = LinkedHashMap<String, String>()
    private val ownedProps = HashMap<String, String>()
    private val originalPriorities = HashMap<Int, Pair<String, Int>>()
    private var previousInterfaces = ""
    private var lastRefresh = 0L
    private var hostapdConfigured = false
    private val qdiscOriginal = HashMap<String, String>()

    /** 网络侧降温装置白名单：显式枚举，杜绝模糊匹配误伤 CPU。 */
    private val coolingWhitelist = setOf(
        "wlan", "modem_bcl", "modem_bw_backoff",
        "modem_lte_dsc", "modem_lte_sub1_dsc", "modem_nr_dsc",
        "modem_nr_scg_dsc", "modem_nr_scg_sub1_dsc", "modem_nr_sub1_dsc",
        "modem_vdd", "pa_lte_sdr0_dsc", "pa_lte_sdr0_sub1_dsc",
        "pa_nr_sdr0_dsc", "pa_nr_sdr0_scg_dsc", "pa_nr_sdr0_scg_sub1_dsc",
        "pa_nr_sdr0_sub1_dsc", "sdr0_lte_dsc", "sdr0_nr_dsc",
    )

    /** 低于该速率的 htb 根类视为异常限速。 */
    private val lowRateThresholdKbit = 100_000L

    /** iface -> 原始根类速率文本，用于 onStop 还原。 */
    private val originalRate = HashMap<String, String>()
    private val clearedOnce = HashSet<String>()
    private var lastTcCheck = 0L
    private var lastTetherSet: List<String> = emptyList()

    override fun onStart() {
        // 这里只做「开机立即生效」，**不是唯一入口**。
        // 2026-12-04：用户定调「所有功能必须周期覆盖，没有例外」。
        // 原先 applyProperties()/applySettings() 只在本函数调用一次，
        // onStart 抛出或 entries 未登记时就永远不再重试。
        // 现已在 tick() 里同样调用二者（均幂等），此处的调用仅缩短冷启动空窗。
        applyProperties()
        syncTcpBuffersFromDevice()
        applySettings()
        refreshCore()
        lastRefresh = System.currentTimeMillis()
        val devices = resolveCoolingDevices()
        clampCooling(devices)
        val ifaces = tetherInterfaces()
        lastTetherSet = ifaces
        lastTcCheck = System.currentTimeMillis()
        clearTetherThrottle(ifaces)
        Logger.i(name, "Dex 网络调优已启动；10s 检查接口与网络降温档，180s 校验核心参数；命中网络降温装置 ${devices.size} 个")
    }

    override fun tick() {
        val interfaces = networkInterfaces()
        val signature = interfaces.joinToString("|") { "${it.name}:${read(File(it, "operstate"))}:${read(File(it, "carrier"))}" }
        if (signature != previousInterfaces) {
            previousInterfaces = signature
            val cpus = networkCpus()
            tuneInterfaces(interfaces, cpus)
            tuneIrqs(cpus)
            syncTcpBuffersFromDevice()
            hostapdConfigured = false
            Logger.i(name, "网络接口变化，已重新应用队列和中断配置: $signature")
        }
        if (!hostapdConfigured && interfaces.any { isHotspot(it) }) {
            hostapdConfigured = tuneHostapd()
        }
        // 每轮校正 RPS/XPS：系统/驱动会在运行中把部分队列的 rps_cpus 清空，
        // 只靠接口签名变化触发会遗漏。纯 sysfs 写，无子进程。
        applyQueueAffinity(interfaces)

        // 网络降温档清零：纯 sysfs 读写，无子进程
        clampCooling(resolveCoolingDevices())

        // 属性周期覆盖（用户定调：无例外）。
        // applyProperty() 内部先读后比，值相同直接 return，不产生任何 fork。
        // persist.vendor.* 这类属性 ROM 的 wifi 服务会在热点/省电切换时改写，
        // 只在 onStart 写一次会被覆盖回默认。
        runCatching { applyProperties() }

        // 设置类「登记」也必须周期执行：SettingsLock 只能纠正「已登记」的条目，
        // 若 onStart 那次 set() 从未执行（异常/热重载），tick 永远无从纠正。
        // set() 对已存在的 entry 只更新 want，不重复 fork（写入由 tick 节流驱动）。
        runCatching { applySettings() }

        // 设置类周期回写锁定：ROM 会在热点启动/Doze 切换时把值改回默认，
        // 只写一次等于没写。内部按 SettingsLock.intervalMs 节流，每轮调无妨。
        runCatching {
            val fixed = SettingsLock.tick()
            if (fixed > 0) Logger.i(name, "设置回写锁定：修正 $fixed 项")
        }

        // 热点 htb 限速：需要 fork tc，接口集变化时立即检查
        val now = System.currentTimeMillis()
        val ifaces = tetherInterfaces()
        if (now - lastTcCheck >= 10_000L || ifaces != lastTetherSet) {
            lastTcCheck = now
            lastTetherSet = ifaces
            clearTetherThrottle(ifaces)
        }

        if (now - lastRefresh >= 180_000L) {
            refreshCore()
            tunePriorities()
            syncTcpBuffersFromDevice()
            lastRefresh = now
        }
    }

    override fun onStop() {
        for ((path, original) in originalFiles) {
            val file = File(path)
            if (read(file) == ownedFiles[path]) writeRaw(file, original)
        }
        // 取消登记并还原（SettingsLock 记着首次写入前的原值）
        for (key in ownedSettings.keys) {
            runCatching {
                SettingsLock.release(SettingsLock.NS.GLOBAL, key, restore = true)
            }
        }
        for ((key, original) in originalProps) {
            if (getProp(key) == ownedProps[key]) setProp(key, original)
        }
        for ((pid, state) in originalPriorities) {
            if (ProcessUtils.procName(pid) == state.first) runCatching {
                if (Process.getThreadPriority(pid) == -12 || Process.getThreadPriority(pid) == -10) {
                    Process.setThreadPriority(pid, state.second)
                }
            }
        }
        for ((iface, kind) in qdiscOriginal) {
            if (kind in setOf("pfifo_fast", "fq", "fq_codel") && File("/sys/class/net/$iface").exists()) {
                directCommand("/system/bin/tc", "qdisc", "replace", "dev", iface, "root", kind)
            }
        }
        // 只把根类速率改回原值；绝不 qdisc replace，否则会重建 qdisc 并抹掉 netd 的类。
        for ((iface, rate) in originalRate) {
            if (File("/sys/class/net/$iface").exists()) {
                directCommand("/system/bin/tc", "class", "change", "dev", iface,
                    "parent", "1:", "classid", "1:1", "htb", "rate", rate, "ceil", rate)
            }
        }
        originalRate.clear()
        Logger.i(name, "网络调优已停止，已尽力恢复本次改动")
    }

    private fun refreshCore() {
        val caps = SystemCapabilities
        val mem = caps.totalMemoryBytes()

        // ---- 1. socket buffer：按设备内存规模推导，不写死 ----
        // 取内存的 1/32 作为单 socket 上限基准，夹在 4MB ~ 64MB。
        // 保守取值原因：单 socket 上限×并发连接数会直接吃内存，
        // 本机 free 仅 ~260MB，取 1/8 会引发内存压力甚至丢包。
        // 8GB → 256MB 触顶于 64MB；12GB → 64MB；4GB → 32MB；2GB → 4MB(下限)。
        val bufferMax = when {
            mem > 0 -> (mem / 32).coerceIn(4L * 1024 * 1024, 64L * 1024 * 1024)
            else -> 16L * 1024 * 1024
        }

        // ---- 2. 队列深度：随内存缩放，且不小于当前系统值 ----
        val backlog = when {
            mem >= 8L * 1024 * 1024 * 1024 -> 30000L
            mem >= 4L * 1024 * 1024 * 1024 -> 20000L
            else -> 10000L
        }

        // ---- 3. RPS flow 表：按在线 CPU 数推导（每核 4096 条） ----
        val cpuCount = caps.onlineCpus().size.coerceAtLeast(1)
        val rpsFlow = (cpuCount * 4096L).coerceIn(4096L, 262144L)

        // 已知的“开关型”参数：语义固定，值本身不是硬件参数
        val switches = linkedMapOf(
            "/proc/sys/net/ipv4/tcp_slow_start_after_idle" to "0",
            "/proc/sys/net/ipv4/tcp_mtu_probing" to "1",
            "/proc/sys/net/ipv4/tcp_fastopen" to "3",
            "/proc/sys/net/ipv4/tcp_ecn" to "1",
            "/proc/sys/net/ipv4/tcp_syncookies" to "1",
            "/proc/sys/net/ipv4/tcp_tw_reuse" to "1",
            "/proc/sys/net/ipv4/ip_forward" to "1",
            "/proc/sys/net/ipv6/conf/all/forwarding" to "1"
        )
        for ((path, value) in switches) writeIfChanged(File(path), value)

        // ---- 4. 规模派生参数 ----
        writeIfChanged(File("/proc/sys/net/core/rmem_max"), bufferMax.toString())
        writeIfChanged(File("/proc/sys/net/core/wmem_max"), bufferMax.toString())
        writeIfChanged(File("/proc/sys/net/core/somaxconn"), backlog.toString())
        writeIfChanged(File("/proc/sys/net/core/netdev_max_backlog"), backlog.toString())
        writeIfChanged(File("/proc/sys/net/core/rps_sock_flow_entries"), rpsFlow.toString())

        // ---- 5. 其余参数：以系统当前值为基准，只抬不降，且不越过系统自报上限 ----
        applyAtLeast("/proc/sys/net/core/netdev_budget", 1200L)
        applyAtLeast("/proc/sys/net/core/netdev_budget_usecs", 8000L)
        applyAtLeast("/proc/sys/net/core/dev_weight", 64L)
        applyAtLeast("/proc/sys/net/core/busy_read", 50L)
        applyAtLeast("/proc/sys/net/ipv4/tcp_max_syn_backlog", backlog)
        // notsent_lowat 过大反而会增加小包延迟，取 buffer 的 1/128 且至少 128KB
        applyAtLeast("/proc/sys/net/ipv4/tcp_notsent_lowat", (bufferMax / 128).coerceAtLeast(128L * 1024))
        applyAtLeast("/proc/sys/net/ipv4/udp_rmem_min", bufferMax / 128)
        applyAtLeast("/proc/sys/net/ipv4/udp_wmem_min", bufferMax / 128)

        // busy_poll 部分内核没有该节点，存在才写
        if (File("/proc/sys/net/core/busy_poll").exists()) {
            applyAtLeast("/proc/sys/net/core/busy_poll", 50L)
        }

        // ---- 6. 拥塞控制：从系统支持列表里选最优 ----
        val available = caps.readText("/proc/sys/net/ipv4/tcp_available_congestion_control")
            ?.split(' ')?.filter { it.isNotBlank() }.orEmpty()
        val preferred = listOf("bbr", "cubic", "reno").firstOrNull { it in available }
        if (preferred != null && available.isNotEmpty()) {
            val cur = caps.readText("/proc/sys/net/ipv4/tcp_congestion_control")
            if (cur != preferred) {
                writeIfChanged(File("/proc/sys/net/ipv4/tcp_congestion_control"), preferred)
            }
        }

        // 刻意不触碰任何 CPU 频率节点（scaling_min_freq / scaling_max_freq）。
        // 用户明确要求：网络优化只管网络，CPU 降频可接受。
        // 历史教训：曾在此处写 scaling_min_freq，导致热控压低 max 后
        // min==max 形成锁频，反而加剧发热。
    }

    /**
     * 以系统当前值为基准抬升：仅当当前值低于目标时才写，绝不下调。
     * 这样换机后即使系统默认值更高，也不会被模块拉低。
     */
    private fun applyAtLeast(path: String, atLeast: Long) {
        val file = File(path)
        if (!file.exists()) return
        val current = runCatching { file.readText() }.getOrNull()?.trim()?.toLongOrNull() ?: return
        if (current >= atLeast) return
        writeIfChanged(file, atLeast.toString())
    }

    private fun networkInterfaces(): List<File> = File("/sys/class/net").listFiles()
        ?.filter { it.name.matches(Regex("^(rmnet|ccmni|pdp_ip|wwan|vsnet|seth|wlan|ap|p2p|softap|eth|en|usb|rndis|ncm|ecm).*")) }
        ?.sortedBy { it.name }.orEmpty()

    private fun networkCpus(): List<Int> {
        val policies = File("/sys/devices/system/cpu/cpufreq").listFiles()
            ?.filter { it.name.startsWith("policy") }
            ?.mapNotNull { pol ->
                val max = read(File(pol, "cpuinfo_max_freq"))?.toLongOrNull() ?: return@mapNotNull null
                val cpus = read(File(pol, "related_cpus"))?.split(Regex("\\s+"))
                    ?.mapNotNull { it.toIntOrNull() }.orEmpty()
                max to cpus
            }?.sortedByDescending { it.first }.orEmpty()
        return (if (policies.size > 1) policies.dropLast(1) else policies)
            .flatMap { it.second }.distinct().sorted().ifEmpty { listOf(0) }
    }

    private fun tuneInterfaces(interfaces: List<File>, cpus: List<Int>) {
        // 激进策略：RPS/XPS 铺满在线 CPU，而不是只取大小核子集。
        // 热点下行是单流为主，全核可让软中断与协议栈并发处理。
        val mask = fullCpuMask()
        for (iface in interfaces) {
            val queues = File(iface, "queues").listFiles().orEmpty()
            for (queue in queues) {
                writeIfChanged(File(queue, "rps_cpus"), mask)
                if (!iface.name.contains("ipa")) writeIfChanged(File(queue, "xps_cpus"), mask)
                writeIfChanged(File(queue, "rps_flow_cnt"), "4096")
            }
            if (iface.name.startsWith("wlan") || iface.name.startsWith("ap")) {
                writeIfChanged(File(iface, "power/control"), "on")
                writeIfChanged(File(iface, "device/power/control"), "on")
            }
            if (read(File(iface, "operstate")) == "up" || read(File(iface, "carrier")) == "1") {
                tuneQdisc(iface.name)
            }
        }
    }

    private fun tuneIrqs(cpus: List<Int>) {
        // 中断亲和铺到全部在线 CPU；cpus 为空时直接返回，避免除零。
        val online = SystemCapabilities.onlineCpus().ifEmpty { cpus }
        if (online.isEmpty()) return
        var index = 0
        val lines = read(File("/proc/interrupts"))?.lineSequence() ?: return
        for (line in lines) {
            val irq = line.trimStart().substringBefore(':').toIntOrNull() ?: continue
            val label = line.trim().substringAfterLast(' ')
            if (!Regex("mhi|ipa|rmnet|modem|glink|wlan|wifi|pci0_wlan", RegexOption.IGNORE_CASE).containsMatchIn(label)) continue
            val target = online[index++ % online.size]
            writeIfChanged(File("/proc/irq/$irq/smp_affinity_list"), target.toString())
        }
    }

    private fun tuneQdisc(iface: String) {
        if (iface in qdiscOriginal) return
        val root = directCommand("/system/bin/tc", "qdisc", "show", "dev", iface).second
            .lineSequence().firstOrNull().orEmpty()
        val kind = root.split(Regex("\\s+")).getOrNull(1) ?: return
        if (kind !in setOf("pfifo_fast", "fq", "fq_codel")) return
        val target = if (iface.startsWith("wlan") || iface.startsWith("ap")) "fq" else "fq_codel"
        if (kind == target || directCommand("/system/bin/tc", "qdisc", "replace", "dev", iface, "root", target).first) {
            qdiscOriginal[iface] = kind
        }
    }

    private fun isHotspot(iface: File): Boolean =
        (iface.name.startsWith("ap") || iface.name == "wlan2") &&
            (read(File(iface, "operstate")) == "up" || read(File(iface, "carrier")) == "1")

    private fun tuneHostapd(): Boolean {
        val file = File("/data/vendor/wifi/hostapd/hostapd_wlan2.conf")
        val before = runCatching { file.readText() }.getOrNull() ?: return false
        var after = before
        for ((key, value) in listOf("vht_oper_chwidth" to "1", "he_oper_chwidth" to "1", "freqlist" to "5735-5815")) {
            val pattern = Regex("(?m)^${Regex.escape(key)}=.*$")
            after = if (pattern.containsMatchIn(after)) after.replace(pattern, "$key=$value") else after.trimEnd() + "\n$key=$value\n"
        }
        if (after == before) return true
        originalFiles.putIfAbsent(file.path, before)
        if (writeRaw(file, after)) {
            ownedFiles[file.path] = after.trim()
            return true
        }
        return false
    }

    private fun tunePriorities() {
        val candidates = File("/proc").listFiles { f -> f.isDirectory && f.name.all(Char::isDigit) }.orEmpty()
        for (dir in candidates) {
            val pid = dir.name.toIntOrNull() ?: continue
            val process = ProcessUtils.procName(pid)
            val target = when {
                process.endsWith("/hostapd") || process == "hostapd" -> -12
                process.endsWith("/wpa_supplicant") || process.endsWith("/wificond") ||
                    process.endsWith("/netd") || process == "wpa_supplicant" ||
                    process == "wificond" || process == "netd" -> -10
                else -> continue
            }
            runCatching {
                val current = Process.getThreadPriority(pid)
                if (current > target) {
                    originalPriorities.putIfAbsent(pid, process to current)
                    Process.setThreadPriority(pid, target)
                }
            }
        }
    }

    /**
     * 登记并写入全局设置。**不只写一次**：登记进 SettingsLock 后由 tick() 周期回写。
     *
     * 为什么不能直接 Settings.Global.putString：app_process 的 ContentResolver
     * 访问 settings provider 会被拒（"Unable to find app for caller
     * android.app.IApplicationThread$Stub$Proxy"），异常还会被 runCatching 吞掉。
     * SettingsLock -> SettingsUtils 有 shell 回退 + 回读校验，才能真写进去。
     *
     * 这些值 ROM 会在热点启动/开机完成/Doze 切换时改回默认，所以必须持续锁定。
     */
    private fun applySettings() {
        // 本模块要长期锁定的全局设置。
        //
        // 全部归 HIGH（10 秒回写）：这些项直接决定热点/网络的转发路径与限速，
        // 一旦被 ROM 改回默认（尤其 tether_offload_disabled=1 会切成 CPU 软转发），
        // 体感立刻掉速，容忍不了 30 秒的空窗。
        for ((key, value) in mapOf(
            "data_saver_mode" to "0", "mobile_data_always_on" to "1",
            "wifi_scan_throttle_enabled" to "0", "soft_ap_timeout_enabled" to "0",
            "tether_offload_disabled" to "0", "soft_ap_wifi6_state" to "1"
        )) {
            // 已登记且期望值未变 -> 跳过。
            //
            // SettingsLock.set() 会「登记 + 立即写一次」，而本函数现在每轮 tick 都跑。
            // 若不做这层判断，每 10 秒会白白 fork 6 次 shell（settings put），
            // 而回写本身已由 SettingsLock.tick() 按 tier 节流驱动。
            // 这里只在「首次登记」或「期望值变化」时才 set。
            if (SettingsLock.wanted(SettingsLock.NS.GLOBAL, key) == value) continue
            runCatching {
                SettingsLock.set(
                    SettingsLock.NS.GLOBAL, key, value,
                    tier = SettingsLock.Tier.HIGH,
                )
            }
        }
    }

    private fun applyProperties() {
        val values = mapOf(
            "persist.vendor.wifi.power_save" to "0",
            "persist.vendor.qcacld.powersave" to "0",
            "wifi.supplicant_scan_interval" to "120"
        )
        for ((key, value) in values) applyProperty(key, value)
    }

    private fun syncTcpBuffersFromDevice() {
        val context = ctx.androidContext ?: return
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val network = runCatching { manager.activeNetwork }.getOrNull() ?: return
        val capabilities = runCatching { manager.getNetworkCapabilities(network) }.getOrNull() ?: return
        val link = runCatching { manager.getLinkProperties(network) }.getOrNull() ?: return
        val value = runCatching {
            link.javaClass.getMethod("getTcpBufferSizes").invoke(link) as? String
        }.getOrNull() ?: return
        if (!validTcpBuffers(value)) return
        val suffix = when {
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> mobileBufferKey(context)
            else -> null
        } ?: return
        applyProperty("net.tcp.buffersize.$suffix", value)
    }

    private fun mobileBufferKey(context: Context): String? {
        val telephony = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return null
        return when (runCatching { telephony.dataNetworkType }.getOrNull()) {
            TelephonyManager.NETWORK_TYPE_LTE -> "lte"
            TelephonyManager.NETWORK_TYPE_NR -> "nr"
            TelephonyManager.NETWORK_TYPE_UMTS -> "umts"
            TelephonyManager.NETWORK_TYPE_HSPA, TelephonyManager.NETWORK_TYPE_HSPAP -> "hspa"
            TelephonyManager.NETWORK_TYPE_HSUPA -> "hsupa"
            TelephonyManager.NETWORK_TYPE_CDMA -> "cdma"
            TelephonyManager.NETWORK_TYPE_EVDO_0, TelephonyManager.NETWORK_TYPE_EVDO_A,
                TelephonyManager.NETWORK_TYPE_EVDO_B -> "evdo"
            else -> null
        }
    }

    private fun validTcpBuffers(value: String): Boolean {
        val numbers = value.split(',').map { it.trim().toLongOrNull() ?: return false }
        return numbers.size == 6 && numbers.all { it in 1..1_073_741_824L } &&
            numbers[0] <= numbers[1] && numbers[1] <= numbers[2] &&
            numbers[3] <= numbers[4] && numbers[4] <= numbers[5]
    }

    private fun applyProperty(key: String, value: String) {
        val old = getProp(key) ?: return
        if (old != value && setProp(key, value)) {
            originalProps.putIfAbsent(key, old)
            ownedProps[key] = value
        }
    }

    private fun getProp(key: String): String? = runCatching {
        val cls = Class.forName("android.os.SystemProperties")
        cls.getMethod("get", String::class.java).invoke(null, key) as String
    }.getOrNull()

    private fun setProp(key: String, value: String): Boolean = runCatching {
        val cls = Class.forName("android.os.SystemProperties")
        cls.getMethod("set", String::class.java, String::class.java).invoke(null, key, value)
        getProp(key) == value
    }.getOrDefault(false)

    // ===== 网络满速守护 =====

    /** 扫描 cooling_device，按 type 精确匹配白名单。 */
    private fun resolveCoolingDevices(): List<Pair<String, File>> {
        val root = File("/sys/class/thermal")
        val dirs = root.listFiles { f -> f.isDirectory && f.name.startsWith("cooling_device") } ?: return emptyList()
        val result = ArrayList<Pair<String, File>>()
        for (dir in dirs) {
            val type = read(File(dir, "type")) ?: continue
            if (type !in coolingWhitelist) continue
            result.add(type to File(dir, "cur_state"))
        }
        return result
    }

    /** 把网络降温档压回 0；已是 0 则不重复写。 */
    private fun clampCooling(devices: List<Pair<String, File>>) {
        for ((type, state) in devices) {
            val current = read(state) ?: continue
            if (current == "0") continue
            if (writeSysfs(state, "0") && clearedOnce.add(type)) {
                Logger.i(name, "已解除网络降温档: $type $current -> 0")
            }
        }
    }

    /** 只有 up/unknown 状态且名字像热点下行的接口才参与。 */
    private fun tetherInterfaces(): List<String> {
        val net = File("/sys/class/net")
        val names = net.list()?.toList() ?: return emptyList()
        return names.filter { name ->
            (name.startsWith("wlan") || name.startsWith("ap_br_") ||
                name.startsWith("softap") || name.startsWith("swlan")) && run {
                val state = read(File(net, "$name/operstate"))
                state == "up" || state == "unknown"
            }
        }
    }

    /**
     * 清除热点下行接口上的异常 htb 限速。
     * 抬速率而不删 qdisc，保留 netd 拓扑；记录原值供 onStop 还原。
     */
    private fun clearTetherThrottle(ifaces: List<String>) {
        for (iface in ifaces) {
            val qdiscLine = directCommand("/system/bin/tc", "qdisc", "show", "dev", iface).second
                .lineSequence().firstOrNull().orEmpty()
            if (!qdiscLine.contains("htb")) continue

            val rateKbit = parseRootHtbRateKbit(
                directCommand("/system/bin/tc", "class", "show", "dev", iface).second
            ) ?: continue
            if (rateKbit > lowRateThresholdKbit) continue

            val raised = directCommand("/system/bin/tc", "class", "change", "dev", iface,
                "parent", "1:", "classid", "1:1", "htb", "rate", RAISE_RATE, "ceil", RAISE_RATE)
            if (originalRate.putIfAbsent(iface, formatRate(rateKbit)) == null) {
                Logger.i(name, "检测到 $iface 被 htb 限速 ${rateKbit / 1000}Mbit，抬到 $RAISE_RATE（${if (raised.first) "ok" else raised.second.take(60)}）")
            }

            val verify = parseRootHtbRateKbit(
                directCommand("/system/bin/tc", "class", "show", "dev", iface).second
            )
            if (verify != null && verify > lowRateThresholdKbit && clearedOnce.add("cleared:$iface")) {
                Logger.i(name, "$iface 限速已抬升至 ${verify / 1000}Mbit")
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

    /** Kbit 数值还原成 tc 可接受的速率串。 */
    private fun formatRate(kbit: Long): String = when {
        kbit >= 1_000_000L && kbit % 1_000_000L == 0L -> "${kbit / 1_000_000L}Gbit"
        kbit >= 1_000L && kbit % 1_000L == 0L -> "${kbit / 1_000L}Mbit"
        else -> "${kbit}Kbit"
    }

    /** sysfs 写入并回读校验。 */
    private fun writeSysfs(file: File, value: String): Boolean = runCatching {
        file.outputStream().use { it.write(value.toByteArray(Charsets.UTF_8)) }
        read(file) == value
    }.getOrDefault(false)

    /** 校正所有队列的 RPS/XPS 亲和与 flow 计数；值不对才写。 */
    private fun applyQueueAffinity(interfaces: List<File>) {
        val mask = fullCpuMask()
        for (iface in interfaces) {
            for (queue in File(iface, "queues").listFiles().orEmpty()) {
                writeIfChanged(File(queue, "rps_cpus"), mask)
                if (!iface.name.contains("ipa")) writeIfChanged(File(queue, "xps_cpus"), mask)
                writeIfChanged(File(queue, "rps_flow_cnt"), "4096")
            }
        }
    }

    /** 在线 CPU 的全位图掩码（如 8 核 -> "ff"）。 */
    /** 在线 CPU 的全位图掩码（委托 SystemCapabilities，避免本地重复实现）。 */
    private fun fullCpuMask(): String = SystemCapabilities.fullCpuMask()

    private fun cpuMask(cpus: List<Int>): String {
        val words = IntArray((cpus.maxOrNull() ?: 0) / 32 + 1)
        for (cpu in cpus) if (cpu >= 0) words[cpu / 32] = words[cpu / 32] or (1 shl (cpu % 32))
        return words.reversed().joinToString(",") { Integer.toUnsignedString(it, 16) }
    }

    private fun read(file: File): String? = runCatching { if (file.isFile) file.readText().trim() else null }.getOrNull()

    private fun writeIfChanged(file: File, value: String): Boolean {
        val before = read(file) ?: return false
        if (before == value) return true
        if (!writeRaw(file, value)) return false
        originalFiles.putIfAbsent(file.path, before)
        ownedFiles[file.path] = value
        return true
    }

    private fun writeRaw(file: File, value: String): Boolean = runCatching {
        file.outputStream().use { it.write(value.toByteArray(Charsets.UTF_8)) }
        true
    }.getOrDefault(false)

    private fun directCommand(vararg args: String): Pair<Boolean, String> = runCatching {
        val process = ProcessBuilder(*args).redirectErrorStream(true).start()
        if (!process.waitFor(2, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            false to ""
        } else {
            val result = process.inputStream.bufferedReader().use { it.readText().take(4096) }
            (process.exitValue() == 0) to result
        }
    }.getOrDefault(false to "")

    private companion object {
        /** 抬升后的根类速率：远高于无线实际上限。 */
        const val RAISE_RATE = "10Gbit"
    }
}
