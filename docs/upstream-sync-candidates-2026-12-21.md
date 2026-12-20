# v2rayNG 上游候选 — 2026-12-21

- fork: `Maolaohei/v2rayNG` `master` @ `953b0cfb`（2026-12-21，Bray-Core 切换后）
- 上次同步基线: `8b4e966a`（2.4.2，2026-11-26）
- upstream tip: `c149b06c`（2.4.7，2026-12-18）
- 区间: 93 个提交，229 个文件，+13,836 / −3,779；2.4.3 → 2.4.7 共 5 个版本

预检：在临时 worktree 里对 93 个提交逐个做 `git cherry-pick --no-commit`
（只做冲突探测，未实际 cherry-pick）：23 个无冲突，70 个冲突。
11-27 起上游先做了 UI/ViewModel 包重构（`ui/mobile/`、`vm/`），
很多后续小修的新路径在 fork 不存在，冲突数不能单独当难度看。

## 可直接 cherry-pick（无冲突）

| 上游 | 主题 | 体量 |
|---|---|---:|
| `c5b595128` | fix(root): DNAT all marked DNS queries and add IPv6 fallback (#6582) | 5 文件 +179/−31 |
| `d999b9321` | fix(service): run CoreRootService core startup off the main thread (#6581) | 2 文件 +496/−39 |
| `1379905aa` | fix: trim whitespace when parsing comma-separated DNS settings (#6556) | 2 文件 +60/−3 |
| `fe332510c` | Preserve SNI when fetching certificate fingerprints (#6553) | 1 文件 +13/−5 |
| `fe8f03159` | Keep the default group when importing a link or QR code (#6635) | 2 文件 +72/−4 |
| `c22472691` | Reject malformed download URLs before constructing OkHttp requests (#6628) | 1 文件 +1/−1 |
| `3a363e9cb` | Update Iran-v2ray-rules source to FDeghy fork (#6596) | 1 文件 +1/−1 |
| `37f3b5161` | Add tests for proxy configuration formats | 8 个新测试文件 +737 |

依赖/工具链（同样无冲突）：`2ce6c64cc` AGP 9.5.2、`d341c6c05` Gradle wrapper 9.9.3、
`9875fb1e7` Kotlin 2.5.0；`17c3cb8ff` hev-socks5-tunnel 2.21.0（子模块 pin）。

## 值得跟，但要按 fork 旧路径/旧包名手工适配

- `8bc76fc45` Skip process-scoped rules when no UID can match (#6615) —— 进程规则无 UID 时
  会退化成全局规则，`CoreConfigManager.kt` 1 处冲突。
- `200225f77` Keep app-specific routing exceptions out of global DNS and LAN policy (#6614) ——
  单个应用的例外不再污染全局 DNS/LAN，`CoreConfigContextBuilder.kt` 1 处冲突。
- `600bb2546` Apply Per-app Routing switch changes to the running service (#6609)
- `9ec203cba` Reset incompatible TCP and KCP headers on transport change (#6645)
- `278d6ec7d` Clear stale Gecko packet sizes when changing Hysteria2 obfuscation (#6646)
- `8b3145d4f` Preserve unfinished outbound values when restoring the editor (#6644)
- `ca405b636` Report failed WebDAV settings saves without replacing the saved configuration (#6622)
- `e6112decf` Preserve the Assets Add menu and Delete confirmation across recreation (#6565)
- `756eb85a8` Persist the dynamic SOCKS port (#6561)
- `eed5e2d76` feat: scroll to top automatically after sorting by test results (#6517)

## 暂缓 / 跳过

- 11-27 的 UI/ViewModel 大重构 8 连（`409ce5c1e` 起）及 TV UI 17 个提交：fork 是自研
  MainScreen/ViewModel 结构，`409ce5c1e` 单独 46 个文件冲突，整组不走。
- 10a9843d8 / a272f0e85 / 1f46fff25 / a947749b3 等订阅更新 UI 改动：依赖重构后的
  目录，先放着；115f35f08 AGP 10 迁移改动面大且与 fork 的构建定制冲突，暂缓。
- 5 个 `up 2.4.x` 版本号提交跳过（fork 自己发版）。
- `ceafeb070` / `ea08ab066` 的 AndroidLibXrayLite 子模块 pin 不跟：已切 Bray-Core
  fork，build.yml 按 Maolaohei/AndroidLibXrayLite-Bray-Core- 的 latest release 下载。
- `16268645e` aar 与 submodule 校验与新的 Bray-Core build.yml 前提不符，跳过。
