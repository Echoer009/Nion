//! 配置：`~/.nion-daemon/config.toml` 的读写与平台相关的路径 / 名称。

use std::collections::BTreeMap;
use std::path::PathBuf;

use anyhow::{Context, Result};
use serde::{Deserialize, Serialize};

/// 默认 relay 地址（用户 VPS 上的部署）。
pub const DEFAULT_RELAY: &str = "https://echonion.org/agent";

/// `config.toml` 里的 `[[agents]]`：覆盖识别结果，或补上注册表里没有的 agent。
///
/// 自己有一份而不直接用协议的 `AgentOverride`：TOML 要跳过空值（`name = null` 写不出来）。
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct AgentOverride {
    /// agent 标识，与识别结果同 id 即覆盖，否则追加。
    pub id: String,
    /// 显示名。
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub name: Option<String>,
    /// 启动命令（第一个元素是可执行文件）。
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub command: Vec<String>,
    /// 追加的环境变量。
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    pub env: BTreeMap<String, String>,
}

impl From<AgentOverride> for nion_agent_protocol::AgentOverride {
    /// 配置里的 `[[agents]]` → `device.info.agent_overrides` 的形状。
    fn from(o: AgentOverride) -> Self {
        Self { id: o.id, name: o.name, command: o.command, env: o.env }
    }
}

impl From<nion_agent_protocol::AgentOverride> for AgentOverride {
    /// 手机下发的 `agents[]` → 配置里的 `[[agents]]`（空值由 TOML 序列化跳过）。
    fn from(o: nion_agent_protocol::AgentOverride) -> Self {
        Self { id: o.id, name: o.name, command: o.command, env: o.env }
    }
}

/// daemon 的全部本地配置。身份密钥与信任状态不在这个文件里（见 `identity` 与 `store`）。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Config {
    /// relay 基址，例如 `https://echonion.org/agent`。
    pub relay: String,
    /// 设备显示名，手机会显示它。
    #[serde(default)]
    pub name: String,
    /// Worker 的 cwd 必须落在这些根目录之下。
    #[serde(default)]
    pub roots: Vec<String>,
    /// 用户自填的标签，例如 `["NDK", "签名 key"]`。
    #[serde(default)]
    pub tags: Vec<String>,
    /// 覆盖或追加 agent 识别结果。
    #[serde(default)]
    pub agents: Vec<AgentOverride>,
    /// 自动从 echonion 更新 daemon（协议 §11）；没写就是开。
    #[serde(default = "default_true")]
    pub auto_update: bool,
}

/// serde 默认值：开。
fn default_true() -> bool {
    true
}

/// 当前平台的协议名（`macos` / `windows` / `linux`）。
pub fn os_name() -> &'static str {
    if cfg!(target_os = "macos") {
        "macos"
    } else if cfg!(target_os = "windows") {
        "windows"
    } else {
        "linux"
    }
}

/// 用户主目录；拿不到就退化成当前目录，避免整台机器不可用。
pub fn home_dir() -> PathBuf {
    dirs::home_dir().unwrap_or_else(|| PathBuf::from("."))
}

/// 本机主机名。
pub fn host_name() -> String {
    hostname::get()
        .ok()
        .and_then(|h| h.into_string().ok())
        .unwrap_or_else(|| "unknown".to_string())
}

/// 测试里把配置目录整体指到临时目录：`Config::save` 会真的写文件，不能落到真实 home。
#[cfg(test)]
static DIR_OVERRIDE: std::sync::Mutex<Option<PathBuf>> = std::sync::Mutex::new(None);

#[cfg(test)]
/// 测试用：把配置目录指到临时目录（整个测试进程共用这一份）。
pub(crate) fn set_dir_for_test(dir: PathBuf) {
    *DIR_OVERRIDE.lock().unwrap() = Some(dir);
}

impl Config {
    /// 配置目录 `~/.nion-daemon`（测试里可能被指到临时目录）。
    pub fn dir() -> PathBuf {
        #[cfg(test)]
        if let Some(dir) = DIR_OVERRIDE.lock().unwrap().clone() {
            return dir;
        }
        home_dir().join(".nion-daemon")
    }

    /// 配置文件路径。
    pub fn path() -> PathBuf {
        Self::dir().join("config.toml")
    }

    /// SQLite 路径（发件箱、已处理 seq、Worker 状态、信任状态）。
    pub fn db_path() -> PathBuf {
        Self::dir().join("daemon.db")
    }

