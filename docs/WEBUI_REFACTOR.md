# ZhangProtect WebUI — 全项目 UI/UX 体系化重构记录

> 长周期任务。本文件是唯一权威进度源。每完成一个阶段就更新，不得把未完成项标记为完成。

## 0. 基线与约束（已核实）

| 项 | 值 |
|---|---|
| 重构基线 | `/data/media/0/Download/Files/ZhangProtect-Android/webroot/index.html` |
| 基线 md5 | `f2aba321841244af1d61833b1016ce7b` |
| 基线体积 | 157529 B / 3185 行 |
| 关系 | 母版 ⊃ 仓库（母版多 445 行，含 hmspush 面板），**只以母版为基线** |

### 构建硬约束（新 UI 必须满足，已全部转为自动断言）

1. 含 `const KSU = "webui-x://http-backend"`（兼容标记）
2. 以 `</html>` 结尾
3. > 1000 B
4. `webroot/config.json` 含 `title`
5. 48 个配置 key 逐字保留、零增删
6. 51 个既有 API 调用保持兼容
7. 205 个 DOM id 不得丢失
8. 116 个业务函数不得丢失

## 1. 审计结论

### 1.1 技术形态

单文件 SPA：`<style>`(246 行) + HTML(570 行) + `<script>`(2353 行)。无框架、无构建、无外链。
状态：`lines[]`（switches.conf 逐行保留，last-wins）、`dirtyKeys`、`loaded`、`busy`。

### 1.2 信息架构

**一级 Tab（5）**：概览 home / 开关 switch / 电源 power / 清理 clean / 设置 settings
**设置二级子面板（6）**：守护 guard / OOM oom / 通知 notify / 调优 tuning / 常规 general / hmspush
**浮层（5）**：cleanModal、prevModal、toast、onlinePanel、editorPanel
**表格**：0 个 `<table>`；数据列表全部是 div。「表格」实际形态为 iOS grouped list。
**分页器**：0 个（列表整体渲染，无分页逻辑）。

### 1.3 关键缺陷（改造依据）

| 编号 | 问题 | 严重度 |
|---|---|---|
| C1 | **全站 0 个 `@media` 断点**，只有 `prefers-color-scheme` | 致命 |
| C2 | `main{max-width:720px}` 固定，桌面 1920 下仍是窄栏 | 高 |
| C3 | `--txt` 变量从未定义，却在 5 处被引用 | 中 |
| C4 | 40+ 处 `style=` 内联硬编码（颜色/宽度/边距） | 中 |
| C5 | 无 `:focus-visible` 统一焦点环 | 高（无障碍） |
| C6 | `.txt{width:150px}` 内联在搜索框，手机端与 flex 冲突 | 高 |
| C7 | 单一 `--radius:12px`，无层级 | 低 |
| C8 | 阴影值散落硬编码 | 低 |
| C9 | 字号硬编码 16 种（10~30px） | 中 |
| C10 | 无全局 focus 规则 | 高 |
| C11 | `.tabbar` 背景色硬编码，深色靠单独覆写 | 低 |
| C12 | Toast(80) 低于 Modal(90)，弹窗时 Toast 被遮 | 中 |
| A1 | `.tab` 是 div，无 role/tabindex/键盘 | 高 |
| A2 | `.pill` 有 role 但无 tabindex/键盘/aria-controls | 高 |
| A3 | 开关隐层 input 无可见焦点样式 | 高 |
| A4 | Modal 无 role/aria-modal/焦点陷阱/ESC/焦点归还 | 高 |
| A5 | 弹窗打开时 body 未锁滚动 | 中 |
| A6 | 图标全是 emoji/几何字符，屏读噪音 | 中 |
| A7 | 大量 div 承载可点击语义 | 中 |
| M1 | 无断点 → 手机即 720px 版压缩 | 致命 |
| M2 | `.cell` 内 150px 固定输入框在 360px 下挤压 | 高 |
| M3 | 顶栏 30px 标题 + 3 胶囊按钮换行 | 中 |
| M4 | 清理页 6 按钮在手机堆 3 行且主次不分 | 中 |
| M5 | `.prevlist{max-height:50vh}` 键盘弹出会溢出 | 中 |
| M6 | `.modal{padding:24px}` 360px 下可用宽仅 312px | 中 |
| M7 | `.btn.sm{height:30px}` 低于 44px 触控标准 | 高 |
| M8 | `.oomapps{max-height:320px}` 手机占用过多，无已选汇总 | 中 |
| M10 | `.grid{1fr 1fr}` 固定两栏，360px 下挤压 | 中 |

### 1.4 冗余文字（已按第七阶段原则处置）

