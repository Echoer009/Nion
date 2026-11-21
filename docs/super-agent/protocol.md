# Nion Super Agent 协议 v1

手机（owner）是 Router，各台电脑/服务器上的 `nion-daemon`（device）开 Worker。两端都主动连 `nion-relay`，
relay 只存储转发，不解析业务消息。daemon 用 ACP（stdio JSON-RPC）驱动本机 agent。

```
手机 Nion ──wss──▶ nion-relay（echonion.org/agent）◀──wss── nion-daemon ──stdio/ACP──▶ omp / claude / opencode …
```

Rust 类型的唯一来源是 `agent/protocol/src/lib.rs`；Kotlin 端手写同形 JSON（`app/.../agent/AgentProtocol.kt`）。
两边字段名一律 snake_case。时间一律 Unix 毫秒（`i64`）。

## 1 身份与凭据

| 身份 | id | 凭据 | 来源 |
|---|---|---|---|
| owner（手机） | 固定 `owner` | relay 环境变量 `NION_RELAY_OWNER_SECRET` | 部署时生成，手机在设置里填 |
| device（daemon） | `dev_<12 位随机小写字母数字>` | `devtok_<32 位随机>`，relay 只存 SHA-256 | 配对时由 relay 签发 |

HTTP 与 WebSocket 都用 `Authorization: Bearer <凭据>`，凭据不进 URL。relay 按凭据判定角色。
单 relay 只有一个 owner（自用）。

## 2 HTTP 接口（基址 `https://echonion.org/agent`，本地开发 `http://127.0.0.1:8790`）

| 方法 路径 | 认证 | 请求 | 响应 |
|---|---|---|---|
| `GET /v1/health` | 无 | — | `{"ok":true,"version":"…"}` |
| `POST /v1/pair/start` | 无 | `{"name":"MacBook","os":"macos"}` | `200 {"device_id","device_token","code":"ABCD-2345","expires_at"}` |
| `POST /v1/pair/wait` | device_token（未批准也可用） | `{}` | 长轮询 ≤ 50 秒：`{"status":"pending"|"approved"|"expired"}` |
| `POST /v1/pair/claim` | owner | `{"code":"ABCD-2345"}` | `200 {"device":DeviceSummary}`；`404 code_not_found`、`410 code_expired` |
| `GET /v1/devices` | owner | — | `{"devices":[DeviceSummary]}` |
| `DELETE /v1/devices/{id}` | owner | — | `204`；该设备凭据立即失效，在线连接以 4403 关闭 |

- 配对码 8 位，字母表 `ABCDEFGHJKLMNPQRSTUVWXYZ23456789`，显示为 `XXXX-XXXX`，10 分钟有效，claim 时忽略大小写与 `-`。
- 未批准的 device_token 只能调 `pair/wait`，不能连 WebSocket（401）。
- `DeviceSummary = {"id","name","os","online":bool,"last_seen":i64|null,"paired_at":i64}`。

## 3 WebSocket：`GET /v1/ws`

连接即认证。relay 每 25 秒发 WS ping，60 秒无任何帧视为断开。单帧 ≤ 1 MiB（超出以 1009 关闭）。
同一身份的新连接顶掉旧连接（旧连接以 4409 关闭）。

### 3.1 信封（relay 只看信封）

客户端 → relay：
```json
{"t":"send","id":17,"to":"dev_ab12cd34ef56","msg":{…}}
{"t":"ack","seq":40}
```
relay → 客户端：
```json
{"t":"hello","you":"owner","last_id":16,"devices":[DeviceSummary]}        // owner 连接成功后第一帧
{"t":"hello","you":"dev_ab12cd34ef56","last_id":0}                        // device 连接成功后第一帧
{"t":"accepted","id":17}
{"t":"rejected","id":17,"error":"unknown_recipient"}
{"t":"deliver","seq":41,"from":"owner","at":1763750000000,"msg":{…}}
{"t":"presence","device":"dev_ab12cd34ef56","online":true,"at":1763750000000}   // 只发给 owner
```

### 3.2 可靠投递（两段各自确认）

