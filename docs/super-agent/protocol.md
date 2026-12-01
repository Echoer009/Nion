# Nion Super Agent 协议 v2

手机（user）是 Router，各台电脑上的 `nion-daemon`（device）开 Worker。两端都主动连 `nion-relay`。
relay 靠签名认人、按绑定关系路由，**只转发密文**；业务消息端到端加密，relay 解不开。daemon 用 ACP（stdio JSON-RPC）驱动本机 agent。

```
手机 Nion ──wss + 密文──▶ nion-relay（echonion.org/agent 或自部署）◀──wss + 密文── nion-daemon ──stdio/ACP──▶ omp / claude / opencode …
                                   ▲
nion-auth（echonion.org/auth）── 签发登录断言（只用于 Team）
```

- Rust 类型与密码学的唯一来源：`agent/protocol/src/lib.rs` + `agent/protocol/src/crypto.rs`。
- Kotlin 端按本文手写同形 JSON 和同样的密码学（BouncyCastle）。
- 两侧都必须通过 `docs/super-agent/test-vectors.json`（§10）。
- 字段名一律 snake_case；时间一律 Unix 毫秒（`i64`）；二进制一律 **base64url 无填充**（下文简称 b64）。
- v1 端点、owner 密钥、device token、配对码全部删除，不兼容。

## 1 身份

每个端点（principal）有两对长期密钥，各 32 字节种子：

| 密钥 | 算法 | 用途 |
|---|---|---|
| sign | Ed25519 | 向 relay 证明身份；给自己的 box 公钥背书 |
| box | X25519 | 端到端加密 |

| 角色 | role 字符串 | id |
|---|---|---|
| 手机 | `user` | `u_` + `base32(sha256(sign_pub))` 前 20 个字符，小写 |
| 电脑 | `device` | `d_` + 同上 |

base32 为 RFC 4648 字母表（`A–Z2–7`），转小写，不填充。

**box 背书**：`box_sig = Ed25519(sign_key, "nion-box-v2\n" || box_pub)`（`box_pub` 为 32 字节原始值）。
任何一端从 relay 拿到对方的 `box_pub` 都必须用**自己已信任的对方 sign 公钥**验 `box_sig`，验不过就当作没有这台设备。
这样 relay 换不掉加密公钥。

存储：手机放在 Android Keystore 包裹的加密存储里；daemon 放在 `~/.nion-daemon/identity.json`
（`{"sign_seed":b64,"box_seed":b64}`，unix 权限 0600，Windows 仅当前用户 ACL）。

## 2 请求认证（HTTP 与 WebSocket 同一种）

每个需要认证的请求带四个头：

| 头 | 值 |
|---|---|
| `X-Nion-Role` | `user` / `device` |
| `X-Nion-Key` | sign_pub（b64） |
| `X-Nion-Ts` | 毫秒时间戳（十进制） |
| `X-Nion-Sig` | 签名（b64） |

签名对象（UTF-8，`\n` 是真换行，末尾无换行）：

```
nion-relay-auth-v2
<role>
<METHOD 大写>
<path>
<ts_ms>
<hex(sha256(body))，小写>
```

- `path` 是从 `/v2` 起的路径，不含 relay 基址前缀（`https://echonion.org/agent` 的 `/agent` 不算）和查询串。
- body 为空（GET、DELETE、WS 握手）时哈希空串：`e3b0c442…b855`。
- relay 用 `X-Nion-Key` 推出 id，验签；`|now - ts| > 5 分钟` 回 `401 clock_skew`，签名不对回 `401 bad_signature`。不做防重放缓存（靠 TLS）。
- **第一次认证成功就创建 principal**（匿名，无邮箱无密码）。role 以第一次为准，之后不同 role 用同一把钥匙回 `401 role_mismatch`。

## 3 HTTP 接口

基址：默认 `https://echonion.org/agent`，本地开发 `http://127.0.0.1:8790`，自部署自填。
错误一律 `{"error":"<code>"}`，下表只列业务错误码；所有认证接口都可能回 §2 的 401。

### 3.1 自身与健康

| 方法 路径 | 认证 | 请求 → 响应 |
|---|---|---|
| `GET /v2/health` | 无 | `{"ok":true,"version":"…","login":bool}`；`login`=是否配置了 nion-auth 公钥（决定 App 是否显示 Team） |
| `PUT /v2/me` | 任意 | `{"box_pub":b64,"box_sig":b64}` → `Me`。`400 bad_box_sig`。每次启动都可以重放（幂等） |
| `GET /v2/me` | 任意 | → `Me` |

`Me = {"id","role","box_pub":b64|null,"account":Account|null}`，`Account = {"id":"a_…","provider":"email"|"discord","display":"…"}`。

### 3.2 配对与设备

| 方法 路径 | 认证 | 请求 → 响应 |
|---|---|---|
| `POST /v2/pair/offer` | device | `{}` → `{"pair_id":"p_…","expires_at"}`。有效 10 分钟。`409 no_box_key`（还没 `PUT /v2/me`） |
| `POST /v2/pair/claim` | user | `{"pair_id"}` → `{"device":DeviceSummary}`。`404 not_found`、`410 expired`、`409 claimed`、`409 device_limit` |
| `GET /v2/devices` | user | → `{"devices":[DeviceSummary]}` |
| `DELETE /v2/devices/{id}` | user | → `204`；解除绑定，设备的在线连接以 4403 关闭 |
| `DELETE /v2/me/owner` | device | → `204`；设备自己解绑（`nion-daemon unpair`），手机收到 `presence` 后看到它消失（`GET /v2/devices` 不再有） |

`DeviceSummary = {"id","sign_pub":b64,"box_pub":b64,"box_sig":b64,"online":bool,"last_seen":i64|null,"paired_at":i64}`。
设备名、系统、agent 列表都在密文的 `device.info` 里，relay 不知道。

- `pair_id` = `p_` + 16 个随机 base32 小写字符。
- 一台设备同一时刻只属于一个 user。claim 一台已属于别人的设备 = 转移（设备主动出示新二维码就表示同意）。
- 每个 user 最多绑 **10 台**；claim 自己已绑的设备不占名额。
- offer 被 claim 后作废（再 claim 回 `409 claimed`）。

### 3.3 登录（只为 Team）

| 方法 路径 | 认证 | 请求 → 响应 |
|---|---|---|
| `POST /v2/login/redeem` | user | `{"assertion"}` → `{"account":Account}` |
| `POST /v2/logout` | user | → `204`；principal 与 account 脱钩 |

错误：`404 login_disabled`（没配 nion-auth 公钥）、`400 bad_assertion`（格式或签名不对）、`401 assertion_expired`、
`403 principal_mismatch`（断言里的 `principal` 不是调用者）、`409 assertion_used`（jti 已兑换过）。

account 由 `(provider, subject)` 唯一确定，第一次兑换时创建，id = `a_` + 16 个随机 base32 小写字符。

### 3.4 Team（需要已登录，否则 `401 login_required`）

