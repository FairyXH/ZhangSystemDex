package io.github.fairyxh.zhangsystemdex.core

import java.io.File

/**
 * 系统能力的动态探测与推导。
 *
 * 设计原则（用户明确要求）：**不把数字写死在代码里**。
 * 所有可调参数的取值都必须从当前系统的实际状态推导，否则换机后直接失效或写坏。
 *
 * 三类推导来源：
 *  1. 现有运行时值：以系统自身的当前值为基准逐步抬升，而不是凭空设一个固定数；
 *  2. 硬件规模：内存总量 / 在线 CPU 数 / 队列数，用规模推算合理上限；
 *  3. 节点存在性：任何路径先探测再使用，不存在即跳过（换 SoC 也能跑）。
 */
object SystemCapabilities {


    /** /proc/meminfo 的 MemTotal（字节）。读不到时返回 0。 */
    fun totalMemoryBytes(): Long {
        val text = runCatching { File("/proc/meminfo").readText() }.getOrNull() ?: return 0
        for (line in text.lineSequence()) {
            if (!line.startsWith("MemTotal:")) continue
            val kb = line.substringAfter(':').trim().substringBefore(' ').toLongOrNull() ?: return 0
            return kb * 1024L
        }
        return 0
    }

    /** 在线 CPU 编号列表（支持 "0-7" / "0-3,6-7" 形式）。 */
    fun onlineCpus(): List<Int> {
        val text = runCatching { File("/sys/devices/system/cpu/online").readText() }.getOrNull()?.trim()
        if (!text.isNullOrEmpty()) {
            val result = ArrayList<Int>()
            for (part in text.split(',')) {
                val seg = part.trim()
                if (seg.isEmpty()) continue
                if (seg.contains('-')) {
                    val pieces = seg.split('-', limit = 2)
                    val from = pieces.getOrNull(0)?.toIntOrNull() ?: continue
                    val to = pieces.getOrNull(1)?.toIntOrNull() ?: continue
                    for (i in from..to) result.add(i)
                } else {
                    seg.toIntOrNull()?.let { result.add(it) }
                }
            }
            if (result.isNotEmpty()) return result.sorted()
        }
        return File("/sys/devices/system/cpu")
            .listFiles { f -> f.isDirectory && f.name.length > 3 && f.name.startsWith("cpu") && f.name.substring(3).all { ch -> ch in '0'..'9' } }
            ?.mapNotNull { it.name.removePrefix("cpu").toIntOrNull() }
            ?.sorted().orEmpty()
    }

    /** CPU 编号列表转 cpumask 十六进制串（如 [0..7] -> "ff"）。 */
    fun cpuMask(cpus: List<Int>): String {
        if (cpus.isEmpty()) return "0"
        val words = IntArray((cpus.maxOrNull() ?: 0) / 32 + 1)
        for (cpu in cpus) if (cpu >= 0) words[cpu / 32] = words[cpu / 32] or (1 shl (cpu % 32))
        return words.reversed().joinToString(",") { Integer.toUnsignedString(it, 16) }
    }

    /** 全部在线 CPU 的掩码。 */
    fun fullCpuMask(): String = cpuMask(onlineCpus())

    /** 现有的 cpufreq policy 目录（可能是 policy0/policy4/policy7，不一定连续）。 */
    fun cpufreqPolicies(): List<File> =
        File("/sys/devices/system/cpu/cpufreq")
            .listFiles { f -> f.isDirectory && f.name.startsWith("policy") }
            ?.sortedBy { it.name.removePrefix("policy").toIntOrNull() ?: 0 }
            ?.toList().orEmpty()

    /** 某个 policy 支持的全部频率（升序）。 */
    fun availableFrequencies(policy: File): List<Long> {
        val raw = runCatching { File(policy, "scaling_available_frequencies").readText() }
            .getOrNull()?.trim() ?: return emptyList()
        if (raw.isEmpty()) return emptyList()
        return raw.split(' ', '\t', '\n', '\r')
            .mapNotNull { it.toLongOrNull() }
            .sorted()
    }

    /** 某个 policy 的硬件最高频率。 */
    fun cpuinfoMaxFreq(policy: File): Long? =
        runCatching { File(policy, "cpuinfo_max_freq").readText() }.getOrNull()?.trim()?.toLongOrNull()

    /** 某个 policy 的硬件最低频率。 */
    fun cpuinfoMinFreq(policy: File): Long? =
        runCatching { File(policy, "cpuinfo_min_freq").readText() }.getOrNull()?.trim()?.toLongOrNull()

    /** 读取整型 sysfs/proc 值。 */
    fun readLong(path: String): Long? =
        runCatching { File(path).readText() }.getOrNull()?.trim()?.toLongOrNull()

    /** 读取字符串 sysfs/proc 值。 */
    fun readText(path: String): String? =
        runCatching { File(path).readText() }.getOrNull()?.trim()

    /**
     * GPU 设备目录自动探测。
     * 高通走 /sys/class/kgsl/kgsl-3d0，其他平台可能没有；不存在则返回 null。
     */
    fun gpuDeviceDir(): File? {
        val dirs = File("/sys/class/kgsl")
            .listFiles { f -> f.isDirectory && f.name.startsWith("kgsl-3d") }
        return dirs?.minByOrNull { it.name }
            ?: File("/sys/class/kgsl/kgsl-3d0").takeIf { it.isDirectory }
    }

    /**
     * 把字节数换算成合理的“内存占比上限”，并夹到系统允许的范围内。
     * 用于 socket buffer 这类需要按设备内存规模伸缩的参数。
     */
    fun scaleByMemory(fraction: Double, floorBytes: Long, ceilingBytes: Long): Long {
        val total = totalMemoryBytes()
        if (total <= 0) return floorBytes
        return (total * fraction).toLong().coerceIn(floorBytes, ceilingBytes)
    }
}
