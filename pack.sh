#!/system/bin/sh
# =============================================================
# pack.sh —— ZhangProtect-Android 打包 + SHA256 完整性自检脚本
#
# 用法:  sh pack.sh
#        （可在 MT 管理器中直接运行；无需电脑、无需安装 zip）
#
# 设计目标（v5，2026-10-22 增补打包前资源检查与清理）：
#   * **打包前先净化母版**：自动删除 dex 运行期产生的污染目录/文件，
#     以及 system/ 下的 0 字节占位，避免脏内容进入发布包；
#   * **打包前校验 APK 有效性**：system/app 下每个内置 APK 必须是
#     非空、ZIP 结构完整、含 AndroidManifest.xml 与 classes.dex 的真实包，
#     任何一项不合格立即中止打包；
#   * **模块自包含**：打包/校验所需的工具全部放在模块目录 tools/ 中，
#     与 aapt / shfmt 采用同样的「随模块分发」策略；
#   * **零系统依赖**：tools/ 内为纯 Python 实现（zippack.py / zipcheck.py /
#     apkcheck.py），不依赖 Android 上罕见的 `zip` 命令，也不依赖 `unzip` 二进制；
#   * **全程进度可见**：打包/解压/SHA256 校验每个阶段都持续打印进度
#     （阶段标题 + 百分比 + 文件数 + 字节数 + 耗时），并在每条 echo 后
#     立即输出，用户不会「干等结果」。Python 以 -u 无缓冲运行。
#   * 只要求系统提供 python3（Android 10+ 默认内置 /system/bin/python3）。
#     若系统确实没有 python3，可从 https://github.com/termux 或
#     模块仓库补入 tools/python3 后再运行。
#   * 保留 v1 全部安全行为：前置检查、最多 3 次重试、SHA256 逐文件比对。
#
# 行为:
#   0. 【前置检查】必须存在 webroot/index.html + webroot/config.json + Main.dex，
#      且 Main.dex 必须包含 HttpBackend 标记（否则说明是旧 dex，拒绝打包）；
#   1. 【资源检查与清理】删除母版中不该存在的内容：
#        - system/ 下除 app/ 以外的子目录（product/system_ext/tools/webroot…）
#        - 顶层 system_ext/ 、product/ 、data/
#        - Main.dex.bak* 、Main.dex.old
#        - system/ 下任何 0 字节文件
#      设 KEEP_DIRTY=1 可跳过清理、仅做检查（排查用）；
#   2. 【APK 校验】system/app 下每个 APK 必须有效，否则中止；
#   3. 【打包】「脚本所在目录的所有文件」，**保留 Unix 权限位**（755/644 原样写入）；
#   4. 产物输出到 上层目录/ZhangProtect-Android.zip；
#   5. 解压回工作区，按 SHA256 逐文件比对，校验完全一致；
#   6. 校验不通过自动重跑，最多 3 次。
#
# 退出码: 0=成功  1=前置检查/资源校验失败或三次校验均失败  2=缺少 python3 运行时
# =============================================================

# ---- 统一以脚本所在目录为基准（不受调用位置影响）----
SRC="$(cd "$(dirname "$0")" && pwd)"
OUT="$(cd "$SRC/.." && pwd)/ZhangProtect-Android.zip"
WORK="$(mktemp -d 2>/dev/null || echo /data/local/tmp/packwork.$$)"
# mktemp 与 /data/local/tmp 都可能不可用（无 root / 受限 SELinux）。
# 兜底到脚本所在目录下的临时工作区，最后无论如何都会被 trap 清理。
if ! mkdir -p "$WORK" 2>/dev/null || [ ! -w "$WORK" ]; then
    WORK="$SRC/.packwork.$$"
    if ! mkdir -p "$WORK" 2>/dev/null; then
        echo "[!] 无法创建临时工作区（尝试过 mktemp、/data/local/tmp、$SRC）"
        exit 1
    fi
fi
MAX_RETRY=3
# 重试计数器：必须在使用前初始化，否则 `[ "" -lt 3 ]` 会报
# "integer expression expected"（Android toybox sh），循环直接不执行。
retry=0
# KEEP_DIRTY / SRC 等变量在 toybox sh 下不会因未定义而报错，但业务逻辑
# 依赖它等于 "1"，这里显式初始化避免歧义。
KEEP_DIRTY="${KEEP_DIRTY:-0}"