| 方法 路径 | 请求 → 响应 |
|---|---|
| `GET /v2/teams` | → `{"teams":[Team]}` |
| `POST /v2/teams` | `{"name"}` → `Team`（调用者为 owner） |
| `DELETE /v2/teams/{id}` | → `204`（仅 owner） |
| `POST /v2/teams/{id}/invites` | `{}` → `{"token","url","expires_at"}`（仅 owner；7 天内可多次使用） |
| `POST /v2/teams/join` | `{"token"}` → `Team`。`404 not_found`、`410 expired`、`409 already_member` |
| `GET /v2/teams/{id}/members` | → `{"members":[Member]}`（成员可看） |
| `DELETE /v2/teams/{id}/members/{account_id}` | → `204`。owner 可删别人；成员可删自己（退出）；owner 删自己 `409 owner_cannot_leave` |

`Team = {"id":"t_…","name","role":"owner"|"member","created_at"}`；
`Member = {"account_id","display","provider","role","joined_at"}`。
非成员访问回 `404 not_found`，非 owner 做 owner 操作回 `403 forbidden`。

- 邀请链接 `url` = `<invite_base><token>`，`invite_base` 默认 `https://echonion.org/t/`（relay 配置）。网页打开后跳 `nion://team?token=<token>`；装了 App 的 Android 上 App Links 直接打开 App。
- Team 名字和成员显示名不加密（relay 要展示给成员），隐私说明里写清楚。
- 预留表 `grants`（谁能给谁的设备派活、哪些 Router 互联），1.0 不开放任何路由。

## 4 端到端加密

每对（user, device）一把对称会话密钥：

```
shared      = X25519(my_box_secret, peer_box_pub)
salt        = min(id_a, id_b) + "\n" + max(id_a, id_b)     // 两个 id 按字节序排
session_key = HKDF-SHA256(ikm = shared, salt, info = "nion-e2e-v2", 输出 32 字节)
```

每条业务消息：

```
aad        = from_id + "\n" + to_id + "\n" + <send 帧的 id，十进制>
ciphertext = b64( nonce(12 字节随机) || ChaCha20-Poly1305(session_key, nonce, aad, utf8(JSON 业务消息)) )
```

- 解密失败的帧直接 ack 掉、丢弃、记日志（不处理）。
- AAD 绑定了收发双方和发送序号，relay 改投、重排、重放都会解密失败或被 id 去重。
- 不做前向保密（长期密钥直接 ECDH），隐私说明里写清楚。

## 5 扫码配对

```mermaid
sequenceDiagram
  participant D as 电脑 daemon
  participant R as relay
  participant P as 手机
  D->>R: PUT /v2/me {box_pub, box_sig}
  D->>R: POST /v2/pair/offer → pair_id
  D->>D: 生成 pair_secret（32 字节，只进二维码）
  D->>D: 显示二维码 nion://pair?r=…&p=…&k=…&s=…
  P->>P: 扫码（或点深链）
  P->>R: POST /v2/pair/claim {pair_id} → DeviceSummary
  P->>P: 核对 DeviceSummary.id == d_(k)，用 k 验 box_sig
  P->>R: send(to=设备, box=手机 box_pub, 密文 pair.confirm{pair_secret, name})
  R->>D: deliver(box=手机 box_pub, 密文)
  D->>D: 用 deliver.box 推会话密钥解密；pair_secret 相符 → 信任 (from, box)
  D-->>P: device.info（密文）
```

二维码内容（所有值 URL 编码）：

```
nion://pair?r=<relay 基址>&p=<pair_id>&k=<设备 sign_pub b64>&s=<pair_secret b64>
```

- 手机把 `r` 当作这台设备所在的 relay；手机当前服务器地址和 `r` 不同时，提示「这台电脑用的是另一台服务器」并拒绝（1.0 一台手机只连一台 relay）。
- 设备的信任状态只有一份：`{user_id, user_box_pub}`。只解密来自它的消息，只给它发消息。重新配对（新二维码）成功后替换。
- 设备在等待配对期间也连着 WS（§6），所以能收到 `pair.confirm`。`pair.confirm` 是唯一会被「未信任发送方」解密的消息：daemon 对任何 `from` 用 `deliver.box` 试解，只认 `pair_secret` 等于当前二维码的那条。
- 手机对设备的信任来自二维码：`k` 是设备 sign 公钥，box 公钥靠 `box_sig` 背书。

## 6 WebSocket：`GET /v2/ws`

握手是一次签了名的 GET（§2，body 为空）。认证失败直接 401，不升级。
relay 每 25 秒发 WS ping，60 秒无任何帧视为断开。单帧 ≤ 1 MiB（超出以 1009 关闭）。
同一身份的新连接顶掉旧连接（旧连接以 4409 关闭）。

### 6.1 帧

客户端 → relay：
```json
{"t":"send","id":17,"to":"d_wyxim75c6m5p4ywv22yw","ciphertext":"…"}
{"t":"send","id":1,"to":"d_…","box":"<发送方 box_pub>","ciphertext":"…"}   // 只有 pair.confirm 带 box
{"t":"ack","seq":40}
```
relay → 客户端：
```json
{"t":"hello","you":"u_…","last_id":16,"devices":[DeviceSummary]}   // user 连接后第一帧
{"t":"hello","you":"d_…","last_id":0}                               // device 连接后第一帧
{"t":"accepted","id":17}
{"t":"rejected","id":17,"error":"unknown_recipient"}
{"t":"deliver","seq":41,"from":"u_…","id":17,"at":1763750000000,"ciphertext":"…"}
{"t":"deliver","seq":42,"from":"u_…","id":1,"at":…,"box":"…","ciphertext":"…"}
{"t":"gap","seq":43,"dropped":120}                                  // 队列溢出，丢了 N 条
{"t":"presence","device":"d_…","online":true,"at":1763750000000}   // 只发给 user
```

`deliver.id` 是发送方 send 帧的 id，原样带过来，接收方用它拼 AAD。

### 6.2 路由

- user 只能发给自己绑定的 device；device 只能发给绑定它的 user（claim 那一刻起就绑定了，所以 `pair.confirm` 能送达），或同一 user 名下的其他 device（§7.6）。否则 `rejected unknown_recipient`。
- `presence` 只发给 user；设备之间不推在线状态。
- 设备被删除或转移后，旧 user 的队列里发往它的消息作废。

### 6.3 可靠投递（与 v1 相同）

1. 发送端每个身份维护自增 `id`（u64，从 1 开始，持久化），帧进本地发件箱，收到 `accepted`/`rejected` 才删除；重连后按 id 顺序重发。relay 对每个发送方记录已接受的最大 id，`id ≤` 它的帧直接回 `accepted` 不重复入队。
   hello 里的 `last_id` 大于本地分配过的最大 id，说明本地被清过：未确认帧按原顺序重新编号为 `last_id+1…` 并**重新加密**（id 在 AAD 里）。
