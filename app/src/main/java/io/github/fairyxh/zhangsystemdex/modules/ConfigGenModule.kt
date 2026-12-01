package io.github.fairyxh.zhangsystemdex.modules

import io.github.fairyxh.zhangsystemdex.core.AppListProvider
import io.github.fairyxh.zhangsystemdex.core.BuiltinPackages
import io.github.fairyxh.zhangsystemdex.core.DaemonLoop
import io.github.fairyxh.zhangsystemdex.core.DexContext
import io.github.fairyxh.zhangsystemdex.core.FileUtils
import io.github.fairyxh.zhangsystemdex.core.GameListProvider
import io.github.fairyxh.zhangsystemdex.core.HmspushTargetList
import io.github.fairyxh.zhangsystemdex.core.Logger
import io.github.fairyxh.zhangsystemdex.core.TrickyStoreTargetList
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Generated configuration: HideMyAppList config.json, DoNotTryAccessibility
 * rules XML and incremental tricky_store/hmspush target lists. All JSON is
 * built through org.json. Replaces HideMyApplistJsonUpdate.sh,
 * DoNotTryAccessibility_Main.sh, tricky_store_target_set.sh and
 * hmspush_target_set.sh.
 */
class ConfigGenModule(
    ctx: DexContext,
    private val scanner: LSPosedScannerModule,
) : DaemonLoop(ctx, 600_000L, pauseAware = false) {
    override val name: String get() = "ConfigGen"

    private val extBlacklistPattern = listOf(
        "com.miui", "com.xiaomi", "com.lbe.security.miui", "com.coolapk.market",
        "com.huawei.hwid", "com.tencent.mm", "com.tencent.mobileqq", "com.microsoft.emmx",
        "com.agc.gcam84", "com.miui.weather2", "luna.safe.luna", "com.xiaomi.market",
        "com.oplus", "com.coloros", "com.heytap", "com.finshell",
    )

    private val extraBlacklist = listOf(
        "org.lsposed.lspatch", "com.omarea.vtools", "io.github.vvb2060.mahoshojo",
        "icu.nullptr.applistdetector", "com.tsng.hidemyapplist", "com.byxiaorun.detector",
        "com.zhenxi.hunter", "luna.safe.luna", "icu.nullptr.nativetest",
        "io.github.huskydg.memorydetector", "me.garfieldhan.holmes", "bin.mt.plus",
        "bin.mt.termex", "org.lsposed.manager", "com.remoteenv.collector","org.localsend.localsend_app",
    )

    private val moreWhiteList = listOf(
        "com.hicorenational.antifraud", "com.coloros.phonemanager", "com.oplus.safecenter",
        "com.oplus.pay", "com.oplus.appplatform",
    )

    override fun onStart() {
        Logger.i(name, "模块启动，首次全量生成（含 Xposed 扫描）")
        generateHma(forceScan = true)
    }

    override fun tick() {
        generateHma(forceScan = false)
    }

    fun generateHma(forceScan: Boolean) {
        try {
            val xposedPackages = scanner.scan(forceScan).map { it.packageName }.toSet()
            // 扫描结果回写全局名单：LSPosed 模块自动成为「重点保护 + 隐藏目标」，
            // 无需用户手工维护，也不需要在保活/OOM/Doze 里另外配一遍。
            BuiltinPackages.updateLsposed(xposedPackages)
            val thirdParty = AppListProvider.thirdPartyPackages().toSet()
            val ime = AppListProvider.inputMethods()
            val games = GameListProvider.refresh(ctx.config.switch("read_game_list_enable")).toSet()
            val userBlack = readUserBlacklist()

            val whiteSys = mutableSetOf<String>()
            for (pkg in AppListProvider.allPackages()) {
                if (pkg.startsWith("com.android.") || pkg.startsWith("com.google.")) whiteSys.add(pkg)
            }
            whiteSys.addAll(ime)
            whiteSys.addAll(games)

            // 内置包名（含用户追加项）必须先进入黑名单池：
            // 它们只作为「被隐藏目标」，绝不能自己进入 scope 被启用隐藏。
            // 历史上这里漏掉 BuiltinPackages，导致 com.byyoung.setting、
            // 以及在 LSPosed 扫描后又被清理出 xposedPackages 的模块漏进 scope。
            val builtinAll = BuiltinPackages.effectiveAll(ctx.config.rootDir)
            val blackPool = linkedSetOf<String>()
            blackPool.addAll(builtinAll)
            blackPool.addAll(xposedPackages)
            blackPool.addAll(extraBlacklist)
            blackPool.add("icu.nullptr.applistdetector")
            blackPool.addAll(userBlack)

            val whiteMode = mutableListOf<String>()
            val blackMode = mutableListOf<String>()
            for (pkg in thirdParty) {
                if (pkg.startsWith("com.android.") || pkg.startsWith("com.google.")) continue
                // 黑名单池应用（Xposed 模块/额外黑名单/用户黑名单/检测器）只作为被隐藏目标，
                // 本身不应进入 scope 被启用隐藏。
                if (pkg in blackPool) continue
                when {
                    matchesAny(pkg, extBlacklistPattern) -> blackMode.add(pkg)
                    pkg in moreWhiteList -> whiteMode.add(pkg)
                    else -> whiteMode.add(pkg)
                }
            }
            whiteMode.addAll(moreWhiteList)

            val scope = JSONObject()
            for (pkg in whiteMode) scope.put(pkg, scopeEntry(useWhitelist = true))
            for (pkg in blackMode) scope.put(pkg, scopeEntry(useWhitelist = false))

            val whiteAppList = JSONArray()
            val baseWhite = listOf(
                "com.miui.securitycenter", "com.miui.guardprovider", "com.huawei.hwid",
                "com.tencent.mm", "com.tencent.mobileqq", "com.google.android.webview",
                "com.microsoft.emmx", "com.eg.android.AlipayGphone", "com.miui.mediaeditor",
                "com.miui.gallery", "com.android.camera", "com.oplus.appplatform",
                "com.coloros.gallery3d",
            )
            for (p in baseWhite) whiteAppList.put(p)
            for (p in whiteSys) whiteAppList.put(p)

            val blackAppList = JSONArray()
            for (p in blackPool) blackAppList.put(p)

            val templates = JSONObject()
            templates.put("Zhang-Protect-WhiteList", JSONObject()
                .put("appList", whiteAppList)
                .put("isWhitelist", true)
                .put("mapsRules", JSONArray())
                .put("queryParamRules", JSONArray()))
            templates.put("Zhang-Protect-BlackList", JSONObject()
                .put("appList", blackAppList)
                .put("isWhitelist", false)
                .put("mapsRules", JSONArray())
                .put("queryParamRules", JSONArray()))

            val root = JSONObject()
            root.put("configVersion", 90)
            root.put("detailLog", false)
            root.put("maxLogSize", 256)
            root.put("forceMountData", true)
            root.put("scope", scope)
            root.put("templates", templates)

            val jsonText = root.toString(2)
            val hmaData = File("/data/data/com.tsng.hidemyapplist/files/config.json")
            if (hmaData.parentFile?.exists() == true) {
                hmaData.writeText(jsonText)
                Logger.i(name, "HMA 配置已写入 ${hmaData.path}")
            }
            val moduleCopy = File(ctx.modDir, "ZhangSetting/隐藏应用列表全隐藏.json")
            moduleCopy.parentFile?.mkdirs()
            moduleCopy.writeText(jsonText)
            // 另外生成一份 config.json 同名副本（HMA 可直接读取/恢复，与 HMA 数据目录同构）
            val moduleConfigCopy = File(ctx.modDir, "ZhangSetting/config.json")
            try {
                moduleConfigCopy.writeText(jsonText)
            } catch (t: Throwable) {
                Logger.w(name, "写入 ZhangSetting/config.json 副本失败: ${t.message}")
            }
            val downloadDir = File("/data/media/0/Download/ZhangSetting")
            downloadDir.mkdirs()
            FileUtils.copyFile(moduleCopy, File(downloadDir, moduleCopy.name))
            FileUtils.copyDirRecursive(File(ctx.modDir, "ZhangSetting"), downloadDir)
            Logger.i(name, "HMA 配置已生成（白名单模式=${whiteMode.size}，黑名单模式=${blackMode.size}，黑名单池=${blackPool.size}）")
        } catch (t: Throwable) {
            Logger.e(name, "生成 HMA 配置失败", t)
        }
    }

    fun generateDoNotTryAccessibility() {
        try {
            val packages = AppListProvider.thirdPartyPackages()
            val sb = StringBuilder()
            sb.append("<?xml version=\"1.0\" encoding=\"utf-8\" standalone=\"yes\" ?>\n")
            sb.append("<map>\n")
            sb.append("    <set name=\"_block_apps\">\n")
            for (pkg in packages) {
                sb.append("        <string>").append(pkg).append("</string>\n")
            }
            sb.append("    </set>\n")
            sb.append("</map>\n")
            val xmlFile = File(ctx.modDir, "ZhangSetting/DoNotTryAccessibility规则.xml")
            xmlFile.parentFile?.mkdirs()
            xmlFile.writeText(sb.toString())
            val downloadDir = File("/data/media/0/Download/ZhangSetting")
            downloadDir.mkdirs()
            FileUtils.copyFile(xmlFile, File(downloadDir, xmlFile.name))
            FileUtils.copyDirRecursive(File(ctx.modDir, "ZhangSetting"), downloadDir)
            Logger.i(name, "已生成 DoNotTryAccessibility 规则（${packages.size} 个应用）")
        } catch (t: Throwable) {
            Logger.w(name, "生成 DoNotTryAccessibility 失败: ${t.message}")
        }
    }

    fun updateTargetList(kind: String) {
        try {
            when (kind) {
                "tricky" -> updateTrickyStore()
                "hmspush" -> updateHmspush()
            }
        } catch (t: Throwable) {
            Logger.w(name, "生成 $kind 目标列表失败: ${t.message}")
        }
    }

    private fun updateTrickyStore() {
        // 契约：TrickyStore 无白名单，sync 内部把 candidates 同时作为已安装集合
        val all = AppListProvider.allPackages()
        val r = TrickyStoreTargetList.sync(all)
        if (r.changed) {
            Logger.i(
                name,
                "tricky_store 同步：新增 ${r.added.size}，去重 ${r.dedupedLines}，" +
                    "白名单剔除 ${r.removedByWhitelist.size}，墓碑 ${r.tombstoned.size}，总计 ${r.total}"
            )
        }
    }

    private fun updateHmspush() {
        val installed = AppListProvider.allPackages()
        val gamePause = GameListProvider.games().toSet()
        val candidates = AppListProvider.thirdPartyPackages()
            .filter { !HmspushTargetList.isExcluded(File(ctx.config.rootDir), it) && it !in gamePause }
        val r = HmspushTargetList.sync(candidates, installed)
        if (r.changed) {
            Logger.i(
                name,
                "hmspush 同步：新增 ${r.added.size}，去重 ${r.dedupedLines}，" +
                    "白名单剔除 ${r.removedByWhitelist.size}，墓碑 ${r.tombstoned.size}，总计 ${r.total}"
            )
        }
    }

    private fun readUserBlacklist(): List<String> {
        // 注意：用户文件可能是旧版本写入的，未必包含后来新增的内置项。
        // 因此这里返回「用户文件 ∪ 内置 hma 类目 ∪ 全局追加项」，保证内置项
        // 不会因为文件陈旧而丢失。
        val out = LinkedHashSet<String>()
        val f = File(ctx.config.rootDir, "HideMyAppList_MoreBlack.txt")
        if (f.exists()) {
            f.readLines()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .forEach { out.add(it.removePrefix("+").trim()) }
        }
        out.addAll(BuiltinPackages.effectiveOf(ctx.config.rootDir, "hma"))
        return out.filter { it.isNotEmpty() }.toList()
    }

    private fun scopeEntry(useWhitelist: Boolean): JSONObject {
        val hooks = JSONArray()
        for (h in listOf("Maps scan", "Intent queries", "ID detections", "API requests")) hooks.put(h)
        val templates = JSONArray()
        templates.put(if (useWhitelist) "Zhang-Protect-WhiteList" else "Zhang-Protect-BlackList")
        return JSONObject()
            .put("applyHooks", hooks)
            .put("applyTemplates", templates)
            .put("enableAllHooks", true)
            .put("excludeSystemApps", false)
            .put("aggressiveFilter", true)
            .put("extraAppList", JSONArray())
            .put("extraMapsRules", JSONArray())
            .put("extraQueryParamRules", JSONArray())
            .put("useWhitelist", useWhitelist)
    }

    private fun matchesAny(pkg: String, patterns: List<String>): Boolean =
        patterns.any { pkg.contains(it) }
}