cleanup() { rm -rf "$WORK"; }
trap cleanup EXIT INT TERM HUP

# 统一的分隔线/步骤函数，保证输出节奏清晰、实时。
LINE="============================================================"
step() { echo; echo "$LINE"; echo "== $*"; echo "$LINE"; }

start_ts=$(date +%s 2>/dev/null || echo 0)
# date 在异常情况下可能输出非数字，统一归零，避免后续整数比较报
# "integer expression expected"（toybox sh 对空串/非数字极敏感）。
case "$start_ts" in
    ''|*[!0-9]*) start_ts=0 ;;
esac
elapsed() {
    now=$(date +%s 2>/dev/null || echo 0)
    case "$now" in
        ''|*[!0-9]*) now=0 ;;
    esac
    if [ "$start_ts" -gt 0 ] 2>/dev/null && [ "$now" -ge "$start_ts" ] 2>/dev/null; then
        echo "$((now - start_ts))s"
    else
        echo "?"
    fi
}

step "ZhangProtect-Android 打包 (pack.sh v4)"
echo "== 源码目录(SRC): $SRC"
echo "== 输出产物(OUT): $OUT"
echo "== 工作区(WORK): $WORK"
echo "== 开始时间: $(date '+%Y-%m-%d %H:%M:%S' 2>/dev/null)"

# -------------------------------------------------------------
# 探测 python3：本模块已内置 Python 运行时（Python.zip → /data/Python），
# 统一通过 tools/python3 入口调用（它会设置 PYTHONHOME / LD_LIBRARY_PATH，
# 这一步是必须的：/data/Python/bin/python3.13 依赖 libpython3.13.so，
# 不设 LD_LIBRARY_PATH 会报 "CANNOT LINK EXECUTABLE"）。
# -------------------------------------------------------------
find_python() {
    # 1) 模块自带 tools/python3（统一入口，首选）
    #    注意：模块位于 /data/media（FUSE 挂载），文件可能没有执行位，
    #    因此这里用 `-f` 判断存在性，再用 `sh` 显式调用。
    if [ -f "$SRC/tools/python3" ]; then
        echo "sh:$SRC/tools/python3"; return 0
    fi
    # 2) 模块内置运行时的**包装**（动态生成一个，保证环境变量正确）
    if [ -f /data/Python/bin/python3.13 ]; then
        WRAP="$WORK/python3"
        {
            echo '#!/system/bin/sh'
            echo 'PREFIX=/data/Python'
            echo 'export PYTHONHOME=$PREFIX'
            echo 'export LD_LIBRARY_PATH=$PREFIX/lib:$LD_LIBRARY_PATH'
            echo 'exec $PREFIX/bin/python3.13 "$@"'
        } >"$WRAP"
        chmod 755 "$WRAP"
        echo "$WRAP"; return 0
    fi
    # 3) 独立 Python 模块（PythonforAndroid）提供的系统包装
    if [ -f /system/bin/python3 ]; then
        echo /system/bin/python3; return 0
    fi
    # 4) PATH
    p="$(command -v python3 2>/dev/null)"
    if [ -n "$p" ] && [ -f "$p" ]; then echo "$p"; return 0; fi
    # 5) 其它常见位置
    for cand in /system/xbin/python3 /data/debian/usr/bin/python3; do
        if [ -f "$cand" ]; then echo "$cand"; return 0; fi
    done
    return 1
}

step "步骤 1/6：探测 Python 运行时"
PY_SPEC="$(find_python)"
if [ -z "$PY_SPEC" ]; then
    echo "[!] 未找到 python3 —— 打包与校验都依赖它。"
    echo "    本模块内置了 Python 运行时（Python.zip → /data/Python），"
    echo "    请确认模块已通过 service.sh 完成首次解压，或手动运行："
    echo "      sh \"$SRC/tools/python3\" -c 'print(1)'"
    exit 2
fi

# 支持 "sh:<脚本>" 形式（FUSE 下无执行位的模块自带脚本）
case "$PY_SPEC" in
sh:*)
    PY_RUN="sh"
    PY_ARG="${PY_SPEC#sh:}"
    ;;
