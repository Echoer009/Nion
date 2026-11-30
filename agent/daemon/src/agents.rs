//! agent 识别与探测（协议 §8.1）。
//!
//! 识别只产出“本机有可能跑起来”的候选：PATH 里有的 binary、npm 全局装了的 npx 包、uv 装了的工具，
//! 加上内置补充表（omp、dsh）和 `config.toml` 的 `[[agents]]`。
//! 探测是真的启动一次 + 发 ACP `initialize`（15 秒超时）：只有成功才算可用。

use std::collections::BTreeMap;
use std::ffi::OsString;
use std::time::Duration;

use anyhow::Result;
use nion_agent_protocol::AgentInfo;

use crate::acp::{self, AcpChild};
use crate::config::{home_dir, AgentOverride, Config};
use crate::process;
use crate::registry::{self, Dist, RegistryAgent};

/// 探测 `initialize` 的超时。
const PROBE_TIMEOUT: Duration = Duration::from_secs(15);

/// 一个可以启动的 agent。
#[derive(Debug, Clone, PartialEq)]
pub struct AgentSpec {
    /// 与手机约定的标识（注册表 id、`omp`、`dsh` 或配置里的 id）。
    pub id: String,
    /// 显示名。
    pub name: String,
    /// 启动命令，`command[0]` 是可执行文件。
    pub command: Vec<String>,
    /// 追加的环境变量。
    pub env: BTreeMap<String, String>,
    /// 注册表里的版本号（`initialize` 没给版本时用它）。
    pub version: Option<String>,
    /// 注册表里的图标 URL。
    pub icon: Option<String>,
    /// 额外前提：必须能找到这个命令，并把绝对路径写进配置的 env 变量。
    pub requires: Option<(String, String)>,
}

impl AgentSpec {
    /// 只有一个命令、没有额外环境变量的简单条目（内置补充表用）。
    fn simple(id: &str, name: &str, command: &[&str]) -> Self {
        Self {
            id: id.to_string(),
            name: name.to_string(),
            command: command.iter().map(|s| s.to_string()).collect(),
            env: BTreeMap::new(),
            version: None,
            icon: None,
            requires: None,
        }
    }
}

/// 探测结果：给手机看的摘要 + daemon 自己要用的能力位。
#[derive(Debug, Clone)]
pub struct AgentProbe {
    pub info: AgentInfo,
    pub load_session: bool,
}

/// 本机可见的安装情况：PATH、npm 全局包、uv 工具。
#[derive(Debug, Clone, PartialEq)]
pub struct Installed {
    /// PATH 原文（`binary` 类按它查找）。
    pub path: OsString,
    /// npm 全局包名 → 该包的 bin 命令名。
    pub npm: BTreeMap<String, String>,
    /// uv 工具包名 → bin 命令名。
    pub uv: BTreeMap<String, String>,
}

impl Installed {
    /// 读当前 PATH 并问 npm / uv 装了哪些包（每次 `device.detect` 都重来一次）。
    pub async fn detect() -> Self {
        let path = std::env::var_os("PATH").unwrap_or_default();
        Self { path, npm: npm_globals().await, uv: uv_tools().await }
    }

    /// 在 PATH 里找命令。
    fn find(&self, name: &str) -> Option<std::path::PathBuf> {
        process::find_in_path(name, &self.path)
    }
}

/// `npm ls -g --json` 里的包名，配合全局 node_modules 里的 package.json 取出 bin 命令名。
async fn npm_globals() -> BTreeMap<String, String> {
    let Ok(out) = tokio::process::Command::new("npm").args(["ls", "-g", "--json"]).output().await else {
        return BTreeMap::new();
    };
    let Ok(value) = serde_json::from_slice::<serde_json::Value>(&out.stdout) else {
        return BTreeMap::new();
    };
    let Some(deps) = value.get("dependencies").and_then(|d| d.as_object()) else {
        return BTreeMap::new();
    };
    let root = npm_global_root().await;
    let mut bins = BTreeMap::new();
    for name in deps.keys() {
        if let Some(bin) = root.as_deref().and_then(|root| read_bin(root, name)) {
            bins.insert(name.clone(), bin);
        }
    }
    bins
}