2. relay 先写接收方持久队列、分配接收方自增 `seq`，再回 `accepted`。在线就 `deliver`；接收方处理完回 `ack`（累计确认）。每次连接建立后先 `hello`，再按 seq 重发所有未确认的。
3. 接收方持久化已处理的最大 seq，`seq ≤` 它的直接再 ack、不处理。
4. 每个接收方队列上限 20000 条，超出丢最旧的，并在下一条投递前插入 `gap` 帧（`gap` 也有 seq，要 ack）。

### 6.4 关闭码

| 码 | 含义 | 客户端处理 |
|---|---|---|
| 4403 | 设备已被删除 / 转移 | daemon：清掉信任状态，回到等待配对 |
| 4409 | 被同身份新连接顶掉 | 不自动重连（另一个实例在跑） |
| 其他 / 网络断开 | — | 带抖动的指数退避重连（1s 起，上限 60s），永不放弃 |

## 7 业务消息（密文里的 JSON）

都是 `{"type":"…", …}`。未知 `type` 必须忽略。

### 7.1 user → device

| type | 字段 | 说明 |
|---|---|---|
| `pair.confirm` | `pair_secret, name` | 见 §5。`name` 是手机名 |
| `device.refresh` | — | 重发 `device.info`，并为每个已知 Worker 发一次 `worker.state` |
| `device.detect` | — | 重新识别 agent（§8），完成后发 `device.info` |
| `worker.spawn` | `worker, agent, cwd, title, prompt, parent?` | `worker` 由手机生成（`w_<uuid 去横线>`）；`agent` 是 `device.info.agents[].id`。带 `parent` 时是用户在主 Worker 详情页手动加的子 Worker（§7.10）：`parent` 必须是本机未归档的 Worker 且 `depth < 2`，否则新 Worker 直接 `failed` |
| `worker.send` | `worker, text, images[]?` | 正在跑一轮时排队，本轮结束后发出。`images` 是图片引用（§7.7），不带就是纯文字 |
| `worker.blob` | `worker, blob, seq, total, mime, data` | 图片分片（§7.7），必须在引用它的 `worker.send` 之前发出 |
| `worker.decide` | `worker, request_id, option_id` | 回答一次权限请求 |
| `worker.answer` | `worker, request_id, answers` | 回答一次提问。`answers=null` 表示拒绝回答 |
| `worker.cancel` | `worker` | 取消当前这一轮（ACP `session/cancel`） |
| `worker.archive` | `worker` | 归档它和本机上的全部子孙（§7.10） |
| `worker.unarchive` | `worker` | 只取消归档它自己，回 `idle`（§7.10） |
| `worker.delete` | `worker` | 删除它和本机上的全部子孙（§7.10），每个回一条 `worker.deleted` |
| `worker.reorder` | `parent, workers[]` | `parent` 为 null 表示顶层。`workers` 是这个父级下本机 Worker 的新顺序（§7.10） |
| `worker.attach` | `worker, agent, session_id, cwd, title` | 把本机 agent 已有的会话挂成 Worker（§7.8）；`worker` 由手机生成 |
| `session.list` | `req, agent, cwd?` | 列这个 agent 在本机已有的会话（§7.8） |
| `schedule.set` | `req, schedule` | 新建或整体替换一条定时任务（§7.9） |
| `schedule.delete` | `req, id` | 删一条定时任务 |
| `schedule.run` | `req, id` | 立刻跑一次（不改下次触发时间） |
| `fs.list` | `req, path` | 列目录（§7.4） |
| `fs.read` | `req, path, offset, limit` | 读文件一段（§7.4） |
| `fs.write` | `req, path, data, append` | 写文件一段（§7.4） |
| `shell.exec` | `req, cwd, command, timeout_ms` | 执行一条命令（§7.4） |
| `mesh.policy.set` | `scope, approve` | 改这台设备的权限（§7.5） |
| `device.config.set` | `name, tags[], roots[], agents[]` | 整体替换设备配置（§7.5） |
| `mesh.roster` | `roster` | 手机签发的设备名单（§7.6） |
| `mesh.approval.decide` | `approval, allow` | 回答一次设备间请求的审批（§7.6） |
| `settings.result` | `req, result` | 回答设备上 agent 的设置请求（§7.6） |

### 7.2 device → user

| type | 字段 | 说明 |
|---|---|---|
| `device.info` | `name, os, arch, hostname, daemon_version, home, roots[], tags[], agents[], policy, agent_overrides[], image_input` | 配对成功、每次连上 relay、收到 `device.refresh` / `device.detect` / `mesh.policy.set` / `device.config.set` 后发 |
| `worker.state` | `worker, state, agent, cwd, title, session_id?, detail?, summary?, at, parent?, parent_device?, depth, keep, sort, archived_at?` | 层级字段见 §7.10 |
| `worker.deleted` | `worker` | 这个 Worker 已从设备上删掉（§7.10），手机删本地记录 |
| `worker.event` | `worker, n, block, kind, op, text?, title?, status?, entries?, images[]?, at` | 同 v1（§9）；`images` 只有 user 块带（§7.7） |
| `worker.permission` | `worker, request_id, title, detail?, options[], at` | 同 v1 |
| `worker.permission_resolved` | `worker, request_id, option_id?` | 同 v1 |
| `worker.ask` | `worker, request_id, questions[], at` | agent 向用户提问（§8.3），Worker 状态同时变 `waiting` |
| `worker.ask_resolved` | `worker, request_id` | 提问已结束（已答、被取消），手机收起 |
| `fs.list_result` | `req, path, entries[], truncated` | §7.4 |
| `fs.read_result` | `req, path, size, offset, data, eof` | §7.4 |
| `fs.write_result` | `req, path, size` | §7.4 |
| `shell.exec_result` | `req, exit_code, stdout, stderr, truncated, timed_out` | §7.4 |
| `op.error` | `req, code, message` | §7.4 的任一请求失败 |
| `mesh.approval` | `approval, from, via, op, at` | 别的设备请求在本机写文件 / 执行命令 / 开 Worker，等手机审批（§7.6） |
| `settings.request` | `req, action, id?, value?, reason?, via` | 本机 agent 经 MCP 查看或修改设置（§7.6） |
| `session.list_result` | `req, agent, sessions[]` | §7.8 |
| `schedule.list` | `req?, schedules[]` | 全部定时任务（§7.9）。回答 `schedule.*` 请求时带 `req`；连上 relay、`device.refresh`、每次触发后不带 |

`worker.state` 可带 `origin: {"device":"d_…","worker":"w_…"}`：这个 Worker 是别的设备上那个 Worker 经 `agent.ask` 开的（§7.6）；手机据此标注来源。
`worker.state` 可带 `schedule: "s_…"`：这个 Worker 是那条定时任务开的（§7.9）。

`agents[]` 元素：`{"id","name","version":str|null,"icon":url|null,"ready":true,"note":null|"…","sessions":bool}`。
`sessions=true` 表示这个 agent 在 `initialize` 里同时声明了 `loadSession` 和 `sessionCapabilities.list`，手机才对它显示「接入已有会话」；旧 daemon 不带，按 `false` 处理。
`ready=false` 时 `note` 写原因；手机只允许对 `ready=true` 的 agent spawn。
`os`：`macos` / `windows` / `linux`。`state`：`starting` / `running` / `waiting` / `idle` / `failed` / `archived`。`archived` 取代 v1 的 `stopped`：agent 进程已关，取消归档后可续聊（§7.10）。

