# ZhangSystemDex Local HTTP API

The daemon embeds `HttpBackend`, exposing read-only and configuration endpoints for the WebUI and scripts. Source: `app/src/main/java/io/github/fairyxh/zhangsystemdex/core/HttpBackend.kt`.

## Endpoint

| Item | Value |
| --- | --- |
| Base URL | `http://127.0.0.1:26437` |
| Listen | Loopback only |
| Auth | None (local interface) |
| Format | JSON |
| Methods | `GET` for read endpoints; `POST` for `*/set`, `*/write`, `*/clean`, `*/sync` and similar |

```bash
curl -s http://127.0.0.1:26437/api/ping
curl -s http://127.0.0.1:26437/api/overview
curl -s "http://127.0.0.1:26437/api/guard/alerts"
```

> [!NOTE]
> For system-level anomalies, query `/api/guard/alerts` **first** instead of repeating `dumpsys` / `logcat`, which adds load to an already struggling system.

There are **56 routes** in total.

---

## 1. Core (8)

| Route | Method | Purpose |
| --- | --- | --- |
| `/api/ping` | GET | Liveness probe returning `"pong"` |
| `/api/paths` | GET | `rootDir` / `modDir` / port / pid |
| `/api/overview` | GET | Backend dex md5, module count, switch count |
| `/api/diag` | POST | Diagnostics entry driven by the request body |
| `/api/powerstatus` | GET | Current power state (charging / level / temperature class) |
| `/api/read` | GET | Read configuration by query target |
| `/api/write` | POST | Write configuration from the request body |
| `/api/reload` | POST | Reload configuration |

## 2. Switches and OTA (3)

| Route | Method | Purpose |
| --- | --- | --- |
| `/api/switch/set` | POST | Change a `switches.conf` feature switch; hot-reloads |
| `/api/ota/status` | GET | OTA state: current version, remote version, update availability |
| `/api/ota/update` | POST | Trigger an OTA update |

## 3. Background stop list (2)

| Route | Method | Purpose |
| --- | --- | --- |
| `/api/bglist/read` | GET | Read `power_bg_stop_list.conf` |
| `/api/bglist/write` | POST | Write `power_bg_stop_list.conf` |

## 4. Built-in apps and OOM (8)

