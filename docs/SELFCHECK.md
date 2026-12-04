# 自读自检（SelfCheck）设计说明

> 面向后续接手者的实现事实记录。所有数字均为真机（OnePlus PKG110 / Android 15 / ColorOS / arm64 / KernelSU）实测。

## 1. 它是什么

`SelfCheck.kt` 是一个**周期性读回校验**引擎：把模块「写入系统的意图」与「从系统读回的当前值」逐条比对，每 30s 跑一轮。

与已有的 `SelfTest.kt` 是两件不同的事：

| | SelfTest.kt | SelfCheck.kt |
|---|---|---|
| 形式 | 一次性主动探测 | 周期性读回比对 |
| 行为 | 调模块方法看有无异常，部分项会 re-apply | 只读，零副作用 |
| 用途 | 人工调试 | 常驻健康监测 |

**不要把它们合并**。SelfTest 的 re-apply 会掩盖真实故障，正是自检要避免的做法。

## 2. 四条设计原则

1. **不伪造**：没跑过的检查不报 PASS；读不到就 SKIP 并写明原因。
2. **只比对自己写的**：Doze 白名单只校验 `doze.conf` 里的包，系统/用户另行添加的条目一概不管。
3. **零副作用**：所有检查都是读文件 / 读 sysfs / 跑只读命令。
4. **可解释**：每条都有 `id / group / label / status / expect / actual / detail`。

## 3. 计分口径（重要，曾被改过）

```
scored  = passed + warned + failed      // 已验证项，SKIP 不计入
score   = round((passed + warned) * 100 / scored)
coverage= round(scored * 100 / total)   // 覆盖率，单独暴露
```

- `score` 只表示**已验证项的正确率**，不因「功能关着没跑」而虚低；
- 但 SKIP **绝不等于通过**：`coverage` 单独对外，`verdict` 必须写明「N 项未验证」；
- `level()`：`failed>0 → 3(红)`；`warned>0 → 2(黄)`；`skipped>0 && coverage<80 → 2(黄)`；否则 `1(绿)`。最后一条是防止绿点掩盖覆盖不足。

## 4. 检查分组（10 组 / 37 项）

| 分组 | 覆盖内容 |
|---|---|
| 内核与运行时 | pid、抽检周期、SystemCapabilities 动态推导值 |
| 网络加速 | rmem_max / wmem_max / backlog / rps_sock_flow、RPS 掩码、网络降温档 |
| 省电与电源 | CPU 无锁频、Doze 白名单、后台限制名单 |
| 应用守护 | 通知使用权、无障碍服务、多任务锁 |
| OOM 保护 | 名单 + 运行进程的 oom_score_adj |
| 垃圾清理 | 用户规则 JSON、清理历史 |
| 网络与存储 | IPv6 disable_ipv6、存储隔离 daemon |
| 配置与名单 | switches.conf 格式、名单文件格式、配置根可写 |
| 模块产物 | HMA config、hmspush / tricky_store 目标表、统一名单合并、appops、内置应用 |
| 守护与自愈 | DexGuard 脚本、守护 pid、事故哨兵、服务守护、进程自检 |

## 5. 三处「判据脱离现实」的坑（已修，勿重蹈）

### 5.1 RPS 不能把虚拟设备算进分母

原实现 `ifaces.take(6)` 取目录顺序前 6 个接口，全是 `dummy0 / gre0 / ifb0 / erspan0` 这类虚拟设备，其 `rps_cpus` 恒为 `00` 且本就不该被改写，于是报出「5/7 已铺」的假偏差。

**正确做法**：只统计真正承载流量的接口（`wlan*` / `rmnet*` / `p2p*` / `ccmni*`），且统计全部 rx 队列而非 `take(2)`。修正后实测 22/22。

### 5.2 Doze 只校验「已安装」的包

`doze.conf` 是跨设备通用的意图清单，里面有大量当前设备未安装的包。拿它们当「应该命中」必然报偏差（曾报 35/76，实际其中 41 个根本没装，已安装的 34 个 34/34 全命中）。

**正确做法**：已安装集合**直读 `/data/system/packages.list`**（每行首列即包名）。

**为什么不用 `pm list packages`**：那要 fork 子进程，daemon 刚启动的窗口内可能返回空串。原实现把「空」当成「查不到安装列表 → 退回校验全部名单」，于是假偏差复现，且该偏差每轮在「有/无」之间跳变，导致稳定判定永远无法收敛，`module.prop` 卡在 ⚪ 不更新。