`image_input`：这台 daemon 收不收 `worker.blob` / `worker.send.images`（§7.7）。旧 daemon 不带这个字段，手机按 `false` 处理并禁用输入框的回形针。

### 7.3 提问（与伙伴 `ask_user` 同形）

```json
{"questions":[{"id":"q1","question":"…","options":[{"label":"…","description":null}],"multi":false,"recommended":0}]}
{"answers":[{"id":"q1","selected":["…"],"custom":"…"}]}
```

- `options` 为空表示纯文本题，只能用 `custom` 回答。
- `recommended` 是推荐选项的下标，可为 null。
- `selected` 是选中的 `label`；`custom` 是用户打的字（可为 null）。两者都空表示这题跳过。

### 7.4 文件与命令

`req` 由手机生成（`r_<uuid 去横线>`），设备对每个请求恰好回一条结果或一条 `op.error`，`req` 原样带回。
手机等结果的超时：`fs.*` 60 秒，`shell.exec` 为 `timeout_ms` + 30 秒；超时按失败处理（设备离线时请求留在发件箱，上线后仍会执行，结果到达时若已超时直接丢弃）。

**路径**：绝对路径；`~` 或 `~/…` 展开为 home；其他相对路径相对 home。设备回的 `path` 是规范化后的绝对路径。

**范围检查**（按 §7.5 的 `scope`）：
- `scope="roots"`：规范化后的路径必须等于某个 root 或在其之下（root 同样规范化后比较；Windows 不区分大小写）。`fs.write` 目标不存在时检查其父目录；`shell.exec` 检查 `cwd`。不满足 → `op.error out_of_scope`。
- `scope="all"`：不检查。
- `approve` 不由设备执行：来自手机的请求，手机在发出前已按 `approve` 让用户确认（`approve` 留给设备间请求，见 plan-mesh 第 2 步）。

| 请求 | 结果 |
|---|---|
| `fs.list {req, path}` | `fs.list_result {req, path, entries:[{name, kind, size, mtime}], truncated}`。`kind`：`file`/`dir`/`link`/`other`；`size` 字节（目录为 0）；`mtime` Unix 毫秒或 null。按名字排序，最多 2000 条，超出 `truncated=true` |
| `fs.read {req, path, offset, limit}` | `fs.read_result {req, path, size, offset, data, eof}`。`limit` 上限 524288（512 KiB），超出按上限读；`data` 是标准 base64（带 padding）；`size` 是文件总长；`eof = offset + 读到的字节数 >= size` |
| `fs.write {req, path, data, append}` | `fs.write_result {req, path, size}`。`data` 标准 base64，解码后 ≤ 512 KiB，否则 `too_large`；`append=false` 创建或截断后写入，`append=true` 追加；父目录不存在时自动创建；`size` 为写后文件长度。大文件由手机分块：首块 `append=false`，其余 `append=true` |
| `shell.exec {req, cwd, command, timeout_ms}` | `shell.exec_result {req, exit_code, stdout, stderr, truncated, timed_out}`。macOS / Linux 用 `$SHELL -lc <command>`（`$SHELL` 为空用 `/bin/sh`）；Windows 用 `powershell.exe -NoProfile -NonInteractive -Command <command>`。`timeout_ms` 上限 600000；超时杀掉整个进程树，`timed_out=true`、`exit_code=null`。stdout / stderr 各取前 262144 字节（UTF-8 有损解码），被截断时 `truncated=true` |

`op.error.code`：

| code | 含义 |
|---|---|
| `out_of_scope` | 不在允许范围内 |
| `not_found` | 路径不存在（含 `shell.exec` 的 cwd） |
| `not_dir` | `fs.list` 的目标不是目录 |
| `is_dir` | `fs.read` / `fs.write` 的目标是目录 |
| `too_large` | `fs.write` 一块超过 512 KiB |
| `bad_request` | 参数非法（base64 解码失败、offset 为负等） |
| `io` | 其他读写或启动失败，`message` 带系统错误原文 |

### 7.5 设备策略与配置

两者都只由手机下发（只接受已配对 user 的消息），设备处理完立即生效并重发一次 `device.info`。

**策略** `mesh.policy.set {scope, approve, spawn}`：`scope` 取 `roots` / `all`，`approve` 取 `ask` / `auto`，`spawn` 取 `never` / `cross_device` / `always`（派生子 Worker 前要不要问，§7.10；缺省 `never`）。设备存进本地数据库（不写 `config.toml`）；新配对的设备默认 `{"scope":"roots","approve":"ask","spawn":"never"}`。手机端「全局默认 + 每台设备覆盖」在手机上合成生效值后下发，设备只认生效值。

**配置** `device.config.set {name, tags[], roots[], agents[]}`：整体替换 `config.toml` 中对应四项（`relay` 不变）。`agents[]` 元素即 `config.toml` 的 `[[agents]]`：`{"id","name":str|null,"command":[…],"env":{…}}`。`agents` 与原值不同时，设备随后重新识别 agent（同 `device.detect`）。roots 变化只影响之后的 Worker 和 §7.4 请求。

`device.info` 新增：
- `policy`：`{"scope":"roots","approve":"ask"}`。
- `agent_overrides`：当前 `config.toml` 的 `[[agents]]` 原样（同上形状），手机编辑配置时以它为底。

### 7.6 设备之间

同一 user 名下的设备可以互发 §7.4 的请求和 `agent.ask`，会话密钥照 §4 由两台设备的 id 与 box 公钥推出。设备靠手机签发的**名单**认识彼此，不向 relay 查公钥。

**名单** `mesh.roster {roster}`：

```
roster  = b64(payload_json) + "." + b64(Ed25519(user_sign, "nion-roster-v1\n" || payload_json))
payload = {"v":1,"user":"u_…","user_sign_pub":"…","issued_at":<ms>,
           "devices":[{"id":"d_…","name":"…","os":"macos","sign_pub":"…","box_pub":"…","box_sig":"…"}]}
```

- 手机在配对成功、删除设备、设备改名后重签，发给名单里的每台设备；连上 relay 后对每台设备补发一次当前名单。
- 设备只接受信任的 user 发来的名单，并逐项检查：`principal_id(user, user_sign_pub) == trust.user_id`；签名有效；`issued_at` 大于已存名单的；每项 `principal_id(device, sign_pub) == id` 且 `box_sig` 有效（任一项不过，整份丢弃）。通过后替换本地名单（存数据库）。
- 只解密、只处理名单里设备发来的消息；名单里没有自己时照存（下一份名单会更新）。重新配对后清空名单。

**设备 → 设备的消息**（其余 type 来自设备时一律忽略）：

