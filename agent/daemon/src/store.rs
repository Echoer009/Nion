//! SQLite 持久化：发件箱（outbox）、已处理的最大 seq、Worker 状态与计数器。
//!
//! 发件箱的 `id` 用 `AUTOINCREMENT`，即协议要求的“发送方自增 id（持久化）”。
//! 之所以不用内存游标，是因为 relay 的幂等规则只需要 id 单调且不重用。

use std::path::Path;
use std::sync::Mutex;

use anyhow::{Context, Result};
use nion_agent_protocol::WorkerState;
use rusqlite::{params, Connection, OptionalExtension};

/// 一个 Worker 在磁盘上的状态。
#[derive(Debug, Clone)]
pub struct WorkerRow {
    /// 手机生成的 `w_<uuid>`。
    pub id: String,
    /// agent 标识（`omp` / `claude` / …）。
    pub agent: String,
    /// 工作目录（启动时已校验在 roots 之下）。
    pub cwd: String,
    /// 手机给的标题。
    pub title: String,
    /// 当前状态。
    pub state: WorkerState,
    /// ACP 会话 id；恢复会话时用。
    pub session_id: Option<String>,
    /// 待发的用户消息（JSON 数组）。
    pub queue: Vec<String>,
    /// daemon 重启后还没重新拉起进程。
    pub needs_reload: bool,
    /// 上次状态变更的说明（failed 时给手机看原因）。
    pub detail: Option<String>,
}

/// 数据库句柄；所有方法都在调用线程同步执行。
pub struct Store {
    conn: Mutex<Connection>,
}

impl Store {
    /// 打开（必要时创建）数据库。表结构在这里建，daemon 启动即可用。
    pub fn open(path: &Path) -> Result<Self> {
        if let Some(dir) = path.parent() {
            std::fs::create_dir_all(dir).with_context(|| format!("创建目录失败：{}", dir.display()))?;
        }
        let conn = Connection::open(path).with_context(|| format!("打开数据库失败：{}", path.display()))?;
        conn.execute_batch(
            "PRAGMA journal_mode=WAL;
             PRAGMA synchronous=NORMAL;
             PRAGMA busy_timeout=5000;
             CREATE TABLE IF NOT EXISTS outbox (
                 id INTEGER PRIMARY KEY AUTOINCREMENT,
                 payload TEXT NOT NULL
             );
             CREATE TABLE IF NOT EXISTS meta (k TEXT PRIMARY KEY, v TEXT NOT NULL);
             CREATE TABLE IF NOT EXISTS workers (
                 id TEXT PRIMARY KEY,
                 agent TEXT NOT NULL,
                 cwd TEXT NOT NULL,
                 title TEXT NOT NULL,
                 state TEXT NOT NULL,
                 session_id TEXT,
                 next_n INTEGER NOT NULL DEFAULT 0,
                 next_k INTEGER NOT NULL DEFAULT 0,
                 queue TEXT NOT NULL DEFAULT '[]',
                 needs_reload INTEGER NOT NULL DEFAULT 0,
                 detail TEXT
             );",
        )
        .context("初始化数据库失败")?;
        Ok(Self { conn: Mutex::new(conn) })
    }

    /// 把一条要发给 owner 的业务消息写进发件箱，返回它的 `id`。
    pub fn enqueue_out(&self, msg: &serde_json::Value) -> Result<u64> {
        let payload = serde_json::to_string(msg).context("序列化业务消息失败")?;
        let conn = self.conn.lock().unwrap();
        conn.execute("INSERT INTO outbox (payload) VALUES (?1)", params![payload])
            .context("写发件箱失败")?;
        Ok(conn.last_insert_rowid() as u64)
    }

    /// relay 已接受的最大 id 超过本地分配过的最大 id（本地库被删过）时，把未确认帧按原顺序重新编号到
    /// `last_id` 之后，并把自增计数推到新的最大值；否则什么都不做。见协议 §3.2。
    pub fn rebase_outbox(&self, last_id: u64) -> Result<()> {
        let mut conn = self.conn.lock().unwrap();
        let allocated: i64 = conn
            .query_row("SELECT seq FROM sqlite_sequence WHERE name = 'outbox'", [], |r| r.get(0))
            .optional()
            .context("读取发件箱计数失败")?
            .unwrap_or(0);
        if (last_id as i64) <= allocated {
            return Ok(());
        }
        let tx = conn.transaction().context("开启事务失败")?;
        let payloads: Vec<String> = {
            let mut stmt = tx.prepare("SELECT payload FROM outbox ORDER BY id").context("查询发件箱失败")?;
            let rows = stmt.query_map([], |r| r.get::<_, String>(0)).context("读取发件箱失败")?;
            rows.collect::<rusqlite::Result<_>>().context("读取发件箱行失败")?
        };
        tx.execute("DELETE FROM outbox", []).context("清空发件箱失败")?;
        for (i, payload) in payloads.iter().enumerate() {
            tx.execute("INSERT INTO outbox (id, payload) VALUES (?1, ?2)", params![last_id as i64 + 1 + i as i64, payload])
                .context("重写发件箱失败")?;
        }
        tx.execute("DELETE FROM sqlite_sequence WHERE name = 'outbox'", []).context("重置发件箱计数失败")?;
        tx.execute(
            "INSERT INTO sqlite_sequence (name, seq) VALUES ('outbox', ?1)",
            params![last_id as i64 + payloads.len() as i64],
        )
        .context("推进发件箱计数失败")?;
        tx.commit().context("提交发件箱重编号失败")?;
        Ok(())
    }

