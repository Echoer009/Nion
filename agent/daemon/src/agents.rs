//! 内置 agent 表与探测。
//!
//! 探测方式是“真的启动一次 + 发 ACP initialize（10 秒超时）”：只有 initialize 成功才算可用，
//! 顺便拿到版本、以及 `loadSession` 能力（daemon 重启后能否恢复会话）。

use std::collections::BTreeMap;
use std::time::Duration;

use nion_agent_protocol::AgentInfo;
use serde_json::json;

use crate::acp::AcpChild;
use crate::config::{home_dir, AgentOverride, Config};
use crate::process;

/// 探测 initialize 的超时。
const PROBE_TIMEOUT: Duration = Duration::from_secs(10);

/// 一个可以启动的 agent。
#[derive(Debug, Clone)]
pub struct AgentSpec {
    /// 与手机约定的标识。
    pub id: String,
    /// 显示名。
    pub name: String,
    /// 启动命令，`command[0]` 是可执行文件。
    pub command: Vec<String>,
    /// 追加的环境变量。
    pub env: BTreeMap<String, String>,
    /// 额外前提：必须能找到这个命令，并把绝对路径写进配置的 env 变量。
    pub requires: Option<(String, String)>,
}

/// 探测结果：给手机看的摘要 + daemon 自己要用的能力位。
#[derive(Debug, Clone)]
pub struct AgentProbe {
    pub info: AgentInfo,
    pub load_session: bool,
}

/// 内置表（顺序即探测顺序），再按 `config.toml` 的 `[[agents]]` 覆盖 / 追加。
pub fn builtin_specs(cfg: &Config) -> Vec<AgentSpec> {
    let mut specs = vec![
        AgentSpec {
            id: "omp".into(),
            name: "omp".into(),
            command: vec!["omp".into(), "acp".into()],
            env: BTreeMap::new(),
            requires: None,
        },
        AgentSpec {
            id: "claude".into(),
            name: "Claude Code".into(),
            command: vec![
                "npx".into(),
                "-y".into(),
                "@agentclientprotocol/claude-agent-acp".into(),
            ],
            env: BTreeMap::new(),
            requires: Some(("claude".into(), "CLAUDE_CODE_EXECUTABLE".into())),
        },
        AgentSpec {
            id: "opencode".into(),
            name: "opencode".into(),
            command: vec!["opencode".into(), "acp".into()],
            env: BTreeMap::new(),
            requires: None,
        },
    ];
    for over in &cfg.agents {
        apply_override(&mut specs, over);
    }
    specs
}

/// 用一条 `[[agents]]` 覆盖内置项，或追加新的 agent。
fn apply_override(specs: &mut Vec<AgentSpec>, over: &AgentOverride) {
    let existing = specs.iter_mut().find(|s| s.id == over.id);
    match existing {
        Some(spec) => {
            if let Some(name) = &over.name {
                spec.name = name.clone();
            }
            if !over.command.is_empty() {
                spec.command = over.command.clone();
            }
            spec.env.extend(over.env.clone());
        }
        None => specs.push(AgentSpec {
            id: over.id.clone(),
            name: over.name.clone().unwrap_or_else(|| over.id.clone()),
            command: over.command.clone(),
            env: over.env.clone(),
            requires: None,
        }),
    }
}

/// 探测一个 agent：命令不存在 / initialize 失败都返回 `ready=false` 并写 note。
pub async fn probe_one(spec: &AgentSpec) -> AgentProbe {
    let unavailable = |note: String| AgentProbe {
        info: AgentInfo {
            id: spec.id.clone(),
            name: spec.name.clone(),
            version: None,
            ready: false,
            note: Some(note),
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
        Ok((version, load_session)) => AgentProbe {
            info: AgentInfo {
                id: spec.id.clone(),
                name: spec.name.clone(),
                version,
                ready: true,
                note: None,
            },
            load_session,
        },
        Err(e) => unavailable(format!("{e:#}")),
    }
}

/// 启动一次 agent，发 `initialize`，拿版本号和 `loadSession` 能力。
async fn probe_initialize(spec: &AgentSpec) -> anyhow::Result<(Option<String>, bool)> {
    let mut child = AcpChild::spawn(spec, &home_dir()).await?;
    child
        .request(1, "initialize", json!({"protocolVersion": 1, "clientCapabilities": {}}))
        .await?;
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
    Ok((version, load_session))
}

/// 并发探测全部 agent，返回时顺序与内置表一致。
pub async fn probe_all(specs: &[AgentSpec]) -> Vec<AgentProbe> {
    futures_util::future::join_all(specs.iter().map(probe_one)).await
}
