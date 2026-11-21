# Super Agent 1.0 计划

> 写于 2026-11-22，用于上下文压缩后继续工作。本文件是 1.0 的唯一计划；协议细节以 `docs/super-agent/protocol.md`（v2 改写后）为准。

## 0. 现状（起点）

- 仓库 `Echoer009/Nion`，worktree `~/PrivateCode/Nion-agent`，分支 `feat/super-agent`，基于已发布的 v0.9.4（`d7810c5`，issue #2 已回复关闭）。
- 已提交（未推送）：
  - `bf427cf feat(agent)`：`agent/protocol`、`agent/relay`、`agent/daemon`、`docs/super-agent/protocol.md`（v1）
  - `c7a2641 feat(companion)`：伙伴的派活工具 `ui/companion/tools/AgentTools.kt`
  - `a12dcb9 feat(app)`：`agent/`（AgentHub/Store/Protocol/Json/ConnectionService/Notifications）+ `ui/agent/`（列表、抽屉、新建浮层、对话页）+ 设置里的实验开关
- 未提交：`docs/super-agent/morning-report.md`（v1 晨报，可以删掉或被本计划取代）。
- v1 已验证通过（模拟器 + 本机 daemon + 线上 relay）：手机开 Worker、手机审批、伙伴派活并回报。
- v1 的问题：relay 只有一个 owner（靠 `NION_RELAY_OWNER_SECRET` 认身份），手机要手填中继地址和密钥；daemon 没有发布渠道；配对要敲命令；agent 列表写死；是实验功能。

## 1. 已确认的决策

| # | 决策 |
|---|---|
| 1 | Super Agent 是 **1.0 正式功能**，去掉实验开关，Agent tab 常驻；版本 1.0.0 |
| 2 | **不注册也能用**：手机首次进 Agent 页自动生成本机密钥身份；只有建/加 Team 时才登录 |
| 3 | 登录方式：**邮箱验证码（Resend）+ Discord**，由音乐注册服务扩展成的通用 `nion-auth` 承担（见 8.2） |
| 4 | 不做任务/对话云同步 |
| 5 | Team 1.0：建 Team、邀请链接拉人、看成员；数据结构为「Team 内 Router 互联」和「给成员电脑派活」预留，1.0 不开放 |
| 6 | 电脑端：macOS、Windows、Linux；用户有 Windows 真机可测 |
| 7 | agent 识别：基于 **ACP 官方注册表** 自动识别本机已装 agent，握手成功才上报 |
| 8 | 一个都没识别到时：提示 + 推荐 **omp、Claude Code、Gemini CLI、dsh（DeepSeek Harness）**（不推 WorkBuddy 这类） |
| 9 | macOS 不签名（无 Apple 开发者账号） |
| 10 | **ask_user**：伙伴必做；Worker 看各 agent 是否支持 |
| 11 | ask_user 形态对齐 omp：单选/多选，一次可问多个问题；**输入框本身向上长高**，问题和选项在输入框里面；打字 = 自定义回答 |
| 12 | **端到端加密 1.0 就做**，relay 只转发密文 |
| 13 | 每个身份最多绑 **5 台**电脑 |
| 14 | **支持自部署**：高级设置里填自己的服务器地址 + 部署文档；默认 echonion |
| 15 | 三块（核心 / ask_user / Team）**并行做**，用 subagent |

## 2. 架构

```mermaid
flowchart LR
  subgraph 手机
    P[Nion App<br/>身份密钥 Ed25519+X25519]
  end
  subgraph 服务器 echonion 或自部署
    R[nion-relay v2<br/>身份认证 / 路由密文 / 配对 / Team / 登录]
  end
  subgraph 电脑
    D[nion-daemon<br/>设备密钥] --> A[ACP agent<br/>注册表识别]
  end
  P <-- WSS + 端到端密文 --> R
  R <-- WSS + 端到端密文 --> D
```

### 2.1 身份（principal）

- 每个端点有一对长期密钥：**Ed25519**（签名、向 relay 证明身份）+ **X25519**（端到端加密）。
  - 手机：存在 Android Keystore 包裹的加密存储里（EncryptedSharedPreferences / Keystore AES 包裹）。
  - 电脑：`~/.nion-daemon/identity.key`，权限 0600（Windows 用当前用户 ACL）。