    /// 身份密钥文件路径。
    pub fn identity_path() -> PathBuf {
        Self::dir().join("identity.json")
    }

    /// ACP 注册表缓存路径。
    pub fn registry_cache_path() -> PathBuf {
        Self::dir().join("registry.json")
    }

    /// 还没生成过配置时的默认值。
    pub fn defaulted() -> Self {
        Self {
            relay: DEFAULT_RELAY.to_string(),
            name: host_name(),
            roots: vec![home_dir().to_string_lossy().into_owned()],
            tags: Vec::new(),
            agents: Vec::new(),
            auto_update: true,
        }
    }

    /// 从磁盘读配置；文件不存在返回默认配置，并把默认值补齐（roots / name / relay）。
    pub fn load() -> Result<Self> {
        let path = Self::path();
        let mut cfg = if path.exists() {
            let text = std::fs::read_to_string(&path)
                .with_context(|| format!("读取配置失败：{}", path.display()))?;
            toml::from_str::<Config>(&text)
                .with_context(|| format!("解析配置失败：{}", path.display()))?
        } else {
            Self::defaulted()
        };
        if cfg.relay.trim().is_empty() {
            cfg.relay = DEFAULT_RELAY.to_string();
        }
        if cfg.name.trim().is_empty() {
            cfg.name = host_name();
        }
        if cfg.roots.is_empty() {
            cfg.roots = vec![home_dir().to_string_lossy().into_owned()];
        }
        Ok(cfg)
    }

    /// 写回磁盘（目录不存在则创建）。
    pub fn save(&self) -> Result<()> {
        let dir = Self::dir();
        std::fs::create_dir_all(&dir).with_context(|| format!("创建目录失败：{}", dir.display()))?;
        let text = toml::to_string_pretty(self).context("序列化配置失败")?;
        let path = Self::path();
        std::fs::write(&path, text).with_context(|| format!("写配置失败：{}", path.display()))?;
        Ok(())
    }

    /// HTTP 基址（去掉结尾斜杠）。
    pub fn base_url(&self) -> String {
        self.relay.trim_end_matches('/').to_string()
    }

    /// WebSocket 地址：`https://host/agent` → `wss://host/agent/v2/ws`。
    pub fn ws_url(&self) -> String {
        let base = self.base_url();
        let ws = if let Some(rest) = base.strip_prefix("https://") {
            format!("wss://{rest}")
        } else if let Some(rest) = base.strip_prefix("http://") {
            format!("ws://{rest}")
        } else {
            base
        };
        format!("{ws}/v2/ws")
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// `[[agents]]` 的 TOML 形状必须能被读回（手写配置文件依赖它）。
    #[test]
    fn config_roundtrip_keeps_agent_overrides() {
        let text = r#"
relay = "https://echonion.org/agent"
name = "MacBook"
roots = ["/Users/me"]
tags = ["NDK"]

[[agents]]
id = "claude-acp"
name = "Claude Agent"
command = ["npx", "-y", "@agentclientprotocol/claude-agent-acp"]

[agents.env]
CLAUDE_CODE_EXECUTABLE = "/usr/local/bin/claude"
"#;
        let cfg: Config = toml::from_str(text).unwrap();
        assert_eq!(cfg.tags, vec!["NDK".to_string()]);
        assert_eq!(cfg.agents.len(), 1);
        assert_eq!(cfg.agents[0].command[0], "npx");
        assert_eq!(
            cfg.agents[0].env.get("CLAUDE_CODE_EXECUTABLE").unwrap(),
            "/usr/local/bin/claude"
        );

        let again: Config = toml::from_str(&toml::to_string_pretty(&cfg).unwrap()).unwrap();
        assert_eq!(again.agents[0].env, cfg.agents[0].env);
        assert_eq!(again.relay, cfg.relay);
    }

    /// 带路径前缀的基址只影响 HTTP/WS 地址，签名路径由调用方传 `/v2/...`。
    #[test]
    fn ws_url_keeps_base_path() {
        let mut cfg = Config::defaulted();
        cfg.relay = "https://echonion.org/agent/".into();
        assert_eq!(cfg.base_url(), "https://echonion.org/agent");
        assert_eq!(cfg.ws_url(), "wss://echonion.org/agent/v2/ws");
        cfg.relay = "http://127.0.0.1:8790".into();
        assert_eq!(cfg.ws_url(), "ws://127.0.0.1:8790/v2/ws");
    }
}