    /// 取 `id > after_id` 的未确认帧，按 id 升序。
    pub fn pending_out(&self, after_id: u64, limit: usize) -> Result<Vec<(u64, String)>> {
        let conn = self.conn.lock().unwrap();
        let mut stmt = conn
            .prepare("SELECT id, payload FROM outbox WHERE id > ?1 ORDER BY id LIMIT ?2")
            .context("查询发件箱失败")?;
        let rows = stmt
            .query_map(params![after_id as i64, limit as i64], |r| {
                Ok((r.get::<_, i64>(0)? as u64, r.get::<_, String>(1)?))
            })
            .context("读取发件箱失败")?;
        let mut out = Vec::new();
        for row in rows {
            out.push(row.context("读取发件箱行失败")?);
        }
        Ok(out)
    }

    /// relay 已接受（或被拒）该帧，删掉。
    pub fn remove_out(&self, id: u64) -> Result<()> {
        let conn = self.conn.lock().unwrap();
        conn.execute("DELETE FROM outbox WHERE id = ?1", params![id as i64])
            .context("删除发件箱帧失败")?;
        Ok(())
    }

    /// 已处理的最大 deliver seq（没有就是 0）。
    pub fn max_seq(&self) -> Result<u64> {
        let conn = self.conn.lock().unwrap();
        let v: Option<String> = conn
            .query_row("SELECT v FROM meta WHERE k = 'max_seq'", [], |r| r.get(0))
            .optional()
            .context("读取 max_seq 失败")?;
        Ok(v.and_then(|s| s.parse().ok()).unwrap_or(0))
    }

    /// 记录已处理的最大 seq（只增不减）。
    pub fn set_max_seq(&self, seq: u64) -> Result<()> {
        let conn = self.conn.lock().unwrap();
        conn.execute(
            "INSERT INTO meta (k, v) VALUES ('max_seq', ?1)
             ON CONFLICT(k) DO UPDATE SET v = CASE
                 WHEN CAST(excluded.v AS INTEGER) > CAST(v AS INTEGER) THEN excluded.v
                 ELSE v
             END",
            params![seq.to_string()],
        )
        .context("写 max_seq 失败")?;
        Ok(())
    }

    /// 插入或更新一个 Worker。
    pub fn save_worker(&self, w: &WorkerRow) -> Result<()> {
        let state = serde_json::to_value(w.state).context("序列化 Worker 状态失败")?;
        let state = state.as_str().unwrap_or("failed").to_string();
        let queue = serde_json::to_string(&w.queue).context("序列化待发消息失败")?;
        let conn = self.conn.lock().unwrap();
        conn.execute(
            "INSERT INTO workers (id, agent, cwd, title, state, session_id, queue, needs_reload, detail)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)
             ON CONFLICT(id) DO UPDATE SET
                 agent = excluded.agent, cwd = excluded.cwd, title = excluded.title,
                 state = excluded.state, session_id = excluded.session_id,
                 queue = excluded.queue, needs_reload = excluded.needs_reload,
                 detail = excluded.detail",
            params![
                w.id,
                w.agent,
                w.cwd,
                w.title,
                state,
                w.session_id,
                queue,
                if w.needs_reload { 1i64 } else { 0i64 },
                w.detail
            ],
        )
        .context("保存 Worker 失败")?;
        Ok(())
    }

    /// 取出所有 Worker（顺序按 id，保证状态重发稳定）。
    pub fn load_workers(&self) -> Result<Vec<WorkerRow>> {
        let conn = self.conn.lock().unwrap();
        let mut stmt = conn
            .prepare(
                "SELECT id, agent, cwd, title, state, session_id, queue, needs_reload, detail
                 FROM workers ORDER BY id",
            )
            .context("查询 Worker 失败")?;
        let rows = stmt
            .query_map([], |r| {
                let state: String = r.get(4)?;
                let queue: String = r.get(6)?;
                Ok(WorkerRow {
                    id: r.get(0)?,
                    agent: r.get(1)?,
                    cwd: r.get(2)?,
                    title: r.get(3)?,
                    state: serde_json::from_str(&format!("\"{state}\"")).unwrap_or(WorkerState::Failed),
                    session_id: r.get(5)?,
                    queue: serde_json::from_str(&queue).unwrap_or_default(),
                    needs_reload: r.get::<_, i64>(7)? != 0,
                    detail: r.get(8)?,
                })
            })
            .context("读取 Worker 失败")?;
        let mut out = Vec::new();
        for row in rows {
            out.push(row.context("读取 Worker 行失败")?);
        }
        Ok(out)
    }