- relay 的身份 id：
  - 手机（Router/owner）：`u_<base32(sha256(ed25519_pub))[:20]>`
  - 电脑（device）：`d_<…同上…>`
- **认证**：每个 HTTP 请求（WS 握手是一次签名 GET）用 Ed25519 签 `"nion-relay-auth-v2\n<role>\n<METHOD>\n<path>\n<ts_ms>\n<hex(sha256(body))>"`，时间差 ±5 分钟，不做防重放缓存。box 公钥由 `PUT /v2/me` 登记，并带 Ed25519 背书 `box_sig`，对端验背书后才用（防 relay 掉包）。不再有 owner secret 和 device token。
- **首次注册**：手机第一次签名认证成功即自动创建 principal（匿名），无邮箱无密码。
- **登录（Team 时）**：邮箱验证码或 Discord OAuth 成功后，创建 `account`，把当前手机 principal 挂到 account 下。换手机时：新手机登录同一账号 → 获得 account 下的设备列表。设备公钥信任要重新建立（见 2.3 的「设备重新确认」），1.0 可以简化为「换手机需要电脑重新扫码」。

### 2.2 端到端加密

- 每对（手机, 电脑）用 X25519 做 ECDH → HKDF-SHA256（salt = 两个 id 按字典序用 `\n` 连接，info = `"nion-e2e-v2"`）→ 32 字节对称密钥。
- 消息体：**ChaCha20-Poly1305（IETF，12 字节随机 nonce）**，AAD = `from_id\nto_id\n<send id>`（防止被改投），密文 = b64url(nonce || ct)。
- 库：
  - Rust：`x25519-dalek`、`ed25519-dalek`、`hkdf`、`sha2`、`chacha20poly1305`
  - Android：BouncyCastle（`org.bouncycastle:bcprov-jdk18on`），因为 minSdk 26 没有系统 ChaCha20/X25519
- relay 能看到的只有：from/to id、时间、长度、在线状态。设备名、agent 列表、Worker 内容全部在密文里。
- 协议文档里放**测试向量**（固定密钥 + 明文 → 密文），Rust 与 Kotlin 两侧单测都要跑同一组向量。
- 1.0 不做前向保密（长期密钥直接 ECDH），隐私说明里写清楚。

### 2.3 扫码配对（取代配对码）

```mermaid
sequenceDiagram
  participant D as 电脑 daemon
  participant R as relay
  participant P as 手机
  D->>R: POST /v2/pair/offer（设备签名认证）→ 拿到 pair_id，有效期 10 分钟
  D->>D: 生成 pair_secret（32 字节，只放进二维码，不发给 relay）
  D->>D: 显示二维码 nion://pair?r=<relay>&p=<pair_id>&k=<设备公钥>&s=<pair_secret>
  P->>P: 扫码（或在电脑上点链接）
  P->>R: POST /v2/pair/claim {pair_id}（手机签名）→ relay 把设备绑到这个手机，检查 5 台上限
  P->>R: 发一条端到端消息 pair_confirm {pair_secret, 手机公钥, 手机名}
  R->>D: 转发
  D->>D: 校验 pair_secret，记住手机公钥（只信这把）
  D-->>P: hello（设备名、系统、agent 列表，全部加密）
```

- 二维码里带着设备公钥，手机直接从二维码拿到，不经过 relay，防止中间人换钥。电脑只接受能出示 pair_secret 的那把手机公钥。
- relay 地址也在二维码里，所以自部署时电脑和手机自动用同一台服务器。

### 2.4 Team（1.0 做基础，数据结构为未来预留）

- 表：`accounts`、`principals(account_id nullable)`、`teams`、`team_members(team_id, account_id, role: owner|member)`、`team_invites(token, expires)`、`grants`（预留：谁能给谁的设备派活、哪些 Router 能互联）。
- 路由规则 1.0：手机 ↔ 自己绑的电脑。预留的规则：同 Team 的 Router ↔ Router、按 `grants` 放行的 owner → 他人设备，**代码里先不开放**。
- 1.0 的 UI：Agent 页抽屉底部「Team」入口 → 登录 → 建 Team / 用邀请链接加入 → 成员列表。邀请链接 `https://echonion.org/t/<token>`，深链打开 App。