| Route | Method | Purpose |
| --- | --- | --- |
| `/api/builtin/apps` | GET | Built-in app inventory (`dir` = installed module's `system/app`) |
| `/api/builtin/status` | GET | Built-in apps across Doze / keep-alive / OOM subsystems |
| `/api/builtin/guard/get` | GET | Per-app guard / OOM switch read |
| `/api/builtin/guard/set` | POST | Per-app guard / OOM switch write (apps with accessibility or notification components are forced into OOM protection) |
| `/api/oom/status` | GET | OOM protection list and activation (`safeFloor` etc.) |
| `/api/oom/apps` | GET | Apps participating in OOM protection |
| `/api/oom/read` | GET | Read OOM configuration |
| `/api/oom/write` | POST | Write OOM configuration |

> Built-in apps always participate in keep-alive, the Doze allowlist, and recents lock regardless of these write endpoints — that is a design constraint, not an option.

## 5. Keep-alive lists (3)

| Route | Method | Purpose |
| --- | --- | --- |
| `/api/keepalive/get` | GET | Read a keep-alive list (type chosen by query) |
| `/api/keepalive/set` | POST | Write a keep-alive list |
| `/api/keepalive/apps` | GET | Candidate apps for keep-alive (filtered by query) |

Covers both notification-access and accessibility keep-alive.

## 6. Shizuku (2)

| Route | Method | Purpose |
| --- | --- | --- |
| `/api/shizuku/status` | GET | Shizuku keep-alive and anti-detection state (`healthy`, `mainPids`, `serverPids`, `restartCount`) |
| `/api/shizuku/residue` | GET | Shizuku residue and anti-detection checks |

> `healthy` is derived from **process-name classification** (`arg0 == shizuku_server` is the server), not from UID shape.

## 7. Incident sentinel (1)

| Route | Method | Purpose |
| --- | --- | --- |
| `/api/guard/alerts` | GET | Read `incidents.log`: `reboot` / `watchdog` / `pre_watchdog` / `restart` / `native_crash` / `crash` / `anr` / `mem_low` |

Collected with zero shell, one JSON per line, keeping the last 64 KB above 256 KB.

## 8. hmspush (6)

| Route | Method | Purpose |
| --- | --- | --- |
| `/api/hmspush/status` | GET | Sync state and current config summary |
| `/api/hmspush/sync` | POST | Run a sync immediately |
| `/api/hmspush/whitelist/get` | GET | Read the whitelist |
| `/api/hmspush/whitelist/set` | POST | Write the whitelist |
| `/api/hmspush/removed/clear` | POST | Clear removed-entry records |
| `/api/hmspush/removed/restore` | POST | Restore removed entries |

Built-in packages are excluded and actively removed from hmspush configuration.

## 9. tricky_store (2)

| Route | Method | Purpose |
| --- | --- | --- |
| `/api/tricky/status` | GET | Target-list status |
| `/api/tricky/sync` | POST | Incremental target-list sync |

## 10. Storage isolation and garbage cleanup (10)

| Route | Method | Purpose |
| --- | --- | --- |
| `/api/rubbish/rules` | GET | Active cleanup rules |
| `/api/rubbish/scan` | POST | Scan only (`dryRun=true`, deletes nothing) |
| `/api/rubbish/clean` | POST | Actually clean (`dryRun=false`) |
| `/api/rubbish/progress` | GET | Task progress |
| `/api/rubbish/result` | GET | Previous task result |
| `/api/rubbish/preview` | POST | Preview the entries that would be handled |
| `/api/rubbish/status` | GET | Cleanup subsystem status |
| `/api/rubbish/history` | GET | History (paged by query) |
| `/api/rubbish/guard/read` | GET | Read protection rules |
| `/api/rubbish/guard/write` | POST | Write protection rules |

> [!CAUTION]
> `/api/rubbish/clean` moves non-standard user directories under `/data/media/*` and clears `CleanedRubbish`. Every execution path in this subsystem is gated by `storage_isolation_enable`; with it off, nothing runs.

## 11. Rule management (11)

| Route | Method | Purpose |
| --- | --- | --- |
| `/api/rules/online/list` | GET | Online rule sources |
| `/api/rules/online/add` | POST | Add a source |
| `/api/rules/online/update` | POST | Update a source |
| `/api/rules/online/remove` | POST | Remove a source |
| `/api/rules/online/fetch` | POST | Fetch online rules |
| `/api/rules/online/content` | GET | View a source's content |
| `/api/rules/validate` | POST | Validate rule text |
| `/api/rules/user/get` | GET | Read user rules |
| `/api/rules/user/set` | POST | Write user rules |
| `/api/rules/user/export` | GET | Export user rules |
| `/api/rules/import` | POST | Import rules |

---

## CLI channel

When HTTP is unnecessary, `Main.dex` exposes equivalent CLI entry points:

```sh
app_process -Djava.class.path=$MODDIR/Main.dex /system/bin --nice-name=zt \
  io.github.fairyxh.zhangsystemdex.Main $MODDIR notification  <action> [pkg...]

app_process -Djava.class.path=$MODDIR/Main.dex /system/bin --nice-name=zt \
  io.github.fairyxh.zhangsystemdex.Main $MODDIR accessibility <action> [pkg...]
```

| Domain | Actions |
| --- | --- |
| `notification` | `grant` \| `revoke` \| `revoke-post` \| `check` \| `probe` \| `list` \| `summary` \| `clean` \| `doze-on` \| `doze-off` \| `rebind` |
| `accessibility` | `enable` \| `disable` \| `check` \| `probe` \| `list` \| `bound` \| `summary` \| `clean` \| `restart` |

Shell wrappers: `tools/notif.sh`, `tools/a11y.sh` (see README section 2).

## Configuration files

| File | Notes |
| --- | --- |
| `config.conf` | Only `root_dir` and `log_enabled` |
| `switches.conf` | All feature switches, properties format, missing keys default to `false` |
| `doze.conf` | Doze allowlist (read when `only_base_enable=false`) |
| `game_pause.conf` | Game pause list (6 defaults) |
| `asguard.conf` | Accessibility-guard package list |
| `notification.conf` / `autorun.conf` | Notification listener / boot autostart |
| `app_manager/*.conf` | Disabled and shadow-mounted app lists |
| `builtin_guard.conf` | `pkg=oom` (legacy `pkg=guard,oom` still readable, guard column ignored) |
| `builtin_forced.conf` | Asynchronous probe cache |
| `cache/xposed_modules.json` | Xposed scan cache |
| `incidents.log` | Incident sentinel records |

## Related

- [Main README](../README.en.md)
- [ADAPT.md](../ADAPT.md)
- [CHANGELOG.md](../CHANGELOG.md)