| 位置 | 处置 |
|---|---|
| 概览「"运行中"=…"已启用"仅表示开关打开」 | **删除**，改用状态徽标 |
| 概览「快速调整常用策略，改动后点右上角保存生效」 | **删除** |
| 电源「由 daemon 电源子系统实时统计；关闭 X 后…」 | **删除**（"—" 自解释） |
| 电源「电池读数来自 BatteryService…」 | 压缩为单行条件说明 |
| 设置·Shizuku 三段长说明 | 压缩为短句 |
| 设置·内置应用长段落 | 压缩为一行约束 + 徽标 |
| 各搜索框「按包名或应用名过滤，勾选即加入名单」 | **删除**，占位符已表达 |
| 电源「安全约束：仅下调 CPU 最高频率…」 | **保留**（关键风险） |
| OOM「绝不触碰 system_server/init/zygote」 | **保留**（安全关键） |
| 「系统应用默认隐藏，搜索 @sys 显示」 | **保留**（不可自解释的规则） |

### 1.5 重复实现

| 重复点 | 次数 | 处置 |
|---|---|---|
| 应用选择器（搜索+列表+textarea） | 4（OOM/通知/无障碍/hmspush） | 已抽 `renderPickerRows()` + `renderPickerSummary()` |
| 内置应用 chips | 3 | 统一 `renderBuiltinChips()` |
| 弹窗 | 2 | 统一 `openOverlay()`/`closeOverlay()` |

## 2. 设计系统

### 2.1 Token 层（`build/00-tokens.css`）

- **颜色**：品牌 `--c-brand`、语义 `--c-ok/--c-warn/--c-err/--c-info`，各自带 `-weak` 变体
- **表面**：`--s-bg < --s-surface < --s-raised < --s-overlay`，另有 `--s-inset`
- **文字**：`--t-primary/secondary/tertiary/disabled/onbrand`
- **描边**：`--b-line / --b-line-strong / --b-sep`
- **阴影**：只有 4 级 `--e-1..--e-4`，禁止临时 drop-shadow
- **字体**：`--f-sans`、`--f-mono`；字号阶梯 **11/12/13/14/15/17/20/24/30**（9 级，原 16 种压缩）
- **间距**：4 的倍数 `--sp-1..--sp-12`
- **圆角**：`--r-xs..--r-2xl` + `--r-pill`（控制件 < 卡片 < 浮层）
- **动效**：`--d-fast/normal/slow` + `--ease`/`--ease-out`
- **层级**：`--z-base/sticky/sidebar/topbar/tabbar/scrim/modal/toast`（集中，禁止魔法数字）
- **尺寸**：`--hit:44px`、`--ctl-h`、`--topbar-h`、`--tabbar-h`、`--sidebar-w`

深色：`prefers-color-scheme: dark` + `[data-theme="dark"]` 双通道。

### 2.2 栅格与断点

| 断点 | 布局 |
|---|---|
| base (<640) | 单栏；底栏 5 tab；统计卡 2 栏（<360 单栏） |
| 640–1023 | 单栏加宽；统计卡 3 栏；底栏保留 |
| 1024–1279 | **图标轨道侧栏**（76px）；底栏隐藏；设置变左列导航 |
| ≥1280 | **完整侧栏**（248px） |
| ≥1920 | 内容限宽 1280px，避免无限拉伸 |

内容容器 `--content-max`：960 → 1120 → 1280。全部 `box-sizing:border-box`。

### 2.3 组件清单（`build/03-components.css` + `04-patterns.css`）

`c-btn`(primary/ghost/outline/danger/sm/icon/block/loading)、`c-iconbtn`、`c-input`、`c-textarea`、`c-search`、`c-switch`、`c-check`(含 radio)、`c-seg`、`subnav`、`c-section`、`c-list`、`c-cell`、`c-stats`/`c-stat`、`c-badge`、`c-tag`、`c-empty`、`c-skel`、`c-alert`、`c-progress`、`c-tip`/`[data-tip]`、`c-modal`、`c-drawer`、`c-toast`、`c-picker`、`c-rule`、`c-mod`、`c-filelist`、`c-table`(+手机卡片化)、`c-pager`、`c-hero`、`c-progressline`

状态覆盖：default / hover / active / focus-visible / disabled / loading / selected / error。

## 3. 实施进度