## 3. 电脑端（nion-daemon v2）

### 3.1 安装

- 发布：GitHub Actions 矩阵构建（macOS arm64/x64、Windows x64、Linux x64/arm64），挂到 GitHub Releases（tag `daemon-vX.Y.Z`）。
- 一行安装（主路径，目标用户都是程序员，并且能绕开 macOS 未签名时的 Gatekeeper 隔离）：
  - macOS / Linux：`curl -fsSL https://echonion.org/pc/install.sh | sh`
  - Windows：`irm https://echonion.org/pc/install.ps1 | iex`
- 安装脚本：下载对应二进制 → 放到用户目录（`~/.nion-daemon/bin`，Windows `%LOCALAPPDATA%\Nion\`）→ `nion-daemon install`（开机自启）→ 启动 → 如果没配对，自动在浏览器打开 `http://127.0.0.1:<随机端口>/pair` 显示二维码，终端里也打一份 ASCII 二维码。
- 落地页 `https://echonion.org/pc`：识别系统，显示对应的一行命令 + 二进制直链。
- 手机端「连接电脑」页面：显示 `echonion.org/pc`，带「复制安装命令」按钮，然后打开扫码器。
- 本地配对页只在等待配对时监听，绑定 127.0.0.1、随机端口，配对完成就关掉。

### 3.2 agent 识别（基于注册表）

- 数据源：`https://cdn.agentclientprotocol.com/registry/v1/latest/registry.json`（46 个 agent，含 `distribution.binary` / `npx` / `uvx` 的启动命令与参数）。daemon 每 24 小时拉一次，缓存在 `~/.nion-daemon/registry.json`；断网用缓存；编译时内置一份快照兜底。
- 识别规则：
  1. `binary` 类：在 PATH 里找可执行文件，名字取 `cmd` 的文件名（例如 `./opencode` → `opencode`）。
  2. `npx` 类：先找该 npm 包装好后的命令名（全局 `npm ls -g --json` + 包的 `bin` 字段），找到就直接用全局命令加 `args` 启动；没装的不算已装。
  3. `uvx` 类：同理查 `uv tool list`。
  4. 注册表里没有、但我们要支持的：内置补充表（至少 omp：`omp acp`）。
  5. Claude Code、Codex：注册表里是转接器（`@agentclientprotocol/claude-agent-acp`、`codex-acp`）。条件：检测到本机装了 `claude` / `codex`，就用转接器启动。
  6. 用户在 `config.toml` 的 `[[agents]]` 里手写的条目优先。
- 候选全部试跑一次 ACP `initialize`，超时 15 秒，成功的才上报，带上 `name`、`version`、图标 URL。结果缓存，PATH 变化或手机请求「重新检测」时再跑。
- 一个都没有时，手机显示推荐：omp、Claude Code、Gemini CLI、dsh（DeepSeek Harness），附安装命令。

### 3.3 其他

- 去掉 `pair --relay` 的配对码流程和 device token，改成 2.3 的扫码流程。保留 `status`、`install`、`uninstall`，新增 `pair`（重新显示二维码）、`unpair`。
- 自更新：1.0 不做，`status` 里提示有新版本即可。

## 4. 手机端

### 4.1 转正

- 删除设置项 `agent_enabled` 及所有读取它的地方（`ui/NionApp.kt` 的过滤、`SettingsScreen` 的实验区块，共 13 处引用），Agent tab 常驻。
- `versionName = "1.0.0"`，`versionCode` +1。
- 删除「中继设置」对话框和 owner secret 存储。高级设置里新增「服务器地址」（默认 `https://echonion.org/agent`）。
- 空状态：没有电脑时显示「连接你的电脑」引导卡（安装命令 + 扫码按钮）。

### 4.2 扫码

- CameraX + ML Kit 条码扫描（`com.google.mlkit:barcode-scanning`，模型打包在 App 里，不依赖 GMS）。也支持 `nion://pair?...` 深链，电脑页面上的链接在手机浏览器里打开时可以直接配对。
- 申请相机权限时说明用途。

