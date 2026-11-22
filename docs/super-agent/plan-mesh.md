# 个人设备网计划(跨设备协作)

> 2026-11-22 定稿。在 1.0 协议 v2 之上增量实现，不动身份、配对和端到端加密。

## 目标

同一个用户名下的手机、Mac、Windows、VPS 组成一张私有设备网：

- 手机上的伙伴能看见、操作所有设备；
- 任何一台设备上的 agent(omp、Claude、opencode……)也能看见、操作网里的其他设备。

只限本人设备，Team 成员不在网里。消息层组网(走 relay、端到端加密)，不分配 IP、不打通端口。

## 权限模型：默认安全，可以放开

每台设备有一份权限(`mesh policy`),**由用户在手机上随时修改**,例如 Mac 全开、VPS 只开部分：

| 字段 | 取值 | 默认 |
|---|---|---|
| `scope` | `roots`:只开放 roots 下的目录;`all`:整台机器 | `roots` |
| `approve` | `ask`:写文件、执行命令要手机批准;`auto`:直接执行 | `ask` |

- **唯一的权威是手机。** 权限只能由用户的手机下发(`mesh.policy.set`,走端到端加密，daemon 只认已配对手机的消息)。daemon 把它存进本地数据库并立即生效；`config.toml` 不再有 `[mesh]`,新设备按默认值。
- **手机上改**:Agent 页设备详情里两个开关(范围、审批)。
- **agent 和伙伴也能改，但必须用户允许**:类似 omp 的 `/settings`,模型可以调用设置工具提出修改(伙伴用 `device_policy` 工具，设备上的 agent 用 MCP 的 `nion_policy`)。提出后不会直接生效，而是变成手机上一张「待你拍板」卡片，写清「哪台设备、从什么改成什么、谁提的、理由」;用户点允许，手机才下发 `mesh.policy.set`。
- 收紧权限(放开 → 默认)同样走确认，规则一致，不做特例。
- 每次修改记一条日志(时间、设备、旧值 → 新值、发起方),在设备详情里可以看到。

| 操作 | `scope` 决定范围 | `approve` 决定是否要批 |
|---|---|---|
| 列目录、读文件 | 是 | 读不需要批 |
| 写文件 | 是 | 是 |
| 执行命令(shell,cwd 在范围内) | 是 | 是 |
| 请本机 agent 干活(开 Worker) | 是 | 沿用 Worker 自己的权限审批 |

- 「要批」= 发到手机的「待你拍板」卡片(复用 `worker.permission` 的 UI),手机不在线就一直等，超时 10 分钟拒绝。
- 单次读写上限 20 MB;更大的文件不传，改为请对方 agent 就地处理。

## 三步

### 第 1 步：伙伴操作所有设备

- 协议：新增 `fs.list` / `fs.read` / `fs.write` / `shell.exec` 请求及其结果(加密，同 `worker.*` 一样走 send),带 `req_id` 对应；新增 `mesh.policy.set`(手机 → 设备)、`mesh.policy`(设备上报当前值)、`mesh.policy.request`(设备上的 agent 提出修改 → 手机)。
- daemon:实现上述四个处理，按本地存的 policy 检查范围和审批；只接受已配对手机发来的 `mesh.policy.set`。
- 手机：设备详情加「范围」「审批」两个开关和修改日志；伙伴新增 `device_fs`、`device_exec`、`device_policy` 工具(`device_policy` 只生成待确认卡片);伙伴可以把 A 机的结果交给 B 机的 Worker(编排在伙伴里完成)。
- 验收：「看下 VPS 上 nginx 最后 100 行日志，让 Mac 上的 Claude 分析」一句话完成。

### 第 2 步：设备之间互信

- 手机用自己的 Ed25519 私钥签一份「我的设备名单」(`{v, user_id, devices:[{id, sign_pub}], issued_at}`),加密下发给每台设备；设备增删时重签。
- 设备只接受名单里、且名单签名能用已信任的手机公钥验过的设备。box 公钥照旧用 `box_sig` 验。
- relay:`can_send` 放开「同一 user 名下的两台设备」互发。relay 仍只见密文。
- 手机离线时设备之间照常互通(名单已经在各设备本地)。

### 第 3 步：agent 用别的设备

- daemon 在本机起一个 MCP 服务(stdio,随 agent 进程拉起),给每个由它启动的 agent 挂上：
  `nion_devices`、`nion_list(device, path)`、`nion_read(device, path)`、`nion_write(device, path, content)`、`nion_exec(device, command, cwd)`、`nion_ask(device, agent, prompt)`、`nion_policy(device, scope?, approve?, reason)`(只提出，经手机确认生效)。
- 这些工具经第 2 步的设备直连执行，权限仍按目标设备当前的 policy。
- 验收：Mac 上的 Claude 自己读 VPS 的日志；Windows 上的 omp 让 Mac 上的 opencode 跑一段测试并拿回结果。

## 改动范围

| 模块 | 改动 |
|---|---|
| `docs/super-agent/protocol.md` | v2 增量：新消息、设备名单、relay 设备互发规则 |
| `agent/protocol` | 新消息类型、名单签名与验签(+ 测试向量) |
| `agent/relay` | `can_send` 加同 user 设备互发 |
| `agent/daemon` | policy 存储与检查、fs/exec 处理、审批转手机、设备直连、MCP 服务 |
| App | 名单签发与下发、设备详情的权限开关与修改日志、伙伴工具、权限修改确认卡片 |

## 验证

本机起两个 daemon(不同 `NION_DAEMON_HOME`)模拟两台设备 + 模拟器：

1. 默认级别：读 roots 内成功、roots 外拒绝；写入弹手机审批。
2. 手机上把 A 改成 `all + auto`、B 保持默认：A 读写执行直接成功，B 照旧受限。
3. 伙伴和 A 上的 agent 各提出一次放开 B:手机出确认卡片，拒绝则不变，允许则生效并留日志。
4. A 的 agent 经 MCP 让 B 干活；手机离线时设备之间照常通。
5. relay 数据库与日志里没有明文。

最后在你的 Win、Mac、VPS 上实测。
