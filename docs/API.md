# ZhangSystemDex 本地 HTTP API

daemon 内置 `HttpBackend`，为 WebUI 与脚本提供只读与配置接口。源码：`app/src/main/java/io/github/fairyxh/zhangsystemdex/core/HttpBackend.kt`。

## 端点

| 项目 | 值 |
| --- | --- |
| 地址 | `http://127.0.0.1:26437` |
| 监听 | 仅回环 |
| 鉴权 | 无（本机接口） |
| 格式 | JSON |
| 方法 | 只读接口用 `GET`；`*/set`、`*/write`、`*/clean`、`*/sync` 等写接口用 `POST` |

```bash
curl -s http://127.0.0.1:26437/api/ping
curl -s http://127.0.0.1:26437/api/overview
curl -s "http://127.0.0.1:26437/api/guard/alerts"
```

> [!NOTE]
> 诊断系统级异常时**优先**查 `/api/guard/alerts`，而不是反复 `dumpsys` / `logcat` —— 后者会加重卡顿系统的负担。

---

## 1. 基础（8）

| 路由 | 方法 | 作用 |
| --- | --- | --- |
| `/api/ping` | GET | 存活探测，返回 `"pong"` |
| `/api/paths` | GET | 返回 `rootDir` / `modDir` / 端口 / pid 等路径信息 |
| `/api/overview` | GET | 后端 dex md5、模块数、开关数等总览 |
| `/api/diag` | POST | 诊断入口，按请求体执行诊断动作 |
| `/api/powerstatus` | GET | 当前电源状态（充电/电量/温度等分级） |
| `/api/read` | GET | 读取配置（查询参数指定目标） |
| `/api/write` | POST | 写入配置（请求体指定目标与内容） |
| `/api/reload` | POST | 重新加载配置 |

## 2. 开关与 OTA（3）

| 路由 | 方法 | 作用 |
| --- | --- | --- |
| `/api/switch/set` | POST | 修改 `switches.conf` 中的功能开关，热加载生效 |
| `/api/ota/status` | GET | OTA 状态：当前版本、远端版本、是否有更新 |
| `/api/ota/update` | POST | 触发 OTA 更新 |

## 3. 后台停用名单（2）

| 路由 | 方法 | 作用 |
| --- | --- | --- |
| `/api/bglist/read` | GET | 读取 `power_bg_stop_list.conf` |
| `/api/bglist/write` | POST | 写入 `power_bg_stop_list.conf` |

## 4. 内置应用与 OOM（8）

| 路由 | 方法 | 作用 |
| --- | --- | --- |
| `/api/builtin/apps` | GET | 内置应用清单（`dir` 固定为**已安装模块**的 `system/app`） |
| `/api/builtin/status` | GET | 内置应用在 Doze / 保活 / OOM 各子系统的生效汇总 |
| `/api/builtin/guard/get` | GET | 逐应用「守护 / OOM」开关读取 |
| `/api/builtin/guard/set` | POST | 逐应用「守护 / OOM」开关写入（含无障碍/通知组件者强制 OOM，不可关） |
| `/api/oom/status` | GET | OOM 保护名单与生效情况（`safeFloor` 等） |
| `/api/oom/apps` | GET | 参与 OOM 保护的应用列表 |
| `/api/oom/read` | GET | 读取 OOM 配置 |
| `/api/oom/write` | POST | 写入 OOM 配置 |

> 不含 `/api/oom/*` 与 `/api/builtin/*` 的写接口时，内置应用仍无条件参与保活、Doze 白名单与多任务锁 —— 这是设计约束，不是可选项。

## 5. 保活名单（3）

| 路由 | 方法 | 作用 |
| --- | --- | --- |
| `/api/keepalive/get` | GET | 读取保活名单（查询参数区分类型） |
| `/api/keepalive/set` | POST | 写入保活名单 |
| `/api/keepalive/apps` | GET | 可用于保活的应用清单（查询参数过滤） |

覆盖通知使用权与无障碍两类保活。

## 6. Shizuku（2）

| 路由 | 方法 | 作用 |
| --- | --- | --- |
| `/api/shizuku/status` | GET | Shizuku 保活与防检测状态（`healthy`、`mainPids`、`serverPids`、`restartCount`） |
| `/api/shizuku/residue` | GET | Shizuku 残留文件与防检测检查结果 |

> `healthy` 基于**进程名分类**（`arg0 == shizuku_server` 为服务端），不再按 UID 形态判断。

## 7. 事故哨兵（1）

| 路由 | 方法 | 作用 |
| --- | --- | --- |
| `/api/guard/alerts` | GET | 读取 `incidents.log`：`reboot` / `watchdog` / `pre_watchdog` / `restart` / `native_crash` / `crash` / `anr` / `mem_low` |

零 shell 采集，单行 JSON，>256KB 时保留末 64KB。

## 8. hmspush（6）

