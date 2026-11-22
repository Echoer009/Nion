# 个人设备网计划(跨设备协作)

> 2026-11-22 定稿。在 1.0 协议 v2 之上增量实现，不动身份、配对和端到端加密。

## 目标

同一个用户名下的手机、Mac、Windows、VPS 组成一张私有设备网：

- 手机上的伙伴能看见、操作所有设备；
- 任何一台设备上的 agent(omp、Claude、opencode……)也能看见、操作网里的其他设备。

只限本人设备，Team 成员不在网里。消息层组网(走 relay、端到端加密)，不分配 IP、不打通端口。

## 权限模型：默认安全，可以放开

每台设备在自己的 `config.toml` 里声明对网里开放到什么程度：

```toml
[mesh]
scope = "roots"   # "roots"(默认):只开放 roots 下的目录;"all":整台机器
approve = "ask"   # "ask"(默认):写文件、执行命令要手机批准;"auto":直接执行
```

| 操作 | `scope` 决定范围 | `approve` 决定是否要批 |
|---|---|---|
| 列目录、读文件 | 是 | 读不需要批 |
| 写文件 | 是 | 是 |
| 执行命令(shell,cwd 在范围内) | 是 | 是 |
| 请本机 agent 干活(开 Worker) | 是 | 沿用 Worker 自己的权限审批 |

- **放开只能在设备本机做**:改 `config.toml` 或运行 `nion-daemon mesh --scope all --approve auto`。手机和其他设备都不能远程提权，这样一台设备或手机被攻破时，不能把别的机器顺手放开。手机设备详情里显示每台的当前级别。
- 「要批」= 发到手机的「待你拍板」卡片(复用 `worker.permission` 的 UI),手机不在线就一直等，超时 10 分钟拒绝。
- 单次读写上限 20 MB;更大的文件不传，改为请对方 agent 就地处理。

## 三步

### 第 1 步：伙伴操作所有设备

- 协议：新增 `fs.list` / `fs.read` / `fs.write` / `shell.exec` 请求及其结果(加密，同 `worker.*` 一样走 send),带 `req_id` 对应。
- daemon:实现上述四个处理，按 `[mesh]` 检查范围和审批。
- 手机：伙伴新增 `device_fs`、`device_exec` 工具；伙伴可以把 A 机的结果交给 B 机的 Worker(编排在伙伴里完成)。
- 验收：「看下 VPS 上 nginx 最后 100 行日志，让 Mac 上的 Claude 分析」一句话完成。

### 第 2 步：设备之间互信

- 手机用自己的 Ed25519 私钥签一份「我的设备名单」(`{v, user_id, devices:[{id, sign_pub}], issued_at}`),加密下发给每台设备；设备增删时重签。
- 设备只接受名单里、且名单签名能用已信任的手机公钥验过的设备。box 公钥照旧用 `box_sig` 验。
- relay:`can_send` 放开「同一 user 名下的两台设备」互发。relay 仍只见密文。
- 手机离线时设备之间照常互通(名单已经在各设备本地)。

### 第 3 步：agent 用别的设备

- daemon 在本机起一个 MCP 服务(stdio,随 agent 进程拉起),给每个由它启动的 agent 挂上：
  `nion_devices`、`nion_list(device, path)`、`nion_read(device, path)`、`nion_write(device, path, content)`、`nion_exec(device, command, cwd)`、`nion_ask(device, agent, prompt)`。
- 这些工具经第 2 步的设备直连执行，权限仍按目标设备的 `[mesh]`。
- 验收：Mac 上的 Claude 自己读 VPS 的日志；Windows 上的 omp 让 Mac 上的 opencode 跑一段测试并拿回结果。

## 改动范围

| 模块 | 改动 |
|---|---|
| `docs/super-agent/protocol.md` | v2 增量：新消息、设备名单、relay 设备互发规则 |
| `agent/protocol` | 新消息类型、名单签名与验签(+ 测试向量) |
| `agent/relay` | `can_send` 加同 user 设备互发 |
| `agent/daemon` | `[mesh]` 配置、fs/exec 处理、审批转手机、设备直连、MCP 服务、`mesh` 子命令 |
| App | 名单签发与下发、伙伴工具、设备详情显示权限级别 |

## 验证

本机起两个 daemon(不同 `NION_DAEMON_HOME`)模拟两台设备 + 模拟器：

1. 默认级别：读 roots 内成功、roots 外拒绝；写入弹手机审批。
2. `scope=all, approve=auto`:读写执行都直接成功。
3. A 的 agent 经 MCP 让 B 干活；手机离线时设备之间照常通。
4. relay 数据库与日志里没有明文。

最后在你的 Win、Mac、VPS 上实测。
