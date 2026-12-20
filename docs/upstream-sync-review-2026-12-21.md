# 上游同步审计 - 2026-12-21

上游 tip：`c149b06c`（2.4.7，2026-12-18）。同步窗口为 `2026-11-26` 审计
（基线 `8b4e966a`）之后，上游新增 93 个提交（2026-11-26 至 2026-12-18），
本次合并 22 个、跳过 71 个，全部按 `cherry-pick -x` 线性落在 `master` 上。
另加 1 个本地换行符归一化提交 `ae481a80`，不改逻辑。

同步前基线：`953b0cfb`（2.4.2/762），已留备份分支 `backup/pre-sync-2026-12-21`。
同步后版本：`2.4.7 (767)`，发布标签计划 `2026.12.21`。

## 已合并

| 上游 | fork | 主题 |
|---|---|---|
| `fe332510c` | `d8d9ee787` | Preserve SNI when fetching certificate fingerprints (#6553) |
| `1379905aa` | `4e1939b4a` | fix: trim whitespace when parsing comma-separated DNS settings (#6556) |
| `2ce6c64cc` | `2a623b1b9` | build(deps): update Android Gradle Plugin to 9.5.2 (#6492) |
| `d341c6c05` | `b7e74e4a5` | build(deps): bump Gradle wrapper to 9.9.3 (#6545) |
| `9875fb1e7` | `6e7aeace6` | build(deps): bump Kotlin to 2.5.0 (#6575) |
| `d999b9321` | `e8053273a` | fix(service): run CoreRootService core startup off the main thread (#6581) |
| `c5b595128` | `a31f6825b` | fix(root): DNAT all marked DNS queries and add IPv6 fallback (#6582) |
| `37f3b5161` | `d89c4bc27` | Add tests for proxy configuration formats |
| `3a363e9cb` | `f33625e52` | Update Iran-v2ray-rules source to FDeghy fork (#6596) |
| `17c3cb8ff` | `f3afa5357` | build(deps): update hev-socks5-tunnel to 2.21.0 (#6620) |
| `c22472691` | `0ab6d2f46` | Reject malformed download URLs before constructing OkHttp requests (#6628) |
| `fe8f03159` | `21d891c72` | Keep the default group when importing a link or QR code (#6635) |
| `e6112decf` | `398d26e57` | Preserve the Assets Add menu and Delete confirmation across recreation (#6565) |
| `756eb85a8` | `68b0e9a39` | Persist the dynamic SOCKS port |
| `eed5e2d76` | `4c4ff9b20` | feat: scroll to top automatically after sorting by test results (#6517) |
| `600bb2546` | `66374cad3` | Apply Per-app Routing switch changes to the running service (#6609) |
| `200225f77` | `0351474a9` | Keep app-specific routing exceptions out of global DNS and LAN policy (#6614) |
| `8bc76fc45` | `d266f4ca5` | Skip process-scoped rules when no UID can match (#6615) |
| `ca405b636` | `2a84d68bb` | Report failed WebDAV settings saves without replacing the saved configuration (#6622) |
| `9ec203cba` | `8d0d974d0` | Reset incompatible TCP and KCP headers on transport change (#6645) |
| `278d6ec7d` | `d258f4fcc` | Clear stale Gecko packet sizes when changing Hysteria2 obfuscation (#6646) |
| `8b3145d4f` | `784247a19` | Preserve unfinished outbound values when restoring the editor (#6644) |

## 适配细节

- `200225f77`：`CoreConfigContextBuilder.kt` 冲突。fork 没有上游此前的
  `calculateRoutingRegionForDns()`，删除该冲突块；保留
  `collectRoutingDomainRulesForDns` 的 `.filter { it.appliesToAllApps }`。
  其余 4 个文件干净应用（5 文件 25 insertions / 6 deletions），新增
  `GlobalRuleScopeTest.kt`。
- `8bc76fc45`：`CoreConfigManager.kt` 冲突。fork 只有三参数
  `buildUserRule(item, ...)`，适配为 `buildUserRule(item, resolveUids)`，无 UID 时返回
  null；UID 组改用 fork 的 `PackageUidResolver.packageUidGroups(context, packages)`，
  保留 `logRoutingUidGroups`。结果（2 文件 43 insertions / 16 deletions）新增
  `CoreConfigProcessRuleTest.kt`。
- `9ec203cba`：`BaseServerActivity.kt` 冲突。fork 没有 `NetworkType.XDRIVE`，删除该
  分支，只保留 `else -> options.headerOptionsFor(state.network).orEmpty()`；
  `FieldOptions.headerOptionsFor()` 与网络切换清空逻辑照常应用（1 文件 15/5）。
- `8b3145d4f`：首轮编译报 `ServerUiState.kt:212-214` 的 `xdriveService` /
  `xdriveSecrets` / `xdriveExtra` 未解析（fork 尚无这些字段）。`draftSnapshot()` 只保留
  fork 存在的 `xhttpExtra` 与 `browserDialerMode`；listSaver 对 `mtu` / `kcpMtu` /
  `kcpTti` 文本的还原保留（1 文件 18 insertions / 6 deletions）。
- `1379905aa` 新增的 `DnsServerListTest.kt` 带 CRLF，`git diff --check` 报 43 条
  trailing whitespace，用 `ae481a80` 归一化为 LF（43 行替换，不改内容）。
- 其余提交为干净 cherry-pick；未产生 merge commit。

## 跳过

按 `docs/upstream-sync-candidates-2026-12-21.md` 的筛选结论跳过 71 个提交：
11-27 的 UI/ViewModel 大重构 8 连（`409ce5c1e` 起）及 TV UI 17 个提交（fork 为
自研 MainScreen/ViewModel 结构）；订阅更新 UI 改动；AGP 10 迁移；5 个 `up 2.4.x`
版本号提交（fork 手动同步为 `2.4.7 (767)`）；`ceafeb070` / `ea08ab066` 的
AndroidLibXrayLite 子模块 pin（已切 Bray-Core fork）；`16268645e` 的 aar/submodule
校验（与 Bray-Core build.yml 前提不符）；其余无归属或依赖重构目录的提交。

## 子模块

```
AndroidLibXrayLite  e23aca42e775ea9c31dc4e37a3472927caa3b9cf  (v26.11.26)
hev-socks5-tunnel   74a76b9eca60f34b72f333f8664d353a0c9adf20  (2.21.0)
```

`V2rayNG/app/libs/` 被 gitignore，本地 `libv2ray.aar` 不随提交变更；CI 的
`build.yml` 会解析 AndroidLibXrayLite 最新 release 并下载实际 AAR。Windows 下
`hev-socks5-tunnel` 子模块工作区仍有本地生成文件与旧 checkout，未纳入提交。

## 验证

- `:app:testFdroidDebugUnitTest`：BUILD SUCCESSFUL in 56s；43 个 testsuite XML，
  227 tests，0 failures，0 errors，1 skipped。跳过的是
  `RootProcessRunnerTest`：Windows 的 Git Bash 会等待后台子进程退出，与 POSIX sh
  语义不同；其余用例全部通过。
- `:app:assembleDebug`：BUILD SUCCESSFUL in 1m，85 actionable tasks；fdroid 与
  playstore 各生成 5 个 APK，fdroid universal 76,229,687 字节。
- 换成 `2.4.7 (767)` 后合并跑 `:app:testFdroidDebugUnitTest :app:assembleDebug`：
  BUILD SUCCESSFUL in 21s，92 actionable tasks；fdroid universal 76,229,691 字节。
- `git diff --check` 干净，源码无冲突标记。

## 发版

- 已先删除历史 52 个 GitHub Release 与 56 个旧 tag；仓库现只保留本次
  `2026.12.21` 标签。
- 版本：`2.4.7 (767)`，提交 `5d393826`，标签 `2026.12.21`，已推送
  `953b0cfb..5d393826`。
- push 触发 `Build APK`：run `50671681138` success；`Validate Fastlane metadata`：
  run `50671681088` success。
- `workflow_dispatch -f release_tag=2026.12.21`：run `50672517892` success。
- GitHub Release `V2rayNG 2026.12.21`（pre-release）：
  https://github.com/Maolaohei/v2rayNG/releases/tag/2026.12.21
  挂载 10 个 APK：fdroid 与 playstore 各 arm64-v8a / armeabi-v7a / universal /
  x86 / x86_64，fdroid universal 77,276,983 字节。

## 内核热更新发版（2026.12.21.2）

- 上游内核包装仓库 `Maolaohei/AndroidLibXrayLite-Bray-Core-` 发布
  `bray-2026.12.22`，构建自 Bray-Core `2026.12.22`（`ed1d37bf`）。
  新增内容为恢复 TUN 入站并重新注册配置加载器/入站创建器，以及 TCP/UDP
  热路径的分配与吞吐优化。
- 下载的 `libv2ray.aar` 为 52,379,137 字节，SHA-256
  `f5f7e18a4f81c0e28a03cbfcf217442d711bd4b8ec40e41ce95b886720405eff`，
  与 GitHub Release asset digest 一致；仅刷新被 `.gitignore` 忽略的
  `V2rayNG/app/libs/libv2ray.aar`，内核二进制不入库。
- 版本升至 `2.4.8 (768)`，提交 `c00535993fdc632034ffc8aa734140512ca5427b`，
  标签 `2026.12.21.2`（同日第二次发版沿用历史 `.2` 重发惯例），已推送
  `f17e2e2e..c0053599`。保留上一轮 `2026.12.21` Release 与 tag。
- 本地验证（JDK 21 + Gradle 9.8.0 + 阿里云 init script）：
  `:app:testFdroidDebugUnitTest :app:assembleDebug` BUILD SUCCESSFUL in 1m 42s，
  92 actionable tasks；43 个 testsuite XML，227 tests，0 failures，0 errors，
  1 skipped；fdroid 与 playstore 各生成 5 个 debug APK。
- push 触发 `Build APK` run `50684885341` success（日志确认
  `Using libv2ray bray-2026.12.22`、下载 52,379,137 字节、单测和 APK 构建成功；
  push 事件的 `Upload to release` 按工作流条件 skipped）；`Validate Fastlane metadata`
  run `50684885284` success。
- `workflow_dispatch -f release_tag=2026.12.21.2`：run `50685409686` success，
  日志确认使用 `bray-2026.12.22` 并上传 10 个 APK。
- 新 GitHub Release `V2rayNG 2026.12.21`（pre-release，tag `2026.12.21.2`）：
  https://github.com/Maolaohei/v2rayNG/releases/tag/2026.12.21.2
  fdroid 与 playstore 各 arm64-v8a / armeabi-v7a / universal / x86 / x86_64；
  fdroid universal 77,676,643 字节，playstore universal 77,676,563 字节。
