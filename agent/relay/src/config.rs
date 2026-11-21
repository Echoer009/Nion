//! relay 运行配置：全部来自环境变量，部署时由 docker --env-file 注入。

/// 默认监听地址。容器里通过 `NION_RELAY_BIND=0.0.0.0:8790` 覆盖。
pub const DEFAULT_BIND: &str = "127.0.0.1:8790";

/// 默认 sqlite 路径。
pub const DEFAULT_DB: &str = "./nion-relay.db";

/// 每个接收方的投递队列上限（协议 §3.2 第 4 条）。
pub const DEFAULT_QUEUE_LIMIT: usize = 20_000;

/// relay 的全部运行参数。
#[derive(Debug, Clone)]
pub struct Config {
    /// HTTP/WS 监听地址，`NION_RELAY_BIND`。
    pub bind: String,
    /// sqlite 文件路径，`NION_RELAY_DB`。
    pub db_path: String,
    /// owner（手机）共享密钥，`NION_RELAY_OWNER_SECRET`，必填。
    pub owner_secret: String,
    /// 单接收方队列上限；生产固定 20000，测试用小值验证 relay.gap。
    pub queue_limit: usize,
}

impl Config {
    /// 从环境变量读取配置；owner 密钥缺失时返回错误（relay 不该在无密钥状态下起来）。
    pub fn from_env() -> Result<Config, String> {
        let bind = std::env::var("NION_RELAY_BIND")
            .ok()
            .filter(|v| !v.trim().is_empty())
            .unwrap_or_else(|| DEFAULT_BIND.to_string());
        let db_path = std::env::var("NION_RELAY_DB")
            .ok()
            .filter(|v| !v.trim().is_empty())
            .unwrap_or_else(|| DEFAULT_DB.to_string());
        let owner_secret = std::env::var("NION_RELAY_OWNER_SECRET")
            .ok()
            .map(|v| v.trim().to_string())
            .filter(|v| !v.is_empty())
            .ok_or("必须设置环境变量 NION_RELAY_OWNER_SECRET")?;
        Ok(Config { bind, db_path, owner_secret, queue_limit: DEFAULT_QUEUE_LIMIT })
    }
}