*) PY_RUN="$PY_SPEC"; PY_ARG="" ;;
esac

echo "[+] 运行时: python3 = ${PY_ARG:-$PY_RUN}"

# 运行自检：确保 zipfile / hashlib 可用（链接正常）
echo "[+] 自检 python3（import zipfile/hashlib）..."
if ! $PY_RUN $PY_ARG -c 'import sys, zipfile, hashlib' >/dev/null 2>&1; then
    echo "[!] python3 运行时不可用（缺少 zipfile/hashlib 或链接失败）"
    exit 2
fi
echo "[+] python3 运行时自检通过"

# -------------------------------------------------------------
# 自带工具定位（tools/ 随模块分发；缺失则视为损坏，直接报错）
# -------------------------------------------------------------
step "步骤 2/6：定位模块自带工具"
ZIPPACK="$SRC/tools/zippack.py"
ZIPCHECK="$SRC/tools/zipcheck.py"

if [ ! -f "$ZIPPACK" ]; then
    echo "[!] 缺少模块自带工具: tools/zippack.py"
    exit 1
fi
if [ ! -f "$ZIPCHECK" ]; then
    echo "[!] 缺少模块自带工具: tools/zipcheck.py"
    exit 1
fi
echo "[+] 自带工具: zippack.py / zipcheck.py"

# -------------------------------------------------------------
# 前置检查(0): 防止再次打出「无 WebUI / 旧 dex」的坏包
# -------------------------------------------------------------
step "步骤 3/6：前置检查（必需文件）"
precheck() {
    rc=0
    if [ ! -f "$SRC/webroot/index.html" ]; then
        echo "[!] 前置检查失败: 缺少 webroot/index.html（WebUI 入口，KernelSU 无处渲染）"
        rc=1
    fi
    if [ ! -f "$SRC/webroot/config.json" ]; then
        echo "[!] 前置检查失败: 缺少 webroot/config.json（WebUI X 宿主清单）"
        rc=1
    fi
    if [ ! -f "$SRC/Main.dex" ]; then
        echo "[!] 前置检查失败: 缺少 Main.dex"
        rc=1
    elif ! grep -aq 'HttpBackend' "$SRC/Main.dex"; then
        echo "[!] 前置检查失败: Main.dex 不含 HttpBackend 标记（疑似旧 dex），WebUI 将无数据后端"
        rc=1
    fi
    if [ "$rc" -ne 0 ]; then
        return 1
    fi
    echo "[+] 前置检查通过: webroot/index.html + webroot/config.json + 含 HttpBackend 的 Main.dex 均就绪"
    return 0
}

precheck || exit 1

# -------------------------------------------------------------
# 资源清理：删除不应存在于母版的运行期产物
#
# 背景（2026-10-22）：在母版目录里直接跑 dex，会产生以下污染：
#   * system/<product|system_ext|tools|webroot>  —— copyMount() 把根目录子项
#     递归复制进 system/ 的副本；其中 product/system_ext 的 APK 是 0 字节占位
#   * 顶层 system_ext/ 、product/ 、data/         —— dex 运行期自动创建
#   * Main.dex.bak* / Main.dex.old                —— 手工备份残留
# 这些会让母版体积虚高、0 字节 APK 混进包、甚至干扰元模块挂载。
# 默认自动清理；设 KEEP_DIRTY=1 可跳过（仅用于排查）。
# -------------------------------------------------------------
step "步骤 4/6：资源检查与清理"

CLEANED=0

# allow 白名单：system/ 下只允许存在这些子目录
#   app      —— 内置系统应用（唯一合法的 system 子项）
SYSTEM_ALLOW="app"

clean_system_subdirs() {
    sysdir="$SRC/system"
    [ -d "$sysdir" ] || return 0
    for d in "$sysdir"/*; do
        [ -e "$d" ] || continue
        [ -d "$d" ] || continue
        name="${d##*/}"
        case " $SYSTEM_ALLOW " in
            *" $name "*) continue ;;
        esac
        if [ "$KEEP_DIRTY" = "1" ]; then
            echo "[!] 保留（KEEP_DIRTY=1）: system/$name"
            continue
        fi
        rm -rf "$d" && {
            echo "[-] 已清理: system/$name（运行期产物）"
            CLEANED=$((CLEANED + 1))
        }
    done
}

