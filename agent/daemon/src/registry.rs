//! ACP 官方注册表：本机有哪些 agent、各自怎么启动（协议 §8.1）。
//!
//! 数据源优先级：`~/.nion-daemon/registry.json`（24 小时内有效）→ 联网拉最新 → 编译时内置快照。
//! 注册表只描述“怎么装 / 怎么启动”，装没装由 `Installed` 判断。

use std::collections::BTreeMap;
use std::time::Duration;

use anyhow::{Context, Result};
use serde::Deserialize;

use crate::config::Config;

/// 注册表 URL。
pub const REGISTRY_URL: &str = "https://cdn.agentclientprotocol.com/registry/v1/latest/registry.json";
/// 缓存有效期：24 小时。
pub const CACHE_TTL_MS: i64 = 24 * 60 * 60 * 1000;
/// 拉取超时。
const FETCH_TIMEOUT: Duration = Duration::from_secs(15);

/// 编译时内置的快照：断网、没缓存时兜底。
const SNAPSHOT: &str = include_str!("../assets/acp-registry.json");

/// 一种可用启动方式。
#[derive(Debug, Clone, PartialEq)]
pub enum Dist {
    /// 直接下载/安装的可执行文件（`cmd` 是注册表里带 `./` 的文件名）。
    Binary { cmd: String, args: Vec<String> },
    /// npm 包（`package` 可能带版本，例如 `@google/gemini-cli@0.70.0`）。
    Npx { package: String, args: Vec<String>, env: BTreeMap<String, String> },
    /// uv 工具（`package` 可能带版本约束，例如 `fast-agent-acp==0.10.63`）。
    Uvx { package: String, args: Vec<String>, env: BTreeMap<String, String> },
}

/// 注册表里一个 agent。
#[derive(Debug, Clone, PartialEq)]
pub struct RegistryAgent {
    pub id: String,
    pub name: String,
    pub version: Option<String>,
    pub icon: Option<String>,
    /// 本平台能用的启动方式（多次回退顺序：binary → npx → uvx）。
    pub dists: Vec<Dist>,
}

/// 注册表文件的 JSON 形状。
#[derive(Deserialize)]
struct Registry {
    agents: Vec<Entry>,
}

/// 注册表里的一条。
#[derive(Deserialize)]
struct Entry {
    id: String,
    name: String,
    #[serde(default)]
    version: Option<String>,
    #[serde(default)]
    icon: Option<String>,
    #[serde(default)]
    distribution: Distribution,
}

/// `distribution` 字段。
#[derive(Deserialize, Default)]
struct Distribution {
    #[serde(default)]
    binary: Option<BTreeMap<String, BinEntry>>,
    #[serde(default)]
    npx: Option<NpxEntry>,
    #[serde(default)]
    uvx: Option<NpxEntry>,
}

/// `binary` 里某个平台的一项。
#[derive(Deserialize)]
struct BinEntry {
    cmd: String,
    #[serde(default)]
    args: Vec<String>,
}

/// `npx` / `uvx` 的一项。
#[derive(Deserialize)]
struct NpxEntry {
    package: String,
    #[serde(default)]
    args: Vec<String>,
    #[serde(default)]
    env: BTreeMap<String, String>,
}

/// 读注册表：缓存新鲜就用缓存，否则联网拉（失败退回缓存），再退回内置快照。
pub async fn load() -> Vec<RegistryAgent> {
    let cache = Config::registry_cache_path();
    let fresh = std::fs::metadata(&cache)
        .ok()
        .and_then(|m| m.modified().ok())
        .and_then(|t| t.elapsed().ok())
        .map(|age| (age.as_millis() as i64) < CACHE_TTL_MS)
        .unwrap_or(false);
    if fresh {
        if let Ok(text) = std::fs::read_to_string(&cache) {
            return parse(&text).unwrap_or_else(fallback);
        }
    }
    match fetch().await {
        Ok(text) => {
            match parse(&text) {
                Some(agents) => {
                    if let Some(dir) = cache.parent() {
                        let _ = std::fs::create_dir_all(dir);
                    }
                    if let Err(e) = std::fs::write(&cache, &text) {
                        eprintln!("[daemon] 写注册表缓存失败：{e:#}");
                    }
                    agents
                }
                None => fallback(),
            }
        }
        Err(e) => {
            eprintln!("[daemon] 拉取 ACP 注册表失败：{e:#}（用缓存或内置快照）");
            match std::fs::read_to_string(&cache).ok().and_then(|t| parse(&t)) {
                Some(agents) => agents,
                None => fallback(),
            }
        }
    }
}

/// 联网拉注册表原文。
async fn fetch() -> Result<String> {
    let client = reqwest::Client::builder().timeout(FETCH_TIMEOUT).build().context("创建 HTTP 客户端失败")?;
    let resp = client.get(REGISTRY_URL).send().await.context("请求 ACP 注册表失败")?;
    if !resp.status().is_success() {
        anyhow::bail!("ACP 注册表返回 {}", resp.status());
    }
    resp.text().await.context("读取 ACP 注册表响应失败")
}