### 4.3 ask_user（伙伴）

- 工具：`ask_user`，参数对齐 omp：
  ```json
  {"questions":[{"id":"q1","question":"…","options":[{"label":"…"}],"multi":false,"recommended":0}]}
  ```
  返回 `{"answers":[{"id":"q1","selected":["…"],"custom":"…"}]}`。
- UI（`ui/companion/CompanionSidebar.kt` 的 `ChatInputBar` 所在区域）：
  - 伙伴调用 ask_user 时，输入框**本身向上长高**（`animateContentSize` + spring，和输入框是同一个 Surface，不是另一张卡片），里面依次放：问题文字、选项（单选是圆点，多选是勾选框）、多题时的「1/3」翻页。
  - 原输入行留在底部：用户不想选，直接打字，打的字就是当前这道题的自定义回答。
  - 最后一题有「提交」按钮，单题单选时点选项直接提交；提交后输入框缩回原高度。
  - 问题挂起期间，伙伴的这一轮处于等待状态；用户直接发普通消息，等同于对当前题的自定义回答并提交。
- Worker：调研结论（2026-11-22）——ACP v1 稳定的 `elicitation/create`（`mode:"form"`，JSON Schema 扁平表单）就是标准提问机制。client 在 `initialize` 声明 `clientCapabilities.elicitation.form = {}` 后：Claude 转接器（`AskUserQuestion`，字段 `question_<n>` + `question_<n>_custom`）、omp（`ask`，`q<n>` + `q<n>__other`）、opencode（`question`，`<key>_custom`）、Codex（单选全 required + note 字段）都会发它；不声明时 Claude/omp 直接不给模型提问工具。Gemini CLI 不支持，退化成一次 `session/request_permission`（拿不到答案）。做法：daemon 把 schema 归一成和伙伴 ask_user 同形的题目列表（`worker.ask`），手机复用同一个输入框组件，回 `worker.answer`；伴生的「其他」字段由 daemon 合并成该题的自由文本。详见 protocol.md v2 §6。

### 4.4 Team 与登录

- 抽屉底部新增「Team」入口 → 登录页（邮箱验证码 / Discord）→ Team 页（建 Team、邀请链接、成员列表、退出）。
- 登录前后 Agent 功能完全一样，登录只解锁 Team。

## 5. 服务器（nion-relay v2）

- 在现有 `agent/relay` 上改（axum + SQLite），表结构加 accounts / principals / teams / team_members / team_invites / grants / pair_offers / email_codes。
- 端点（草案，以 protocol.md v2 为准）：
  - `GET /v2/auth/challenge`；之后用签名头认证
  - `POST /v2/pair/offer`、`POST /v2/pair/claim`、`DELETE /v2/devices/{id}`、`GET /v2/devices`
  - `POST /v2/login/redeem`（提交 nion-auth 签发的身份断言；邮箱与 Discord 流程都在 nion-auth，见 8.2）
  - `POST /v2/teams`、`POST /v2/teams/{id}/invites`、`POST /v2/teams/join`、`GET /v2/teams/{id}/members`、`DELETE /v2/teams/{id}/members/{account}`
  - `GET /v2/ws`：认证后收发 `{"t":"send","to":…,"ciphertext":…}` / `deliver`，保留 v1 的 seq/ack/离线队列语义
- 每个手机 principal 最多 5 台设备；邮箱验证码限流（每邮箱每分钟 1 次、每小时 5 次；每 IP 每小时 20 次）。
- v1 端点直接删掉（clean cutover，v1 只有我们自己在用）。线上 v1 数据库作废，部署 v2 时新建。
- 自部署：relay Docker 镜像发布到 `ghcr.io/echoer009/nion-relay`，`docs/super-agent/self-host.md` 写 compose 示例；不配 nion-auth 公钥就没有 Team 登录。
- 部署：沿用 `agent/relay/deploy/deploy.sh`（rsync 到 echonion `/root/nion-relay`，VPS 原生构建，compose 重启；nginx 已把 `/agent/` 反代过去；健康检查 `/agent/v1/health` → v2 改为 `/agent/v2/health`）。

## 6. 并行拆分（subagent）