    /// 取一个 Worker（不存在返回 None）。
    pub fn load_worker(&self, id: &str) -> Result<Option<WorkerRow>> {
        Ok(self.load_workers()?.into_iter().find(|w| w.id == id))
    }

    /// 分配下一个事件序号 `n`（持久化自增，跨重启连续）。
    pub fn next_event_n(&self, worker: &str) -> Result<u64> {
        let conn = self.conn.lock().unwrap();
        let n: i64 = conn
            .query_row(
                "UPDATE workers SET next_n = next_n + 1 WHERE id = ?1 RETURNING next_n",
                params![worker],
                |r| r.get(0),
            )
            .context("分配事件序号失败")?;
        Ok(n as u64)
    }

    /// 分配下一个块序号 `<k>`（持久化自增）。
    pub fn next_block_k(&self, worker: &str) -> Result<u64> {
        let conn = self.conn.lock().unwrap();
        let k: i64 = conn
            .query_row(
                "UPDATE workers SET next_k = next_k + 1 WHERE id = ?1 RETURNING next_k",
                params![worker],
                |r| r.get(0),
            )
            .context("分配块序号失败")?;
        Ok(k as u64)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 发件箱 id 必须单调递增且删除后不重用（幂等依赖它），max_seq 持久化。
    #[test]
    fn outbox_ids_and_seq_persist() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("daemon.db");
        {
            let store = Store::open(&path).unwrap();
            let a = store.enqueue_out(&serde_json::json!({"type":"device.info"})).unwrap();
            let b = store.enqueue_out(&serde_json::json!({"type":"worker.state"})).unwrap();
            assert_eq!((a, b), (1, 2));
            store.remove_out(a).unwrap();
            let pending = store.pending_out(0, 10).unwrap();
            assert_eq!(pending.len(), 1);
            assert_eq!(pending[0].0, 2);
            assert!(store.pending_out(2, 10).unwrap().is_empty());
            store.set_max_seq(7).unwrap();
            store.set_max_seq(3).unwrap();
            store.set_max_seq(12).unwrap();
            store.set_max_seq(9).unwrap();
            assert_eq!(store.max_seq().unwrap(), 12);
        }
        // 重开数据库：id 不回到 1，max_seq 还在。
        let store = Store::open(&path).unwrap();
        let c = store.enqueue_out(&serde_json::json!({"type":"device.info"})).unwrap();
        assert_eq!(c, 3);
        assert_eq!(store.max_seq().unwrap(), 12);
    }

    /// 本地库被删（计数从 1 重来）而 relay 记着更大的 last_id：未确认帧必须挪到 last_id 之后，后续分配接着走。
    #[test]
    fn rebase_moves_outbox_past_relay_last_id() {
        let dir = tempfile::tempdir().unwrap();
        let store = Store::open(&dir.path().join("daemon.db")).unwrap();
        store.enqueue_out(&serde_json::json!({"type":"a"})).unwrap();
        store.enqueue_out(&serde_json::json!({"type":"b"})).unwrap();
        store.rebase_outbox(2).unwrap();
        assert_eq!(store.pending_out(0, 10).unwrap().iter().map(|r| r.0).collect::<Vec<_>>(), vec![1, 2]);

        store.rebase_outbox(40).unwrap();
        let pending = store.pending_out(0, 10).unwrap();
        assert_eq!(pending.iter().map(|r| r.0).collect::<Vec<_>>(), vec![41, 42]);
        assert!(pending[0].1.contains("\"a\""));
        assert_eq!(store.enqueue_out(&serde_json::json!({"type":"c"})).unwrap(), 43);
    }

    /// Worker 行、事件序号与块序号都要跨重启保留。
    #[test]
    fn worker_counters_survive_reopen() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("daemon.db");
        let row = WorkerRow {
            id: "w_1".into(),
            agent: "omp".into(),
            cwd: "/tmp".into(),
            title: "测试".into(),
            state: WorkerState::Running,
            session_id: Some("s1".into()),
            queue: vec!["排队的一句".into()],
            needs_reload: false,
            detail: Some("上次失败的原因".into()),
        };
        {
            let store = Store::open(&path).unwrap();
            store.save_worker(&row).unwrap();
            assert_eq!(store.next_event_n("w_1").unwrap(), 1);
            assert_eq!(store.next_event_n("w_1").unwrap(), 2);
            assert_eq!(store.next_block_k("w_1").unwrap(), 1);
        }
        let store = Store::open(&path).unwrap();
        let loaded = store.load_worker("w_1").unwrap().unwrap();
        assert_eq!(loaded.state, WorkerState::Running);
        assert_eq!(loaded.session_id.as_deref(), Some("s1"));
        assert_eq!(loaded.queue, vec!["排队的一句".to_string()]);
        assert_eq!(loaded.detail.as_deref(), Some("上次失败的原因"));
        assert_eq!(store.next_event_n("w_1").unwrap(), 3);
        assert_eq!(store.next_block_k("w_1").unwrap(), 2);
    }
}