1. **发送端 → relay**：每个身份维护自增 `id`（u64，从 1 开始，持久化）。帧进本地发件箱，收到 `accepted`/`rejected`
   才删除。重连后按 id 顺序重发未确认的帧。relay 对每个发送方记录已接受的最大 id，`id ≤ 已接受` 的帧直接回
   `accepted` 不重复入队（幂等）。
   hello 里的 `last_id` 是 relay 已接受的该身份最大 id。客户端持久化"分配过的最大 id"；若 `last_id` 大于它，
   说明本地库被清过（重装、删库），客户端必须把所有未确认帧按原顺序重新编号为 `last_id+1…`，并把计数推进到
   新的最大值，然后再发送。正常情况下 `last_id` 不可能超过本地计数。
2. **relay → 接收端**：relay 先把消息写进接收方的持久队列，分配该接收方的自增 `seq`，再回 `accepted`。
   接收方在线就立即 `deliver`；接收方处理完后回 `ack`（累计确认：`seq` 及之前全部确认），relay 删除已确认的。
   每次连接建立后，relay 先发 `hello`，再按 seq 顺序重发所有未确认的消息。
3. 接收方持久化"已处理的最大 seq"，`seq ≤` 它的 deliver 直接再 ack 一次、不处理。
4. 每个接收方队列上限 20000 条，超出丢最旧的，并在下一次投递前插入一条
   `{"t":"deliver","seq":…,"from":"relay","msg":{"type":"relay.gap","dropped":N}}`。
5. `to` 只能是：owner 发给自己已配对的 device；device 只能发给 `owner`。否则 `rejected`。

### 3.3 关闭码

| 码 | 含义 | 客户端处理 |
|---|---|---|
| 4401 | 凭据无效 | 停止重连，提示重新配对/检查密钥 |
| 4403 | 设备已被删除 | 删除本地凭据，停止重连 |
| 4409 | 被同身份新连接顶掉 | 不自动重连（另一个实例在跑） |
| 其他 / 网络断开 | — | 带抖动的指数退避重连（1s 起，上限 60s），永不放弃 |

## 4 业务消息（`msg`，relay 不解析）

所有 `msg` 都是 `{"type":"…", …}`。未知 `type` 必须忽略（向前兼容）。

### 4.1 owner → device

| type | 字段 | 说明 |
|---|---|---|
| `device.refresh` | — | daemon 重发 `device.info`，并为每个已知 Worker 发一次 `worker.state` |
| `worker.spawn` | `worker, agent, cwd, title, prompt` | `worker` 由手机生成（`w_<uuid 去横线>`）。启动 agent → `session/new` → 发首条 prompt |
| `worker.send` | `worker, text` | 发给 Worker 的一句话。正在跑一轮时排队，本轮结束后发出 |
| `worker.decide` | `worker, request_id, option_id` | 回答一次权限请求 |
| `worker.cancel` | `worker` | 取消当前这一轮（ACP `session/cancel`），Worker 保留 |
| `worker.stop` | `worker` | 结束 Worker：取消、关进程，状态变 `stopped`，之后的消息都回 `failed` |

### 4.2 device → owner

| type | 字段 | 说明 |
|---|---|---|
| `device.info` | `name, os, arch, hostname, daemon_version, home, roots[], tags[], agents[]` | 每次连上 relay 后、收到 `device.refresh` 时发 |
| `worker.state` | `worker, state, agent, cwd, title, session_id?, detail?, summary?, at` | Worker 状态变化时发 |
| `worker.event` | `worker, n, block, kind, op, text?, title?, status?, entries?, at` | Worker 的输出，见 4.3 |
| `worker.permission` | `worker, request_id, title, detail?, options[], at` | agent 请求权限，等手机回答 |
| `worker.permission_resolved` | `worker, request_id, option_id?` | 权限请求已结束（`option_id` 为空表示被取消），手机撤掉卡片 |

`options[]` 元素：`{"option_id","name","kind"}`，`kind` 原样取自 ACP：`allow_once` / `allow_always` / `reject_once` / `reject_always`。