先由我（主 agent）单独完成**契约**，再并行分发：

**第 0 步（我自己做，串行）**
- 改写 `docs/super-agent/protocol.md` 为 v2：身份、认证、加密格式 + 测试向量、配对、端点、WS 帧、Team 表、ask_user 的 Worker 侧消息（如果有）。
- `agent/protocol` crate：v2 类型 + `crypto` 模块 + 测试向量单测。
- `app/.../agent/AgentContract.kt`：v2 契约接口（身份、配对、Team、登录）。

**然后并行（每个 slice 独占自己的文件）**

| Slice | 负责的文件 | 内容 |
|---|---|---|
| RelayV2 | `agent/relay/**` | 签名认证、principal/account、扫码配对、5 台上限、Team 与邀请、`/v2/login/redeem` 验签、删除 v1、集成测试、部署 |
| DaemonV2 | `agent/daemon/**` | 身份密钥、端到端加密、扫码配对（本地网页 + 终端二维码）、注册表识别、install/uninstall 适配 |
| DaemonDist | `.github/workflows/daemon.yml`、`agent/daemon/dist/**`（install.sh / install.ps1）、`docs/super-agent/self-host.md`、echonion 上 `/pc` 落地页 | 多平台构建、发布、安装脚本、落地页 |
| AndroidCore | `app/.../agent/**`、`app/.../ui/agent/**`、`ui/NionApp.kt`、`ui/settings/SettingsScreen.kt`、`build.gradle.kts` | 去实验开关、1.0 版本号、身份与加密（BouncyCastle）、relay v2 客户端、扫码（CameraX + ML Kit）、连接电脑引导、服务器地址设置、Team/登录 UI |
| NionAuth | `agent/auth/**`（从 VPS 收进仓库）、VPS `/root/nion-music-register` 部署、caddy 路由 | 音乐注册扩展成通用 nion-auth：Discord + Resend 邮箱、签发断言、页面 UI 重做、保持 `/music/reg/*` 兼容 |
| AskUser | `ui/companion/**`（除 `tools/AgentTools.kt`）、新增 `ui/companion/tools/AskUserTool.kt` | ask_user 工具 + 输入框长高的 UI + 多题/多选 + 自定义回答 |
| WorkerAsk（调研） | 只读 | 查 omp、Claude Code 转接器、opencode 在 ACP 下如何表达「向用户提问」，给出能否映射到 ask_user 的结论 |

- 冲突点：`ui/NionApp.kt` 只给 AndroidCore；AskUser 不碰它。`Cargo.lock` 由我在合并后统一处理。
- 每个 slice 中途不跑全量构建，完成后各跑自己的定向检查：`cargo test -p <crate>`，或 Android `:app:compileStandardDebugKotlin`。Gradle 共用一把锁 `flock /tmp/nion-agent-gradle.lock`。

## 7. 验证

- Rust：`cargo test -p nion-agent-protocol -p nion-relay -p nion-daemon`（含加密测试向量、relay 集成测试、daemon 假 agent 测试）。
- Android：`AgentProtocolTest`（加测试向量），`:app:assembleStandardDebug`。
- 端到端（模拟器 `emulator-5554` + 本机 daemon + 线上 relay v2）：
  1. 全新安装 → Agent 页 → 连接电脑 → 本机跑 install.sh → 浏览器出二维码 → 用模拟器扫码（模拟器摄像头不方便时，用 `adb shell am start -d 'nion://pair?...'` 走深链）→ 设备出现。
  2. 识别：手机上显示的 agent 列表 = 本机真实装的 ACP agent。
  3. 开 Worker、审批、伙伴派活（复用 v1 的三个场景）。
  4. ask_user：让伙伴问一个多题多选的问题，分别验证点选和打字回答。
  5. Team：邮箱登录 → 建 Team → 邀请链接 → 另一个模拟器或 App 实例加入 → 成员列表。
  6. 抓 relay 数据库和日志，确认看不到明文。
- Windows 真机：用户手上有，install.ps1 → 扫码 → 开 Worker。

## 8. 用户答复（2026-11-22 压缩后）

