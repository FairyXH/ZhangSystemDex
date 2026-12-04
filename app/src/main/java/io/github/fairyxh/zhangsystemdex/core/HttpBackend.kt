package io.github.fairyxh.zhangsystemdex.core

import io.github.fairyxh.zhangsystemdex.core.rubbish.JsonBuilder
import io.github.fairyxh.zhangsystemdex.core.rubbish.OnlineRuleStore
import io.github.fairyxh.zhangsystemdex.core.rubbish.RubbishCleaner
import io.github.fairyxh.zhangsystemdex.core.rubbish.RubbishGuard
import io.github.fairyxh.zhangsystemdex.core.rubbish.RubbishProgress
import io.github.fairyxh.zhangsystemdex.core.rubbish.RuleDoc
import io.github.fairyxh.zhangsystemdex.core.rubbish.RuleDocCodec
import io.github.fairyxh.zhangsystemdex.core.rubbish.UserGuardRules
import io.github.fairyxh.zhangsystemdex.modules.IncidentWatchModule
import io.github.fairyxh.zhangsystemdex.modules.OnlineRuleModule
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Local HTTP backend for the module WebUI.
 *
 * Design goal (user requirement): Main.dex hosts ALL data reads/writes and the
 * WebUI only renders. The daemon binds a TCP server to 127.0.0.1 ONLY (never on
 * an external interface), on a FIXED port declared in config.conf (`http_port`).
 *
 * Every endpoint returns JSON (UTF-8) and adds permissive CORS headers so the
 * page also works when opened as a local file (file:// origin) inside any
 * WebView, independent of the host JS bridge (KSU.exec / window.$), which is
 * what previously made the UI hang forever on "加载中…".
 *
 * This server is intentionally tiny and dependency-free: a single accept loop
 * on its own thread, one request per connection, no keep-alive. It is a control
 * plane for the module's own config, not a general purpose web server.
 */
class HttpBackend(
    ctx: DexContext,
    private val port: Int,
) : DaemonLoop(ctx, 1000L, pauseAware = false) {

    override val name: String = "HttpBackend"

    private var server: ServerSocket? = null

    /** Dedicated accept thread: the periodic DaemonLoop tick is far too slow for
     *  HTTP (1 request/second). We run our own blocking accept loop so the WebUI
     *  is snappy, and hand each connection to a short-lived worker thread so one
     *  slow request (e.g. a big rubbish scan) never blocks the others. */
    /** 当前活跃的 HTTP 连接线程数（用于并发上限软限流）。 */
    private val activeConns = java.util.concurrent.atomic.AtomicInteger(0)
    /** 因并发超限被拒绝的连接累计数（限频告警用）。 */
    @Volatile private var connRejects = 0L

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    private var boundPort: Int = port

    /** The port actually bound (useful when `port` is 0 -> ephemeral). */
    fun activePort(): Int = boundPort

    override fun onStart() {
        try {
            // Bind to loopback only: never reachable from Wi-Fi/mobile network.
            val ss = ServerSocket(port, 128, InetAddress.getByName("127.0.0.1"))
            ss.soTimeout = 1000
            server = ss
            boundPort = ss.localPort
            Logger.i(name, "HTTP 后端已监听 http://127.0.0.1:$boundPort （仅回环）")
            startAcceptLoop(ss)
        } catch (t: Throwable) {
            Logger.e(name, "HTTP 后端监听失败（端口 $port）", t)
        }
    }

    private fun startAcceptLoop(ss: ServerSocket) {
        if (acceptThread != null) return
        val t = Thread({
            while (server === ss && !ss.isClosed) {
                val sock = try {
                    ss.accept()
                } catch (_: java.net.SocketTimeoutException) {
                    continue
                } catch (_: Throwable) {
                    break
                }
                // One short-lived thread per connection: concurrent + non-blocking.
                //
                // ⚠ 必须有并发上限：每连接一线程且 soTimeout=10s，若无上限，
                //   异常客户端（大量慢连接/重连风暴）会堆积成百上千个线程，
                //   每个线程至少 1MB 栈，在可用内存常年吃紧的设备上会直接拖垮 daemon。
                //   这里用「活跃连接计数」做软限流：超额时直接拒绝并关闭连接，
                //   既不排队（不占内存）、也不阻塞 accept 循环。
                if (activeConns.get() >= MAX_CONNS) {
                    connRejects++
                    if (connRejects % 50 == 1L) {
                        Logger.w(name, "并发连接已达上限 $MAX_CONNS，拒绝新连接（累计 $connRejects）")
                    }
                    try { sock.close() } catch (_: Throwable) {}
                    continue
                }
                activeConns.incrementAndGet()
                Thread({
                    try {
                        handle(sock)
                    } catch (e: Throwable) {
                        Logger.w(name, "处理请求失败: ${e.message}")
                    } finally {
                        try { sock.close() } catch (_: Throwable) {}
                        activeConns.decrementAndGet()
                    }
                }, "HttpConn").apply { isDaemon = true }.start()
            }
        }, "HttpAccept")
        t.isDaemon = true
        acceptThread = t
        t.start()
    }

    override fun onStop() {
        try { server?.close() } catch (_: Throwable) {}
        server = null
        acceptThread = null
        Logger.i(name, "HTTP 后端已停止")
    }

    override fun tick() {
        // No-op: accept is handled by the dedicated accept thread started in
        // onStart(). The DaemonLoop tick only exists because the base class
        // requires it. (Previously this single accept() per 1000ms tick made the
        // WebUI take ~1s per request -> "保存很慢很卡".)
        if (server == null) onStart()
    }

    // ------------------------------------------------------------------
    // Request handling
    // ------------------------------------------------------------------

    companion object {
        /** POST 请求体上限（字节）。本服务的写接口只收配置/规则文本，2MB 足够。 */
        private const val MAX_BODY_BYTES = 2 * 1024 * 1024

        /**
         * 同时处理的 HTTP 连接数上限。
         *
         * WebUI 正常交互只有个位数并发；16 足够覆盖「多个页面同时拉数据」，
         * 又能把线程堆积牢牢压住（16 线程 × ~1MB 栈 ≈ 16MB，可接受）。
         */
        private const val MAX_CONNS = 16

        /** `/api/read` 单文件上限（字节）。读接口只面向配置文件/规则文本。 */
        private const val MAX_READ_FILE_BYTES = 1L * 1024L * 1024L
    }

    private fun handle(sock: Socket) {
        sock.soTimeout = 10000
        val input: InputStream = BufferedInputStream(sock.getInputStream())
        val out: OutputStream = sock.getOutputStream()

        val requestLine = readLine(input) ?: return
        val parts = requestLine.split(" ")
        if (parts.size < 2) return
        val method = parts[0].uppercase()
        val rawTarget = parts[1]
        Logger.i(name, "请求 $method $rawTarget")

        // Read headers, tracking Content-Length for POST bodies.
        var contentLength = 0
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            val idx = line.indexOf(':')
            if (idx > 0) {
                val hk = line.substring(0, idx).trim().lowercase()
                val hv = line.substring(idx + 1).trim()
                if (hk == "content-length") contentLength = hv.toIntOrNull() ?: 0
            }
        }

        val body = if (method == "POST" && contentLength > 0) {
            // 请求体大小上限：防止异常/恶意 Content-Length 直接分配巨量内存。
            // daemon 堆上限 512MB、设备可用内存常年吃紧，一次超大分配就可能被 LMK 杀掉。
            if (contentLength > MAX_BODY_BYTES) {
                Logger.w(name, "请求体过大已拒绝: $contentLength > $MAX_BODY_BYTES")
                try { respond(out, 413, jsonError("请求体过大")) } catch (_: Throwable) {}
                return
            }
            val buf = ByteArray(contentLength)
            var read = 0
            while (read < contentLength) {
                val n = input.read(buf, read, contentLength - read)
                if (n < 0) break
                read += n
            }
            String(buf, 0, read, StandardCharsets.UTF_8)
        } else ""

        // Split path and query string.
        val qIdx = rawTarget.indexOf('?')
        val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
        val query = if (qIdx >= 0) parseQuery(rawTarget.substring(qIdx + 1)) else emptyMap()

        val result: String = try {
            // CORS preflight: Chromium sends OPTIONS before a POST that carries
            // Content-Type: application/json. Answer it directly with 2xx and the
            // full CORS header set (no JSON error body) so the follow-up POST is
            // allowed. Previously OPTIONS fell through to route() -> jsonError,
            // which still returned HTTP 200 and looked fine in curl, but some
            // WebView builds reject a preflight whose body/headers look wrong.
            if (method == "OPTIONS") "" else route(method, path, query, body)
        } catch (t: Throwable) {
            Logger.e(name, "路由异常 $path", t)
            jsonError("内部错误: ${t.message}")
        }
        respond(out, 200, result)
    }

    private fun route(
        method: String,
        path: String,
        query: Map<String, String>,
        body: String,
    ): String {
        return when (path) {
            "/", "/index.html" -> jsonOk("\"zhangsystemdex-http\"")
            "/api/ping" -> jsonOk("\"pong\"")
            "/api/paths" -> apiPaths()
            "/api/read" -> apiRead(query)
            "/api/write" -> apiWrite(method, body)
            "/api/bglist/read" -> apiReadFile(File(ctx.config.rootDir, "power_bg_stop_list.conf"))
            "/api/bglist/write" -> apiWriteFile(method, body, File(ctx.config.rootDir, "power_bg_stop_list.conf"))
            "/api/powerstatus" -> apiPowerStatus()
            // ===== 实时总览（概览页数据源，聚合模块/清理/省电/系统）=====
            "/api/overview" -> apiOverview()
            "/api/switch/set" -> apiSwitchSet(method, body)
            "/api/reload" -> apiReload()
            "/api/diag" -> apiDiag(method, body)
            // ===== 免重启在线更新（OTA）=====
            "/api/ota/status" -> apiOtaStatus()
            "/api/ota/update" -> apiOtaUpdate(method)
            // ===== 垃圾清理 =====
            "/api/rubbish/rules" -> apiRubbishRules()
            "/api/rubbish/scan" -> apiRubbishScanStart(method, body, dryRun = true)
            "/api/rubbish/clean" -> apiRubbishScanStart(method, body, dryRun = false)
            "/api/rubbish/progress" -> apiRubbishProgress()
            "/api/rubbish/result" -> apiRubbishResult()
            "/api/rubbish/preview" -> apiRubbishPreview(method, body)
            "/api/rubbish/status" -> apiRubbishStatus()
            "/api/rubbish/history" -> apiRubbishHistory(query)
            "/api/rubbish/guard/read" -> apiRubbishGuardRead()
            "/api/rubbish/guard/write" -> apiRubbishGuardWrite(method, body)
            // ===== 在线规则（多源直链 + 定期拉取）=====
            "/api/rules/online/list" -> apiOnlineList()
            "/api/rules/online/add" -> apiOnlineAdd(method, body)
            "/api/rules/online/update" -> apiOnlineUpdate(method, body)
            "/api/rules/online/remove" -> apiOnlineRemove(method, body)
            "/api/rules/online/fetch" -> apiOnlineFetch(method, body)
            "/api/rules/online/content" -> apiOnlineContent(query)
            // ===== 规则编辑器（校验/导入/导出/用户规则）=====
            "/api/rules/validate" -> apiRulesValidate(method, body)
            "/api/rules/user/get" -> apiUserRulesGet()
            "/api/rules/user/set" -> apiUserRulesSet(method, body)
            "/api/rules/user/export" -> apiRulesExport()
            "/api/rules/import" -> apiRulesImport(method, body)
            // ===== OOM 保护名单 =====
            "/api/oom/read" -> apiOomRead()
            "/api/oom/write" -> apiOomWrite(method, body)
            "/api/oom/status" -> apiOomStatus()
            "/api/oom/apps" -> apiOomApps()
            // ===== 权限保活（通知使用权 / 无障碍服务）=====
            "/api/keepalive/get" -> apiKeepAliveGet(query)
            "/api/keepalive/set" -> apiKeepAliveSet(method, body)
            "/api/keepalive/apps" -> apiKeepAliveApps(query)
            // ===== 模块内置应用（system/app/，默认保活不听配置）=====
            "/api/builtin/apps" -> apiBuiltinApps()
            "/api/builtin/status" -> apiBuiltinStatus()
            "/api/builtin/guard/get" -> apiBuiltinGuardGet()
            "/api/builtin/guard/set" -> apiBuiltinGuardSet(method, body)
            // ===== Shizuku 守护（保活 + 防检测）=====
            "/api/shizuku/status" -> apiShizukuStatus()
            // 事故哨兵：读取后台采集的 watchdog/崩溃/软重启记录（纯文件，零 shell）。
            "/api/guard/alerts" -> apiGuardAlerts(query)
            "/api/shizuku/residue" -> apiShizukuResidue()
            "/api/hmspush/status" -> apiHmspushStatus()
            "/api/hmspush/sync" -> apiHmspushSync(method)
            "/api/hmspush/whitelist/get" -> apiHmspushWhitelistGet()
            "/api/hmspush/whitelist/set" -> apiHmspushWhitelistSet(method, body)
            "/api/hmspush/removed/clear" -> apiHmspushRemovedClear(method)
            "/api/hmspush/removed/restore" -> apiHmspushRemovedRestore(method, body)
            // ===== 自读自检 =====
            "/api/selftest" -> apiSelfTest(method, query)
            "/api/selftest/run" -> apiSelfTestRun(method)
            "/api/tricky/status" -> apiTrickyStatus()
            "/api/tricky/sync" -> apiTrickySync(method)
            else -> jsonError("未知接口: $path")
        }
    }

    // ------------------------------------------------------------------
    // Endpoints
    // ------------------------------------------------------------------

    /**
     * 内置应用清单的「运行期真源」目录（即 `<模块>/system/app`）。
     *
     * 优先**已安装模块** `/data/adb/modules/Zhang/system/app`；仅当它不存在时
     * 才退回到 `ctx.modDir`（免重启更新时 daemon 可能由母版目录启动）。
     * 母版只是发布副本，不作为运行期真源。
     */
    private fun builtinRoot(): File =
        BuiltinApps.effectiveRoot(File(ctx.config.rootDir), ctx.modDir)

    /** 内置应用的**模块根目录**（`.../Zhang`），`BuiltinApps.packages` 期望此层级。 */
    private fun builtinModuleDir(): String =
        BuiltinApps.effectiveModuleDir(File(ctx.config.rootDir), ctx.modDir)

    /** 内置应用包名（真源同上）。 */
    private fun builtinPackages(): List<String> =
        BuiltinApps.packages(builtinModuleDir())

    /** Page bootstrap: absolute paths + fixed port, so the UI need not shell out. */
    private fun apiPaths(): String {
        val root = ctx.config.rootDir
        val mod = ctx.modDir
        val body = StringBuilder()
        body.append("{")
        body.append("\"ok\":true,")
        body.append("\"rootDir\":").append(q(root)).append(',')
        body.append("\"modDir\":").append(q(mod)).append(',')
        body.append("\"switchesFile\":").append(q("$root/switches.conf")).append(',')
        body.append("\"configFile\":").append(q("$mod/config.conf")).append(',')
        body.append("\"bgListFile\":").append(q("$root/power_bg_stop_list.conf")).append(',')
        body.append("\"port\":").append(boundPort).append(',')
        body.append("\"pid\":").append(android.os.Process.myPid())
        body.append("}")
        return jsonRaw(body.toString())
    }

    /** Read switches.conf (or any file under an allow-listed base) as text. */
    private fun apiRead(query: Map<String, String>): String {
        val target = query["path"]?.takeIf { it.isNotBlank() }
            ?: return apiReadFile(File(ctx.config.rootDir, "switches.conf"))
        return apiReadFile(File(target))
    }

    private fun apiReadFile(f: File): String {
        val safe = guard(f)
        if (safe != null) return safe
        if (!f.exists() || !f.isFile) {
            return jsonRaw("{\"ok\":false,\"code\":1,\"content\":\"\",\"message\":\"文件不存在\"}")
        }
        // 大文件保护：readText + StringBuilder + JSON 转义串会同时驻留约 3 份内存。
        // daemon 堆上限 512MB、设备可用内存常年吃紧，这里对超大文件直接拒绝，
        // 避免 WebUI 误点某个大文件就把 daemon 抬到 OOM 边缘。
        if (f.length() > MAX_READ_FILE_BYTES) {
            return jsonError("文件过大（${f.length()} 字节 > 上限 ${MAX_READ_FILE_BYTES}），请在终端查看")
        }
        val text = try {
            f.readText(Charsets.UTF_8)
        } catch (t: Throwable) {
            return jsonError("读取失败: ${t.message}")
        }
        val body = StringBuilder()
        body.append("{\"ok\":true,\"code\":0,\"path\":").append(q(f.absolutePath))
        body.append(",\"size\":").append(f.length())
        body.append(",\"content\":").append(q(text)).append("}")
        return jsonRaw(body.toString())
    }

    /** Write switches.conf / bg list atomically (temp + rename), mirroring the page's old shell logic. */
    private fun apiWrite(method: String, body: String): String {
        if (method != "POST") return jsonError("需要 POST")
        val obj = MiniJson.parseObject(body) ?: return jsonError("请求体不是 JSON")
        val path = obj["path"]?.takeIf { it.isNotBlank() }
            ?: return jsonError("缺少 path")
        val content = obj["content"] ?: ""
        return apiWriteFile(method, body, File(path))
    }

    private fun apiWriteFile(method: String, body: String, f: File): String {
        if (method != "POST") return jsonError("需要 POST")
        val safe = guard(f)
        if (safe != null) return safe
        // Body may be either {"content": "..."} or a raw text payload.
        val content = if (body.trimStart().startsWith("{")) {
            MiniJson.parseObject(body)?.get("content") ?: ""
        } else body

        return try {
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, f.name + ".http.tmp")
            FileOutputStream(tmp).use { it.write(content.toByteArray(Charsets.UTF_8)) }
            // Atomic replace.
            if (f.exists() && !f.delete()) {
                // fall through; renameTo below may still succeed on same fs
            }
            if (!tmp.renameTo(f)) {
                // Cross-device or failure: copy + delete.
                f.writeText(content, Charsets.UTF_8)
                tmp.delete()
            }
            Logger.i(name, "已写入 ${f.absolutePath} (${content.length} chars)")
            // Main save path writes switches.conf: force an immediate in-memory
            // reload so the daemon picks the change up without waiting for the
            // 60s mtime-gated cycle (which can be skipped due to 1s mtime granularity).
            if (f.name == "switches.conf") {
                try { ctx.config.reloadSwitches() } catch (_: Throwable) {}
            }
            jsonRaw("{\"ok\":true,\"code\":0,\"message\":\"OK\"}")
        } catch (t: Throwable) {
            jsonError("写入失败: ${t.message}")
        }
    }

    /** Toggle a single switch by editing switches.conf in place (line-preserving, last-wins). */
    private fun apiSwitchSet(method: String, body: String): String {
        if (method != "POST") return jsonError("需要 POST")
        val obj = MiniJson.parseObject(body) ?: return jsonError("请求体不是 JSON")
        val key = obj["key"]?.takeIf { it.isNotBlank() } ?: return jsonError("缺少 key")
        val value = obj["value"] ?: ""
        val f = File(ctx.config.rootDir, "switches.conf")
        val safe = guard(f)
        if (safe != null) return safe
        if (!f.exists()) return jsonError("switches.conf 不存在")

        return try {
            val lines = f.readText(Charsets.UTF_8).replace("\r\n", "\n").split("\n").toMutableList()
            // Update the LAST occurrence (matches daemon last-wins semantics).
            var last = -1
            for (i in lines.indices) {
                val p = parseSwitchLine(lines[i]) ?: continue
                if (p.first == key) last = i
            }
            if (last >= 0) {
                val p = parseSwitchLine(lines[last])!!
                val cmt = if (p.second.isNotBlank()) " " + p.second else ""
                lines[last] = "$key=$value$cmt"
            } else {
                lines.add("$key=$value")
            }
            val text = lines.joinToString("\n")
            val tmp = File(f.parentFile, f.name + ".http.tmp")
            tmp.writeText(text, Charsets.UTF_8)
            if (!tmp.renameTo(f)) {
                f.writeText(text, Charsets.UTF_8)
                tmp.delete()
            }
            // Force a synchronous in-memory reload so /api/rubbish/status etc.
            // reflect the change immediately (mtime has 1s granularity on /data/adb).
            ctx.config.reloadSwitches()
            jsonRaw("{\"ok\":true,\"code\":0,\"message\":\"OK\"}")
        } catch (t: Throwable) {
            jsonError("保存失败: ${t.message}")
        }
    }

    /**
     * Battery + power subsystem facts. Two data sources are merged:
     *
     *  1. `dumpsys battery` — the authoritative kernel/HAL battery readings
     *     (level, status, plugged, health, temperature, voltage, current).
     *  2. [io.github.fairyxh.zhangsystemdex.core.power.PowerOptimizer] live
     *     snapshot — whether the optimization subsystem is running, its current
     *     policy level, applied action and fail-open counter.
     *
     * All fields are always present (never omitted) so the WebUI can render a
     * stable grid; unavailable readings are reported as null and the UI shows
     * a placeholder. `ok=false` is only returned when nothing at all could be
     * read.
     */
    private fun apiPowerStatus(): String {
        val bat = readBatteryFacts()
        val opt = io.github.fairyxh.zhangsystemdex.core.power.PowerOptimizer.live()
        val snap = opt?.snapshot()
        val subsystemEnabled = ctx.config.switch("power_optimize_enable")

        val body = StringBuilder()
        body.append("{\"ok\":true")

        // ---- Raw battery facts -------------------------------------------
        body.append(",\"level\":").append(bat.level)
        body.append(",\"scale\":").append(bat.scale)
        body.append(",\"status\":").append(bat.status)
        body.append(",\"plugged\":").append(bat.plugged)
        body.append(",\"health\":").append(bat.health)
        body.append(",\"present\":").append(bat.present)
        body.append(",\"temperature\":").append(bat.temperature)
        body.append(",\"voltage\":").append(bat.voltage)
        body.append(",\"currentNow\":").append(bat.currentNow)

        // Derived / human-meaningful fields.
        body.append(",\"charging\":").append(bat.charging)
        body.append(",\"statusText\":").append(q(bat.statusText))
        body.append(",\"pluggedText\":").append(q(bat.pluggedText))
        body.append(",\"healthText\":").append(q(bat.healthText))
        body.append(",\"levelPercent\":").append(if (bat.level >= 0) bat.level else -1)

        // ---- Subsystem facts ---------------------------------------------
        body.append(",\"subsystemEnabled\":").append(subsystemEnabled)
        body.append(",\"running\":").append(opt != null)
        body.append(",\"eventDriven\":").append(snap?.get("eventDriven") ?: false)
        body.append(",\"screenOn\":").append(snap?.get("screenOn") ?: bat.screenOn)
        body.append(",\"policyLevel\":").append(snap?.get("level") ?: 0)
        body.append(",\"policyLevelText\":").append(q(policyLevelText(snap?.get("level"))))
        body.append(",\"lastAction\":").append(q(snap?.get("lastAction")?.toString() ?: ""))
        body.append(",\"kernelApplied\":").append(snap?.get("kernelApplied") ?: false)
        body.append(",\"hasBgTargets\":").append(snap?.get("hasBgTargets") ?: false)
        body.append(",\"policyAppliedCount\":").append(snap?.get("policyAppliedCount") ?: 0)
        body.append(",\"policyRevertCount\":").append(snap?.get("policyRevertCount") ?: 0)
        body.append(",\"backgroundRestrictCount\":").append(snap?.get("backgroundRestrictCount") ?: 0)
        body.append(",\"lowBatteryEnterCount\":").append(snap?.get("lowBatteryEnterCount") ?: 0)
        body.append(",\"failOpenCount\":").append(snap?.get("failOpenCount") ?: 0)
        body.append(",\"screenOffCount\":").append(snap?.get("screenOffCount") ?: 0)
        body.append(",\"screenOnCount\":").append(snap?.get("screenOnCount") ?: 0)
        body.append(",\"lastTransitionMs\":").append(snap?.get("lastTransitionMs") ?: 0L)

        // Thresholds the policy actually uses (so the UI can explain the level).
        body.append(",\"lowBatteryThreshold\":")
            .append(ctx.config.getString("power_low_battery_threshold", "20").trim().toIntOrNull() ?: 20)
        body.append(",\"timestamp\":").append(System.currentTimeMillis())
        body.append("}")
        return jsonRaw(body.toString())
    }

    // ======================================================================
    // 实时总览（/api/overview）——概览页的单一数据源
    //
    // 目标（用户需求）：概览页要"信息越全面越好、要实时"。本接口把后端
    // 能看到的一切聚合为一份 JSON，供前端每 2 秒轮询一次：
    //   - modules  各功能模块的真实运行状态（线程级 ground-truth）+ 心跳
    //   - power    省电子系统实时快照（策略/计数/最近动作）
    //   - clean    垃圾清理：主开关/规则数/最近一次会话统计/历史累计
    //   - system   电池/屏幕/内存/存储/负载/开机时长/温度/进程数
    //   - backend  daemon 进程、端口、dex 校验、运行时长
    //   - config   配置文件路径与开关总数
    // ======================================================================
    private fun apiOverview(): String {
        val now = System.currentTimeMillis()
        val bat = readBatteryFacts()
        val sb = StringBuilder()
        sb.append("{\"ok\":true")
        sb.append(",\"timestamp\":").append(now)

        // ---------- backend ----------
        val dexFile = File(ctx.config.rootDir, "Main.dex")
        val started = RuntimeRegistry.daemonStartedMs
        sb.append(",\"backend\":{")
        sb.append("\"pid\":").append(ProcessUtils.selfPid())
        sb.append(",\"port\":").append(ctx.config.httpPort)
        sb.append(",\"uptimeMs\":").append(if (started > 0) now - started else 0L)
        sb.append(",\"startedMs\":").append(started)
        sb.append(",\"dexPath\":").append(q(dexFile.path))
        sb.append(",\"dexSize\":").append(if (dexFile.exists()) dexFile.length() else 0L)
        sb.append(",\"dexMd5\":").append(q(md5Of(dexFile)))
        sb.append(",\"configPath\":").append(q(File(ctx.config.rootDir, "switches.conf").path))
        sb.append(",\"moduleDir\":").append(q(RuntimeRegistry.moduleDir.ifEmpty { ctx.modDir }))
        sb.append(",\"configRoot\":").append(q(ctx.config.rootDir))
        sb.append("}")

        // ---------- config ----------
        sb.append(",\"config\":{")
        sb.append("\"switchCount\":").append(ctx.config.allSwitchKeys().size)
        sb.append(",\"logEnabled\":").append(ctx.config.logEnabled)
        sb.append(",\"powersave\":").append(ctx.config.switch("powersave_enable"))
        sb.append("}")

        // ---------- modules ----------
        sb.append(",\"modules\":[")
        var firstM = true
        for ((key, st) in RuntimeRegistry.snapshot()) {
            if (!firstM) sb.append(',')
            firstM = false
            sb.append("{\"key\":").append(q(key))
            sb.append(",\"label\":").append(q(st.label))
            sb.append(",\"desc\":").append(q(st.desc))
            sb.append(",\"enabled\":").append(st.enabled)
            sb.append(",\"running\":").append(st.running)
            sb.append(",\"tickCount\":").append(st.tickCount)
            sb.append(",\"lastTickMs\":").append(st.lastTickMs)
            sb.append(",\"lastTickAgoMs\":").append(if (st.lastTickMs > 0) now - st.lastTickMs else -1L)
            sb.append(",\"lastAction\":").append(q(st.lastAction))
            // counters
            sb.append(",\"counters\":{")
            var firstC = true
            for ((ck, cv) in st.counters.entries.sortedBy { it.key }) {
                if (!firstC) sb.append(',')
                firstC = false
                sb.append(q(ck)).append(':').append(cv)
            }
            sb.append("}")
            // extras (numbers/bools/strings)
            sb.append(",\"extras\":{")
            var firstE = true
            for ((ek, ev) in st.extras.entries.sortedBy { it.key }) {
                if (!firstE) sb.append(',')
                firstE = false
                sb.append(q(ek)).append(':')
                when (ev) {
                    is Boolean -> sb.append(ev)
                    is Number -> sb.append(ev)
                    else -> sb.append(q(ev.toString()))
                }
            }
            sb.append("}")
            sb.append("}")
        }
        sb.append("]")

        // ---------- power ----------
        val opt = io.github.fairyxh.zhangsystemdex.core.power.PowerOptimizer.live()
        val snap = opt?.snapshot()
        sb.append(",\"power\":{")
        sb.append("\"subsystemEnabled\":").append(ctx.config.switch("power_optimize_enable"))
        sb.append(",\"running\":").append(opt != null)
        sb.append(",\"eventDriven\":").append(snap?.get("eventDriven") ?: false)
        sb.append(",\"screenOn\":").append(snap?.get("screenOn") ?: bat.screenOn)
        sb.append(",\"policyLevel\":").append(snap?.get("level") ?: 0)
        sb.append(",\"policyLevelText\":").append(q(policyLevelText(snap?.get("level"))))
        sb.append(",\"kernelApplied\":").append(snap?.get("kernelApplied") ?: false)
        sb.append(",\"hasBgTargets\":").append(snap?.get("hasBgTargets") ?: false)
        sb.append(",\"policyAppliedCount\":").append(snap?.get("policyAppliedCount") ?: 0)
        sb.append(",\"policyRevertCount\":").append(snap?.get("policyRevertCount") ?: 0)
        sb.append(",\"backgroundRestrictCount\":").append(snap?.get("backgroundRestrictCount") ?: 0)
        sb.append(",\"lowBatteryEnterCount\":").append(snap?.get("lowBatteryEnterCount") ?: 0)
        sb.append(",\"failOpenCount\":").append(snap?.get("failOpenCount") ?: 0)
        sb.append(",\"screenOffCount\":").append(snap?.get("screenOffCount") ?: 0)
        sb.append(",\"screenOnCount\":").append(snap?.get("screenOnCount") ?: 0)
        sb.append(",\"lastAction\":").append(q(snap?.get("lastAction")?.toString() ?: ""))
        sb.append(",\"lowBatteryThreshold\":")
            .append(ctx.config.getString("power_low_battery_threshold", "20").trim().toIntOrNull() ?: 20)
        sb.append("}")

        // ---------- clean ----------
        sb.append(",\"clean\":")
        sb.append(cleanOverviewJson(now))

        // ---------- system ----------
        sb.append(",\"system\":")
        sb.append(systemOverviewJson(bat, now))

        sb.append("}")
        return jsonRaw(sb.toString())
    }

    /** Aggregate of everything the clean subsystem can report right now. */
    private fun cleanOverviewJson(now: Long): String {
        val sb = StringBuilder()
        sb.append("{")
        sb.append("\"masterEnabled\":").append(ctx.config.switch("rubbish_clean_enable"))
        sb.append(",\"screenOffOnly\":").append(ctx.config.switch("rubbish_clean_screen_off_only"))
        sb.append(",\"forceWhenRunning\":").append(ctx.config.switch("rubbish_force_when_running"))
        sb.append(",\"bigFileMb\":").append(ctx.config.getString("rubbish_big_file_mb", "100"))
        sb.append(",\"auditLog\":").append(q(RubbishGuard.auditLog().filePath()))
        // Enabled rule count from switches.conf (rubbish_rule_*).
        val ruleKeys = ctx.config.allSwitchKeys().filter { it.startsWith("rubbish_rule_") }
        val enabledRules = ruleKeys.count { ctx.config.switch(it) }
        sb.append(",\"ruleTotal\":").append(ruleKeys.size)
        sb.append(",\"ruleEnabled\":").append(enabledRules)
        // Last session stats recorded by the cleaner (via audit log tail).
        val last = lastCleanSession()
        sb.append(",\"lastSession\":{")
        sb.append("\"files\":").append(last?.first ?: 0)
        sb.append(",\"bytes\":").append(last?.second ?: 0L)
        sb.append(",\"atMs\":").append(last?.third ?: 0L)
        sb.append(",\"agoMs\":").append(if (last != null && last.third > 0) now - last.third else -1L)
        sb.append("}")
        // Live counters pushed by SystemTuningModule (the clean executor).
        val mc = RuntimeRegistry.get("system_tuning")
        sb.append(",\"cleanedFiles\":").append(mc?.counters?.get("cleanFiles") ?: 0L)
        sb.append(",\"cleanedBytes\":").append(mc?.counters?.get("cleanBytes") ?: 0L)
        sb.append(",\"cleanRuns\":").append(mc?.counters?.get("cleanRuns") ?: 0L)
        sb.append(",\"lastCleanAgoMs\":").append(
            (mc?.extras?.get("lastCleanMs") as? Long)?.let { if (it > 0) now - it else -1L } ?: -1L
        )
        sb.append(",\"lastCleanFiles\":").append((mc?.extras?.get("lastCleanFiles") as? Long) ?: 0L)
        sb.append(",\"lastCleanBytes\":").append((mc?.extras?.get("lastCleanBytes") as? Long) ?: 0L)
        // Lifetime totals from the audit log (survive daemon restarts).
        val cum = RubbishGuard.auditLog().cumulative()
        sb.append(",\"totalFiles\":").append(cum.first)
        sb.append(",\"totalBytes\":").append(cum.second)
        sb.append(",\"totalSessions\":").append(cum.third)
        // Recent audit lines (last 8, most recent first).
        sb.append(",\"recent\":[")
        val tail = RubbishGuard.auditLog().tail(8).reversed()
        tail.forEachIndexed { i, l ->
            if (i > 0) sb.append(',')
            sb.append(q(l))
        }
        sb.append("]")
        sb.append("}")
        return sb.toString()
    }

    /** Parse the audit log tail for the last "session" total (files/bytes/time). */
    private fun lastCleanSession(): Triple<Int, Long, Long>? {
        return try {
            val lines = RubbishGuard.auditLog().tail(200)
            for (l in lines.reversed()) {
                // matches:  "[...] 会话结束 ... 文件=N 字节=M" or "cleaned N files, M bytes"
                val f = Regex("(?i)(?:已清理|清理|cleaned|文件|files)[^0-9]{0,8}(\\d+)").find(l)
                val b = Regex("(?i)(?:字节|bytes|B)[^0-9]{0,8}(\\d+)").find(l)
                val t = parseAuditTime(l)
                if (f != null && b != null) {
                    return Triple(f.groupValues[1].toIntOrNull() ?: 0, b.groupValues[1].toLongOrNull() ?: 0L, t)
                }
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun parseAuditTime(line: String): Long = try {
        val m = Regex("(\\d{4})-(\\d{2})-(\\d{2})[ T](\\d{2}):(\\d{2}):(\\d{2})").find(line)
        if (m != null) {
            val cal = java.util.Calendar.getInstance()
            cal.set(
                m.groupValues[1].toInt(), m.groupValues[2].toInt() - 1, m.groupValues[3].toInt(),
                m.groupValues[4].toInt(), m.groupValues[5].toInt(), m.groupValues[6].toInt()
            )
            cal.set(java.util.Calendar.MILLISECOND, 0)
            cal.timeInMillis
        } else 0L
    } catch (_: Throwable) {
        0L
    }

    /** System-wide live facts: battery, memory, storage, load, thermal, uptime. */
    private fun systemOverviewJson(bat: BatteryFacts, now: Long): String {
        val sb = StringBuilder()
        sb.append("{")
        // battery
        sb.append("\"battery\":{")
        sb.append("\"level\":").append(bat.level)
        sb.append(",\"charging\":").append(bat.charging)
        sb.append(",\"statusText\":").append(q(bat.statusText))
        sb.append(",\"pluggedText\":").append(q(bat.pluggedText))
        sb.append(",\"temperature\":").append(bat.temperature)          // raw (0.1 °C)
        sb.append(",\"temperatureC\":").append(fmtTempC(bat.temperature, 10.0)) // normalized °C
        sb.append(",\"voltage\":").append(bat.voltage)
        sb.append(",\"currentNow\":").append(bat.currentNow)
        sb.append(",\"healthText\":").append(q(bat.healthText))
        sb.append("}")
        // screen
        sb.append(",\"screenOn\":").append(bat.screenOn)
        // memory (MemTotal/MemAvailable in kB)
        val mem = readMemInfo()
        sb.append(",\"mem\":{")
        sb.append("\"totalKb\":").append(mem.first)
        sb.append(",\"availKb\":").append(mem.second)
        sb.append(",\"usedKb\":").append(if (mem.first > 0) mem.first - mem.second else 0L)
        sb.append(",\"usedPercent\":").append(
            if (mem.first > 0) ((mem.first - mem.second) * 100 / mem.first).toInt() else -1
        )
        sb.append("}")
        // storage of /data
        val data = File("/data")
        sb.append(",\"storage\":{")
        sb.append("\"dataTotal\":").append(data.totalSpace)
        sb.append(",\"dataFree\":").append(data.usableSpace)
        sb.append("}")
        // load / uptime / processes
        sb.append(",\"load1\":").append(readLoad1())
        sb.append(",\"uptimeMs\":").append(readUptimeMs())
        sb.append(",\"procCount\":").append(ProcessUtils.processCount())
        // thermal: pick the max VALID zone temperature, already normalized to °C.
        sb.append(",\"thermalMaxC\":").append(readThermalMaxC())
        sb.append(",\"thermalZoneCount\":").append(thermalValidZoneCount)
        sb.append("}")
        return sb.toString()
    }

    /**
     * Format a raw temperature reading as normalized °C with 1 decimal, or `-1`
     * when the value is missing/invalid. `divisor` converts from the sensor's
     * unit to °C (e.g. 10.0 for `dumpsys battery` which reports 0.1 °C units).
     *
     * Sentinel handling: `Int.MIN_VALUE` (no reading) and any physically absurd
     * value (outside -40..125 °C) map to -1 so the UI shows "—" instead of a
     * garbage number like 6000 ℃.
     */
    private fun fmtTempC(raw: Int, divisor: Double): String {
        if (raw == Int.MIN_VALUE) return "-1"
        val c = raw / divisor
        if (c < -40.0 || c > 125.0) return "-1"
        return String.format(java.util.Locale.US, "%.1f", c)
    }

    /** Number of thermal zones that contributed a valid temperature. */
    private var thermalValidZoneCount: Int = 0

    /**
     * Max VALID thermal-zone temperature in °C (1 decimal), or -1 if none.
     *
     * Why the filtering: the Linux thermal framework documents the per-zone
     * `temp` file as millidegrees C (0.001 °C), but on this device many zones
     * are NOT temperatures at all and must be ignored:
     *   - `vbat` reports millivolts (e.g. 3986), `pm8550b-ibat-lvl0` reports mA
     *     (e.g. -93), several `bcl-lvl*` report 0;
     *   - `mmw0/1/2` report -273000 (a "no sensor" placeholder).
     * Taking a naive max over all zones produced nonsense (and the frontend's old
     * unit-guessing turned 60000 into "6000 ℃"). We therefore only accept values
     * that convert to a plausible temperature, and also skip zones whose type
     * names are known non-temperature signals.
     */
    private fun readThermalMaxC(): String {
        thermalValidZoneCount = 0
        var maxMilli = Int.MIN_VALUE
        try {
            // /sys/class/thermal and /sys/devices/virtual/thermal expose the SAME
            // zones (they are two sysfs views). Scanning both double-counts them,
            // so pick whichever exists, preferring the class symlink.
            val root = if (File("/sys/class/thermal").isDirectory) File("/sys/class/thermal")
                       else File("/sys/devices/virtual/thermal")
            val children = root.listFiles() ?: return fmtTempC(Int.MIN_VALUE, 1000.0)
            for (c in children) {
                if (!c.name.startsWith("thermal_zone")) continue
                val tf = File(c, "temp")
                if (!tf.exists()) continue
                val v = tf.readText().trim().toIntOrNull() ?: continue
                // Reject placeholders / non-temperature signals.
                if (v <= 0) continue                       // 0 or -273000 placeholders, mV/mA garbage
                // millidegrees: accept 1..150000 → 0.001..150 °C
                if (v > 150000) continue
                val type = try {
                    File(c, "type").readText().trim()
                } catch (_: Throwable) {
                    ""
                }
                if (!isTemperatureZone(type)) continue
                thermalValidZoneCount++
                if (v > maxMilli) maxMilli = v
            }
        } catch (_: Throwable) {
        }
        return fmtTempC(maxMilli, 1000.0)
    }

    /** Heuristic: exclude zone types that are known non-temperature signals. */
    private fun isTemperatureZone(type: String): Boolean {
        val t = type.lowercase()
        // Battery current / voltage rails and charge-level buckets are not temps.
        if (t.contains("ibat") || t.contains("vbat") || t.contains("bcl-lvl")) return false
        if (t.contains("current") || t.contains("voltage")) return false
        return true
    }

    /** Read MemTotal/MemAvailable (kB) from /proc/meminfo. */
    private fun readMemInfo(): Pair<Long, Long> {
        return try {
            var total = -1L
            var avail = -1L
            File("/proc/meminfo").forEachLine { line ->
                when {
                    line.startsWith("MemTotal:") -> total = line.filter { it.isDigit() }.toLongOrNull() ?: -1L
                    line.startsWith("MemAvailable:") -> avail = line.filter { it.isDigit() }.toLongOrNull() ?: -1L
                }
            }
            total to (if (avail >= 0) avail else 0L)
        } catch (_: Throwable) {
            -1L to 0L
        }
    }

    private fun readLoad1(): Double = try {
        File("/proc/loadavg").readText().trim().split(" ").firstOrNull()?.toDoubleOrNull() ?: -1.0
    } catch (_: Throwable) {
        -1.0
    }

    private fun readUptimeMs(): Long = try {
        val secs = File("/proc/uptime").readText().trim().split(" ").firstOrNull()?.toDoubleOrNull() ?: 0.0
        (secs * 1000).toLong()
    } catch (_: Throwable) {
        0L
    }

    /** Parsed subset of `dumpsys battery` plus the screen state. */
    private class BatteryFacts {
        var level: Int = -1
        var scale: Int = -1
        var status: Int = -1
        var plugged: Int = -1
        var health: Int = -1
        var present: Boolean = false
        var temperature: Int = Int.MIN_VALUE   // tenths of a degree C
        var voltage: Int = -1                  // mV
        var currentNow: Int = Int.MIN_VALUE    // µA (signed)
        var charging: Boolean = false
        var screenOn: Boolean = false
        var statusText: String = "未知"
        var pluggedText: String = "未连接"
        var healthText: String = "未知"
    }

    /**
     * Read the battery facts from `dumpsys battery`. The framework sticky
     * intent is not reachable from app_process, so `dumpsys` is the portable
     * source. Every field is best-effort: a missing line leaves the sentinel.
     */
    private fun readBatteryFacts(): BatteryFacts {
        val f = BatteryFacts()
        val out = sysfsBatteryText() ?: ShellExecutor.run("dumpsys battery 2>/dev/null")
        if (out != null) {
            f.level = intField(out, "level", -1)
            f.scale = intField(out, "scale", -1)
            f.status = intField(out, "status", -1)
            f.health = intField(out, "health", -1)
            f.present = boolField(out, "present", false)
            f.voltage = intField(out, "voltage", -1)
            // Temperature: standard AOSP uses `temperature:` (tenths of °C);
            // some OEM builds (OPLUS) expose `PhoneTemp:` as a fallback.
            f.temperature = intField(out, "temperature", Int.MIN_VALUE)
                .let { if (it == Int.MIN_VALUE) intField(out, "PhoneTemp", Int.MIN_VALUE) else it }
            // Current: standard is `current now:`; OPLUS uses `Battery current:`.
            f.currentNow = intField(out, "current now", Int.MIN_VALUE)
                .let { if (it == Int.MIN_VALUE) intField(out, "current_now", Int.MIN_VALUE) else it }
                .let { if (it == Int.MIN_VALUE) intField(out, "Battery current", Int.MIN_VALUE) else it }
            // `plugged:` is absent on some OEM builds; derive it from the
            // per-source power flags instead.
            f.plugged = intField(out, "plugged", Int.MIN_VALUE)
                .let { if (it == Int.MIN_VALUE) derivePlugged(out) else it }
        }
        f.charging = f.status == 2 || f.status == 5 || f.plugged > 0
        f.statusText = statusText(f.status)
        f.pluggedText = pluggedText(f.plugged)
        f.healthText = healthText(f.health)
        f.screenOn = screenOnNow()
        return f
    }

    /**
     * Derive the `plugged` bitmask from OEM `* powered` flags when the standard
     * `plugged:` line is missing. Mirrors BatteryManager's BATTERY_PLUGGED_*.
     */
    private fun derivePlugged(out: String): Int {
        var mask = 0
        if (boolField(out, "AC powered", false)) mask = mask or 0x1
        if (boolField(out, "USB powered", false)) mask = mask or 0x2
        if (boolField(out, "Wireless powered", false)) mask = mask or 0x4
        if (boolField(out, "Dock powered", false)) mask = mask or 0x8
        return mask
    }

    private fun intField(text: String, field: String, def: Int): Int {
        // Allow optional whitespace before the colon (`Battery current : -31`).
        val m = Regex("(?:^|\\n)\\s*" + Regex.escape(field) + "\\s*:\\s*(-?\\d+)").find(text) ?: return def
        return m.groupValues[1].toIntOrNull() ?: def
    }

    private fun boolField(text: String, field: String, def: Boolean): Boolean {
        val m = Regex("(?:^|\\n)\\s*" + Regex.escape(field) + "\\s*:\\s*(true|false)").find(text) ?: return def
        return m.groupValues[1].equals("true", ignoreCase = true)
    }

    private fun screenOnNow(): Boolean =
        try {
            val c = SystemContext.get() ?: return false
            val pm = c.getSystemService(android.content.Context.POWER_SERVICE) as? android.os.PowerManager
                ?: return false
            pm.isInteractive
        } catch (_: Throwable) {
            false
        }

    private fun statusText(s: Int): String = when (s) {
        1 -> "未知"
        2 -> "充电中"
        3 -> "放电中"
        4 -> "未充电"
        5 -> "已充满"
        else -> "未知"
    }

    private fun pluggedText(p: Int): String = when (p) {
        0 -> "未连接"
        1 -> "交流电源"
        2 -> "USB"
        4 -> "无线充电"
        8 -> "Dock"
        else -> if (p > 0) "已连接" else "未连接"
    }

    private fun healthText(h: Int): String = when (h) {
        1 -> "未知"
        2 -> "良好"
        3 -> "过热"
        4 -> "已损坏"
        5 -> "过压"
        6 -> "未指定故障"
        7 -> "过冷"
        else -> "未知"
    }

    /** Map the numeric policy level to a professional label matching PowerPolicyEngine. */
    private fun policyLevelText(level: Any?): String = when ((level as? Number)?.toInt() ?: 0) {
        0 -> "空闲（系统默认）"
        1 -> "息屏省电"
        2 -> "低电量省电"
        3 -> "充电恢复"
        else -> "空闲（系统默认）"
    }

    private fun sysfsBatteryText(): String? {
        val b = sysfsBattery() ?: return null
        val sb = StringBuilder(256)
        sb.append("Current Battery Service state:\n")
        sb.append("  AC powered: ").append(b.ac).append('\n')
        sb.append("  USB powered: ").append(b.usb).append('\n')
        sb.append("  Wireless powered: ").append(b.wireless).append('\n')
        sb.append("  status: ").append(b.status).append('\n')
        sb.append("  health: ").append(b.health).append('\n')
        sb.append("  present: true\n")
        sb.append("  level: ").append(b.level).append('\n')
        sb.append("  scale: 100\n")
        if (b.voltage > 0) sb.append("  voltage: ").append(b.voltage).append('\n')
        if (b.temperature != Int.MIN_VALUE) sb.append("  temperature: ").append(b.temperature).append('\n')
        if (b.current != Int.MIN_VALUE) sb.append("  current now: ").append(b.current).append('\n')
        return sb.toString()
    }

    private class SysfsBattery {
        var level = -1
        var status = 1
        var health = 1
        var voltage = -1
        var temperature = Int.MIN_VALUE
        var current = Int.MIN_VALUE
        var ac = false
        var usb = false
        var wireless = false
    }

    private fun readSysfs(path: String): String? = try {
        val f = File("/sys/class/power_supply/battery", path)
        if (f.exists()) f.readText().trim() else null
    } catch (_: Throwable) {
        null
    }

    private fun readNode(path: String): String? {
        return try {
            val f = File(path)
            if (f.exists()) f.readText().trim() else null
        } catch (e: Throwable) {
            null
        }
    }

    private fun plugState(b: SysfsBattery) {
        var ac = readSysfs("AC_online") == "1"
        var usb = readSysfs("USB_online") == "1"
        var wl = readSysfs("Wireless_online") == "1"
        if (!ac && !usb && !wl) {
            val dirs = File("/sys/class/power_supply").listFiles()
            if (dirs != null) {
                for (d in dirs) {
                    val online = readNode(d.path + "/online")
                    if (online != "1") continue
                    val ty = readNode(d.path + "/type")
                    val tl = ty?.lowercase() ?: ""
                    if (tl == "usb" || tl == "usb_c" || tl == "usb_pd") {
                        usb = true
                    } else if (tl == "ac" || tl == "mains") {
                        ac = true
                    } else if (tl == "wireless") {
                        wl = true
                    } else if (d.name.lowercase().contains("usb")) {
                        usb = true
                    }
                }
            }
        }
        if (!ac && !usb && !wl && b.status == 2) ac = true
        b.ac = ac
        b.usb = usb
        b.wireless = wl
    }

    private fun sysfsBattery(): SysfsBattery? {
        val level = readSysfs("capacity")?.toIntOrNull() ?: return null
        val b = SysfsBattery()
        b.level = level
        val st = readSysfs("status")?.lowercase()
        b.status = when {
            st == null -> 1
            st.startsWith("charging") -> 2
            st.startsWith("discharging") -> 3
            st.startsWith("not charging") -> 4
            st.startsWith("full") -> 5
            else -> 1
        }
        b.health = when (readSysfs("health")?.lowercase()) {
            "good" -> 2
            "overheat" -> 3
            "dead" -> 4
            "over voltage" -> 5
            "failure" -> 7
            "cold" -> 8
            else -> 1
        }
        readSysfs("voltage_now")?.toLongOrNull()?.let { uv ->
            b.voltage = if (uv > 100000L) (uv / 1000L).toInt() else uv.toInt()
        }
        readSysfs("temp")?.toIntOrNull()?.let { b.temperature = it }
        readSysfs("current_now")?.toLongOrNull()?.let { b.current = it.toInt() }
        plugState(b)
        return b
    }

    private fun readBatteryInt(key: String, def: Int): Int {
        // Retained for backwards compatibility with any older caller.
        val out = sysfsBatteryText() ?: ShellExecutor.run("dumpsys battery 2>/dev/null") ?: return def
        val map = mapOf(
            "EXTRA_LEVEL" to "level",
            "EXTRA_STATUS" to "status",
            "EXTRA_PLUGGED" to "plugged",
        )
        val field = map[key] ?: return def
        val m = Regex("$field:\\s*(\\d+)").find(out) ?: return def
        return m.groupValues[1].toIntOrNull() ?: def
    }

    /** Force an immediate switches.conf reload + module resync without waiting 60s. */
    private fun apiReload(): String {
        // Force (not mtime-gated): WebUI writes then reloads within the same second,
        // and /data/adb mtime granularity would otherwise skip the reload.
        ctx.config.reloadSwitches()
        return jsonRaw("{\"ok\":true,\"reloaded\":true}")
    }
    /**
     * Diagnostic sink for the WebUI. The page POSTs small JSON blobs describing
     * client-side events (toggle, error, page-load) so we can see — from the
     * daemon side — what really happens inside the WebView, independent of the
     * `log_enabled` master switch: diagnostics are ALWAYS written to a dedicated
     * `webui_diag.log` so they survive even when normal logging is off.
     */
    private fun apiDiag(method: String, body: String): String {
        if (method != "POST") return jsonError("需要 POST")
        try {
            val line = timestampForDiag() + " " + body.replace("\n", " ")
            val dir = File(ctx.config.rootDir, "log")
            dir.mkdirs()
            File(dir, "webui_diag.log").appendText(line + "\n")
        } catch (_: Throwable) {
        }
        return jsonRaw("{\"ok\":true}")
    }
    private fun timestampForDiag(): String =
        java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US)
            .format(java.util.Date())

    // ------------------------------------------------------------------
    // 免重启在线更新（OTA）
    //
    // 直接把最新 Main.dex / webroot/index.html 写进「已存在的模块目录」并重启
    // daemon 进程即可生效——无需刷 zip、无需重启设备（模块目录在运行时本就可写，
    // daemon 同一时刻只从 /data/adb/Zhang/Main.dex 加载）。
    // ------------------------------------------------------------------
    // 使用 github.com/.../raw/main/（302 跳转到带 cache-busting 的 CDN），
    // 比 raw.githubusercontent.com 更新及时：后者 CDN 缓存可能滞后数分钟~数小时，
    // 会把刚推送的新 dex 误当成旧版本下载回来。
    private val otaRepoRaw = "https://github.com/FairyXH/ZhangSystemDex/raw/main"
    private val otaDexUrl = "$otaRepoRaw/Main.dex"
    private val otaUiUrl = "$otaRepoRaw/app/src/main/assets/webroot/index.html"
    /** modDir 由 ConfigManager 暴露；兜底 /data/adb/modules/Zhang。 */
    private fun modDirFile(): File {
        val p = try { ctx.config.moduleDir } catch (_: Throwable) { null }
        val d = if (p != null) File(p) else null
        return if (d != null && d.exists()) d else File("/data/adb/modules/Zhang")
    }

    /** POSIX single-quote a string for safe use in a `/system/bin/sh -c` command. */
    private fun shq(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    private fun md5Of(f: File): String {
        return try {
            val dig = java.security.MessageDigest.getInstance("MD5")
            f.inputStream().use { ins ->
                val buf = ByteArray(1 shl 16)
                while (true) {
                    val n = ins.read(buf)
                    if (n <= 0) break
                    dig.update(buf, 0, n)
                }
            }
            dig.digest().joinToString("") { "%02x".format(it) }
        } catch (_: Throwable) { "" }
    }

    /** 当前版本状态：本地 dex / UI 的大小与 md5，以及仓库地址。 */
    private fun apiOtaStatus(): String {
        val mod = modDirFile()
        val dex = File(mod, "Main.dex")
        val ui = File(mod, "webroot/index.html")
        val sb = StringBuilder()
        sb.append("{\"ok\":true")
        sb.append(",\"modDir\":").append(quoteJson(mod.absolutePath))
        sb.append(",\"dexPath\":").append(quoteJson(dex.absolutePath))
        sb.append(",\"dexSize\":").append(if (dex.exists()) dex.length() else 0L)
        sb.append(",\"dexMd5\":").append(quoteJson(if (dex.exists()) md5Of(dex) else ""))
        sb.append(",\"uiSize\":").append(if (ui.exists()) ui.length() else 0L)
        sb.append(",\"uiMd5\":").append(quoteJson(if (ui.exists()) md5Of(ui) else ""))
        sb.append(",\"source\":").append(quoteJson(otaDexUrl))
        sb.append(",\"curl\":").append(ShellExecutor.fileExists("/system/bin/curl"))
        sb.append("}")
        return jsonRaw(sb.toString())
    }

    /**
     * 执行免重启更新：
     *  1. 用系统 curl 下载最新 dex + UI 到模块目录旁的临时文件；
     *  2. 校验 dex 魔数（dex\n0xx）与非空；
     *  3. 备份现有文件，原子替换进模块目录，并同步 dex 到 /data/adb/Zhang；
     *  4. 返回结果，随后在后台（分离进程）重启 daemon —— 新 dex/UI 立即生效，
     *     无需刷入 zip、无需重启设备。
     */
    private fun apiOtaUpdate(method: String): String {
        if (method != "POST") return jsonError("需要 POST")
        val mod = modDirFile()
        if (!mod.exists()) return jsonError("模块目录不存在: ${mod.absolutePath}")
        val dex = File(mod, "Main.dex")
        val ui = File(mod, "webroot/index.html")
        val tmpDex = File(mod, "Main.dex.ota.tmp")
        val tmpUi = File(mod, "webroot/index.html.ota.tmp")
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date())
        val backupDir = File(ctx.config.rootDir, "_backup_ota_$stamp")
        val log = StringBuilder()

        fun dl(url: String, out: File): Boolean {
            out.parentFile?.mkdirs()
            // -f: HTTP 错误直接失败；-L 跟随跳转；--max-time 防卡死；重试 2 次。
            val cmd = "/system/bin/curl -fL --connect-timeout 10 --max-time 120 --retry 2 -s -o " +
                    shq(out.absolutePath) + " " + shq(url)
            val code = ShellExecutor.runExit(cmd, 150_000)
            return code == 0 && out.exists() && out.length() > 0
        }

        try {
            // 1. 下载
            if (!dl(otaDexUrl, tmpDex)) {
                tmpDex.delete()
                return jsonError("下载 Main.dex 失败（检查网络/源地址）")
            }
            log.append("dex 下载完成(${tmpDex.length()}B); ")
            val uiOk = dl(otaUiUrl, tmpUi)
            if (uiOk) log.append("UI 下载完成(${tmpUi.length()}B); ") else log.append("UI 下载失败(跳过); ")

            // 2. 校验 dex 魔数：前 4 字节 "dex\n"，第 7 字节 '0'（035/036/037...）
            val magic = ByteArray(8)
            tmpDex.inputStream().use { it.read(magic) }
            val isDex = magic[0] == 'd'.code.toByte() && magic[1] == 'e'.code.toByte() &&
                    magic[2] == 'x'.code.toByte() && magic[3] == '\n'.code.toByte()
            if (!isDex) {
                tmpDex.delete()
                return jsonError("下载内容不是合法 dex（魔数校验失败）")
            }

            // 3. 备份 + 替换
            backupDir.mkdirs()
            if (dex.exists()) dex.copyTo(File(backupDir, "Main.dex"), overwrite = true)
            if (ui.exists()) ui.copyTo(File(backupDir, "index.html"), overwrite = true)

            // dex：写入模块目录（service.sh 重启时会自动同步到配置根 /data/adb/Zhang，
            // 因此这里不再重复写配置根，避免与重启产生写竞态/半截文件）。
            if (!tmpDex.renameTo(dex)) {
                dex.writeBytes(tmpDex.readBytes()); tmpDex.delete()
            }
            runCatching { android.system.Os.chmod(dex.absolutePath, 493) } // 0755

            // UI：写入 webroot
            if (uiOk) {
                if (!tmpUi.renameTo(ui)) {
                    ui.writeBytes(tmpUi.readBytes()); tmpUi.delete()
                }
            } else {
                tmpUi.delete()
            }
            log.append("已写入模块目录并备份到 ${backupDir.name}; ")

            // 4. 后台重启 daemon（完全分离的进程，避免随本次响应/旧 daemon 一起被杀）
            //    关键：把重启逻辑写成临时脚本，用 setsid 在新的会话/进程组中运行，
            //    这样旧 daemon 被 kill（含 pkill）时不会连带杀掉重启脚本；
            //    脚本内 sleep 2 等旧进程彻底退出后再拉起，避免端口/pid 竞态。
            val svc = File(mod, "service.sh")
            val stop = File(mod, "停止Dex.sh")
            val rlog = File(ctx.config.rootDir, "log/ota_restart.log")
            val restartSh = File(ctx.config.rootDir, "ota_restart.sh")
            val restartBody = buildString {
                append("#!/system/bin/sh\n")
                append("exec >>").append(shq(rlog.absolutePath)).append(" 2>&1\n")
                append("echo \"[OTA] restart begin $(date)\"\n")
                append("sleep 2\n")
                if (stop.exists()) append("/system/bin/sh ").append(shq(stop.absolutePath)).append("\n")
                append("sleep 2\n")
                append("if [ -f ").append(shq(svc.absolutePath)).append(" ]; then\n")
                append("  /system/bin/sh ").append(shq(svc.absolutePath)).append("\n")
                append("else\n")
                append("  echo '[OTA] service.sh 不存在，无法自动重启'\n")
                append("fi\n")
                append("echo \"[OTA] restart done rc=$?\"\n")
            }
            restartSh.writeText(restartBody, Charsets.UTF_8)
            runCatching { android.system.Os.chmod(restartSh.absolutePath, 493) } // 0755
            // setsid 使其脱离当前会话；nohup 忽略挂断；末尾 & 立即返回。
            ShellExecutor.runBackground(
                "setsid /system/bin/sh " + shq(restartSh.absolutePath) + " </dev/null >/dev/null 2>&1 &"
            )
            log.append("已触发后台重启; ")

            val sb = StringBuilder()
            sb.append("{\"ok\":true,\"code\":0")
            sb.append(",\"dexMd5\":").append(quoteJson(md5Of(dex)))
            sb.append(",\"uiSize\":").append(if (ui.exists()) ui.length() else 0L)
            sb.append(",\"backup\":").append(quoteJson(backupDir.absolutePath))
            sb.append(",\"message\":").append(quoteJson(log.toString()))
            sb.append("}")
            return jsonRaw(sb.toString())
        } catch (t: Throwable) {
            return jsonError("更新失败: ${t.message}")
        }
    }

    private fun quoteJson(s: String): String {
        val b = StringBuilder("\"")
        for (c in s) when (c) {
            '"' -> b.append("\\\"")
            '\\' -> b.append("\\\\")
            '\n' -> b.append("\\n")
            '\r' -> b.append("\\r")
            '\t' -> b.append("\\t")
            else -> if (c.code < 0x20) b.append("\\u%04x".format(c.code)) else b.append(c)
        }
        return b.append("\"").toString()
    }

    // ------------------------------------------------------------------
    // Rubbish cleaning endpoints
    //
    // SAFETY: the WebUI never passes filesystem paths. It only passes rule ids;
    // every path is derived from the server-side rule table (RubbishRuleSet)
    // and every deletion still goes through RubbishGuard's central audit.
    // ------------------------------------------------------------------

    @Volatile
    private var rubbishCleaner: RubbishCleaner? = null

    private fun cleaner(): RubbishCleaner =
        rubbishCleaner ?: synchronized(this) {
            rubbishCleaner ?: RubbishCleaner(ctx.config).also { rubbishCleaner = it }
        }

    /** Rule table + current switch state (for rendering the WebUI clean tab). */
    private fun apiRubbishRules(): String = cleaner().rulesToJson()

    /**
     * 启动扫描（dryRun=true）或清理（dryRun=false）的**后台任务**。
     *
     * 重要：完整扫描要遍历几十万个文件、持续数十秒到数分钟。此前这里是
     * 同步阻塞调用（WebUI 只能干等，且容易触发连接超时）。现在改为：
     *   - 立即返回 `{ok:true, running:true}`（若已有任务在跑则 running:false）；
     *   - 后台线程执行 scan/clean，实时更新 [RubbishProgress]；
     *   - 前端轮询 `/api/rubbish/progress` 显示进度，完成后取 `/api/rubbish/result`。
     *
     * Gate: `rubbish_clean_enable` must be true for BOTH scan and clean so the
     * feature cannot even be triggered from the UI while disabled. Scan itself
     * is read-only, but requiring the master switch keeps behaviour predictable.
     */
    private fun apiRubbishScanStart(method: String, body: String, dryRun: Boolean): String {
        if (method != "POST") return jsonError("需要 POST")
        if (!ctx.config.switch("rubbish_clean_enable")) {
            return jsonError("垃圾清理总开关未开启（rubbish_clean_enable=false）")
        }
        if (RubbishProgress.isRunning()) {
            return jsonRaw("{\"ok\":true,\"running\":true,\"message\":\"已有任务在运行\"}")
        }
        val obj = if (body.trimStart().startsWith("{")) MiniJson.parseObject(body) else emptyMap()
        val ruleIds = parseRuleIds(obj?.get("rules"))
        val jobName = if (dryRun) "rubbish-scan" else "rubbish-clean"
        Thread({
            val c = cleaner()
            try {
                val total = c.previewRuleCount(ruleIds)
                if (!RubbishProgress.begin(dryRun, total)) return@Thread
                val summary = if (dryRun) c.scan(ruleIds) else c.clean(ruleIds)
                RubbishProgress.finish(c.summaryToJson(summary))
            } catch (t: Throwable) {
                Logger.e(name, "垃圾任务执行失败", t)
                RubbishProgress.fail(t.message ?: "未知错误")
            }
        }, jobName).apply { isDaemon = true }.start()
        return jsonRaw("{\"ok\":true,\"running\":true,\"message\":\"任务已启动\"}")
    }

    /** 轮询扫描/清理进度。 */
    private fun apiRubbishProgress(): String {
        val s = RubbishProgress.snapshot()
        val sb = JsonBuilder.obj {
            key("ok"); value(true); comma()
            key("running"); value(s.running); comma()
            key("phase"); value(s.phase.name.lowercase()); comma()
            key("dryRun"); value(s.dryRun); comma()
            key("ruleId"); value(s.ruleId); comma()
            key("ruleName"); value(s.ruleName); comma()
            key("currentPath"); value(s.currentPath); comma()
            key("rulesDone"); value(s.rulesDone); comma()
            key("rulesTotal"); value(s.rulesTotal); comma()
            key("shardDone"); value(s.shardDone); comma()
            key("shardTotal"); value(s.shardTotal); comma()
            key("hitFiles"); value(s.hitFiles); comma()
            key("hitBytes"); value(s.hitBytes); comma()
            key("elapsedMs"); value(s.elapsedMs); comma()
            key("message"); value(s.message)
        }
        return jsonRaw(sb)
    }

    /** 取最近一次任务的结果（scan/clean 的 Summary JSON）。 */
    private fun apiRubbishResult(): String {
        val json = RubbishProgress.resultJson()
        if (json.isEmpty()) return jsonError("暂无结果")
        return jsonRaw(json)
    }

    /** 清理预览：列出点击清理后将被删除的具体路径（只读）。 */
    private fun apiRubbishPreview(method: String, body: String): String {
        if (method != "POST") return jsonError("需要 POST")
        if (!ctx.config.switch("rubbish_clean_enable")) {
            return jsonError("垃圾清理总开关未开启（rubbish_clean_enable=false）")
        }
        if (RubbishProgress.isRunning()) return jsonError("已有任务在运行，请稍候")
        val obj = if (body.trimStart().contains("{")) MiniJson.parseObject(body) else emptyMap()
        val ruleIds = parseRuleIds(obj?.get("rules"))
        val maxPer = (obj?.get("max")?.toIntOrNull() ?: 200).coerceIn(10, 500)
        return try {
            val c = cleaner()
            val summary = c.preview(ruleIds, maxPer)
            c.summaryToJson(summary)
        } catch (t: Throwable) {
            Logger.e(name, "清理预览失败", t)
            jsonError("预览失败: ${t.message}")
        }
    }

    /** Quick status: master switch + per-rule switches (cheap, no filesystem walk). */
    private fun apiRubbishStatus(): String {
        val sb = JsonBuilder.obj {
            key("ok"); value(true); comma()
            key("masterEnabled"); value(ctx.config.switch("rubbish_clean_enable")); comma()
            key("screenOffOnly"); value(ctx.config.switch("rubbish_clean_screen_off_only")); comma()
            key("forceWhenRunning"); value(ctx.config.switch("rubbish_force_when_running")); comma()
            key("bigFileMb"); value(ctx.config.getString("rubbish_big_file_mb", "100")); comma()
            key("wxChatMediaDays"); value(ctx.config.getString("rubbish_wx_chat_media_days", "30")); comma()
            key("auditLog"); value(RubbishGuard.auditLog().filePath())
        }
        return jsonRaw(sb)
    }

    /** Recent audit lines (default 100, max 500). */
    private fun apiRubbishHistory(query: Map<String, String>): String {
        val lines = (query["lines"]?.toIntOrNull() ?: 100).coerceIn(1, 500)
        val tail = RubbishGuard.auditLog().tail(lines)
        val sb = JsonBuilder.obj {
            key("ok"); value(true); comma()
            key("path"); value(RubbishGuard.auditLog().filePath()); comma()
            key("lines"); raw(JsonBuilder.arr {
                tail.forEachIndexed { i, l ->
                    if (i > 0) comma()
                    value(l)
                }
            })
        }
        return jsonRaw(sb)
    }

    /** Read the user-editable guard config (deny_path / deny_word). */
    private fun apiRubbishGuardRead(): String {
        val f = File(ctx.config.rootDir, "rubbish_guard.conf")
        val content = try {
            if (f.exists()) f.readText(Charsets.UTF_8) else UserGuardRules.defaultContent()
        } catch (t: Throwable) {
            return jsonError("读取失败: ${t.message}")
        }
        val sb = JsonBuilder.obj {
            key("ok"); value(true); comma()
            key("path"); value(f.path); comma()
            key("content"); value(content)
        }
        return jsonRaw(sb)
    }

    /** Write the guard config (append-only semantics are the user's responsibility). */
    private fun apiRubbishGuardWrite(method: String, body: String): String {
        if (method != "POST") return jsonError("需要 POST")
        val obj = MiniJson.parseObject(body) ?: return jsonError("请求体不是 JSON")
        val content = obj["content"] ?: return jsonError("缺少 content")
        val f = File(ctx.config.rootDir, "rubbish_guard.conf")
        return try {
            val tmp = File(f.parentFile, f.name + ".http.tmp")
            tmp.writeText(content, Charsets.UTF_8)
            if (!tmp.renameTo(f)) {
                f.writeText(content, Charsets.UTF_8)
                tmp.delete()
            }
            // Reload immediately so the new rules take effect without a restart.
            RubbishGuard.loadUserRules(f.path)
            jsonRaw("{\"ok\":true,\"code\":0,\"message\":\"OK\"}")
        } catch (t: Throwable) {
            jsonError("写入失败: ${t.message}")
        }
    }

    // ==================================================================
    // 在线规则 / 规则编辑器
    //
    // 数据全部落在 {rootDir}/online_rules/ 与 {rootDir}/user_rules.json，
    // 通过 [OnlineRuleStore] 读写（含 JSON 校验、只增不删合并、大小/超时限制）。
    //
    // 安全：所有来自这里的规则在扫描/删除时仍经 RubbishGuard 与
    // JunkPatterns.isProtectedPath 审查——数据驱动不降低安全性。
    // ==================================================================

    private fun rulesRoot(): File = File(ctx.config.rootDir)

    /** 使 RubbishCleaner 的规则合并缓存失效（规则变更后必须调用）。 */
    private fun invalidateRuleCache() {
        try { cleaner().invalidateRuleCache() } catch (_: Throwable) {}
    }

    /** 列出所有订阅源（含状态/上次拉取/规则数），并附带总览计数。 */
    private fun apiOnlineList(): String {
        val sources = OnlineRuleStore.listSources(rulesRoot())
        val sb = StringBuilder()
        sb.append("{\"ok\":true")
        sb.append(",\"masterEnabled\":").append(ctx.config.switch(OnlineRuleModule.SWITCH_KEY))
        sb.append(",\"dir\":").append(q(File(rulesRoot(), OnlineRuleStore.DIR_NAME).path))
        sb.append(",\"sources\":[")
        sources.forEachIndexed { i, s ->
            if (i > 0) sb.append(',')
            sb.append('{')
            sb.append("\"id\":").append(q(s.id))
            sb.append(",\"name\":").append(q(s.name))
            sb.append(",\"url\":").append(q(s.url))
            sb.append(",\"enabled\":").append(s.enabled)
            sb.append(",\"intervalHours\":").append(s.intervalHours)
            sb.append(",\"lastFetchMs\":").append(s.lastFetchMs)
            sb.append(",\"lastStatus\":").append(q(s.lastStatus))
            sb.append(",\"lastError\":").append(q(s.lastError))
            sb.append(",\"ruleCount\":").append(s.ruleCount)
            sb.append(",\"sha256\":").append(q(s.sha256))
            sb.append(",\"hasCache\":").append(OnlineRuleStore.readSourceContent(rulesRoot(), s.id) != null)
            sb.append('}')
        }
        sb.append("]}")
        return jsonRaw(sb.toString())
    }

    /** 新增订阅源：{name,url,intervalHours,enabled}，创建后立即尝试拉取一次。 */
    private fun apiOnlineAdd(method: String, body: String): String {
        if (method != "POST") return jsonError("需要 POST")
        val obj = MiniJson.parseObject(body) ?: return jsonError("请求体不是 JSON")
        val name = obj["name"]?.trim().orEmpty()
        val url = obj["url"]?.trim().orEmpty()
        if (url.isEmpty()) return jsonError("缺少 url")
        if (!OnlineRuleStore.isHttpUrl(url)) return jsonError("URL 必须是 http(s) 直链")
        val interval = (obj["intervalHours"]?.toIntOrNull() ?: 24).coerceIn(1, 24 * 30)
        val enabled = obj["enabled"]?.equals("true", true) ?: obj["enabled"]?.equals("1") ?: true
        val id = OnlineRuleStore.addSource(rulesRoot(), name, url, interval, enabled)
            ?: return jsonError("新增失败（URL 非法）")
        // 立即拉取一次，让用户马上看到结果（失败不影响创建，源仍保留、状态为 FAILED）。
        val (ok, count, err) = OnlineRuleStore.fetchSource(rulesRoot(), id)
        invalidateRuleCache()
        val sb = StringBuilder()
        sb.append("{\"ok\":true,\"code\":0,\"id\":").append(q(id))
        sb.append(",\"fetched\":").append(ok)
        sb.append(",\"ruleCount\":").append(count)
        sb.append(",\"message\":").append(q(if (ok) "已创建并拉取成功" else "已创建，但拉取失败: $err"))
        sb.append("}")
        return jsonRaw(sb.toString())
    }

    /** 更新订阅源：{id,name?,url?,enabled?,intervalHours?}。 */
    private fun apiOnlineUpdate(method: String, body: String): String {
        if (method != "POST") return jsonError("需要 POST")
        val obj = MiniJson.parseObject(body) ?: return jsonError("请求体不是 JSON")
        val id = obj["id"]?.trim().orEmpty()
        if (id.isEmpty()) return jsonError("缺少 id")
        val url = obj["url"]?.trim()?.takeIf { it.isNotEmpty() }
        if (url != null && !OnlineRuleStore.isHttpUrl(url)) return jsonError("URL 必须是 http(s) 直链")
        val enabled = when {
            obj.containsKey("enabled") -> obj["enabled"]!!.equals("true", true) || obj["enabled"] == "1"
            else -> null
        }
        val ok = OnlineRuleStore.updateSource(
            rulesRoot(), id,
            name = obj["name"]?.trim()?.takeIf { it.isNotEmpty() },
            url = url,
            enabled = enabled,
            intervalHours = obj["intervalHours"]?.toIntOrNull(),
        )
        if (!ok) return jsonError("更新失败（源不存在或 URL 非法）")
        invalidateRuleCache()
        return jsonRaw("{\"ok\":true,\"code\":0,\"message\":\"OK\"}")
    }

    /** 删除订阅源（连同其缓存目录）。 */
    private fun apiOnlineRemove(method: String, body: String): String {
        if (method != "POST") return jsonError("需要 POST")
        val obj = MiniJson.parseObject(body) ?: return jsonError("请求体不是 JSON")
        val id = obj["id"]?.trim().orEmpty()
        if (id.isEmpty()) return jsonError("缺少 id")
        if (!OnlineRuleStore.removeSource(rulesRoot(), id)) return jsonError("源不存在")
        invalidateRuleCache()
        return jsonRaw("{\"ok\":true,\"code\":0,\"message\":\"已删除\"}")
    }

    /** 立即拉取一个源（失败保留旧缓存）。 */
    private fun apiOnlineFetch(method: String, body: String): String {
        if (method != "POST") return jsonError("需要 POST")
        val obj = MiniJson.parseObject(body) ?: return jsonError("请求体不是 JSON")
        val id = obj["id"]?.trim().orEmpty()
        if (id.isEmpty()) return jsonError("缺少 id")
        val (ok, count, err) = OnlineRuleStore.fetchSource(rulesRoot(), id)
        invalidateRuleCache()
        val sb = StringBuilder()
        sb.append("{\"ok\":").append(ok)
        sb.append(",\"code\":").append(if (ok) 0 else 1)
        sb.append(",\"ruleCount\":").append(count)
        sb.append(",\"message\":").append(q(if (ok) "拉取成功，共 $count 条规则" else err))
        sb.append("}")
        return jsonRaw(sb.toString())
    }

    /** 读取某源缓存原文（供编辑器「从在线源导入」）。 */
    private fun apiOnlineContent(query: Map<String, String>): String {
        val id = query["id"]?.trim().orEmpty()
        if (id.isEmpty()) return jsonError("缺少 id")
        val text = OnlineRuleStore.readSourceContent(rulesRoot(), id)
            ?: return jsonError("该源暂无缓存，请先拉取")
        val sb = JsonBuilder.obj {
            key("ok"); value(true); comma()
            key("id"); value(id); comma()
            key("content"); value(text)
        }
        return jsonRaw(sb)
    }

    /** 校验规则 JSON：返回规范化后的 JSON（编辑器「校验」按钮）。 */
    private fun apiRulesValidate(method: String, body: String): String {
        if (method != "POST") return jsonError("需要 POST")
        val json = extractRuleText(body) ?: return jsonError("请求体不是 JSON")
        return when (val r = RuleDocCodec.parse(json, strict = true)) {
            is RuleDoc.Result.Err -> jsonRaw(
                "{\"ok\":false,\"code\":1,\"message\":${q(r.message)}}"
            )
            is RuleDoc.Result.Ok -> {
                val normalized = RuleDocCodec.encode(r.doc)
                val sb = StringBuilder()
                sb.append("{\"ok\":true,\"code\":0")
                sb.append(",\"name\":").append(q(r.doc.name))
                sb.append(",\"groups\":").append(r.doc.groups.size)
                sb.append(",\"normalized\":").append(q(normalized))
                sb.append("}")
                jsonRaw(sb.toString())
            }
        }
    }

    /** 读取用户本地规则原文（无则返回空模板）。 */
    private fun apiUserRulesGet(): String {
        val text = OnlineRuleStore.readUserRules(rulesRoot())
            ?: RuleDocCodec.encode(RuleDoc.Doc(name = "我的规则", description = "本地自定义规则"))
        val sb = JsonBuilder.obj {
            key("ok"); value(true); comma()
            key("path"); value(OnlineRuleStore.userRulesFile(rulesRoot()).path); comma()
            key("content"); value(text)
        }
        return jsonRaw(sb)
    }

    /** 保存用户本地规则（严格校验后落盘）。 */
    private fun apiUserRulesSet(method: String, body: String): String {
        if (method != "POST") return jsonError("需要 POST")
        val json = extractRuleText(body) ?: return jsonError("请求体不是 JSON")
        val err = OnlineRuleStore.saveUserRules(rulesRoot(), json)
        if (err != null) return jsonError(err)
        invalidateRuleCache()
        return jsonRaw("{\"ok\":true,\"code\":0,\"message\":\"用户规则已保存\"}")
    }

    /**
     * 导出合并规则（内建 + 在线 + 用户），供编辑器查看/修改后另存。
     *
     * 可选 `?scope=user|online|all`（默认 all）；仅 all 会包含内建规则。
     */
    private fun apiRulesExport(): String {
        val doc = RuleDoc.Doc(
            name = "ZhangProtect 规则导出",
            author = "ZhangSystemDex",
            description = "内建 + 在线 + 用户规则合并导出（可编辑后另存为用户规则）",
            groups = cleaner().exportGroups(),
        )
        val text = RuleDocCodec.encode(doc)
        val sb = JsonBuilder.obj {
            key("ok"); value(true); comma()
            key("groups"); value(doc.groups.size); comma()
            key("content"); value(text)
        }
        return jsonRaw(sb)
    }

    /**
     * 导入规则：{json, target} target = "user"（默认）或 "online:<srcId>"。
     *
     * - user：严格校验后写入 user_rules.json；
     * - online：写入该源缓存（覆盖，属于用户主动的显式操作）。
     */
    private fun apiRulesImport(method: String, body: String): String {
        if (method != "POST") return jsonError("需要 POST")
        val json = extractRuleText(body) ?: return jsonError("请求体不是 JSON")
        val obj = if (body.trimStart().startsWith("{")) MiniJson.parseObject(body) else null
        val target = obj?.get("target")?.trim().orEmpty().ifEmpty { "user" }

        val parsed = RuleDocCodec.parse(json, strict = true)
        if (parsed is RuleDoc.Result.Err) return jsonError("规则校验失败: ${parsed.message}")
        val doc = (parsed as RuleDoc.Result.Ok).doc

        if (target.startsWith("online:")) {
            val srcId = target.substringAfter("online:").trim()
            if (srcId.isEmpty()) return jsonError("缺少源 id")
            if (OnlineRuleStore.findSource(rulesRoot(), srcId) == null) return jsonError("源不存在")
            val f = File(File(File(rulesRoot(), OnlineRuleStore.DIR_NAME), srcId), "rules.json")
            return try {
                f.parentFile?.mkdirs()
                f.writeText(json, Charsets.UTF_8)
                invalidateRuleCache()
                jsonRaw("{\"ok\":true,\"code\":0,\"groups\":${doc.groups.size},\"message\":\"已导入到在线源\"}")
            } catch (t: Throwable) {
                jsonError("写入失败: ${t.message}")
            }
        }

        val err = OnlineRuleStore.saveUserRules(rulesRoot(), RuleDocCodec.encode(doc))
        if (err != null) return jsonError(err)
        invalidateRuleCache()
        return jsonRaw("{\"ok\":true,\"code\":0,\"groups\":${doc.groups.size},\"message\":\"已导入为用户规则\"}")
    }

    /**
     * 从请求体中提取规则 JSON 文本。
     *
     * 支持两种形式：
     *  - `{"content":"<规则JSON字符串>"}`（WebUI 编辑器提交）；
     *  - 直接以 `{"version":...` / `{"groups":[...]}` 开头的原始规则文档
     *    （读取整个 body，因为 MiniJson 是扁平解析器，无法处理嵌套 groups）。
     */
    private fun extractRuleText(body: String): String? {
        val t = body.trim()
        if (t.isEmpty()) return null
        // 原始规则文档：直接返回整个 body。
        if (t.startsWith("{") && (t.contains("\"groups\"") || t.contains("\"version\""))) {
            // 但若它是包装体（含 content 键且不含 groups），走下面分支。
            if (!t.contains("\"groups\"")) {
                MiniJson.parseObject(t)?.let { m -> m["content"]?.let { return it } }
            } else {
                return t
            }
        }
        val obj = MiniJson.parseObject(t) ?: return null
        return obj["content"]
    }

    // ==================================================================
    // OOM 保护名单 API
    // ==================================================================

    /**
     * 构建字符串数组 JSON（`["a","b"]`）。
     *
     * 注意：[JsonBuilder.arr] 不会自动插入逗号，元素间必须显式分隔，
     * 否则会生成 `["a""b"]` 这样的非法 JSON（曾导致前端解析失败）。
     */
    private fun jsonStrArray(items: List<String>): String = JsonBuilder.arr {
        var first = true
        for (it in items) {
            if (!first) comma()
            first = false
            value(it)
        }
    }

    /** 读取名单文件内容（含注释行，便于 UI 原样编辑）。 */
    private fun apiOomRead(): String {
        val f = OomProtectList.file(File(ctx.config.rootDir))
        if (!f.exists()) {
            // 首次：返回内置默认内容（不落盘，保存时再写）。
            val sb = StringBuilder()
            sb.append("{\"ok\":true,\"path\":").append(q(f.absolutePath))
            sb.append(",\"exists\":false,\"content\":").append(q(OomProtectList.DEFAULT_CONTENT)).append('}')
            return jsonRaw(sb.toString())
        }
        val text = try { f.readText(Charsets.UTF_8) } catch (t: Throwable) {
            return jsonError("读取失败: ${t.message}")
        }
        val sb = StringBuilder()
        sb.append("{\"ok\":true,\"path\":").append(q(f.absolutePath))
        sb.append(",\"exists\":true,\"content\":").append(q(text)).append('}')
        return jsonRaw(sb.toString())
    }

    /** 写入名单（归一化后原子落盘）。 */
    private fun apiOomWrite(method: String, body: String): String {
        if (method != "POST") return jsonError("需要 POST")
        val obj = MiniJson.parseObject(body) ?: return jsonError("请求体不是 JSON")
        val content = obj["content"] ?: return jsonError("缺少 content")
        val normalized = OomProtectList.normalize(content)
        val f = OomProtectList.file(File(ctx.config.rootDir))
        return try {
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, f.name + ".http.tmp")
            tmp.writeText(OomProtectList.render(normalized), Charsets.UTF_8)
            if (!tmp.renameTo(f)) {
                f.writeText(OomProtectList.render(normalized), Charsets.UTF_8)
                tmp.delete()
            }
            Logger.i(name, "OOM 名单已写入 ${normalized.size} 项")
            val sb = StringBuilder()
            sb.append("{\"ok\":true,\"code\":0,\"count\":").append(normalized.size)
            sb.append(",\"packages\":").append(jsonStrArray(normalized)).append('}')
            jsonRaw(sb.toString())
        } catch (t: Throwable) {
            jsonError("写入失败: ${t.message}")
        }
    }

    /** 名单 + 运行时状态。 */
    private fun apiOomStatus(): String {
        val enabled = ctx.config.switch("oom_protect_enable")
        val root = File(ctx.config.rootDir)
        val f = OomProtectList.file(root)
        // 手工名单（oom_protect.conf）与生效名单（∪ 保活名单）分别上报，
        // 便于 UI 说明「保活的应用自动获得 OOM 保护」。
        val manual = OomProtectList.read(root)
        val effective = OomProtectList.effectivePackages(root)
        val fromKeepAlive = effective.filter { it !in manual.toSet() }
        val protectedList = RuntimeRegistry.get("oom_protect")
            ?.let { state ->
                (state.extras["protectedList"] as? String)?.split(',')
                    ?.filter { it.isNotBlank() } ?: emptyList()
            } ?: emptyList()
        val sb = StringBuilder()
        sb.append('{').append("\"ok\":true")
        sb.append(",\"enabled\":").append(enabled)
        sb.append(",\"path\":").append(q(f.absolutePath))
        sb.append(",\"manual\":").append(manual.size)
        sb.append(",\"known\":").append(effective.size)
        sb.append(",\"fromKeepAlive\":").append(jsonStrArray(fromKeepAlive))
        // 模块内置应用（system/app/）：始终受 OOM 保护，不听从 oom_protect_enable。
        val builtin = OomProtectList.builtinPackages(root)
        val builtinSet = builtin.toHashSet()
        sb.append(",\"builtin\":").append(jsonStrArray(builtin))
        sb.append(",\"builtinCount\":").append(builtin.size)
        sb.append(",\"builtinProtected\":").append(jsonStrArray(protectedList.filter { it in builtinSet }))
        sb.append(",\"count\":").append(protectedList.size)
        sb.append(",\"protected\":").append(jsonStrArray(protectedList))
        sb.append(",\"safeFloor\":").append(io.github.fairyxh.zhangsystemdex.modules.OomProtectModule.SAFE_FLOOR)
        // 内存看门狗状态。
        val st = RuntimeRegistry.get("oom_protect")
        sb.append(",\"watchdogMemUsed\":").append((st?.extras?.get("memUsedPercent") as? Int) ?: 0)
        sb.append(",\"watchdogProtectedShare\":").append((st?.extras?.get("watchdogProtectedShare") as? Int) ?: 0)
        sb.append(",\"watchdogHits\":").append((st?.extras?.get("watchdogHits") as? Long) ?: 0L)
        sb.append(",\"watchdogTrigger\":").append(
            io.github.fairyxh.zhangsystemdex.modules.OomProtectModule.WATCHDOG_MEM_USED_TRIGGER
        )
        sb.append('}')
        return jsonRaw(sb.toString())
    }

    /** 已安装应用清单（应用选择器数据源）。 */
    private fun apiOomApps(): String {
        val apps = try { AppListProvider.allPackages().sorted() } catch (t: Throwable) {
            Logger.w(name, "枚举应用失败: ${t.message}")
            emptyList()
        }
        val system = try { AppListProvider.systemPackages().toHashSet() } catch (_: Throwable) { HashSet<String>() }
        val sb = StringBuilder()
        sb.append("{\"ok\":true,\"apps\":").append(JsonBuilder.arr {
            var first = true
            for (pkg in apps) {
                if (!first) comma()
                first = false
                raw(JsonBuilder.obj {
                    key("pkg"); value(pkg); comma()
                    key("system"); value(pkg in system)
                })
            }
        }).append('}')
        return jsonRaw(sb.toString())
    }

    // ==================================================================
    // 权限保活（通知使用权 / 无障碍服务）
    // ==================================================================

    /** 解析 kind 参数：notif|a11y（默认 notif）。 */
    private fun keepAliveKind(param: String?): KeepAliveKind =
        if (param == "a11y" || param == "accessibility") KeepAliveKind.ACCESSIBILITY
        else KeepAliveKind.NOTIFICATION

    /**
     * GET /api/keepalive/get?kind=notif|a11y
     * 返回：名单、当前系统已启用的包、以及每个名单项的当前状态。
     */
    private fun apiKeepAliveGet(query: Map<String, String>): String {
        val kind = keepAliveKind(query["kind"])
        val rootDir = java.io.File(ctx.config.rootDir)
        // 首次访问即落盘默认配置（通知类默认含 com.catchingnow.np）
        val list = KeepAliveList.ensureFile(rootDir, kind)

        // 系统侧当前已启用的包
        val enabledPkgs: Set<String> = try {
            when (kind) {
                KeepAliveKind.NOTIFICATION -> NotificationGrant.listPackages().toSet()
                KeepAliveKind.ACCESSIBILITY -> AccessibilityGrant.listPackages().toSet()
            }
        } catch (t: Throwable) {
            Logger.w(name, "读取 ${kind.fileName} 系统状态失败: ${t.message}")
            emptySet()
        }

        val sb = StringBuilder()
        sb.append("{\"ok\":true,\"kind\":").append(q(kind.name.lowercase()))
        sb.append(",\"file\":").append(q(KeepAliveList.file(rootDir, kind).absolutePath))
        sb.append(",\"pathsFile\":").append(q(KeepAliveList.pathsFile(rootDir, kind).absolutePath))
        val paths = KeepAliveList.readPaths(rootDir, kind)
        sb.append(",\"paths\":{")
        var pf = true
        paths.forEach { (p, c) ->
            if (!pf) sb.append(',')
            pf = false
            sb.append(q(p)).append(':').append(q(c))
        }
        sb.append('}')
        sb.append(",\"title\":").append(q(kind.title))
        // userList = 文件中的用户名单（不含内置应用，供 UI 回写）；
        // list = 实际生效名单（用户名单 ∪ 内置应用）；builtin = 内置应用。
        val userOnly = KeepAliveList.readUserOnly(rootDir, kind)
        val builtin = KeepAliveList.builtinPackages(rootDir)
        sb.append(",\"userList\":").append(jsonStrArray(userOnly))
        sb.append(",\"list\":").append(jsonStrArray(list))
        sb.append(",\"builtin\":").append(jsonStrArray(builtin))
        sb.append(",\"builtinCount\":").append(builtin.size)
        sb.append(",\"enforced\":").append(jsonStrArray(list))
        sb.append(",\"enabled\":").append(jsonStrArray(enabledPkgs.sorted()))
        // 总开关当前值（供页面直接读取，无需再解析 switches.conf）
        val swOn = try { ctx.config.switch(kind.let {
            when (it) {
                KeepAliveKind.NOTIFICATION -> "notif_keepalive_enable"
                KeepAliveKind.ACCESSIBILITY -> "a11y_keepalive_enable"
            }
        }) } catch (_: Throwable) { false }
        sb.append(",\"switchEnabled\":").append(swOn)
        sb.append(",\"items\":").append(JsonBuilder.arr {
            var first = true
            for (pkg in list) {
                if (!first) comma()
                first = false
                raw(JsonBuilder.obj {
                    key("pkg"); value(pkg); comma()
                    key("enabled"); value(pkg in enabledPkgs); comma()
                    key("label"); value(AppListProvider.label(pkg) ?: pkg); comma()
                    key("installed"); value(AppListProvider.installed(pkg))
                })
            }
        })
        sb.append('}')
        return jsonRaw(sb.toString())
    }

    /**
     * POST /api/keepalive/set  {kind, content} 或 {kind, packages:[...]}
     * 归一化后原子落盘。
     */
    private fun apiKeepAliveSet(method: String, body: String): String {
        if (method != "POST") return jsonError("需要 POST")
        val obj = MiniJson.parseObject(body) ?: return jsonError("请求体不是 JSON")
        val kind = keepAliveKind(obj["kind"])
        val rootDir = java.io.File(ctx.config.rootDir)

        val normalized: List<String> = when {
            obj["content"] != null -> KeepAliveList.normalize(obj["content"]!!)
            obj["packages"] != null -> {
                // 支持 JSON 数组或以换行/逗号分隔的字符串
                val raw = obj["packages"]!!
                val parts = if (raw.trimStart().startsWith("[")) {
                    raw.trim().trimStart('[').trimEnd(']')
                        .split(',').map { it.trim().trim('"') }
                } else {
                    raw.split('\n', ',')
                }
                KeepAliveList.normalize(parts.joinToString("\n"))
            }
            else -> return jsonError("缺少 content 或 packages")
        }

        // 只把用户名单写盘（内置应用不入文件，始终隐式生效）。
        val toWrite = normalized.filter { it !in KeepAliveList.builtinPackages(rootDir).toSet() }
        if (!KeepAliveList.write(rootDir, kind, toWrite)) {
            return jsonError("写入失败: ${kind.fileName}")
        }
        val effective = KeepAliveList.read(rootDir, kind)
        val sb = StringBuilder()
        sb.append("{\"ok\":true,\"code\":0,\"kind\":").append(q(kind.name.lowercase()))
        sb.append(",\"count\":").append(effective.size)
        sb.append(",\"userList\":").append(jsonStrArray(toWrite))
        sb.append(",\"list\":").append(jsonStrArray(effective)).append('}')
        return jsonRaw(sb.toString())
    }

    /**
     * GET /api/keepalive/apps?kind=notif|a11y
     * 枚举所有「已声明」该权限的应用（供 WebUI 勾选列表）。
     * 额外标注：是否在保活名单、是否已启用、是否系统应用。
     */
    private fun apiKeepAliveApps(query: Map<String, String>): String {
        val kind = keepAliveKind(query["kind"])
        val rootDir = java.io.File(ctx.config.rootDir)
        val inList = KeepAliveList.read(rootDir, kind).toHashSet()

        val apps: List<String> = try {
            when (kind) {
                KeepAliveKind.NOTIFICATION -> AppListProvider.notificationListenerApps()
                KeepAliveKind.ACCESSIBILITY -> AppListProvider.accessibilityApps()
            }
        } catch (t: Throwable) {
            Logger.w(name, "枚举 ${kind.fileName} 应用失败: ${t.message}")
            emptyList()
        }

        val system: Set<String> = try {
            AppListProvider.systemPackages().toHashSet()
        } catch (_: Throwable) { emptySet() }

        val enabledPkgs: Set<String> = try {
            when (kind) {
                KeepAliveKind.NOTIFICATION -> NotificationGrant.listPackages().toSet()
                KeepAliveKind.ACCESSIBILITY -> AccessibilityGrant.listPackages().toSet()
            }
        } catch (_: Throwable) { emptySet() }

        val sb = StringBuilder()
        sb.append("{\"ok\":true,\"kind\":").append(q(kind.name.lowercase()))
        sb.append(",\"apps\":").append(JsonBuilder.arr {
            var first = true
            for (pkg in apps) {
                if (!first) comma()
                first = false
                raw(JsonBuilder.obj {
                    key("pkg"); value(pkg); comma()
                    key("label"); value(AppListProvider.label(pkg) ?: pkg); comma()
                    key("system"); value(pkg in system); comma()
                    key("inList"); value(pkg in inList); comma()
                    key("enabled"); value(pkg in enabledPkgs)
                })
            }
        }).append('}')
        return jsonRaw(sb.toString())
    }

    // ==================================================================
    // Shizuku 守护
    // ==================================================================

    // ==================================================================
    // 模块内置应用（system/app/）—— 默认保活，不听从配置
    // ==================================================================
    /**
     * GET /api/builtin/apps
     *
     * 列出模块自身携带（挂载为系统应用）的全部内置应用。这些应用由
     * [BuiltinApps] 从 `<modDir>/system/app/` 枚举（目录名即包名），
     * **默认**且**强制**获得下列保活（不受任何开关控制）：
     *   - Doze 白名单（电池优化白名单）
     *   - 多任务 Lock（MIUI locked_apps / ColorOS launcher）
     *   - 通知使用权保活、无障碍服务保活
     *   - OOM 保护（oom_score_adj）
     */
    private fun apiBuiltinApps(): String {
        val rootDir = File(ctx.config.rootDir)
        // 名单真源 = 已安装模块的 system/app（母版仅发布副本）。
        val effDir = builtinRoot()
        val modDir = builtinModuleDir()
        val list = BuiltinApps.packages(modDir)
        val sb = StringBuilder()
        sb.append("{\"ok\":true")
        sb.append(",\"dir\":").append(q(effDir.absolutePath))
        sb.append(",\"count\":").append(list.size)
        sb.append(",\"packages\":").append(JsonBuilder.arr {
            var first = true
            for (pkg in list) {
                if (!first) comma(); first = false
                raw(JsonBuilder.obj {
                    key("pkg"); value(pkg); comma()
                    key("label"); value(AppListProvider.label(pkg) ?: pkg); comma()
                    key("installed"); value(AppListProvider.installed(pkg)); comma()
                    key("apk"); value(BuiltinApps.apkOf(modDir, pkg)?.name ?: ""); comma()
                    key("guard"); value(BuiltinConfig.isGuardEnabled(rootDir, pkg)); comma()
                    key("oomChecked"); value(BuiltinConfig.isOomChecked(rootDir, pkg)); comma()
                    key("forcedOom"); value(BuiltinConfig.isForcedOom(pkg)); comma()
                    key("oomEffective"); value(BuiltinConfig.isOomEnabled(rootDir, pkg))
                })
            }
        })
        sb.append('}')
        return jsonRaw(sb.toString())
    }

    /**
     * GET /api/builtin/guard/get
     *
     * 返回内置应用的「守护 / OOM」逐应用开关（`builtin_guard.conf`），
     * 以及每个应用的 `forced`（强制 OOM，不可关）标记。
     */
    private fun apiBuiltinGuardGet(): String {
        val rootDir = File(ctx.config.rootDir)
        // 与 /api/builtin/apps 保持一致：名单真源 = 已安装模块。
        val list = builtinPackages()
        val sb = StringBuilder()
        sb.append("{\"ok\":true,\"file\":").append(q(BuiltinConfig.file(rootDir).absolutePath))
        sb.append(",\"count\":").append(list.size)
        sb.append(",\"items\":").append(JsonBuilder.arr {
            var first = true
            for (pkg in list) {
                if (!first) comma(); first = false
                raw(JsonBuilder.obj {
                    key("pkg"); value(pkg); comma()
                    key("label"); value(AppListProvider.label(pkg) ?: pkg); comma()
                    key("guard"); value(BuiltinConfig.isGuardEnabled(rootDir, pkg)); comma()
                    key("oom"); value(BuiltinConfig.isOomChecked(rootDir, pkg)); comma()
                    key("forcedOom"); value(BuiltinConfig.isForcedOom(pkg))
                })
            }
        })
        sb.append('}')
        return jsonRaw(sb.toString())
    }

    /**
     * POST /api/builtin/guard/set
     * Body: {"pkg":"<pkg>","guard":true|false,"oom":true|false}
     *
     * 仅写入用户可改的字段；`oom` 对「强制 OOM」的内置应用无效（会返回 forcedOom=true）。
     */
    private fun apiBuiltinGuardSet(method: String, body: String): String {
        if (method != "POST") return jsonError("需要 POST")
        val obj = if (body.trimStart().startsWith("{")) MiniJson.parseObject(body) ?: emptyMap() else emptyMap()
        val pkg = obj["pkg"]?.trim().orEmpty()
        if (pkg.isEmpty()) return jsonError("缺少 pkg")
        val rootDir = File(ctx.config.rootDir)
        if (pkg !in builtinPackages()) return jsonError("非内置应用: $pkg")
        val guard = obj["guard"]?.trim()?.let { it == "true" || it == "1" }
        val oom = obj["oom"]?.trim()?.let { it == "true" || it == "1" }
        if (guard == null && oom == null) return jsonError("缺少 guard 或 oom")
        if (!BuiltinConfig.set(rootDir, pkg, guard, oom)) return jsonError("写入失败")
        val sb = StringBuilder()
        sb.append("{\"ok\":true,\"code\":0,\"pkg\":").append(q(pkg))
        sb.append(",\"guard\":").append(BuiltinConfig.isGuardEnabled(rootDir, pkg))
        sb.append(",\"oom\":").append(BuiltinConfig.isOomChecked(rootDir, pkg))
        sb.append(",\"forcedOom\":").append(BuiltinConfig.isForcedOom(pkg))
        sb.append(",\"oomEffective\":").append(BuiltinConfig.isOomEnabled(rootDir, pkg)).append('}')
        return jsonRaw(sb.toString())
    }

    /**
     * GET /api/builtin/status
     *
     * 汇总内置应用在四个保活子系统中的生效情况（供 WebUI 展示）：
     *   - doze：当前 `dumpsys deviceidle whitelist` 中命中的内置应用；
     *   - keepalive：两个保活名单里命中的内置应用；
     *   - oom：当前实际受 OOM 保护的内置应用（运行时快照）。
     */
    private fun apiBuiltinStatus(): String {
        val list = builtinPackages()
        val set = list.toHashSet()
        val rootDir = File(ctx.config.rootDir)
        val guardSet = BuiltinConfig.guardPackages(rootDir).toHashSet()
        val oomSet = BuiltinConfig.oomPackages(rootDir).toHashSet()

        // Doze 命中（仅统计启用内置守护的）
        val dozeHit = try {
            val out = ShellExecutor.run("dumpsys deviceidle whitelist", 15000L) ?: ""
            list.filter { it in guardSet && out.contains(it) }
        } catch (_: Throwable) { emptyList() }

        // 保活名单命中（read 已按 guard 过滤内置应用）
        val notifHit = KeepAliveList.read(rootDir, KeepAliveKind.NOTIFICATION)
            .filter { it in set && it in guardSet }
        val a11yHit = KeepAliveList.read(rootDir, KeepAliveKind.ACCESSIBILITY)
            .filter { it in set && it in guardSet }

        // OOM 运行时快照
        val oomProtected = RuntimeRegistry.get("oom_protect")
            ?.let { st ->
                (st.extras["protectedList"] as? String)?.split(',')
                    ?.filter { it.isNotBlank() && it in set } ?: emptyList()
            } ?: emptyList()

        // 多任务 Lock 命中（MIUI 写入 settings system locked_apps）
        val locked = try {
            val v = ShellExecutor.run("settings get system locked_apps", 15000L) ?: ""
            list.filter { it in guardSet && v.contains(it) }
        } catch (_: Throwable) { emptyList() }

        val forcedOom = list.filter { BuiltinConfig.isForcedOom(it) }

        val sb = StringBuilder()
        sb.append("{\"ok\":true")
        sb.append(",\"count\":").append(list.size)
        sb.append(",\"packages\":").append(jsonStrArray(list))
        sb.append(",\"guard\":").append(jsonStrArray(guardSet.toList()))
        sb.append(",\"guardOff\":").append(jsonStrArray(list.filter { it !in guardSet }))
        sb.append(",\"oomEnabled\":").append(jsonStrArray(oomSet.toList()))
        sb.append(",\"forcedOom\":").append(jsonStrArray(forcedOom))
        sb.append(",\"doze\":").append(jsonStrArray(dozeHit))
        sb.append(",\"locked\":").append(jsonStrArray(locked))
        sb.append(",\"notifKeepAlive\":").append(jsonStrArray(notifHit))
        sb.append(",\"a11yKeepAlive\":").append(jsonStrArray(a11yHit))
        sb.append(",\"oomProtected\":").append(jsonStrArray(oomProtected))
        sb.append('}')
        return jsonRaw(sb.toString())
    }

    /**
     * Shizuku 运行状态：
     *   - 主进程 / 服务端 pid 列表（区分 uid）
     *   - 是否健康（两者都在）
     *   - 保活/防检测开关
     *   - 已清理的痕迹计数
     */
    /**
     * /api/guard/alerts?limit=N
     *
     * 返回「事故哨兵」（[io.github.fairyxh.zhangsystemdex.modules.IncidentWatchModule]）
     * 后台采集到的事故记录（watchdog / 软重启 / native crash / ANR / 内存低点）。
     *
     * 全部来自纯文件读取，**不执行任何 shell**，因此查询本接口不会给 system_server
     * 增加 Binder 压力——这正是替代「反复 dumpsys/logcat 取证」的正解。
     */
    private fun apiGuardAlerts(query: Map<String, String>): String {
        val limit = (query["limit"]?.toIntOrNull() ?: 100).coerceIn(1, 1000)
        val lines = IncidentWatchModule.readRecent(ctx, limit)
        val sb = StringBuilder()
        sb.append("{\"ok\":true,\"count\":").append(lines.size)
        sb.append(",\"uptimeSec\":").append(
            try { java.io.File("/proc/uptime").readText().substringBefore(' ').toDouble().toLong() }
            catch (_: Throwable) { 0L }
        )
        sb.append(",\"alerts\":[")
        lines.forEachIndexed { i, ln ->
            if (i > 0) sb.append(',')
            sb.append(ln.trim())
        }
        sb.append("]}")
        return sb.toString()
    }

    private fun apiShizukuStatus(): String {
        // 探测口径必须与 ShizukuModule.snapshot() 一致：包名进程 + 服务端进程
        // （服务端进程名是 shizuku_server，**不含包名**）。
        // 2026-10-07 修复：此前只查包名，导致 serverPids 恒为空、健康状态误报。
        val snap = try {
            io.github.fairyxh.zhangsystemdex.modules.ShizukuModule.snapshotStatic()
        } catch (_: Throwable) {
            io.github.fairyxh.zhangsystemdex.modules.ShizukuModule.Snapshot(emptyList(), emptyList())
        }
        val sb = StringBuilder()
        sb.append("{\"ok\":true")
        sb.append(",\"package\":").append(q(io.github.fairyxh.zhangsystemdex.core.ShizukuResidue.PACKAGE))
        sb.append(",\"installed\":").append(
            try { AppListProvider.sourceDir(io.github.fairyxh.zhangsystemdex.core.ShizukuResidue.PACKAGE) != null }
            catch (_: Throwable) { false }
        )
        sb.append(",\"healthy\":").append(snap.healthy)
        sb.append(",\"mainPids\":").append(JsonBuilder.arr {
            var first = true
            for (p in snap.mainPids) { if (!first) comma(); first = false; raw(p.toString()) }
        })
        sb.append(",\"serverPids\":").append(JsonBuilder.arr {
            var first = true
            for (p in snap.serverPids) { if (!first) comma(); first = false; raw(p.toString()) }
        })
        sb.append(",\"keepaliveEnabled\":").append(ctx.config.switch("shizuku_keepalive_enable"))
        sb.append(",\"detectEnabled\":").append(ctx.config.switch("shizuku_detect_enable"))
        sb.append(",\"cleanStarter\":").append(ctx.config.switch("shizuku_detect_clean_starter"))
        val st = RuntimeRegistry.get("shizuku_guard")
        sb.append(",\"restartCount\":").append((st?.counters?.get("keepAliveRestarts") ?: 0L))
        sb.append(",\"cleanCount\":").append((st?.counters?.get("detectCleaned") ?: 0L))
        sb.append(",\"running\":").append(st?.running ?: false)
        sb.append('}')
        return jsonRaw(sb.toString())
    }

    /** 当前 Shizuku 痕迹文件清单（防检测预览）。 */
    private fun apiShizukuResidue(): String {
        val allowGuarded = ctx.config.switch("shizuku_detect_enable") &&
            ctx.config.switch("shizuku_detect_clean_starter")
        val targets = io.github.fairyxh.zhangsystemdex.core.ShizukuResidue.targets(allowGuarded)
        val sb = StringBuilder()
        sb.append("{\"ok\":true")
        sb.append(",\"guardedAllowed\":").append(allowGuarded)
        sb.append(",\"found\":").append(JsonBuilder.arr {
            var first = true
            for (p in targets) {
                if (!first) comma()
                first = false
                raw(JsonBuilder.obj {
                    key("path"); value(p); comma()
                    key("guarded"); value(
                        io.github.fairyxh.zhangsystemdex.core.ShizukuResidue.isGuarded(p)
                    ); comma()
                    key("size"); value(java.io.File(p).length())
                })
            }
        })
        sb.append(",\"alwaysClean\":").append(jsonStrArray(
            io.github.fairyxh.zhangsystemdex.core.ShizukuResidue.ALWAYS_CLEAN
        ))
        sb.append(",\"guardedClean\":").append(jsonStrArray(
            io.github.fairyxh.zhangsystemdex.core.ShizukuResidue.GUARDED_CLEAN
        ))
        sb.append('}')
        return jsonRaw(sb.toString())
    }

    /** Parse the `rules` field: either ["id1","id2"] or "id1,id2". */
    private fun parseRuleIds(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        val s = raw.trim()
        val parts = if (s.startsWith("[")) {
            s.trimStart('[').trimEnd(']')
                .split(',')
                .map { it.trim().trim('"') }
        } else {
            s.split(',')
        }
        return parts.map { it.trim() }.filter { it.isNotEmpty() }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    /** Reject paths outside the module/config roots to keep the surface safe. */
    private fun guard(f: File): String? {
        return try {
            val canon = f.canonicalPath
            val allowed = listOf(
                File(ctx.config.rootDir).canonicalPath,
                File(ctx.modDir).canonicalPath,
            )
            if (allowed.any { canon == it || canon.startsWith(it + File.separator) }) null
            else jsonError("拒绝访问根目录之外: $canon")
        } catch (t: Throwable) {
            jsonError("路径校验失败: ${t.message}")
        }
    }

    /** Parse "key=value  # comment" -> (key, comment). Null when not a config line. */
    private fun parseSwitchLine(line: String): Pair<String, String>? {
        val t = line.trim()
        if (t.isEmpty() || t.startsWith("#")) return null
        val i = line.indexOf('=')
        if (i <= 0) return null
        val key = line.substring(0, i).trim()
        if (key.isEmpty()) return null
        val rest = line.substring(i + 1)
        val h = rest.indexOf('#')
        val comment = if (h >= 0) rest.substring(h) else ""
        return key to comment
    }

    private fun respond(out: OutputStream, code: Int, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 ").append(code).append(" OK\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
            append("Access-Control-Allow-Headers: Content-Type\r\n")
            // Chrome Private Network Access: a page served from a public / opaque
            // origin (file://, webui-x://) that calls a loopback address must be
            // granted this header on BOTH the preflight and the real response,
            // otherwise Chromium silently blocks the request. This is the reason
            // GET /api/paths worked while POST /api/write never reached the daemon.
            append("Access-Control-Allow-Private-Network: true\r\n")
            append("Vary: Origin\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        var prev = -1
        while (true) {
            val c = input.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) {
                if (prev == '\r'.code) sb.setLength(sb.length - 1)
                return sb.toString()
            }
            sb.append(c.toChar())
            prev = c
        }
    }

    private fun parseQuery(q: String): Map<String, String> {
        if (q.isEmpty()) return emptyMap()
        val map = HashMap<String, String>()
        for (pair in q.split("&")) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            if (eq < 0) {
                map[urlDecode(pair)] = ""
            } else {
                map[urlDecode(pair.substring(0, eq))] = urlDecode(pair.substring(eq + 1))
            }
        }
        return map
    }

    private fun urlDecode(s: String): String =
        try {
            URLDecoder.decode(s, "UTF-8")
        } catch (_: Throwable) {
            s
        }

    // JSON string escaping.
    private fun q(s: String): String {
        val sb = StringBuilder(s.length + 16)
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c < ' ') sb.append(String.format("\\u%04x", c.code)) else sb.append(c)
            }
        }
        sb.append('"')
        return sb.toString()
    }


    // ---------------------------------------------------------------
    // tricky_store / hmspush 目标列表
    // ---------------------------------------------------------------

    private fun apiHmspushStatus(): String {
        val dir = File("/data/adb/hmspush")
        val conf = File(dir, HmspushTargetList.CONF_NAME)
        val wl = File(dir, HmspushTargetList.WHITELIST_NAME)
        val removedFile = File(dir, HmspushTargetList.REMOVED_NAME)
        if (!removedFile.exists()) {
            runCatching { removedFile.parentFile?.mkdirs(); removedFile.writeText("") }
        }
        val targets = HmspushTargetList.readPackages(dir)
        val whitelist = HmspushTargetList.readWhitelist(dir)
        val removed = HmspushTargetList.readRemoved(dir)
        // 母版语义：被 EXCLUDE_PATTERN 命中且已安装的应用，按字典序排序。
        // smali: apiHmspushStatus$excluded$1 -> HmspushTargetList.isExcluded(String)
        //       .local "excluded" + CollectionsKt.sorted(Iterable)
        val excluded = try {
            AppListProvider.allPackages()
                .filter { HmspushTargetList.isExcluded(File(ctx.config.rootDir), it) }
                .sorted()
        } catch (t: Throwable) {
            Logger.w(name, "枚举被排除应用失败: ${t.message}")
            emptyList<String>()
        }
        val sb = StringBuilder()
        sb.append("{\"ok\":true,\"code\":0")
        sb.append(",\"dir\":").append(q(dir.absolutePath))
        sb.append(",\"confPath\":").append(q(conf.absolutePath))
        sb.append(",\"whitelistPath\":").append(q(wl.absolutePath))
        sb.append(",\"targetCount\":").append(targets.size)
        sb.append(",\"whitelistCount\":").append(whitelist.size)
        sb.append(",\"targets\":").append(qList(targets))
        sb.append(",\"whitelist\":").append(qList(whitelist.toList().sorted()))
        sb.append(",\"removed\":").append(qList(removed))
        sb.append(",\"excluded\":").append(qList(excluded))
        sb.append('}')
        return jsonRaw(sb.toString())
    }

    private fun apiHmspushSync(method: String): String {
        if (method != "POST") return jsonError("需要 POST")
        val dir = File("/data/adb/hmspush")
        val candidates: List<String>
        val installed: List<String>
        try {
            val all = AppListProvider.allPackages()
            installed = all
            candidates = all.filter { !HmspushTargetList.isExcluded(File(ctx.config.rootDir), it) }
        } catch (t: Throwable) {
            Logger.w(name, "同步失败（应用枚举不可用）: ${t.message}")
            return jsonError("同步失败（应用枚举不可用）")
        }
        val r = HmspushTargetList.sync(candidates, installed)
        val targets = HmspushTargetList.readPackages(dir)
        val sb = StringBuilder()
        sb.append("{\"ok\":true,\"code\":0")
        sb.append(",\"added\":").append(qList(r.added))
        sb.append(",\"removedByWhitelist\":").append(qList(r.removedByWhitelist))
        sb.append(",\"tombstoned\":").append(qList(r.tombstoned))
        sb.append(",\"dedupedLines\":").append(r.dedupedLines)
        sb.append(",\"targetCount\":").append(targets.size)
        sb.append('}')
        return jsonRaw(sb.toString())
    }

    private fun apiHmspushWhitelistGet(): String {
        val dir = File("/data/adb/hmspush")
        val f = File(dir, HmspushTargetList.WHITELIST_NAME)
        val set = runCatching { HmspushTargetList.readWhitelist(dir) }.getOrElse {
            Logger.w(name, "读取白名单失败: ${it.message}")
            emptySet()
        }
        val content = runCatching { if (f.exists()) f.readText() else "" }.getOrDefault("")
        val sb = StringBuilder()
        sb.append("{\"ok\":true,\"code\":0")
        sb.append(",\"path\":").append(q(f.absolutePath))
        sb.append(",\"exists\":").append(f.exists())
        sb.append(",\"content\":").append(q(content))
        sb.append(",\"whitelist\":").append(qList(set.toList().sorted()))
        sb.append('}')
        return jsonRaw(sb.toString())
    }

    private fun apiHmspushWhitelistSet(method: String, body: String): String {
        if (method != "POST") return jsonError("需要 POST")
        val json = runCatching { org.json.JSONObject(body) }.getOrNull()
            ?: return jsonError("请求体不是 JSON")
        if (!json.has("content")) return jsonError("缺少 content")
        val content = json.optString("content", "")
        val dir = File("/data/adb/hmspush")
        val packages = IncrementalTargetList.parsePackages(content)
        if (!HmspushTargetList.writeWhitelist(dir, packages)) {
            return jsonError("写入白名单失败")
        }
        Logger.i(name, "hmspush 白名单已更新 ${packages.size} 项")
        val targets = HmspushTargetList.readPackages(dir)
        val wl = packages.toSet()
        val removedByWhitelist = targets.filter { wl.contains(it) }
        val sb = StringBuilder()
        sb.append("{\"ok\":true,\"code\":0")
        sb.append(",\"count\":").append(packages.size)
        sb.append(",\"packages\":").append(qList(packages))
        sb.append(",\"removedByWhitelist\":").append(qList(removedByWhitelist))
        sb.append(",\"targetCount\":").append(targets.size)
        sb.append('}')
        return jsonRaw(sb.toString())
    }

    private fun apiHmspushRemovedClear(method: String): String {
        if (method != "POST") return jsonError("需要 POST")
        val dir = File("/data/adb/hmspush")
        val before = HmspushTargetList.readRemoved(dir).size
        val restored = try {
            HmspushTargetList.clearRemoved(dir)
        } catch (t: Throwable) {
            Logger.w(name, "清空墓碑失败: ${t.message}")
            return jsonError("清空墓碑失败: ${t.message}")
        }
        Logger.i(name, "hmspush 墓碑已清空（原有 $before 条，重新纳入 ${restored.size} 个）")
        val targets = HmspushTargetList.readPackages(dir)
        val sb = StringBuilder()
        sb.append("{\"ok\":true,\"code\":0")
        sb.append(",\"cleared\":").append(before)
        sb.append(",\"restored\":").append(qList(restored))
        sb.append(",\"targetCount\":").append(targets.size)
        sb.append('}')
        return jsonRaw(sb.toString())
    }

    private fun apiHmspushRemovedRestore(method: String, body: String): String {
        if (method != "POST") return jsonError("需要 POST")
        val json = runCatching { org.json.JSONObject(body) }.getOrNull()
            ?: return jsonError("请求体不是 JSON")
        val arr = json.optJSONArray("packages") ?: return jsonError("缺少 packages")
        val wanted = ArrayList<String>()
        for (i in 0 until arr.length()) {
            val s = arr.optString(i, "").trim()
            if (s.isNotEmpty()) wanted.add(s)
        }
        if (wanted.isEmpty()) return jsonError("packages 为空")
        val dir = File("/data/adb/hmspush")
        val restored = try {
            HmspushTargetList.restoreRemoved(dir, wanted)
        } catch (t: Throwable) {
            Logger.w(name, "恢复失败: ${t.message}")
            return jsonError("恢复失败: ${t.message}")
        }
        if (restored.isEmpty()) return jsonError("这些包不在墓碑记录中")
        Logger.i(name, "hmspush 撤回删除 ${restored.size} 个：${restored.joinToString(",")}")
        val targets = HmspushTargetList.readPackages(dir)
        val sb = StringBuilder()
        sb.append("{\"ok\":true,\"code\":0")
        sb.append(",\"restored\":").append(qList(restored))
        sb.append(",\"targetCount\":").append(targets.size)
        sb.append('}')
        return jsonRaw(sb.toString())
    }

    private fun apiTrickyStatus(): String {
        val dir = File("/data/adb/tricky_store")
        val conf = File(dir, TrickyStoreTargetList.CONF_NAME)
        val removedFile = File(dir, TrickyStoreTargetList.REMOVED_NAME)
        if (!removedFile.exists()) {
            runCatching { removedFile.parentFile?.mkdirs(); removedFile.writeText("") }
        }
        val targets = IncrementalTargetList.readPackages(conf)
        val removed = IncrementalTargetList.readRemovedPackages(TrickyStoreTargetList.specFor(dir))
        val sb = StringBuilder()
        sb.append("{\"ok\":true,\"code\":0")
        sb.append(",\"confPath\":").append(q(conf.absolutePath))
        sb.append(",\"targetCount\":").append(targets.size)
        sb.append(",\"removed\":").append(qList(removed))
        sb.append('}')
        return jsonRaw(sb.toString())
    }

    private fun apiTrickySync(method: String): String {
        if (method != "POST") return jsonError("需要 POST")
        val all = try {
            AppListProvider.allPackages()
        } catch (t: Throwable) {
            Logger.w(name, "应用枚举失败: ${t.message}")
            return jsonError("应用枚举失败: ${t.message}")
        }
        val r = TrickyStoreTargetList.sync(all)
        Logger.i(
            name,
            "tricky_store 手动同步：新增 ${r.added.size}，记录用户删除 ${r.tombstoned.size}，" +
                "收敛重复行 ${r.dedupedLines}，当前 ${r.total} 个"
        )
        val sb = StringBuilder()
        sb.append("{\"ok\":true,\"code\":0")
        sb.append(",\"added\":").append(qList(r.added))
        sb.append(",\"tombstoned\":").append(qList(r.tombstoned))
        sb.append(",\"dedupedLines\":").append(r.dedupedLines)
        sb.append(",\"targetCount\":").append(r.total)
        sb.append('}')
        return jsonRaw(sb.toString())
    }

    private fun qList(items: Collection<String>): String {
        val sb = StringBuilder("[")
        var first = true
        for (s in items) {
            if (!first) sb.append(',')
            first = false
            sb.append(q(s))
        }
        sb.append(']')
        return sb.toString()
    }

    private fun jsonOk(inner: String): String = jsonRaw("{\"ok\":true,\"code\":0,\"result\":$inner}")

    private fun jsonError(msg: String): String =
        jsonRaw("{\"ok\":false,\"code\":1,\"message\":${q(msg)}}")

    private fun jsonRaw(raw: String): String = raw

    /**
     * Minimal JSON object parser for flat string maps. Only what the WebUI sends
     * ({"path":"...","content":"..."}) is supported; nested structures are not
     * needed and are intentionally rejected to keep the surface tiny.
     */
    private object MiniJson {
        fun parseObject(s: String): Map<String, String>? {
            val t = s.trim()
            if (!t.startsWith("{") || !t.endsWith("}")) return null
            val map = HashMap<String, String>()
            var i = 1
            val n = t.length
            while (i < n - 1) {
                // skip whitespace and commas
                while (i < n && (t[i] == ' ' || t[i] == '\n' || t[i] == '\r' || t[i] == '\t' || t[i] == ',')) i++
                if (i >= n - 1) break
                if (t[i] != '"') return null
                val keyRes = readString(t, i) ?: return null
                val key = keyRes.first
                i = keyRes.second
                while (i < n && t[i] != ':') i++
                if (i >= n) return null
                i++ // skip ':'
                while (i < n && t[i] == ' ') i++
                if (i >= n) return null
                if (t[i] == '"') {
                    val valRes = readString(t, i) ?: return null
                    map[key] = valRes.first
                    i = valRes.second
                } else {
                    // bare token (number/bool/null) up to , or }
                    val start = i
                    while (i < n - 1 && t[i] != ',' && t[i] != '}') i++
                    map[key] = t.substring(start, i).trim()
                }
            }
            return map
        }

        private fun readString(t: String, start: Int): Pair<String, Int>? {
            if (t[start] != '"') return null
            val sb = StringBuilder()
            var i = start + 1
            while (i < t.length) {
                val c = t[i]
                when {
                    c == '\\' && i + 1 < t.length -> {
                        when (val e = t[i + 1]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'u' -> {
                                if (i + 5 < t.length) {
                                    val hex = t.substring(i + 2, i + 6)
                                    sb.append(hex.toInt(16).toChar())
                                    i += 4
                                }
                            }
                            else -> sb.append(e)
                        }
                        i += 2
                    }
                    c == '"' -> return sb.toString() to (i + 1)
                    else -> {
                        sb.append(c)
                        i++
                    }
                }
            }
            return null
        }
    }

    // ======================================================================
    // 自读自检
    // ======================================================================

    /**
     * GET /api/selftest —— 返回最近一次抽检快照（不触发新的检查）。
     * GET /api/selftest?detail=1 —— 附带每条检查明细。
     */
    private fun apiSelfTest(method: String, query: Map<String, String>): String {
        val snap = SelfCheck.last
        val detail = query["detail"] == "1"
        val sb = StringBuilder()
        sb.append("{")
        if (snap == null) {
            sb.append("\"ok\":true,\"hasResult\":false,")
            sb.append("\"level\":0,\"verdict\":\"未抽检\",\"score\":0,")
            sb.append("\"passed\":0,\"warned\":0,\"failed\":0,\"skipped\":0,\"total\":0,\"coverage\":0,")
            sb.append("\"lastRunMs\":0,\"lastError\":").append(quoteJson(SelfCheck.lastError))
            sb.append("}")
            return jsonOk(sb.toString())
        }
        sb.append("\"ok\":true,\"hasResult\":true,")
        sb.append("\"level\":").append(snap.level()).append(",")
        sb.append("\"verdict\":").append(quoteJson(snap.verdict())).append(",")
        sb.append("\"score\":").append(snap.score).append(",")
        sb.append("\"passed\":").append(snap.passed).append(",")
        sb.append("\"warned\":").append(snap.warned).append(",")
        sb.append("\"failed\":").append(snap.failed).append(",")
        sb.append("\"skipped\":").append(snap.skipped).append(",")
        sb.append("\"total\":").append(snap.total).append(",")
        sb.append("\"scored\":").append(snap.scored).append(",")
        sb.append("\"coverage\":").append(snap.coverage).append(",")
        sb.append("\"elapsedMs\":").append(snap.elapsedMs).append(",")
        sb.append("\"lastRunMs\":").append(snap.ts).append(",")
        sb.append("\"lastError\":").append(quoteJson(SelfCheck.lastError))
        if (detail) {
            sb.append(",\"items\":[")
            snap.items.forEachIndexed { i, it ->
                if (i > 0) sb.append(",")
                sb.append("{")
                sb.append("\"id\":").append(quoteJson(it.id)).append(",")
                sb.append("\"group\":").append(quoteJson(it.group)).append(",")
                sb.append("\"label\":").append(quoteJson(it.label)).append(",")
                sb.append("\"status\":").append(quoteJson(it.status.name)).append(",")
                sb.append("\"expect\":").append(quoteJson(it.expect)).append(",")
                sb.append("\"actual\":").append(quoteJson(it.actual)).append(",")
                sb.append("\"detail\":").append(quoteJson(it.detail))
                sb.append("}")
            }
            sb.append("]")
        }
        sb.append("}")
        return jsonOk(sb.toString())
    }

    /** POST /api/selftest/run —— 立即触发一次抽检（调试用）。 */
    private fun apiSelfTestRun(method: String): String {
        if (method != "POST") return jsonError("需要 POST")
        return try {
            val snap = SelfCheck.runOnce(ctx)
            val sb = StringBuilder()
            sb.append("{\"ok\":true,\"score\":").append(snap.score)
            sb.append(",\"passed\":").append(snap.passed)
            sb.append(",\"warned\":").append(snap.warned)
            sb.append(",\"failed\":").append(snap.failed)
            sb.append(",\"skipped\":").append(snap.skipped)
            sb.append(",\"coverage\":").append(snap.coverage)
            sb.append(",\"verdict\":").append(quoteJson(snap.verdict()))
            sb.append("}")
            jsonOk(sb.toString())
        } catch (t: Throwable) {
            jsonError("抽检失败: " + (t.message ?: t.javaClass.simpleName))
        }
    }

}