| type | 字段 | 说明 |
|---|---|---|
| `fs.list` / `fs.read` / `fs.write` / `shell.exec` | 同 §7.4，另加 `via` | 结果同 §7.4，回给发送方设备 |
| `agent.ask` | `req, agent, cwd?, prompt, title, worker?, via, depth, keep` | 在本机开一个子 Worker（`worker` 为空）或往 `worker` 续一轮；`cwd` 为空用第一个 root。新 Worker 的 `parent = via.worker`、`parent_device` = 发送方设备、`depth` 原样（发送方已算好父 depth + 1，> 2 → `op.error bad_request`）、`keep` 原样（§7.10） |
| `agent.ask_result` | `req, worker, state, text` | 这一轮结束（`idle` / `failed` / `archived`）时回给发送方；`text` 是本轮 agent 输出拼接，最多 64 KiB（超出保留结尾） |
| `fs.*_result` / `shell.exec_result` / `op.error` | 同 §7.4 | 回给发请求的设备 |

- `via = {"worker":"w_…","agent":"omp","title":"…"}`：发起请求的是本机哪个 Worker，供审批卡片和会话级放行使用。
- `agent.ask` 开的 Worker 和手机开的一样上报给手机（`worker.state` 带 `origin`），权限请求、提问照常到手机。`worker` 指向的 Worker 不是这台设备经 `agent.ask` 开的 → `op.error bad_request`。
- 范围检查同 §7.4，按**目标设备**的 `scope`。`agent.ask` 的 `cwd` 同样检查。
- `op.error.code` 新增 `denied`（用户拒绝）。

**审批**：目标设备 `approve="ask"` 时，`fs.write`、`shell.exec` 先发 `mesh.approval` 给手机，等 `mesh.approval.decide`：`allow=true` 才执行，否则回 `op.error denied`。`fs.list` / `fs.read` 不审批。`approve="auto"` 时直接执行。`agent.ask` 不看 `approve`，改看目标设备的 `spawn_approval`（§7.10）：`cross_device` / `always` 时审批，`never` 时直接执行。

```json
{"type":"mesh.approval","approval":"a_…","from":"d_…","via":{"worker":"w_…","agent":"omp","title":"…"},
 "op":{"type":"shell.exec","cwd":"/srv","command":"tail -100 nginx.log","timeout_ms":60000},"at":…}
```

`op` 是原请求去掉 `req` 和 `via`（`fs.write` 的 `data` 换成 `size`，即解码后的字节数）。手机卡片写清「哪台设备的哪个 agent、要在哪台设备做什么」，选项：允许 / 本次会话都允许 / 拒绝。「本次会话都允许」按 `(from, via.worker)` 记在手机内存里，之后同一个 Worker 的请求手机自动回 `allow=true`；那个 Worker 结束即失效。手机删除设备时，涉及它的待审批作废（目标设备收不到 decide，发起方超时）。

**发起方等待**：`fs.*` 60 秒，`shell.exec` 为 `timeout_ms` + 30 秒，`agent.ask` 30 分钟；都**另加**等审批的时间上限 10 分钟。超时按失败返回给 agent，迟到的结果丢弃。

**设置** `settings.request {req, action, id?, value?, reason?, via}`（设备 → user）：设备上的 agent 经 MCP `nion_settings` 查看或修改设置，`action` 取 `list` / `get` / `set`。手机按伙伴 `settings` 工具同一套注册表和确认规则执行，但只认 `device.` 开头的设置项（其余 → 结果里 `error`）；确认卡片的发起方写「<设备名> 上的 <agent>」，会话级放行按 `(设备, via.worker)`。回 `settings.result {req, result}`，`result` 即伙伴 `settings` 工具返回的 JSON 对象原样。发起方等 10 分钟。

### 7.7 图片

手机的输入框可以带图片发给 Worker（一条消息最多 4 张）。图片**不走** `worker.send` 的正文，而是先按帧上限切片，再由 `worker.send` 引用。

**手机侧**：相册选的图先压成 JPEG（长边 ≤ 2560，质量 ≈ 85，压完仍 > 2 MiB 就降质量再缩尺寸；HEIC / PNG / WebP 都转 JPEG，GIF 不支持）。每张图分配一个 blob id `b_<uuid 去横线>`，按 384 KiB 切片：

```json
{"type":"worker.blob","worker":"w_…","blob":"b_…","seq":0,"total":3,"mime":"image/jpeg","data":"<标准 base64，带 padding>"}
{"type":"worker.send","worker":"w_…","text":"看看这张","images":[{"blob":"b_…","mime":"image/jpeg"}]}
```

- `data` 解码后 ≤ 512 KiB；手机按 384 KiB 切，base64 后加 AAD 加 JSON 信封仍远低于 relay 单帧 1 MiB。
- 分片必须在引用它的 `worker.send` **之前**发出（同一发件箱、按发送 id 递增；relay 对同一发送方按接受顺序投给接收方）。
- 纯图消息 `text` 为空字符串；`images` 为空时手机不带这个键，帧与纯文字消息一字不差。
- 图片存在手机 `cacheDir/agent-images/<blob>.jpg`，轨迹里只留 blob id，不把 base64 塞进要反复同步的 `worker.event`。

**设备侧**：

1. 按 `blob` 收片：同一片重复到达只认第一份（幂等），乱序按 `seq` 排；收齐才能用。没被引用的分片 10 分钟后丢弃，内存总量超上限先丢最旧的。
2. 收到 `worker.send` 时按 blob id 取图，最多等 2 秒兜底乱序；分片实在没收齐就只发文字（文字不能因为图片丢了而丢）。
3. 看该 Worker 的 agent 在 ACP `initialize` 返回的 `agentCapabilities.promptCapabilities.image`：
   - `true`：`session/prompt` 的 `prompt` 数组在文字块之后追加 `{"type":"image","mimeType":"image/jpeg","data":"<标准 base64>"}`。图片给 agent 看，不落盘。
   - 其他（`false` / 没这个字段 / 还没 initialize）：把图写到 `std::env::temp_dir()/nion-daemon-images/<worker>/image-<n>.<ext>`（Windows 也是同一个 API，路径是绝对路径），并在文字前面追加一行「用户发了图片：<绝对路径>」；多张图多行。没有文字时 prompt 就是这些说明行。
4. `worker.event` 的 user 块带上 `images` 引用（`[{"blob","mime"}]`），**不回传字节**；手机按 blob id 找回自己发的那张图显示在气泡里（别的手机发的图本机没有，显示占位）。

**兼容**：`Msg` 的反序列化不拒未知字段，旧 daemon 收到带 `images` 的 `worker.send` 会忽略图片、文字照常送出；旧 daemon 收到未知的 `worker.blob` 类型直接丢弃（协议 §7「未知 type 必须忽略」）。旧 daemon 的 `device.info` 没有 `image_input`，手机按 `false` 处理，禁用回形针并提示升级。

### 7.8 接入本机已有会话

用户在电脑上用终端 / IDE 跟 agent 聊过的会话，可以挂到手机上接着聊。前提是 agent 的 `sessions=true`（§7.2）。

**列会话** `session.list {req, agent, cwd?}` → `session.list_result {req, agent, sessions:[…]}` 或 `op.error {req, …}`：