/// npm 全局安装根目录（`npm prefix -g` 的 lib/node_modules 或 Windows 的 node_modules）。
async fn npm_global_root() -> Option<std::path::PathBuf> {
    let out = tokio::process::Command::new("npm").args(["prefix", "-g"]).output().await.ok()?;
    let prefix = std::path::PathBuf::from(String::from_utf8(out.stdout).ok()?.trim());
    let unix_like = prefix.join("lib/node_modules");
    if unix_like.is_dir() {
        return Some(unix_like);
    }
    let windows_like = prefix.join("node_modules");
    windows_like.is_dir().then_some(windows_like)
}

/// 读包的 package.json，取 `bin` 里的命令名：对象取第一个键，字符串形式的 bin
/// 按 npm 规则以包名（去掉 scope）作为命令名。
fn read_bin(root: &std::path::Path, package: &str) -> Option<String> {
    let text = std::fs::read_to_string(root.join(package).join("package.json")).ok()?;
    let value: serde_json::Value = serde_json::from_str(&text).ok()?;
    match value.get("bin")? {
        serde_json::Value::String(_) => package.rsplit('/').next().map(str::to_string),
        serde_json::Value::Object(map) => map.keys().next().cloned(),
        _ => None,
    }
}

/// `uv tool list` 里的 `包名 → bin 命令名`。
async fn uv_tools() -> BTreeMap<String, String> {
    let Ok(out) = tokio::process::Command::new("uv").args(["tool", "list"]).output().await else {
        return BTreeMap::new();
    };
    let Ok(text) = String::from_utf8(out.stdout) else { return BTreeMap::new() };
    parse_uv_tools(&text)
}

/// 解析 `uv tool list`：包名一行（`pkg v1.2.3`），随后 `- bin` 行给出可执行文件名。
/// 实际输出形如：
/// ```text
/// trafilatura v2.2.0
/// - trafilatura
/// ```
fn parse_uv_tools(text: &str) -> BTreeMap<String, String> {
    let mut out = BTreeMap::new();
    let mut current: Option<String> = None;
    for line in text.lines() {
        let trimmed = line.trim();
        if let Some(bin) = trimmed.strip_prefix("- ") {
            if let Some(package) = &current {
                out.entry(package.clone()).or_insert_with(|| bin.trim().to_string());
            }
            continue;
        }
        if let Some(name) = trimmed.split_whitespace().next() {
            current = Some(name.to_string());
        }
    }
    out
}

/// 合并配置覆盖、内置补充表与注册表，得出本机可尝试的 agent（同 id 前者覆盖后者）。
pub fn specs(cfg: &Config, registry: &[RegistryAgent], installed: &Installed) -> Vec<AgentSpec> {
    let mut out: Vec<AgentSpec> = Vec::new();
    for over in &cfg.agents {
        push_or_replace(&mut out, override_spec(over));
    }
    for spec in supplement_specs(installed) {
        push_or_replace(&mut out, spec);
    }
    for entry in registry {
        if let Some(spec) = registry_spec(entry, installed) {
            push_or_replace(&mut out, spec);
        }
    }
    out
}

/// 同 id 已在表里就保留前面的（配置 → 内置补充表 → 注册表，前者优先），否则追加。
fn push_or_replace(out: &mut Vec<AgentSpec>, spec: AgentSpec) {
    if out.iter().any(|s| s.id == spec.id) {
        return;
    }
    out.push(spec);
}

/// 一条 `[[agents]]`：有 command 就是完整条目，否则只当它是名字/环境变量覆盖。
fn override_spec(over: &AgentOverride) -> AgentSpec {
    AgentSpec {
        id: over.id.clone(),
        name: over.name.clone().unwrap_or_else(|| over.id.clone()),
        command: over.command.clone(),
        env: over.env.clone(),
        version: None,
        icon: None,
        requires: None,
    }
}

/// 注册表里没有、但要支持的两个：omp 和 dsh（DeepSeek Harness）。
fn supplement_specs(installed: &Installed) -> Vec<AgentSpec> {
    let mut out = Vec::new();
    if installed.find("omp").is_some() {
        out.push(AgentSpec::simple("omp", "omp", &["omp", "acp"]));
    }
    if installed.find("dsh-acp").is_some() {
        out.push(AgentSpec::simple("dsh", "DeepSeek Harness", &["dsh-acp"]));
    } else if installed.find("dsh").is_some() {
        out.push(AgentSpec::simple("dsh", "DeepSeek Harness", &["dsh", "--profile", "acp"]));
    }
    out
}

