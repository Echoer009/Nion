//! 接入本机已有会话（协议 §7.8）：`session.list` 与 `worker.attach`。

use std::sync::Arc;

use nion_agent_protocol::{Msg, OpErrorCode, WorkerState};
use tokio::sync::mpsc;

use super::Hub;
use crate::agents::AgentSpec;
use crate::config::home_dir;
use crate::process;
use crate::sessions;
use crate::store::WorkerRow;
use crate::worker::{Worker, WorkerCmd};

impl Hub {
    /// 找一个能接入已有会话的 agent：认识、探测可用、`sessions=true`；否则给出手机能看懂的原因。
    async fn session_agent(&self, agent: &str) -> Result<AgentSpec, String> {
        let Some(spec) = self.specs().await.into_iter().find(|s| s.id == agent) else {
            return Err(format!("未知 agent：{agent}"));
        };
        if self.probes.lock().unwrap().is_empty() {
            self.probe_all_agents(false).await;
        }
        let probe = self.probes.lock().unwrap().get(agent).cloned();
        match probe {
            Some(p) if p.info.ready && p.info.sessions => Ok(spec),
            Some(p) if p.info.ready => Err(format!("{} 不支持接入已有会话", p.info.name)),
            Some(p) => Err(format!("agent 不可用：{}", p.info.note.unwrap_or_else(|| "不可用".to_string()))),
            None => Err("agent 不可用".to_string()),
        }
    }

    /// 这个会话挂在哪个活着的 Worker 上（`archived` / `failed` 的不算）。
    fn attached_worker(&self, agent: &str, session_id: &str) -> Option<String> {
        let rows = self.ctx.store.load_workers().ok()?;
        rows.into_iter()
            .find(|w| {
                w.agent == agent
                    && w.session_id.as_deref() == Some(session_id)
                    && !matches!(w.state, WorkerState::Archived | WorkerState::Failed)
            })
            .map(|w| w.id)
    }

    /// `session.list`：临时拉起 agent 列会话，结果或错误回给手机。
    pub(super) async fn list_sessions(self: Arc<Self>, req: String, agent: String, cwd: Option<String>) {
        let reply = match self.collect_sessions(&agent, cwd).await {
            Ok(sessions) => Msg::SessionListResult { req, agent, sessions },
            Err((code, message)) => Msg::OpError { req, code, message },
        };
        self.ctx.emit(&reply);
    }

    /// `list_sessions` 的主体：校验 → 列举 → 标出已经挂上的。
    async fn collect_sessions(
        &self,
        agent: &str,
        cwd: Option<String>,
    ) -> Result<Vec<nion_agent_protocol::SessionInfo>, (OpErrorCode, String)> {
        let spec = self.session_agent(agent).await.map_err(|m| (OpErrorCode::BadRequest, m))?;
        let roots = self.ctx.cfg().roots;
        let cwd = match cwd {
            Some(cwd) => Some(
                process::validate_cwd(&cwd, &roots).map_err(|e| (OpErrorCode::OutOfScope, format!("{e:#}")))?,
            ),
            None => None,
        };
        let listed = tokio::time::timeout(
            sessions::LIST_TIMEOUT,
            sessions::list(&spec, cwd.as_deref(), &home_dir(), &roots),
        )
        .await
        .map_err(|_| (OpErrorCode::Io, format!("列会话超时（{} 秒）", sessions::LIST_TIMEOUT.as_secs())))?
        .map_err(|e| (OpErrorCode::Io, format!("{e:#}")))?;
        Ok(listed
            .into_iter()
            .map(|mut s| {
                s.worker = self.attached_worker(agent, &s.session_id);
                s
            })
            .collect())
    }

    /// `worker.attach`：校验后建 Worker，立刻 `session/load` 并重放历史。
    pub(super) async fn attach(self: &Arc<Self>, worker: String, agent: String, session_id: String, cwd: String, title: String) {
        // 幂等：relay 可能重投同一帧。
        let known = self.workers.lock().unwrap().contains_key(&worker)
            || self.ctx.store.load_worker(&worker).ok().flatten().is_some();
        if known {
            return;
        }
        let spec = match self.session_agent(&agent).await {
            Ok(spec) => spec,
            Err(detail) => return self.failed_row(worker, agent, cwd, title, detail, None, None, 0),
        };
        let cwd_path = match process::validate_cwd(&cwd, &self.ctx.cfg().roots) {
            Ok(path) => path,
            Err(e) => return self.failed_row(worker, agent, cwd, title, format!("{e:#}"), None, None, 0),
        };
        if let Some(other) = self.attached_worker(&agent, &session_id) {
            return self.failed_row(worker, agent, cwd, title, format!("这个会话已经接入为 {other}"), None, None, 0);
        }

        let row = WorkerRow {
            id: worker,
            agent,
            cwd: cwd_path.to_string_lossy().into_owned(),
            title,
            state: WorkerState::Starting,
            session_id: Some(session_id),
            queue: Vec::new(),
            needs_reload: false,
            detail: None,
            origin: None,
            schedule: None,
            replay: true,
            // 接入已有会话 = 顶层 Worker
            parent: None,
            parent_device: None,
            depth: 0,
            keep: true,
            sort: self.ctx.store.next_sort(None).unwrap_or(0),
            archived_at: None,
        };
        if let Err(e) = self.ctx.store.save_worker(&row) {
            eprintln!("[daemon] 保存 Worker 失败：{e:#}");
            return;
        }
        let (tx, rx) = mpsc::unbounded_channel();
        self.workers.lock().unwrap().insert(row.id.clone(), tx.clone());
        // session_agent 已确认支持 loadSession
        tokio::spawn(Worker::new(self.ctx.clone(), Some(self.clone()), row, spec, true).run(rx));
        let _ = tx.send(WorkerCmd::Attach);
    }
}