- `agent` 不认识或 `sessions=false` → `op.error bad_request`。`cwd` 给了就必须过 §7.4 的 roots 检查（不看 `scope`，Worker 的 cwd 一律只认 roots），否则 `op.error out_of_scope`，并作为 ACP `session/list` 的 `cwd` 过滤条件；不给就不过滤。
- daemon 临时拉起 agent（cwd 用请求的 `cwd`，没给用 home）→ `initialize` → `session/list`，按 `nextCursor` 翻页，最多 10 页、200 条，然后杀掉进程。整个过程超过 30 秒 → `op.error io`。
- 只返回 `cwd` 在某个 root 之下的会话（挂不上的不给手机看），按 `updated_at` 倒序。
- 元素：`{"session_id","cwd","title":str|null,"updated_at":Unix 毫秒|null,"worker":"w_…"|null}`。`worker` 非空表示这个会话已经挂成了本机的那个 Worker（状态不是 `archived` / `failed`），手机直接跳过去，不再重复挂。

**挂会话** `worker.attach {worker, agent, session_id, cwd, title}`：

- 幂等（同 `worker` 重投忽略）。`agent` 不认识 / `sessions=false`、`cwd` 不在 roots 之下、同一 `session_id` 已经挂在另一个活着的 Worker 上 → 直接 `worker.state failed`，`detail` 说明原因。
- 否则新建 Worker（`starting`）→ 拉起 agent → `initialize` → `session/load {sessionId, cwd, mcpServers}`。ACP 规定 agent 在回 `session/load` 之前用 `session/update` 把历史整段重放一遍：daemon 把重放的 `user_message_chunk` 记成 `user` 块，其余（回复、思考、工具、计划）和正常一轮同样转成 `worker.event`，手机就看到了完整历史。
- load 成功后补一个 system 块「已接入电脑上的会话」，状态 `idle`；之后和普通 Worker 完全一样。load 失败 → `failed`，`detail` 带 agent 的报错。
- daemon 重启后的恢复（§8.2）**不重放**历史：手机已经有了，重放只会重复。
- 同一个会话如果还在电脑的终端里开着，两边同时写由 agent 自己处理，daemon 不加锁；手机挂之前提示用户先关掉电脑上那个。

### 7.9 定时任务

定时任务存在 daemon 的库里、由 daemon 到点触发：手机关机、断网都照常跑，只要电脑开着。

`schedule` 对象（手机 → 设备）：

```json
{"id":"s_…","title":"晨报","agent":"claude-acp","cwd":"/Users/me/work","prompt":"总结昨天的提交",
 "trigger":{"kind":"cron","expr":"0 9 * * 1-5"},"enabled":true,"mode":"new","keep":3,"worker":null}
```

- `id` 由手机生成（`s_<uuid 去横线>`）；`schedule.set` 同 `id` 整体替换。
- `trigger` 按 `kind` 区分（以后的事件触发会是新的 `kind`，旧端不认识的整条跳过）：
  - `{"kind":"cron","expr":"…"}`：5 段标准 cron（分 时 日 月 周，周 0 或 7 都是周日，支持 `*`、`,`、`-`、`/`），按**电脑的本地时区**。
  - `{"kind":"at","ms":…}`：一次性触发的 Unix 毫秒。
- `mode`：`new` / `same`，缺省 `new`（旧手机不带这个字段）。
  - `new`：每次触发开一个新 Worker，`title` 是「<任务标题> · MM-dd HH:mm」，`worker.state` 带 `schedule`。只保留最近 `keep` 个这条任务开出来、未归档的 Worker：每次新开之后，更早的自动归档（和手动归档一样连子孙一起收掉）。这条任务本身不建空闲 Worker，它就是新开 Worker 的入口。
  - `same`：每次触发把 `prompt` 发到同一个 Worker（正在跑一轮就排队）。`worker` 非空就用那个 Worker；`worker=null` 时 `schedule.set` 立即建一个默认 Worker：标题 = 任务标题、状态 `idle`、没有 session、不起 agent 进程、`worker.state.schedule` 标记这条任务；它的 id 写回 `worker` 并随 `schedule.list` 返回，同时发一条 `worker.state`。同一 `id` 再次 `set` 且 `worker` 仍为空时，如果旧任务是 `same` 且它的 Worker 行还在（归档/失败也算），沿用那个 Worker、不重复建；只有旧 Worker 已被删除才新建。第一次触发时才走 `ensure_ready` 拉起进程并 `session/new`，之后一直续在这个 Worker 上。
- `keep`：`new` 模式保留的最近 Worker 数，整数 1..=50，缺省 3；只对 `new` 有意义。越界 → `op.error bad_request`。
- `worker`：`same` 模式的固定目标；`new` 模式下无意义。目标 Worker 已经 `archived` / `failed` / 不存在 → 这次不跑，记 `last_error`。
- 兼容：旧手机不发 `mode` / `keep` 时按 `new` / 3 处理；旧手机带了非空 `worker` 的任务按 `same` 处理（旧语义就是把 prompt 发到那个 Worker）。
- `enabled=false`：保留但不触发。
- 删除任务（`schedule.delete`）不删 `same` 模式的默认 Worker，用户还能继续看它的结果。

`schedule.list.schedules[]` 元素（设备 → 手机）= 上面的对象（含 `mode` / `keep` / 生效后的 `worker`）+ `{"next_run":ms|null,"last_run":ms|null,"last_worker":"w_…"|null,"last_error":str|null}`，按 `id` 排序。

**请求与结果**：`schedule.set` / `schedule.delete` / `schedule.run` 成功回 `schedule.list {req, schedules}`，失败回 `op.error {req, code, message}`：
- `bad_request`：cron 解析不了、`at` 的时刻已经过去、`agent` 不认识、`keep` 不在 1..=50、`id` 不存在（delete / run）。
- `out_of_scope`：`cwd` 不在 roots 之下（同 §7.8）。

**触发规则**：
- daemon 每次算出 `next_run` 存库；到点（或 daemon 启动 / 电脑醒来时发现已经过点）就跑一次，错过的多次只补跑一次，然后从当前时间往后算下一次。
- `kind:"at"` 跑过一次后 `enabled=false`、`next_run=null`。
- 失败（agent 不可用、Worker 起不来）记进 `last_error`，下次照常触发；成功清掉 `last_error`。
- 每次触发后发一次不带 `req` 的 `schedule.list`。

### 7.10 Worker 层级、排序、归档

**字段**（`worker.state` 每次都带全）：

| 字段 | 说明 |
|---|---|
| `parent` | 父 Worker id；顶层为 null |
| `parent_device` | 父 Worker 所在设备 id；顶层为 null。跨设备子 Worker 的 `parent_device` ≠ 本设备，手机把它显示在父 Worker 所在设备的分组下，卡片标注实际运行设备 |
| `depth` | 0 / 1 / 2。顶层 0，最多 2 |
| `keep` | false 表示一次性：经 `nion_ask` 派出、本轮结果交回后 daemon 自动归档它（不级联到父） |
| `sort` | 同一设备、同一 `parent` 下的顺序，小的在前。新 Worker 排在同级末尾 |
| `archived_at` | 归档时间（毫秒），未归档为 null |