### 5.3 HMA 配置的真实字段名

不是 `blackAppList` / `blackPool`，而是：

```json
{ "configVersion": 90,
  "templates": { "Zhang-Protect-WhiteList": ..., "Zhang-Protect-BlackList": ... } }
```

### 5.4 通知/无障碍授权列表：不能用长度字段截断

`/data/system/users/0/settings_secure.xml` 虽名为 xml，实际是 SettingsProvider 的
**二进制序列化**格式。一个条目长这样：

```
<键名 30 字节> / 00 05 02 64 63 6f 6d 2e 6f ...
                    │  │  │  └ 'c' 'o' 'm' '.' 'o' ...
                    │  │  └ 0x64 = 100
                    │  └ 0x02 = String
                    └ tag
```

**坑**：`0x64`（100）不是总长度，只是首段长度。实测通知监听项真实值是 **613 字节**、
无障碍是 **748 字节**。原实现按 len 截断，得到的前 100 字节里也含 `.`，于是
`if (v.contains(".")) return v` 立刻返回——保底的长扫描路径永远走不到。

后果：`com.catchingnow.np` / `com.ai.assistance.operit` / `app.operit` 三个包只匹配上
一个，自检稳定报 `1/3 命中`（WARN）与 `0/1 命中`（FAIL）。**连续 8/8 轮复现**，
不是偶发，也不是 namespace 或权限问题（已验证 daemon 与 ksu shell 看到的文件
md5 完全一致）。

**正确做法**：忽略 len 字段，从值起点开始**扫描连续可打印 ASCII 直到遇到非打印字节**。

```kotlin
var k = i + 4            // 跳过 tag / type / len
val sb = StringBuilder()
while (k < b.size) {
    val c = b[k].toInt() and 0xFF
    if (c < 0x20 || c > 0x7E) break
    sb.append(c.toChar()); k++
}
```

**另一个教训**：`settings get secure xxx` 走 ShellExecutor 双闸门，可能超时返回空或
残缺串。自检应**字节直读优先、shell 兜底**，否则会把读取失败误判成「没授权」。

修复后真机 8/8 轮全绿：通知 3/3、无障碍 1/1、总分 31/31、覆盖 84%。

### 5.5 前端取数：必须拆一层 result 信封

本项目里 `api(path, body)` **不拆信封**，原样返回后端 JSON。但并非所有接口都用同一种外层结构：

| 接口 | 返回形态 |
|---|---|
| `/api/paths`、`/api/oom/status`、`/api/powerstatus` … | 数据直接在顶层 |
| `/api/selftest`、`/api/selftest/run` | 多套一层 `{ok, code, result:{...}}` |

把 selftest 的返回值直接当 result 用，`d.hasResult` / `d.items` 全是 `undefined`，
于是永远走「等待首次抽检」分支 —— **卡片和明细都是空的**，但手动检测的提示仍能显示
「31/31 通过」（因为那处单独读了 `r.result.passed`），表现极具迷惑性。

正确写法：

```js
const raw = await api("/api/selftest");
const d = (raw && raw.result) ? raw.result : raw;   // 兼容两种形态
```

**排查提示**：遇到「有数字但列表不显示」，先确认取数层级，再看渲染函数。

### 5.6 CPU 锁频：min==max 不等于模块越界

原判据只要 `scaling_min_freq == scaling_max_freq` 就报 FAIL。真机取证推翻了它：

```
硬件上限 cpuinfo_max : 2265600 / 3148800 / 2956800 / 3302400
常态 scaling_max     : 1689600 / 1612800 / 1612800 / 1363200
perf HAL 下发        : /sys/kernel/msm_performance/parameters/cpu_max_freq
                       0:1689600 1:1689600 2:1612800 ... 7:1363200  ← 与 scaling_max 一致
```

高温（72~78℃）时内核把 `scaling_min` 自动 clamp 到 `scaling_max`，**没有人抬高 min**
——是 max 先被压低的结果。这属于 ROM 热控保护，不是模块越界。
120 次采样中 7 次（5.8%）命中，导致模块简介红灯闪烁且指向错误方向。

新判据分三档：

| 条件 | 判定 | 含义 |
|---|---|---|
| `min==max` 且 `max >= cpuinfo_max` | **FAIL** | 真把 min 拉到硬件满频，属越界 |
| `min==max` 但 `max < cpuinfo_max` | **WARN** | 热控压缩上限，系统保护行为 |
| `min < max` | **PASS** | 正常 |