/// 注册表条目 → 启动方式；本机没装的返回 None。
fn registry_spec(entry: &RegistryAgent, installed: &Installed) -> Option<AgentSpec> {
    // 转接器：本机有 claude / codex 才出现，用注册表里 pin 好的 npx 包启动。
    let adapter = match entry.id.as_str() {
        "claude-acp" => Some(("claude", "CLAUDE_CODE_EXECUTABLE")),
        "codex-acp" => Some(("codex", "")),
        _ => None,
    };
    if let Some((host, env_var)) = adapter {
        let path = installed.find(host)?;
        let Dist::Npx { package, args, env } = entry.dists.iter().find(|d| matches!(d, Dist::Npx { .. }))? else {
            return None;
        };
        let mut env = env.clone();
        if !env_var.is_empty() {
            env.insert(env_var.to_string(), path.to_string_lossy().into_owned());
        }
        let mut command = vec!["npx".to_string(), "-y".to_string(), package.clone()];
        command.extend(args.iter().cloned());
        return Some(AgentSpec {
            id: entry.id.clone(),
            name: entry.name.clone(),
            command,
            env,
            version: entry.version.clone(),
            icon: entry.icon.clone(),
            requires: None,
        });
    }

    let (command, env) = entry.dists.iter().find_map(|dist| match dist {
        Dist::Binary { cmd, args } => {
            let name = registry::binary_name(cmd);
            installed.find(name).map(|_| {
                let mut command = vec![name.to_string()];
                command.extend(args.iter().cloned());
                (command, BTreeMap::new())
            })
        }
        Dist::Npx { package, args, env } => installed.npm.get(registry::package_name(package)).map(|bin| {
            let mut command = vec![bin.clone()];
            command.extend(args.iter().cloned());
            (command, env.clone())
        }),
        Dist::Uvx { package, args, env } => installed.uv.get(registry::package_name(package)).map(|bin| {
            let mut command = vec![bin.clone()];
            command.extend(args.iter().cloned());
            (command, env.clone())
        }),
    })?;
    Some(AgentSpec {
        id: entry.id.clone(),
        name: entry.name.clone(),
        command,
        env,
        version: entry.version.clone(),
        icon: entry.icon.clone(),
        requires: None,
    })
}

/// 探测一个 agent：命令不存在 / initialize 失败都返回 `ready=false` 并写 note。
pub async fn probe_one(spec: &AgentSpec) -> AgentProbe {
    let unavailable = |note: String| AgentProbe {
        info: AgentInfo {
            id: spec.id.clone(),
            name: spec.name.clone(),
            version: spec.version.clone(),
            icon: spec.icon.clone(),
            ready: false,
            note: Some(note),
            sessions: false,
        },
        load_session: false,
    };

    if spec.command.is_empty() {
        return unavailable("没有配置启动命令".into());
    }
    let Some(program) = process::resolve_program(&spec.command[0]) else {
        return unavailable(format!("未找到命令 {}", spec.command[0]));
    };

    let mut env = spec.env.clone();
    if let Some((need, var)) = &spec.requires {
        if !env.contains_key(var) {
            match process::resolve_program(need) {
                Some(path) => {
                    env.insert(var.clone(), path.to_string_lossy().into_owned());
                }
                None => return unavailable(format!("未找到命令 {need}")),
            }
        }
    }

    let mut command = vec![program.to_string_lossy().into_owned()];
    command.extend(spec.command.iter().skip(1).cloned());
    let run_spec = AgentSpec { command, env, ..spec.clone() };

    match probe_initialize(&run_spec).await {
        Ok(caps) => AgentProbe {
            info: AgentInfo {
                id: spec.id.clone(),
                name: spec.name.clone(),
                version: caps.version.or_else(|| spec.version.clone()),
                icon: spec.icon.clone(),
                ready: true,
                note: None,
                // 接入已有会话要先列出来再 load，两个能力缺一不可（§7.8）
                sessions: caps.load_session && caps.list_sessions,
            },
            load_session: caps.load_session,
        },
        Err(e) => unavailable(format!("{e:#}")),
    }
}

/// `initialize` 里 daemon 关心的那几项。
struct Caps {
    version: Option<String>,
    load_session: bool,
    list_sessions: bool,
}