| 路由 | 方法 | 作用 |
| --- | --- | --- |
| `/api/hmspush/status` | GET | 同步状态与当前配置摘要 |
| `/api/hmspush/sync` | POST | 立即执行同步 |
| `/api/hmspush/whitelist/get` | GET | 读取白名单 |
| `/api/hmspush/whitelist/set` | POST | 写入白名单 |
| `/api/hmspush/removed/clear` | POST | 清空已移除记录 |
| `/api/hmspush/removed/restore` | POST | 恢复被移除条目 |

内置应用包会被从 hmspush 配置中**排除并主动移除**。

## 9. tricky_store（2）

| 路由 | 方法 | 作用 |
| --- | --- | --- |
| `/api/tricky/status` | GET | 目标列表状态 |
| `/api/tricky/sync` | POST | 增量同步目标列表 |

## 10. 存储隔离与垃圾清理（10）

| 路由 | 方法 | 作用 |
| --- | --- | --- |
| `/api/rubbish/rules` | GET | 当前生效的清理规则 |
| `/api/rubbish/scan` | POST | 扫描（`dryRun=true`，不删除） |
| `/api/rubbish/clean` | POST | 实际清理（`dryRun=false`） |
| `/api/rubbish/progress` | GET | 任务进度 |
| `/api/rubbish/result` | GET | 上次任务结果 |
| `/api/rubbish/preview` | POST | 预览将处理的条目 |
| `/api/rubbish/status` | GET | 清理子系统状态 |
| `/api/rubbish/history` | GET | 历史记录（查询参数分页） |
| `/api/rubbish/guard/read` | GET | 读取保护规则 |
| `/api/rubbish/guard/write` | POST | 写入保护规则 |

> [!CAUTION]
> `/api/rubbish/clean` 会移动 `/data/media/*` 下的非标准用户目录并清理 `CleanedRubbish`。该子系统所有执行路径都受 `storage_isolation_enable` 总闸门控；关闭状态下不会执行。

## 11. 规则管理（11）

| 路由 | 方法 | 作用 |
| --- | --- | --- |
| `/api/rules/online/list` | GET | 在线规则源列表 |
| `/api/rules/online/add` | POST | 添加在线规则源 |
| `/api/rules/online/update` | POST | 更新规则源 |
| `/api/rules/online/remove` | POST | 删除规则源 |
| `/api/rules/online/fetch` | POST | 拉取在线规则 |
| `/api/rules/online/content` | GET | 查看某规则源内容 |
| `/api/rules/validate` | POST | 校验规则文本 |
| `/api/rules/user/get` | GET | 读取用户自定义规则 |
| `/api/rules/user/set` | POST | 写入用户自定义规则 |
| `/api/rules/user/export` | GET | 导出用户规则 |
| `/api/rules/import` | POST | 导入规则 |

---

## CLI 通道

不需要 HTTP 时，`Main.dex` 内置等价 CLI：

```sh
app_process -Djava.class.path=$MODDIR/Main.dex /system/bin --nice-name=zt \
  io.github.fairyxh.zhangsystemdex.Main $MODDIR notification  <action> [pkg...]

app_process -Djava.class.path=$MODDIR/Main.dex /system/bin --nice-name=zt \
  io.github.fairyxh.zhangsystemdex.Main $MODDIR accessibility <action> [pkg...]
```

| 域 | 可用动作 |
| --- | --- |
| `notification` | `grant` \| `revoke` \| `revoke-post` \| `check` \| `probe` \| `list` \| `summary` \| `clean` \| `doze-on` \| `doze-off` \| `rebind` |
| `accessibility` | `enable` \| `disable` \| `check` \| `probe` \| `list` \| `bound` \| `summary` \| `clean` \| `restart` |

shell 包装脚本：`tools/notif.sh`、`tools/a11y.sh`（见主 README 第 2 节）。

## 配置文件

| 文件 | 说明 |
| --- | --- |
| `config.conf` | 仅 `root_dir` 与 `log_enabled` |
| `switches.conf` | 全部功能开关，属性格式，缺省默认 `false` |
| `doze.conf` | Doze 白名单（`only_base_enable=false` 时读取） |
| `game_pause.conf` | 游戏暂停列表（默认 6 个） |
| `asguard.conf` | 无障碍守护包列表 |
| `notification.conf` / `autorun.conf` | 通知监听 / 开机自启动 |
| `app_manager/*.conf` | 停用与遮蔽应用列表 |
| `builtin_guard.conf` | `pkg=oom`（旧格式 `pkg=guard,oom` 仍可读，guard 列忽略） |
| `builtin_forced.conf` | 异步探测缓存 |
| `cache/xposed_modules.json` | Xposed 扫描缓存 |
| `incidents.log` | 事故哨兵记录 |

## 相关文档

- [主 README](../README.md)
- [ADAPT.md](../ADAPT.md)
- [CHANGELOG.md](../CHANGELOG.md)
