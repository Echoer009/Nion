# Super Agent 1.0 验收清单（2026-11-22 早）

截图在 `~/nion-agent-e2e/screens/`。环境：模拟器 `nion_api36` + 本机 v2 relay（`127.0.0.1:8790`，`adb reverse`）+ 本机 v2 daemon + 本机 nion-auth（`127.0.0.1:8791`，验证码打印到日志代替发信）。线上一律没碰。

## 提交（feat/super-agent，未推送）

| 提交 | 内容 |
|---|---|
| `1c8f422` | 协议 v2 契约 |
| `175c9cb` | relay v2 |
| `2102af5` | 电脑端分发 + nion-auth |
| `0c3ff98` | daemon v2 |
| `dcb9e9f` | relay 修复：先连上再被认领的设备发不出消息 |
| `4d2cbde` | App v2：身份、加密、扫码配对、提问、Team |
| 最后一个 | App 转正：去实验开关、1.0.0 |

## 已在模拟器上实测通过

| 场景 | 结果 | 截图 |
|---|---|---|
| 全新进 Agent 页 | 「连接你的电脑」引导，无需注册 | 01 |
| daemon `pair` → 手机打开 `nion://pair` 深链 | 配对成功，设备在线 | 02、03 |
| agent 识别 | omp、Claude Agent、OpenCode、OpenCode V2（本机真实安装的） | 03 |
| 开 Worker（opencode）→ 手机审批 | 「待你拍板」到达，点允许后电脑上 `v2.txt` 写入 `v2ok` | 04 |
| 手机离线时 daemon 发消息 | relay 队列里只有 base64url 密文（1094/366 字节）；手机上线后补齐，队列清零 | — |
| Worker 通过 ACP elicitation 提问（omp） | 单题：选 Green → `color.txt` = `green` | 05 |
| Worker 多题提问 | 左右滑动换题，高度固定不跳；提交后 `ask2.txt` = `fruit: cherry / day: Tue` | 06 |
| 伙伴 ask_user 多题 | 你在模拟器上答的那轮，伙伴复述正确 | — |
| 伙伴派活 → 审批 → 汇报 | 派给 omp、执行权限经手机批准、结束后伙伴主动转述 | 07 |
| 邮箱登录 → 兑换断言 | 登录成功；同一断言二次兑换 `409 assertion_used` | 08 |
| 建 Team → 邀请 → 另一身份加入 | 成员列表出现 friend@example.com；重复加入 `409 already_member` | 09 |
| `https://echonion.org/t/<token>` | 直接打开 App 走加入流程（假 token 提示找不到） | 10 |

自动化检查：`cargo test`（protocol 5、daemon 59、relay 集成 17）全绿；nion-auth `pytest` 9 个全绿；Android agent + AskState 单测 34 个全绿；debug APK 构建通过。

## 今晚改的问题

1. **relay：配对后设备第一条消息被拒**（`unknown_recipient`）。设备握手时还没主人，relay 用的是握手时缓存的 owner。改成现查库，断线通知同理。先写红测试再修。
2. **深链落到「今天」页**：`MainActivity` 没设 `singleTask`，深链开了第二个实例。已改。
3. **多题提问换题时输入框上下跳** + **要能左右滑**：改成 HorizontalPager，高度取最高那题；「提交」按钮在非最后一题也占位。
4. debug 包允许明文连本机 relay（只进 debug，正式包仍只走 HTTPS）；self-host.md 去掉「局域网可用 http」的错误说法。

## 等你的事

1. Discord 后台已加回调 `https://echonion.org/auth/discord/callback`（原有 4 条没动，刷新后确认已保存）。
   DNS 已迁到新 Cloudflare 号（Echonion105，NS `meera`/`venkat`），5 条站点记录 + 5 条 Resend 记录，SSL 完全（严格），迁移后各站点返回码与迁移前一致。
   Resend：`send.echonion.org` 已验证，只能发信的 API key 在本机 `/tmp/resend.key`（部署时写进 VPS `.env`），测试邮件已发出。
2. **点头后我再做**：部署 v2 relay + nion-auth 到 echonion（删 v1 容器和库）；推分支；打 `daemon-v*` tag 触发 Release；推 ghcr。
3. **Windows 真机**：安装命令、扫码、开 Worker。
4. **真机扫码**：模拟器扫不了屏幕，扫码是用深链代替测的；相机扫码要真机。

## 没验证的

- Discord 登录、真实邮件（要线上 + Resend）。
- 安装脚本和 Actions 产物（要推 tag）。
- 本机 v1 daemon 配置备份在 `~/.nion-daemon-v1-backup`，确认不要了可以删。