/// 启动一次 agent，发 `initialize`，拿版本号、`loadSession` 与 `sessionCapabilities.list` 能力。
async fn probe_initialize(spec: &AgentSpec) -> Result<Caps> {
    let mut child = AcpChild::spawn(spec, &home_dir()).await?;
    child.request(1, "initialize", acp::initialize_params()).await?;
    let result = child.await_response(1, PROBE_TIMEOUT).await?;
    child.kill();

    let version = result
        .get("agentInfo")
        .and_then(|i| i.get("version"))
        .and_then(|v| v.as_str())
        .map(str::to_string);
    let load_session = result
        .get("agentCapabilities")
        .and_then(|c| c.get("loadSession"))
        .and_then(|b| b.as_bool())
        .unwrap_or(false);
    // ACP：`sessionCapabilities.list` 存在（通常是 `{}`）即支持 `session/list`
    let list_sessions = result
        .pointer("/agentCapabilities/sessionCapabilities/list")
        .is_some_and(|v| !v.is_null());
    Ok(Caps { version, load_session, list_sessions })
}

/// 并发探测全部候选，返回顺序与 `specs` 一致。
pub async fn probe_all(specs: &[AgentSpec]) -> Vec<AgentProbe> {
    futures_util::future::join_all(specs.iter().map(probe_one)).await
}

#[cfg(all(test, unix))]
mod tests {
    use super::*;