1. **Resend**：用户让我自己处理。echonion.org 的 DNS 在 Cloudflare（`val/corey.ns.cloudflare.com`）。做法：用浏览器中继（用户自己的 Chrome）注册 Resend、在 Cloudflare 加 `send.echonion.org` 的 SPF/DKIM/MX 记录、生成 API key，写进 VPS 的 `.env`，不进仓库。只加子域记录，不动现有记录。
2. **Discord**：把音乐注册服务（VPS `/root/nion-music-register`，FastAPI 单文件 `app.py`，容器 `music-register`，由 `odysseia_caddy` 反代 `/music/reg/*`，Discord client id `1400045042349113394`）**扩展成通用登录服务 `nion-auth`**，并重做页面 UI：
   - 一个服务负责 Discord OAuth 与 Resend 邮箱验证码；`state` 里带 `purpose`（`music` 走原 Navidrome 注册流程，`agent` 走 Team 登录）。
   - `agent` 登录成功后，nion-auth 用自己的 Ed25519 私钥签发短期身份断言（`{provider, subject, display, principal_id, exp}`），经 `nion://agentauth?assertion=…` 深链回 App；App 提交给 relay `POST /v2/login/redeem`，relay 只用配置的 nion-auth 公钥验签。relay 自身不接 Discord、不发邮件。自部署可以不配 nion-auth，就没有 Team。
   - 原 `/music/reg/start`、`/music/reg/callback` 路径保持可用（Discord 后台已登记的回调、App 里的入口都不变），新增通用回调 `https://echonion.org/auth/discord/callback` 需要在 Discord 后台登记。
   - 页面 UI 改用 Nion 的配色和卡片样式（浅色/深色跟随系统），中文文案。
   - 源码收进本仓库 `agent/auth/`（目前只在 VPS 上，没有版本管理）。
3. **dsh = DeepSeek Harness**（`deepseek-ai/deepseek-harness`）：CLI `@deepseek-ai/dsh`（bin `dsh`），ACP 用 `dsh --profile acp`（需 `dsh plugin --profile acp add @openma/deepseek-harness-acp@latest`，或独立包 `@openma/deepseek-harness-acp` 的 `dsh-acp`）。不在 ACP 注册表里，进 daemon 的内置补充表：检测 `dsh-acp` 优先，其次 `dsh` + profile acp。推荐安装命令 `npm i -g @deepseek-ai/dsh @openma/deepseek-harness-acp`。
4. Windows 真机测试时配合跑一行安装命令。

## 9. 环境备忘（压缩后继续用）

- **进度**：见第 10 节。
- v1 owner 密钥的使用点（AndroidCore 要整体替换掉）：`agent/AgentHub.kt`（`_config`/`HubConfig` 第 70 行起，`runSession` 与 `relayRequest` 带 `Bearer ownerSecret`，`configure()`/`claimPairCode()` 在第 661/675 行附近）、`agent/AgentStore.kt`（`readConfig`/`writeConfig` 第 85–115 行）、`ui/agent/AgentDevicePanel.kt`（中继设置对话框与配对码对话框，第 200–250 行）、`agent/AgentContract.kt`（`HubConfig`、`configure`、`claimPairCode`）。