clean_top_level() {
    # 顶层不该出现的目录/文件（dex 运行期产物、手工备份）
    for name in system_ext product data; do
        t="$SRC/$name"
        [ -e "$t" ] || continue
        if [ "$KEEP_DIRTY" = "1" ]; then
            echo "[!] 保留（KEEP_DIRTY=1）: $name"
            continue
        fi
        rm -rf "$t" && {
            echo "[-] 已清理: $name/（dex 运行期自动创建）"
            CLEANED=$((CLEANED + 1))
        }
    done

    for t in "$SRC"/Main.dex.bak* "$SRC"/Main.dex.old; do
        [ -e "$t" ] || continue
        if [ "$KEEP_DIRTY" = "1" ]; then
            echo "[!] 保留（KEEP_DIRTY=1）: ${t##*/}"
            continue
        fi
        rm -f "$t" && {
            echo "[-] 已清理: ${t##*/}（手工备份残留）"
            CLEANED=$((CLEANED + 1))
        }
    done
}

clean_zero_byte() {
    # system/ 下的 0 字节文件一律清除（典型污染占位）
    [ -d "$SRC/system" ] || return 0
    for f in $(find "$SRC/system" -type f -size 0 2>/dev/null); do
        if [ "$KEEP_DIRTY" = "1" ]; then
            echo "[!] 保留（KEEP_DIRTY=1）: ${f#$SRC/}"
            continue
        fi
        rm -f "$f" && {
            echo "[-] 已清理: ${f#$SRC/}（0 字节）"
            CLEANED=$((CLEANED + 1))
        }
    done
}

if [ "$KEEP_DIRTY" = "1" ]; then
    echo "[!] KEEP_DIRTY=1 —— 跳过清理，仅做检查"
fi

clean_system_subdirs
clean_top_level
clean_zero_byte

if [ "$CLEANED" -eq 0 ]; then
    echo "[+] 无需清理，母版已干净"
else
    echo "[+] 清理完成，共处理 $CLEANED 项"
fi

# -------------------------------------------------------------
# module.prop 归一化：发布包必须是「初始态」，不能带上开发机的运行状态
#
# 背景：自检每 30s 会把真实状态写进 module.prop 的 description，例如
#   description=🟢 ZhangProtect｜自检 31/31 通过 · 已验证项正常，6 项未验证 · 覆盖 84%
# 若母版就是开发机那份，直接打包等于把「这一台机器的瞬时状态」发给所有人。
# 发布包必须回到确定性的初始态，由用户设备上的自检在首次抽检后自行写入。
#
# 只原位替换 description 一行，其余字段与顺序不动；已是默认值则不重写（幂等）。
# -------------------------------------------------------------
MODULE_PROP="$SRC/module.prop"
DEFAULT_DESC="⚪ ZhangProtect｜自检未运行"

normalize_module_prop() {
    if [ ! -f "$MODULE_PROP" ]; then
        echo "[!] 跳过 module.prop 归一化：文件不存在"
        return 0
    fi

    if [ "$KEEP_DIRTY" = "1" ]; then
        echo "[!] 保留（KEEP_DIRTY=1）: module.prop 不归一化"
        return 0
    fi

    cur=$(grep '^description=' "$MODULE_PROP" 2>/dev/null | head -n 1 | sed 's/^description=//')

    if [ "$cur" = "$DEFAULT_DESC" ]; then
        echo "[+] module.prop 已是默认态（$DEFAULT_DESC）"
        return 0
    fi

    tmp="$MODULE_PROP.norm.$$"
    # 逐行重写：命中 description= 就地替换，其余原样输出 -> 字段顺序不变
    replaced=0
    while IFS= read -r line || [ -n "$line" ]; do
        case "$line" in
            description=*)
                echo "description=$DEFAULT_DESC"
                replaced=1
                ;;
            *)
                echo "$line"
                ;;
        esac
    done < "$MODULE_PROP" > "$tmp"

    if [ "$replaced" -eq 0 ]; then
        echo "description=$DEFAULT_DESC" >> "$tmp"
    fi

    chmod --reference="$MODULE_PROP" "$tmp" 2>/dev/null || chmod 644 "$tmp"
    mv -f "$tmp" "$MODULE_PROP"

    echo "[-] module.prop 已归一化"
    if [ -n "$cur" ]; then
        echo "    原值: $cur"
    else
        echo "    原值: （原文件无 description 行，已追加）"
    fi
    echo "    新值: $DEFAULT_DESC"
}