    /// 用临时目录当 PATH、手工填 npm/uv 清单，模拟一台机器的安装情况。
    fn installed_with(dir: &std::path::Path, files: &[&str]) -> Installed {
        for name in files {
            let path = dir.join(name);
            std::fs::write(&path, "#!/bin/sh\n").unwrap();
            #[cfg(unix)]
            {
                use std::os::unix::fs::PermissionsExt;
                std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o755)).unwrap();
            }
        }
        Installed { path: dir.as_os_str().to_os_string(), npm: BTreeMap::new(), uv: BTreeMap::new() }
    }

    /// `binary` 类：PATH 里有这个文件才出现，命令名取 `cmd` 的文件名、参数取注册表的 args。
    #[test]
    fn binary_agent_is_detected_from_path() {
        let registry = registry::load_snapshot_for_test();
        let dir = tempfile::tempdir().unwrap();

        let without = specs(&Config::defaulted(), &registry, &installed_with(dir.path(), &[]));
        assert!(!without.iter().any(|s| s.id == "opencode"), "PATH 里没有 opencode 时不该出现");

        let with = specs(&Config::defaulted(), &registry, &installed_with(dir.path(), &["opencode"]));
        let opencode = with.iter().find(|s| s.id == "opencode").expect("PATH 里有 opencode 就该出现");
        assert_eq!(opencode.command, vec!["opencode".to_string(), "acp".to_string()]);
        assert!(opencode.icon.is_some(), "devicet.info 要带图标 URL");
        assert!(opencode.version.is_some());
    }

    /// `npx` 类：npm 全局没装就不算，装了就用包的 bin 加注册表的 args。
    #[test]
    fn npx_agent_needs_global_install() {
        let registry = registry::load_snapshot_for_test();
        let dir = tempfile::tempdir().unwrap();
        let mut installed = installed_with(dir.path(), &[]);
        assert!(!specs(&Config::defaulted(), &registry, &installed).iter().any(|s| s.id == "gemini"));

        installed.npm.insert("@google/gemini-cli".into(), "gemini".into());
        let with_npm = specs(&Config::defaulted(), &registry, &installed);
        let gemini = with_npm.iter().find(|s| s.id == "gemini").expect("npm 全局装了就该出现");
        assert_eq!(gemini.command, vec!["gemini".to_string(), "--acp".to_string()]);
    }

    /// 转接器：本机没有 claude 时不出现；有 claude 时用 npx 包并带上 CLAUDE_CODE_EXECUTABLE。
    #[test]
    fn adapters_require_the_host_cli() {
        let registry = registry::load_snapshot_for_test();
        let dir = tempfile::tempdir().unwrap();

        let without = specs(&Config::defaulted(), &registry, &installed_with(dir.path(), &["codex"]));
        assert!(!without.iter().any(|s| s.id == "claude-acp"), "没有 claude 时不该出现 claude-acp");
        assert!(without.iter().any(|s| s.id == "codex-acp"), "有 codex 时应有 codex-acp");

        let installed = installed_with(dir.path(), &["codex", "claude"]);
        let with = specs(&Config::defaulted(), &registry, &installed);
        let claude = with.iter().find(|s| s.id == "claude-acp").expect("有 claude 就该出现");
        assert_eq!(claude.command[0], "npx");
        assert!(claude.command.contains(&"-y".to_string()));
        assert!(
            claude.command.iter().any(|c| c.starts_with("@agentclientprotocol/claude-agent-acp")),
            "{:?}",
            claude.command
        );
        let only_bin = std::env::split_paths(&installed.path).next().unwrap().join("claude");
        assert_eq!(
            claude.env.get("CLAUDE_CODE_EXECUTABLE").map(String::as_str),
            Some(only_bin.to_string_lossy().as_ref())
        );
    }

    /// 内置补充表：omp 用 `omp acp`；dsh 优先 `dsh-acp`，否则 `dsh --profile acp`。
    #[test]
    fn supplements_cover_omp_and_dsh() {
        let registry = registry::load_snapshot_for_test();
        let dir = tempfile::tempdir().unwrap();
        let with_dsh = specs(&Config::defaulted(), &registry, &installed_with(dir.path(), &["omp", "dsh"]));
        let omp = with_dsh.iter().find(|s| s.id == "omp").expect("有 omp 就该出现");
        assert_eq!(omp.command, vec!["omp".to_string(), "acp".to_string()]);
        let dsh = with_dsh.iter().find(|s| s.id == "dsh").expect("有 dsh 就该出现");
        assert_eq!(dsh.command, vec!["dsh".to_string(), "--profile".to_string(), "acp".to_string()]);

        let with_acp = specs(
            &Config::defaulted(),
            &registry,
            &installed_with(dir.path(), &["omp", "dsh", "dsh-acp"]),
        );
        let dsh = with_acp.iter().find(|s| s.id == "dsh").unwrap();
        assert_eq!(dsh.command, vec!["dsh-acp".to_string()]);
    }

    /// 包的 `bin` 可能是对象（取第一个键）或字符串（命令名就是包名）。
    #[test]
    fn reads_bin_name_from_package_json() {
        let dir = tempfile::tempdir().unwrap();
        let scoped = dir.path().join("@google/gemini-cli");
        std::fs::create_dir_all(&scoped).unwrap();
        std::fs::write(scoped.join("package.json"), r#"{"bin":{"gemini":"dist/index.js"}}"#).unwrap();
        assert_eq!(read_bin(dir.path(), "@google/gemini-cli").as_deref(), Some("gemini"));

        let single = dir.path().join("single");
        std::fs::create_dir_all(&single).unwrap();
        std::fs::write(single.join("package.json"), r#"{"bin":"./cli.js"}"#).unwrap();
        assert_eq!(read_bin(dir.path(), "single").as_deref(), Some("single"));
    }

    /// `uv tool list` 的真实输出里 bin 行是 `- name`，前面没有缩进；每个工具各自一行。
    #[test]
    fn uv_tool_list_parses_bin_names() {
        let text = "trafilatura v2.2.0\n- trafilatura\nfast-agent-acp v0.10.63\n- fast-agent-acp\n- fast-agent\n";
        let tools = parse_uv_tools(text);
        assert_eq!(tools.get("trafilatura").map(String::as_str), Some("trafilatura"));
        assert_eq!(tools.get("fast-agent-acp").map(String::as_str), Some("fast-agent-acp"));
        assert_eq!(tools.len(), 2);
    }

    /// `[[agents]]` 里手写的条目优先，能覆盖注册表条目，也能补上注册表没有的。
    #[test]
    fn config_overrides_win() {
        let registry = registry::load_snapshot_for_test();
        let dir = tempfile::tempdir().unwrap();
        let mut cfg = Config::defaulted();
        cfg.agents = vec![
            AgentOverride {
                id: "opencode".into(),
                name: Some("我的 opencode".into()),
                command: vec!["my-opencode".into(), "acp".into()],
                env: BTreeMap::new(),
            },
            AgentOverride {
                id: "custom".into(),
                name: None,
                command: vec!["custom-agent".into()],
                env: BTreeMap::new(),
            },
        ];
        let found = specs(&cfg, &registry, &installed_with(dir.path(), &["opencode"]));
        let opencode = found.iter().find(|s| s.id == "opencode").unwrap();
        assert_eq!(opencode.name, "我的 opencode");
        assert_eq!(opencode.command[0], "my-opencode");
        let custom = found.iter().find(|s| s.id == "custom").unwrap();
        assert_eq!(custom.name, "custom");
    }
}