`detail` 里附带 perf HAL 的 `cpu_max_freq` 读数，便于分辨到底是谁在压频。

> 另注：模块自身的 `PerformanceModule.applyMaxCpu()` 确实会把 min 写成 max，
> 但它只在 `max_cpu_enable=true` 时执行，且该开关默认为 `false`。
> 排查这类问题先查开关，再怀疑代码。

## 6. 启动竞态防抖

**问题**：daemon 重启后第一轮抽检可能撞上其它模块尚未完成首轮写入、或系统服务未就绪，出现一次性 WARN，下一轮即恢复。若每轮都写 `module.prop`，用户下拉通知栏会看到绿黄闪烁——那是采样时机问题，不是真实故障。

**做法**：

```kotlin
val fp = items.filter { FAIL || WARN }.joinToString("|") { "${it.id}:${it.status}" }
if (fp == prevFingerprint) { stable = snap; writeModuleProp(snap) }
else { prevFingerprint = fp; stable?.let { writeModuleProp(it) } }
```

- 连续两轮指纹一致才落盘；
- 首轮不稳定则保持 ⚪ 初始态；
- **API（`/api/selftest`）始终返回最新真实读数**，防抖只影响对外展示的 `module.prop`。

真机验收：重置 ⚪ 后 kill daemon，t=10s / 20s 保持 ⚪，t=30s 稳定为 🟢，持续 150s 无闪烁。

## 7. module.prop 展示格式

初始（未抽检）：

```
description=⚪ ZhangProtect｜自检未运行
```

运行后：

```
description=🟢 ZhangProtect｜自检 31/31 通过 · 已验证项正常，6 项未验证 · 覆盖 84%
```

灯号：🟢 全绿 / 🟡 有偏差或覆盖不足 / 🔴 有失败 / ⚪ 未抽检。

**打包时 `module.prop` 必须回到 ⚪ 初始态**，否则会把开发机的运行时状态带进发布包。

这一条已由 `pack.sh` 自动完成（`normalize_module_prop`，插在资源清理之后、APK 校验之前）：

- 只原位替换 `description` 一行，其余字段与顺序不动；
- 已是默认值则跳过（幂等，不改 mtime）；
- `KEEP_DIRTY=1` 时跳过，便于调试保留现场；
- 缺失该行时追加到末尾。

因此手动重置不是必需步骤；需要打「现场包」时才显式设 `KEEP_DIRTY=1`。

## 8. HTTP 接口

| 接口 | 说明 |
|---|---|
| `GET /api/selftest` | 最近一轮快照（不触发新检查），含 `coverage` |
| `GET /api/selftest?detail=1` | 附带 `items` 明细 |
| `POST /api/selftest/run` | 立即触发一轮（调试用） |

后端端口取自 `config.conf` 的 `http_port`（默认 **26437**），仅绑 `127.0.0.1`，无鉴权。

> 注意：不要把它和 Operit 自己的 42171 端口搞混，那是另一个进程。

## 9. WebUI 卡片

- 概览页最上方，默认收起，只显示灯号 / 通过数 / 结论 / 覆盖率 / 进度条；
- 点击展开，按分组列出每项状态；
- 单项再点击，展开「结论 / 期望 / 实际 / 说明 / 分组」——即判定依据（从系统读出的原始值）；
- 30s 轮询，页面隐藏或不在概览页时暂停；
- 初始态显示「等待首次抽检…」，绝不编造通过率。

## 10. 配置项

| 键 | 默认 | 说明 |
|---|---|---|
| `selftest_enable` | **true** | 自检总开关，加入 `SPECIAL_DEFAULT_TRUE` |
| `selftest_interval_seconds` | 30 | 抽检周期，钳制 10~3600 秒 |

> 坑：`selftest_enable` 曾被误插入 `ConfigManager.kt` 的 KDoc 注释块里，导致它既不在 `SPECIAL_DEFAULT_TRUE` 集合内、又把注释破坏。加开关时务必确认落在集合字面量内并带逗号。

## 11. 已知未验证项（SKIP 的合理来源）

- 省电子系统 / 清理总开关 / 禁用 IPv6 / 存储隔离：功能开关关闭，对应项 SKIP；
- 用户规则 / 清理历史：文件尚未产生；
- HMA 配置：HMA 跑在独立 mount namespace，ksu shell 下不可读时降级为读母版副本。

这些是真实的「未验证」，不是失败。`verdict` 会显式写出数量，不允许它们隐形。
