# 自部署 Nion 服务器

Nion 默认连 `https://echonion.org/agent`。不想经过我们的服务器，可以自己跑一个 `nion-relay`。
relay 只转发端到端密文，不存任务内容；自部署主要是为了网络可达性和自己掌控。

## 你需要

- 一台手机和电脑都能访问到的机器（VPS、家里的 NAS、局域网服务器都行），装好 Docker。
- 一个 HTTPS 反向代理（Caddy、nginx 等）。正式版 App 只连 `https://`，局域网自部署也要配证书。
- 不需要数据库：relay 自带 SQLite。

## 1 跑 relay

`compose.yaml`：

```yaml
services:
  nion-relay:
    image: ghcr.io/echoer009/nion-relay:latest
    container_name: nion-relay
    restart: unless-stopped
    environment:
      NION_RELAY_BIND: 0.0.0.0:8790
      NION_RELAY_DB: /data/nion-relay-v2.db
    volumes:
      - ./data:/data
    ports:
      - "127.0.0.1:8790:8790"
```

```sh
mkdir -p data && docker compose up -d
curl http://127.0.0.1:8790/v2/health   # {"ok":true,"version":"…","login":false}
```

| 环境变量 | 默认 | 说明 |
|---|---|---|
| `NION_RELAY_BIND` | `127.0.0.1:8790` | 监听地址 |
| `NION_RELAY_DB` | `./nion-relay-v2.db` | SQLite 文件 |
| `NION_RELAY_AUTH_PUBKEY` | 无 | 登录服务的 Ed25519 公钥。不配就没有登录和 Team，其余功能不受影响 |
| `NION_RELAY_INVITE_BASE` | `https://echonion.org/t/` | Team 邀请链接前缀（配了登录才有用） |

## 2 反向代理

relay 必须挂在某个路径前缀下或独立域名上，并且**要转发 WebSocket**。下面两种任选其一。

Caddy（前缀 `/agent`，Caddy 自动处理 WebSocket 和证书）：

```caddy
example.com {
    handle_path /agent/* {
        reverse_proxy 127.0.0.1:8790
    }
}
```

nginx：

```nginx
location /agent/ {
    proxy_pass http://127.0.0.1:8790/;   # 末尾的 / 会剥掉 /agent 前缀
    proxy_http_version 1.1;
    proxy_set_header Upgrade $http_upgrade;
    proxy_set_header Connection "upgrade";
    proxy_set_header Host $host;
    proxy_read_timeout 120s;
}
```

relay 要看到的路径是 `/v2/...`（签名里包含路径），所以前缀一定要剥掉。验证：

```sh
curl https://example.com/agent/v2/health
```

你的服务器地址就是 `https://example.com/agent`（不带末尾 `/`）。

## 3 电脑端连到你的服务器

```sh
# macOS / Linux
curl -fsSL https://echonion.org/pc/install.sh | NION_RELAY=https://example.com/agent sh
```

```powershell
# Windows
$env:NION_RELAY = 'https://example.com/agent'; irm https://echonion.org/pc/install.ps1 | iex
```

安装脚本只从 GitHub Releases 下载程序，之后电脑只连你的服务器。已经装过的电脑重新跑一遍即可切换。

## 4 手机端

Nion → 设置 → 高级 → 服务器地址，填 `https://example.com/agent`。
扫码时二维码里带着服务器地址，手机和电脑不在同一台服务器上会提示，不会配对到错的地方。

换服务器会清掉手机上已配对的电脑（它们属于旧服务器），重新扫码即可。

## 5 数据与隐私

- relay 能看到：手机和电脑的公钥 id、谁和谁绑定、消息的时间和长度、在线状态。
- relay 看不到：电脑名、系统、agent 列表、任务内容、权限请求、提问和回答——这些都在端到端密文里。
- 备份只需要 `data/` 目录。删掉它等于所有人重新扫码配对。

## 6 升级

```sh
docker compose pull && docker compose up -d
```

电脑端（nion-daemon）不用手动升级：它每 6 小时去 echonion 查一次签过名的更新清单，有新版就自己下载、校验、在没有任务在跑时重启（协议 §11）。连自部署 relay 的电脑也一样从 echonion 拿官方版本。不想自动升级就在 `~/.nion-daemon/config.toml` 里写 `auto_update = false`。