normalize_module_prop

# 清理后再确认 system/ 结构
if [ -d "$SRC/system" ]; then
    remain=""
    for d in "$SRC/system"/*; do
        [ -d "$d" ] || continue
        remain="$remain ${d##*/}"
    done
    echo "[+] system/ 子目录:$remain"
fi

# -------------------------------------------------------------
# APK 有效性校验：system/app 下每个 APK 必须真实可用
# -------------------------------------------------------------
step "步骤 5/6：校验 system/app 内 APK 有效性"

APKCHECK="$SRC/tools/apkcheck.py"
if [ ! -f "$APKCHECK" ]; then
    echo "[!] 缺少 tools/apkcheck.py，无法校验 APK 有效性"
    exit 1
fi

if [ ! -d "$SRC/system/app" ]; then
    echo "[!] 缺少 system/app 目录（模块内置系统应用将全部缺失）"
    exit 1
fi

echo "[>] 开始校验（非空 / ZIP 结构 / AndroidManifest.xml / classes.dex / CRC）..."
if ! $PY_RUN $PY_ARG -u "$APKCHECK" "$SRC/system/app"; then
    echo ""
    echo "[!] APK 校验未通过，拒绝打包。"
    echo "    请删除或替换上方列出的不合格条目后重试。"
    exit 1
fi
echo "[+] APK 校验通过"

while [ "$retry" -lt "$MAX_RETRY" ]; do
    retry=$((retry + 1))
    step "步骤 6/6：打包（第 $retry 次尝试 / 共 $MAX_RETRY 次）"

    rm -f "$OUT"

    # 1) 打包到临时文件（tools/zippack.py，保留权限位；内部打印进度）
    TMPZIP="$WORK/ZhangProtect-Android.zip"
    rm -f "$TMPZIP"
    echo "[>] 调用 zippack.py 开始打包（下方为其实时进度）..."
    if ! $PY_RUN $PY_ARG -u "$ZIPPACK" "$SRC" "$TMPZIP"; then
        echo "[!] 打包失败，重试..."
        continue
    fi
    if [ ! -f "$TMPZIP" ]; then
        echo "[!] 未生成 zip，重试..."
        continue
    fi

    # 2) 移动到目标位置（成功后才落盘，避免半成品）
    if ! mv -f "$TMPZIP" "$OUT"; then
        echo "[!] 产物移动到 $OUT 失败，重试..."
        continue
    fi
    echo "[+] 打包完成: $OUT ($(wc -c < "$OUT") 字节，累计 $(elapsed))"

    # 3) 解压 + SHA256 逐文件校验（tools/zipcheck.py；内部打印进度）
    step "步骤 6/6：解压 + SHA256 逐文件校验（第 $retry 次尝试）"
    echo "[>] 调用 zipcheck.py 开始校验（下方为其实时进度）..."
    # 每次校验前清空解压目录：zipcheck.py 复用同一目录时，
    # 上一轮的残留文件会让本轮比对产生"多余文件"假失败。
    rm -rf "$WORK/unzip"
    if $PY_RUN $PY_ARG -u "$ZIPCHECK" "$OUT" "$SRC" "$WORK/unzip"; then
        step "成功 ✅"
        echo "[+] 产物: $OUT"
        echo "[+] 大小: $(wc -c < "$OUT") 字节"
        echo "[+] 耗时: $(elapsed)"
        exit 0
    fi
    echo "[!] 校验未通过，将在清理后重试..."
done

step "失败 ❌"
# 失败收尾：删除可能残留的半成品产物，避免用户拿到未通过校验的 zip 误刷。
# 历史行为：重试耗尽后 $OUT 会留在上层目录（最后一次打包已 mv 过去但校验失败），
# 极易被误认为是可用产物。
if [ -f "$OUT" ]; then
    rm -f "$OUT"
    echo "[!] 已删除未通过校验的产物: $OUT"
fi
echo "[!] $MAX_RETRY 次校验均未通过，请检查上方差异明细。"
echo "[!] 耗时: $(elapsed)"
exit 1