`origin`（§7.6）保留不变：本机 `nion_ask` 派出的子 Worker `origin = {device: 本机, worker: 父}`。

**归档** `worker.archive {worker}`：对它和本机上 `parent` 链指向它的全部子孙（深的先），逐个：正在跑的先 `session/cancel`，关掉 agent 进程，挂着的权限请求与提问作废（回 `worker.permission_resolved` / `worker.ask_resolved`，对 `agent.ask` 发起方回 `agent.ask_result state=archived`），状态 `archived`，写 `archived_at`，发 `worker.state`。别的设备上的子孙由手机展开后分别发 `worker.archive`。

**取消归档** `worker.unarchive {worker}`：只处理它自己。状态 `idle`，`archived_at=null`，下一次 `worker.send` 时拉起进程并 `session/load`；agent 不支持 `loadSession` 时状态仍 `idle`，`detail` 写「这个 agent 不能恢复会话，只能查看记录」，`worker.send` 让它变 `failed`。

**删除** `worker.delete {worker}`：同归档的范围与关进程步骤，然后删除 Worker、事件、待发消息，逐个发 `worker.deleted {worker}`。不存在的 id 也回 `worker.deleted`（手机据此清掉离线时留下的记录）。

**排序** `worker.reorder {parent, workers[]}`：`workers` 里每个都必须是本机 Worker 且 `parent` 等于请求的 `parent`，否则整条忽略。daemon 按数组顺序重写 `sort`（0, 10, 20 …），对每个发 `worker.state`。未列出的同级 Worker 排在后面，相对顺序不变。拖动只改顺序，不改 `parent`。

**派生**：
- agent 经 MCP `nion_ask`（§8.4）派子 Worker：子 `depth` = 父 `depth` + 1，父 `depth` = 2 时 `nion_ask` 不出现在 `tools/list` 里，强行调用回工具错误。
- 用户在主 Worker 详情页手动加：`worker.spawn` 带 `parent`，只能同设备，`keep=true`。
- 审批按本机策略的 `spawn`：`never` 不问；`cross_device` 只在子 Worker 跑在别的设备上时由**目标设备**发 `mesh.approval`；`always` 本机派生也发 `mesh.approval`（`from` 为本机 id，`op` 为 `{"type":"agent.ask","agent","cwd","title","prompt"}`）。用户手动加的不审批。

**系统提示**：daemon 不另加前言；什么时候拆任务、怎么用 `keep`，都写在 `nion_ask` 的工具描述里。

## 8 daemon 的 ACP 行为

### 8.1 agent 识别

数据源按优先级合并（同 id 前者覆盖后者）：
1. `config.toml` 的 `[[agents]]`（`id, name, command[], env{}`）。
2. 内置补充表：

| id | 名称 | 启动 |
|---|---|---|
| `omp` | omp | `omp acp` |
| `dsh` | DeepSeek Harness | 有 `dsh-acp` 用 `dsh-acp`；否则有 `dsh` 用 `dsh --profile acp` |

3. ACP 官方注册表 `https://cdn.agentclientprotocol.com/registry/v1/latest/registry.json`：每 24 小时拉一次，缓存 `~/.nion-daemon/registry.json`，拉不到用缓存，再不行用编译时内置快照。注册表的 `id` 直接作为 agent id（`claude-acp`、`codex-acp`、`gemini`、`opencode` …），`name`、`version`、`icon` 也取自注册表。
   - `binary`：PATH 里有 `cmd` 的文件名（`./opencode` → `opencode`）就用它加 `args`。
   - `npx`：npm 全局装了该包（`npm ls -g --json`），用包的 `bin` 命令加 `args`；没装不算。
   - `uvx`：`uv tool list` 里有，同理。
   - 转接器（`claude-acp`、`codex-acp`）：本机有 `claude` / `codex` 时才是候选，用 `npx -y <包>` 加 `args` 启动；`claude-acp` 额外设 `CLAUDE_CODE_EXECUTABLE=<which claude>`。

每个候选试跑一次 `initialize`（超时 15 秒），成功的 `ready=true`，失败的不上报（手机只看到真能用的）。结果缓存，`device.detect` 或 daemon 重启时重跑。一个都没有时手机显示推荐（omp、Claude Code、Gemini CLI、dsh）。

### 8.2 Worker

- 每个 Worker 一个 agent 子进程、一个 ACP session。`initialize` 声明 `clientCapabilities: {"elicitation":{"form":{}}}`，不提供 fs / terminal（这些请求回 JSON-RPC 错误）。
- `session/request_permission` → `worker.permission`，等 `worker.decide` / `worker.cancel` / `worker.archive`；取消时回 `{"outcome":{"outcome":"cancelled"}}`。
- daemon 重启后：`loadSession=true` 的 Worker 在下一次 `worker.send` 时重新拉起并 `session/load`；不支持的标 `failed`。
- `cwd` 必须在某个 `roots[]` 之下且存在，否则 `failed`。

### 8.3 `elicitation/create` → `worker.ask`

ACP v1 的 `elicitation/create`（`mode:"form"`，`requestedSchema` 是扁平 JSON Schema object）归一成 §7.3 的题目：

| schema 属性 | 题目 |
|---|---|
| `type:"string"` + `enum` 或 `oneOf[{const,title}]` | 单选；选项 label 取 `title`（没有就取值） |
| `type:"array"` + `items.enum` / `items.anyOf` | 多选 |
| `type:"boolean"` | 单选「是 / 否」 |
| `type:"string"`，名字是另一题的伴生字段（`<k>_custom`、`<k>__other`、`question_<n>_custom`） | 不单独成题，作为那题的 `custom` |
| 其他 `type:"string"` / `number` | 纯文本题 |

`question` 取属性的 `title`，没有就取 `description`，再没有用整个请求的 `message`。`recommended` 取 `default` 对应的下标。
回答时 daemon 反向填回 `content`：选项值、伴生字段写 `custom`；纯文本题写 `custom`（数字题按数字解析）。
`answers=null` → `{"action":"decline"}`；Worker 被 cancel / archive → `{"action":"cancel"}`。
agent 不声明 elicitation（如 Gemini CLI）时不会提问，只会走权限请求。

### 8.4 MCP：agent 使用别的设备

daemon 给它启动的每个 Worker 挂一个 stdio MCP 服务器，agent 由此看到 `nion_*` 工具。

- daemon 启动时在 `127.0.0.1:0` 起一个本机桥（随机端口，随机 32 字节 token，只在内存里）。
- `session/new` / `session/load` 的 `mcpServers` 固定为：
  ```json
  [{"name":"nion","command":"<daemon 可执行文件绝对路径>","args":["mcp"],
    "env":[{"name":"NION_MCP_URL","value":"http://127.0.0.1:<port>"},
           {"name":"NION_MCP_TOKEN","value":"<token>"},
           {"name":"NION_MCP_WORKER","value":"w_…"},
           {"name":"NION_MCP_DEPTH","value":"0"}]}]
  ```