- Android 构建：`cd ~/PrivateCode/Nion-agent/app && flock /tmp/nion-agent-gradle.lock env JAVA_HOME=$HOME/tools/amazon-corretto-25.jdk/Contents/Home ANDROID_HOME=$HOME/tools/android-sdk ./gradlew :app:assembleStandardDebug -q`
- APK：`app/app/build/outputs/apk/standard/debug/app-standard-debug.apk`；adb：`~/tools/android-sdk/platform-tools/adb`；模拟器 `emulator-5554`（nion_api36）。**别卸载 App**，会丢已有配置。
- `adb input text` 在 Gboard 上会丢字，长文本要分小段打并回读校验；输入中文没有可用办法，要用户手动输入或用剪贴板。按返回键收键盘会触发页面的 BackHandler（会关掉浮层、切走页面），改点输入法左下角的收起箭头。
- 模拟器里伙伴已配置 GLM 网关（`https://api-gateway.glm.ai/v1`，模型 `glm-5.2`，key 来自 `~/.omp/agent/models.yml` 的 `glm` provider），用户知情；1.0 收尾时提醒清掉。
- 本机 daemon 服务：omp 服务名 `nion-daemon2`，跑的是 `target/release/nion-daemon run`（v1）。v2 上线前停掉：写 `proc://nion-daemon2/kill`。
- 测试目录 `~/nion-agent-e2e/`（含只作用于该目录、让 opencode 每次都询问的 `opencode.json`）。
- relay v1 线上：echonion `/root/nion-relay`（compose 项目，容器 `nion-relay`），`.env` 里有 `NION_RELAY_OWNER_SECRET`；健康检查 `https://echonion.org/agent/v1/health`。VPS 8 核 15G，同机还跑着 navidrome、music-register、odysseia 系列。
- ACP 注册表快照已下载到 `/tmp/acp-registry.json`（46 个 agent）。
- 提交用 eval 的 `commit` 命名空间（`commit.draft(repo="/Users/liangjunfeng/PrivateCode/Nion-agent")`），不用 `git add`。
- 仓库规则：`AGENTS.md`，每个函数和 Composable 都要有中文注释；主题之外不准硬编码颜色；不写防御性代码；不写无意义的测试。
- UI 规则（用户强调过）：新 UI 必须照着现有页面做——任务卡、清单抽屉、新建任务浮层、伙伴聊天、`SectionHeader`、`NionAlpha`。不要交给 subagent 自由发挥审美；UI 要么我自己写，要么给 subagent 指定照着哪个组件做，最后我截图对照验收。

## 10. 第二轮答复与执行安排（2026-11-22 晚）

**答复**
- 范围：全做（连接傻瓜化 + 协议 + 发布 + ask_user + 登录/Team）。
- box 公钥防掉包：方案 A，`PUT /v2/me` 带 `box_sig`（已写进 protocol.md §1 和测试向量 `*_box_sig`）。
- 时间差 ±5 分钟，不做防重放缓存。
- GitHub：推分支、打 tag、发 Release、推 ghcr **之前先问用户**。
- App 交付到 debug 包在模拟器验收通过为止，正式包和发布由用户做。
- 线上 v1：只有我们自己在用，部署 v2 时直接删掉 v1 数据库和容器。
- 浏览器：Chrome 已登录 Discord 开发者后台；Resend 用 GitHub 注册；**Cloudflare 未登录**，DNS 那步等用户醒来。
- 发件人 `Nion <noreply@send.echonion.org>`。
- 邀请链接：网页兜底 + Android App Links 都做。`assetlinks.json` 用的 SHA-256 指纹：
  - release（`app/app/nion-release.jks`，alias `nion`）：`99:B7:B5:41:DC:0E:A1:80:F2:7D:52:D0:84:C9:B5:9E:74:B4:A2:03:BC:AE:42:5C:CE:4A:D2:3D:DE:B4:B3:7B`
  - debug（`~/.android/debug.keystore`）：`70:4E:94:1E:1C:BD:8B:08:C0:69:58:C1:14:18:E7:38:11:AE:3B:C2:C4:FE:C9:A1:B6:ED:55:71:4A:04:99:81`
  - 包名 `com.echonion.nion`（`character` flavor 是 `com.echonion.nion.character`，一起写进去）
- 推荐顺序：omp、Claude Code、Gemini CLI、dsh。
- 验证：各片只跑定向检查；合并时跑一次 `cargo test` 三个 crate + APK 构建。
- 用户睡觉期间：契约写完自查后直接开第 1 轮，只写代码跑测试，不推送、不部署、不碰线上。

**subagent 同时最多 2 个**，第 6 节的并行改为分轮：

| 轮 | 2 个 subagent | 主 agent 同时做 |
|---|---|---|
| 0 | — | 契约（已完成：protocol.md v2、protocol crate v2 + crypto + 向量单测、AgentContract.kt v2） |
| 1 | RelayV2、DaemonV2 | DaemonDist：install.sh / install.ps1、Actions、`/pc` 落地页、self-host.md |
| 2 | AndroidCore、AskUser | NionAuth；Resend + Cloudflare；Discord 回调登记 |
| 3 | — | 合并、部署 v2、模拟器端到端、Windows 真机 |