`agents[]` 元素：`{"id":"omp","name":"omp","version":"19.0.0"|null,"ready":true,"note":null|"…"}`。
`ready=false` 时 `note` 写原因（未安装、initialize 失败…）。手机只允许对 `ready=true` 的 agent spawn。

`os` 取值：`macos` / `windows` / `linux`。`roots[]`：daemon 配置里允许 Worker 工作的根目录。

`state` 取值：

| state | 含义 |
|---|---|
| `starting` | 正在启动 agent / 建会话 |
| `running` | 正在跑一轮 |
| `waiting` | 这一轮卡在权限请求上，等你 |
| `idle` | 这一轮结束，等下一句话。带 `summary`：最后一条 agent 消息的末尾 ≤ 600 字 |
| `stopped` | 被 `worker.stop` 结束 |
| `failed` | 出错（`detail` 写原因）。进程崩溃、cwd 不存在、agent 不可用、未知 worker 都是它 |

### 4.3 `worker.event`：按块追加

Worker 的输出被组织成**块**（block）。每个事件作用于一个块：

| kind | block | op | 字段 | 手机怎么处理 |
|---|---|---|---|---|
| `user` | `u<k>` | `set` | `text` | 你（或 Router）发出的那句话 |
| `agent` | `a<k>` | `append` | `text` | 追加到该块的文本末尾 |
| `thought` | `r<k>` | `append` | `text` | 追加（UI 默认折叠） |
| `tool` | `t_<toolCallId>` | `set` | `title, status` | 替换该块；`status`: `pending`/`in_progress`/`completed`/`failed` |
| `plan` | `plan` | `set` | `entries[{content,status}]` | 替换 |
| `turn_end` | `e<k>` | `set` | `text`=stop_reason | 一轮结束的分隔线 |
| `system` | `s<k>` | `set` | `text` | daemon 自己的提示（重启、恢复会话失败…） |

- `n`：该 Worker 的事件序号，从 1 自增，daemon 持久化。手机按 `(worker, n)` 去重。
- daemon 合并 agent / thought 的流式碎片：同一块的碎片攒到 **1.5 秒或 4 KB** 再发一个 `append` 事件，
  一轮结束时立即冲刷。不要逐 token 发。
- 块 id 中的 `<k>` 是该 Worker 内自增的整数。

## 5 daemon 的 ACP 行为

- 每个 Worker 一个 agent 子进程，一个 ACP session。`initialize` 声明 `clientCapabilities: {}`
  （不提供 fs / terminal，agent 自己读写磁盘、跑命令）。agent 发来的 `fs/*`、`terminal/*` 请求回 JSON-RPC 错误。
- `session/request_permission` → 转成 `worker.permission`，一直等到 `worker.decide`、`worker.cancel` 或 `worker.stop`。
  取消时按 ACP 回 `{"outcome":{"outcome":"cancelled"}}`。
- daemon 重启后：对 agent `loadSession=true` 的 Worker，下一次 `worker.send` 时重新拉起进程并 `session/load`；
  不支持的标成 `failed`（`detail`: "daemon 重启，agent 不支持恢复会话"）。
- 内置 agent 表（按此顺序探测，命令不存在就 `ready=false`）：

| id | 启动命令 |
|---|---|
| `omp` | `omp acp` |
| `claude` | `npx -y @agentclientprotocol/claude-agent-acp`，环境变量 `CLAUDE_CODE_EXECUTABLE=<which claude>`；没装 `claude` 就 `ready=false` |
| `opencode` | `opencode acp` |

  `config.toml` 的 `[[agents]]` 可以追加或覆盖（`id, name, command[], env{}`）。
- Worker 的 `cwd` 必须在某个 `roots[]` 之下（规范化后比较）且存在，否则 `failed`。

## 6 手机端行为

- 设置里填 relay 地址（默认 `https://echonion.org/agent`）和 owner 密钥；输入配对码批准新设备。
- 有 Worker 处于 `starting/running/waiting` 时开前台服务保持连接；全部空闲后关掉。
- `worker.permission` 到达 → 「待你拍板」卡片 + 系统通知。`worker.state=idle/failed` 且这个 Worker 是 Router 派的 →
  交给伙伴转述。