- `nion-daemon mcp`：MCP stdio 服务器（换行分隔 JSON-RPC，`protocolVersion` 回 `2025-06-18`），只做转发：`tools/list` 返回下表；`tools/call` → `POST <URL>/call`（`Authorization: Bearer <token>`，body `{"worker","tool","args"}`）→ 桥回 `{"text":"…","is_error":bool}` → MCP 结果 `{"content":[{"type":"text","text":…}],"isError":…}`。
- 桥按 `NION_MCP_WORKER` 填 `via`（Worker 的 agent 与 title 取自 daemon 自己的记录）。

| 工具 | 参数 | 行为 |
|---|---|---|
| `nion_devices` | — | 名单里的设备（id、名字、系统，标出哪台是本机） |
| `nion_list` | `device, path` | `fs.list` |
| `nion_read` | `device, path, offset?, limit?` | `fs.read`，`data` 按 UTF-8 有损解码成文本返回，带 `size` / `eof` |
| `nion_write` | `device, path, content, append?` | `fs.write`，`content` 是文本，超过 512 KiB 由桥分块 |
| `nion_exec` | `device, command, cwd?, timeout_ms?` | `shell.exec`；`cwd` 为空用目标设备 home，`timeout_ms` 默认 120000 |
| `nion_ask` | `prompt, title?, device?, agent?, cwd?, worker?, keep?` | 派子 Worker（§7.10）：`device` 默认本机，`agent` 默认和调用方相同，`keep` 默认 true，`title` 默认取 `prompt` 前 30 字。返回 `worker` 与本轮输出；续聊时把 `worker` 传回来，只能续自己派出的子 Worker。父 depth = 2 时不提供 |
| `nion_settings` | `action, id?, value?, reason?` | `settings.request`，只能碰 `device.` 设置项 |

- `device` 填名单里的 id 或名字（名字不区分大小写）；找不到 → 工具错误，文本列出可用设备。
- `device` 是本机时 `nion_list` / `nion_read` / `nion_write` / `nion_exec` 直接在本机执行，按本机 `scope` 检查，不审批；`nion_ask` 对本机直接开 Worker / 续一轮（不经 relay、不审批，Worker 同样带 `origin` 上报手机）。
- 结果、错误都写成给模型看的中文短文本；`op.error` 的 `code` 原样带上。

## 9 `worker.event`：按块追加（同 v1）

| kind | block | op | 字段 |
|---|---|---|---|
| `user` | `u<k>` | `set` | `text, images[]?`（图片引用见 §7.7） |
| `agent` | `a<k>` | `append` | `text` |
| `thought` | `r<k>` | `append` | `text` |
| `tool` | `t_<toolCallId>` | `set` | `title, status`（`pending`/`in_progress`/`completed`/`failed`） |
| `plan` | `plan` | `set` | `entries[{content,status}]` |
| `turn_end` | `e<k>` | `set` | `text`=stop_reason |
| `system` | `s<k>` | `set` | `text` |

`n` 为该 Worker 事件序号（持久化），手机按 `(worker, n)` 去重；agent / thought 碎片攒到 1.5 秒或 4 KB 再发，一轮结束立即冲刷。

## 10 登录断言（nion-auth）

App 打开 `https://echonion.org/auth/start?purpose=agent&provider=<email|discord>&principal=<u_…>`（自部署：`<auth 基址>/start`）。
nion-auth 完成 Discord OAuth 或邮箱验证码后签发断言，跳回 `nion://agentauth?assertion=<断言>`：

```
assertion = b64(payload_json) + "." + b64(Ed25519(issuer_key, "nion-auth-assertion-v1\n" || payload_json))
payload   = {"v":1,"jti":"…","provider":"email"|"discord","subject":"…","display":"…","principal":"u_…","exp":<ms>}
```

- `subject`：邮箱（小写）或 Discord user id；`display`：邮箱或 Discord 用户名。
- 有效期 10 分钟；relay 记录已兑换的 jti（至少保留到 exp 之后）。
- relay 只配 nion-auth 的公钥（`NION_RELAY_AUTH_PUBKEY`，b64），不接 Discord、不发邮件。

## 11 电脑端自动更新

daemon 自己从 echonion 拉新版本，不经过手机。

- 清单：`https://echonion.org/pc/files/manifest.json`，签名：同目录 `manifest.json.sig`（对 `manifest.json` 原始字节的 Ed25519 签名，标准 base64）。公钥编译进 daemon（`update.rs` 的 `RELEASE_PUB`），私钥只在发布者的电脑上（`~/.nion-release/daemon-sign.key`），由 `agent/auth/deploy/publish-daemon.sh` 签名后上传。
- 清单格式：`{"assets":{"nion-daemon-macos-arm64":{"version":"0.2.0","sha256":"<hex>"},…}}`。每个平台一项，名字同安装脚本（`nion-daemon-{macos-arm64,macos-x64,linux-x64,linux-arm64,windows-x64.exe}`）；只发布了部分平台时，其余平台的项保持原样。
- 节奏：daemon 启动 2 分钟后查一次，之后每 6 小时一次。签名不对、没有本平台的项、版本不比自己新（按 `X.Y.Z` 逐段数字比较）→ 什么都不做。
- 有新版：下载本平台二进制 → 核对 sha256 → 写到可执行文件旁边的临时名 → 改名替换自己。替换时机等到没有 `starting` / `running` / `waiting` 的 Worker（每 5 分钟再看一次），不打断正在跑的一轮。
- 重启：macOS（launchd `KeepAlive.SuccessfulExit=false`）和 Linux（systemd `Restart=on-failure`）退出码 75 交给服务管理器拉起新版本；Windows 没有服务管理器，先拉起新的 `nion-daemon run` 再退出（新进程连上 relay 会把旧连接顶掉，§6.4）。
- 重启后 Worker 的恢复同 §8.2：支持 `loadSession` 的下次发言时恢复，不支持的变 `failed`。
- `config.toml` 写 `auto_update = false` 关掉。

## 12 测试向量

`docs/super-agent/test-vectors.json`，所有种子为 32 字节 hex，Rust（`cargo test -p nion-agent-protocol`）和 Kotlin（`AgentCryptoTest`）都必须逐项通过：

| 字段 | 检查 |
|---|---|
| `*_sign_seed` / `*_box_seed` → `*_sign_pub` / `*_box_pub` | 公钥派生 |
| `user_id` / `device_id` | §1 id 派生 |
| `user_box_sig` / `device_box_sig` | §1 box 背书（Ed25519 确定性签名，可逐字节比对） |
| `shared_secret`、`session_key` | §4 两侧各算一遍都相等 |
| `nonce` + `plaintext` + `aad`（`send_id`）→ `envelope` | §4 加密逐字节相等；解密还原 |
| `auth_body` + `auth_ts` → `auth_message` → `auth_sig` | §2，user 身份签 `POST /v2/pair/claim` |
| `auth_issuer_seed` → `auth_issuer_pub`；`assertion` | §10 验签通过，payload 可解析 |
| `roster_payload` → `roster` | §7.6 用 `user_sign_seed` 签名，逐字节相等；验签通过 |
