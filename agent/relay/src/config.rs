//! relay 运行配置：全部来自环境变量，部署时由 docker --env-file 注入。

use nion_agent_protocol::crypto;

/// 默认监听地址。容器里通过 `NION_RELAY_BIND=0.0.0.0:8790` 覆盖。
pub const DEFAULT_BIND: &str = "127.0.0.1:8790";

/// 默认 sqlite 路径（v2 表结构，与 v1 库文件分开）。
pub const DEFAULT_DB: &str = "./nion-relay-v2.db";

/// 默认邀请链接前缀。
pub const DEFAULT_INVITE_BASE: &str = "https://echonion.org/t/";

/// 每个接收方的投递队列上限（协议 §6.3 第 4 条）。
pub const DEFAULT_QUEUE_LIMIT: usize = 20_000;

/// relay 的全部运行参数。
#[derive(Debug, Clone)]
pub struct Config {
    /// HTTP/WS 监听地址，`NION_RELAY_BIND`。
    pub bind: String,
    /// sqlite 文件路径，`NION_RELAY_DB`。
    pub db_path: String,
    /// nion-auth 的 Ed25519 公钥（b64），`NION_RELAY_AUTH_PUBKEY`；不配则没有登录与 Team。
    pub auth_pubkey: Option<String>,
    /// 邀请链接前缀（保证以 `/` 结尾），`NION_RELAY_INVITE_BASE`。
    pub invite_base: String,
    /// 单接收方队列上限；生产固定 20000，测试用小值验证 gap 帧。
    pub queue_limit: usize,
}

impl Config {
    /// 从环境变量读取配置；身份靠自己签名的四个头声明，不再有共享密钥。
    pub fn from_env() -> Result<Config, String> {
        let bind = env_or("NION_RELAY_BIND", DEFAULT_BIND);
        let db_path = env_or("NION_RELAY_DB", DEFAULT_DB);
        // 邀请链接是 `invite_base + token`，缺尾斜杠会拼出坏 URL，这里补上。
        let mut invite_base = env_or("NION_RELAY_INVITE_BASE", DEFAULT_INVITE_BASE);
        if !invite_base.ends_with('/') {
            invite_base.push('/');
        }
        let auth_pubkey = match std::env::var("NION_RELAY_AUTH_PUBKEY").ok().map(|v| v.trim().to_string()) {
            Some(value) if !value.is_empty() => {
                // 配错公钥会让所有登录静默失败，所以启动时就报出来。
                if crypto::unb64_32(&value).is_none() {
                    return Err("NION_RELAY_AUTH_PUBKEY 不是 32 字节 base64url 公钥".to_string());
                }
                Some(value)
            }
            _ => None,
        };
        Ok(Config { bind, db_path, auth_pubkey, invite_base, queue_limit: DEFAULT_QUEUE_LIMIT })
    }
}

/// 读一个环境变量；未设置或全空白时用默认值。
fn env_or(key: &str, default: &str) -> String {
    std::env::var(key)
        .ok()
        .map(|v| v.trim().to_string())
        .filter(|v| !v.is_empty())
        .unwrap_or_else(|| default.to_string())
}
