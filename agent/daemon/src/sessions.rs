//! 列出 agent 在本机已有的会话（协议 §7.8 的 `session.list`）。
//!
//! 临时拉起一次 agent：`initialize` → 按 `nextCursor` 翻页调 `session/list` → 杀进程。
//! 挂会话（`worker.attach`）不在这里，走 Worker 的 `session/load`。

use std::path::Path;
use std::time::Duration;

use anyhow::{anyhow, Result};
use nion_agent_protocol::SessionInfo;
use serde_json::{json, Value};

use crate::acp::{self, AcpChild};
use crate::agents::AgentSpec;
use crate::process;

/// 最多翻这么多页（协议 §7.8）。
const MAX_PAGES: usize = 10;
/// 最多返回这么多条。
const MAX_SESSIONS: usize = 200;
/// 整个列举过程的时限。
pub const LIST_TIMEOUT: Duration = Duration::from_secs(30);

/// 列 `spec` 这个 agent 的会话；`cwd` 给了就作为 ACP 的过滤条件。
///
/// 只留 `cwd` 在 `roots` 之下的（挂不上的不给手机看），按最后活动时间倒序。
/// `worker` 字段由调用方（知道哪些会话已经挂成 Worker）填。
pub async fn list(spec: &AgentSpec, cwd: Option<&Path>, home: &Path, roots: &[String]) -> Result<Vec<SessionInfo>> {
    let mut child = AcpChild::spawn(spec, cwd.unwrap_or(home)).await?;
    let result = fetch(&mut child, cwd).await;
    child.kill();
    let mut sessions: Vec<SessionInfo> = result?
        .into_iter()
        .filter(|s| process::validate_cwd(&s.cwd, roots).is_ok())
        .collect();
    // 没有时间的排最后
    sessions.sort_by(|a, b| b.updated_at.cmp(&a.updated_at));
    Ok(sessions)
}

/// `initialize` + 逐页 `session/list`。
async fn fetch(child: &mut AcpChild, cwd: Option<&Path>) -> Result<Vec<SessionInfo>> {
    child.request(1, "initialize", acp::initialize_params()).await?;
    child.await_response(1, LIST_TIMEOUT).await?;

    let mut out = Vec::new();
    let mut cursor: Option<String> = None;
    for page in 0..MAX_PAGES {
        let mut params = json!({});
        if let Some(cwd) = cwd {
            params["cwd"] = json!(cwd.to_string_lossy());
        }
        if let Some(c) = &cursor {
            params["cursor"] = json!(c);
        }
        let id = 2 + page as u64;
        child.request(id, "session/list", params).await?;
        let result = child.await_response(id, LIST_TIMEOUT).await?;
        let items = result
            .get("sessions")
            .and_then(Value::as_array)
            .ok_or_else(|| anyhow!("agent 的 session/list 没有返回 sessions"))?;
        out.extend(items.iter().filter_map(parse_session));
        if out.len() >= MAX_SESSIONS {
            out.truncate(MAX_SESSIONS);
            break;
        }
        cursor = result.get("nextCursor").and_then(Value::as_str).map(str::to_string);
        if cursor.is_none() {
            break;
        }
    }
    Ok(out)
}

/// ACP `SessionInfo` → 协议的会话项；`updatedAt` 是 ISO 8601，换成 Unix 毫秒。
fn parse_session(v: &Value) -> Option<SessionInfo> {
    Some(SessionInfo {
        session_id: v.get("sessionId")?.as_str()?.to_string(),
        cwd: v.get("cwd")?.as_str()?.to_string(),
        title: v.get("title").and_then(Value::as_str).filter(|t| !t.trim().is_empty()).map(str::to_string),
        updated_at: v
            .get("updatedAt")
            .and_then(Value::as_str)
            .and_then(|t| chrono::DateTime::parse_from_rfc3339(t).ok())
            .map(|t| t.timestamp_millis()),
        worker: None,
    })
}