/// 解析注册表原文；不是合法注册表就返回 None。
fn parse(text: &str) -> Option<Vec<RegistryAgent>> {
    let registry: Registry = serde_json::from_str(text).ok()?;
    Some(
        registry
            .agents
            .into_iter()
            .map(|entry| RegistryAgent {
                id: entry.id,
                name: entry.name,
                version: entry.version,
                icon: entry.icon,
                dists: dists_of(entry.distribution),
            })
            .collect(),
    )
}

/// 内置快照。
fn fallback() -> Vec<RegistryAgent> {
    parse(SNAPSHOT).expect("内置 ACP 注册表快照必须能解析")
}

#[cfg(test)]
/// 测试用：直接拿内置快照，避免联网。
pub fn load_snapshot_for_test() -> Vec<RegistryAgent> {
    fallback()
}

/// 收集本平台能用的启动方式，顺序即回退顺序。
fn dists_of(dist: Distribution) -> Vec<Dist> {
    let mut out = Vec::new();
    let key = platform_key();
    if let Some(entry) = dist.binary.as_ref().and_then(|b| b.get(&key)) {
        out.push(Dist::Binary { cmd: entry.cmd.clone(), args: entry.args.clone() });
    }
    if let Some(npx) = dist.npx {
        out.push(Dist::Npx { package: npx.package, args: npx.args, env: npx.env });
    }
    if let Some(uvx) = dist.uvx {
        out.push(Dist::Uvx { package: uvx.package, args: uvx.args, env: uvx.env });
    }
    out
}

/// 注册表里平台键的写法（`darwin-aarch64` / `linux-x86_64` / `windows-aarch64`）。
fn platform_key() -> String {
    let os = if cfg!(target_os = "macos") {
        "darwin"
    } else if cfg!(target_os = "windows") {
        "windows"
    } else {
        "linux"
    };
    format!("{os}-{}", std::env::consts::ARCH)
}

/// 去掉包名里的版本后缀：`@scope/pkg@1.0` → `@scope/pkg`，`pkg==1.0` → `pkg`。
pub fn package_name(spec: &str) -> &str {
    let head = spec.split("==").next().unwrap_or(spec);
    match head.rfind('@') {
        Some(at) if at > 0 => &head[..at],
        _ => head,
    }
}

/// `binary` 的 `cmd` 是路径形式（`./opencode` / `amp-acp.exe`），PATH 里查的是文件名。
pub fn binary_name(cmd: &str) -> &str {
    cmd.rsplit(['/', '\\']).next().unwrap_or(cmd)
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 内置快照必须能解析，且认得注册表里真实存在的几个 agent（手机上的推荐列表依赖它们）。
    #[test]
    fn snapshot_parses_and_lists_known_agents() {
        let agents = fallback();
        assert!(agents.len() > 20, "内置快照太小：{}", agents.len());
        for id in ["claude-acp", "codex-acp", "gemini", "opencode"] {
            let agent = agents.iter().find(|a| a.id == id).unwrap_or_else(|| panic!("快照里没有 {id}"));
            assert!(!agent.name.is_empty());
            assert!(agent.icon.is_some(), "{id} 应该有图标 URL");
            assert!(!agent.dists.is_empty(), "{id} 在本平台应该有启动方式");
        }
        // opencode 是 binary 分发，命令名去掉 `./`，参数带 `acp`。
        let opencode = agents.iter().find(|a| a.id == "opencode").unwrap();
        match &opencode.dists[0] {
            Dist::Binary { cmd, args } => {
                assert_eq!(binary_name(cmd), "opencode");
                assert_eq!(args, &vec!["acp".to_string()]);
            }
            other => panic!("opencode 应该是 binary 分发：{other:?}"),
        }
        // gemini 是 npx 分发，启动参数是 `--acp`。
        let gemini = agents.iter().find(|a| a.id == "gemini").unwrap();
        match &gemini.dists[0] {
            Dist::Npx { package, args, .. } => {
                assert_eq!(package_name(package), "@google/gemini-cli");
                assert_eq!(args, &vec!["--acp".to_string()]);
            }
            other => panic!("gemini 应该是 npx 分发：{other:?}"),
        }
    }

    /// 包名去版本：作用域包和 uv 的 `==` 约束都要认。
    #[test]
    fn package_name_strips_versions() {
        assert_eq!(package_name("@google/gemini-cli@0.70.0"), "@google/gemini-cli");
        assert_eq!(package_name("@agentclientprotocol/codex-acp@2.9.0"), "@agentclientprotocol/codex-acp");
        assert_eq!(package_name("fast-agent-acp==0.10.63"), "fast-agent-acp");
        assert_eq!(package_name("opencode"), "opencode");
    }

    /// `binary` 的 cmd 可能是带目录的形式，PATH 里查的是文件名。
    #[test]
    fn binary_name_takes_file_name() {
        assert_eq!(binary_name("./opencode"), "opencode");
        assert_eq!(binary_name("./agy_acp_server.par"), "agy_acp_server.par");
        assert_eq!(binary_name("amp-acp.exe"), "amp-acp.exe");
    }
}