| 阶段 | 状态 | 说明 |
|---|---|---|
| A 项目审计 | ✅ | 见第 1 节 |
| B 设计系统 | ✅ | tokens + reset + 6 层 CSS，共 54KB |
| C 全局导航与布局 | ✅ | 桌面侧栏/平板轨道/手机底栏 + roving tabindex |
| D 表格/分页/搜索 | ✅ | 表格手机卡片化、分页器组件、4 处选择器统一 |
| E 表单控件 | ✅ | 输入/开关/复选/搜索统一，44px 触达 |
| F 弹窗浮层 | ✅ | 统一 overlay 管理器：滚动锁/ESC/焦点陷阱/遮罩 |
| G 业务页面 | ✅ | 5 个一级 + 6 个二级全部重写外壳 |
| H 移动端专项 | ⏳ | 正在进行多视口验证 |
| I 视觉与交互测试 | ⏳ | Xvfb 环境搭建中 |
| J 回归与报告 | ⬜ | |

## 4. 验证工具链

- **回归断言** `regress.py`：id/key/API/函数 零丢失
- **真实浏览器**：Ubuntu `/opt/uitest` 下 Chromium（Playwright Python 1.65.3）
- 环境：Xvfb + openbox（proot 下 headless 渲染进程会崩，必须用 X）
- 视口：360 / 375 / 390 / 430 / 768 / 1024 / 1280 / 1440 / 1920

### 已确认的环境事实

- 设备 Chrome/Chromium 不可用；`com.google.android.webview` 158 可用
- WebView 渲染器 SELinux 域禁网 → 设备内无法端到端连后端
- `/data/adb` 与 `/sdcard` 对第三方 App 均 `ERR_ACCESS_DENIED`；assets 内嵌可行
- 设备上跑批量 UI 测试会影响正常使用 → 改为 Ubuntu Xvfb 内测试

## 5. 已修问题

| 问题 | 修法 |
|---|---|
| `main{width:100%}+padding` 导致 3px 横向溢出 | 改 `width:auto` + `box-sizing:border-box`，并加 `html{overflow-x:hidden}` 兜底 |
| `c-tip` 类被附加到 `c-badge` 上，样式不生效 | 增加 `[data-tip]` 通用选择器，不依赖额外类 |
| `.c-check` 仅 22px 高 | 统一 `min-height:var(--hit)` |
| `subnav` 横向滚动触发整页溢出 | 加 `overscroll-behavior-x:contain` |
| `updatePortPid` 引用不存在的 `#ovPortPid` | 拆写 `#ovPort`/`#ovPid`，保留旧 id 兼容 |
| 弹窗 ESC/遮罩关闭时回调未清理 | 引入 `onOverlayDismiss` |
| Toast 用 `className=` 整体覆盖会丢基类 | 改 `classList` 原子增删 |
| `setStatus` 无条件显示 | 改 `hidden` + 语义 variant |

## 6. 缺陷复盘：设置二级面板不切换（2026-12-03）

**现象**：设置页 6 个子面板全部堆在一起，顶部胶囊点击只有高亮变化，内容不变。

**根因**：重写 CSS 时只保留了 `.pane` 的显示/隐藏规则，**漏了 `.subpane`**：

```css
.pane{ display:none; }            /* 有 */
.pane.is-active{ display:block; }  /* 有 */
/* .subpane 的对应两条：缺失 → 所有子面板恒为 display:block */
```

`switchSettingsSub()` 一直在正确地给面板增删 `is-active`，但因为没有任何
`display:none` 的基准规则，增删类名对可见性毫无影响。

**修复**：

```css
.subpane{ display:none; }
.subpane.is-active{ display:block; min-width:0; }
```

**同时发现并补齐的同类漏写**：

| 缺失规则 | 影响 |
|---|---|
| `.c-cell.is-modified` | 未保存改动标记不显示（改完配置看不出哪些脏了） |
| `.c-section__foot` | 说明文字完全没有样式，退化成正文 |

**新增回归防线**：`contract_audit.py`

审计四件事，全部为自动断言：
1. JS 里 `classList.add/remove/toggle` 用到的每个类，CSS 中必须有定义
2. 关键「状态对」必须成对存在（`.pane`/`.subpane`/`.c-modal`/`.c-drawer`/
   `.c-toast`/`.c-scrim`/`.topbar`/`.c-btn`/`.live-dot`/`.c-cell`）
3. 带有 `display:none` 的容器必须有对应的可见态规则
4. 设置页 6 个面板的 `id`、`data-sub`、`aria-controls` 必须一一对应，
   且初始恰好 1 个 `is-active`

**设备端实测证据**（390×844，逐个子面板触发）：

```
触发        激活       可见子面板数
 guard     guard     1
 oom       oom       1
 notify    notify    1
 tuning    tuning    1
 general   general   1
 hmspush   hmspush   1
```

每个子面板触发后，`visibleSubCount` 恒为 1，激活项与被点项完全一致。
