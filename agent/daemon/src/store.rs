//! SQLite 持久化：发件箱（outbox）、已处理的最大 seq、Worker 状态与计数器、信任状态、待配对 offer。
//!
//! 发件箱的 `id` 用 `AUTOINCREMENT`，即协议要求的“发送方自增 id（持久化）”。
//! 发件箱里存的是**明文**业务消息：`id` 进 AAD，hello 要求重新编号时必须在发送前重新加密，
//! 所以加密推迟到真正写出帧的那一刻（见 `relay`）。

use std::path::Path;
use std::sync::Mutex;

use anyhow::{Context, Result};
use nion_agent_protocol::crypto::RosterPayload;
use nion_agent_protocol::{Origin, Policy, ScheduleInfo, WorkerState};
use rusqlite::{params, Connection, OptionalExtension};

/// 信任状态：设备只认这一个 user（协议 §5）。
#[derive(Debug, Clone, PartialEq)]
pub struct Trust {
    /// 手机 principal id（`u_…`）。
    pub user_id: String,
    /// 手机的 box 公钥（b64url）；会话密钥由它和本机 box 私钥推出。
    pub user_box_pub: String,
}

/// 当前打印在二维码里的那次配对 offer；常驻服务收到 `pair.confirm` 时拿它核对。
#[derive(Debug, Clone, PartialEq)]
pub struct PendingPair {
    pub pair_id: String,
    /// base64url 的 32 字节，只出现在二维码里，不发给 relay。
    pub pair_secret: String,
    /// Unix 毫秒。
    pub expires_at: i64,
}

/// 一个 Worker 在磁盘上的状态。
#[derive(Debug, Clone)]
pub struct WorkerRow {
    /// 手机生成的 `w_<uuid>`。
    pub id: String,
    /// agent 标识（注册表 id 或内置补充表 id）。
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
    /// 经 `agent.ask` 开的 Worker 才有：来源设备与来源 Worker（§7.6）。
    pub origin: Option<Origin>,
    /// 定时任务开的 Worker 才有：那条任务的 id（§7.9）。
    pub schedule: Option<String>,
    /// 刚经 `worker.attach` 挂上、还没 load 过：load 时把 agent 重放的历史转成事件（§7.8）。
    pub replay: bool,
    /// 父 Worker id；顶层为 None（§7.10）。
    pub parent: Option<String>,
    /// 父 Worker 所在设备 id；顶层为 None。
    pub parent_device: Option<String>,
    /// 层级 0 / 1 / 2。
    pub depth: u32,
    /// false = 一次性：本轮结果交回后自动归档。
    pub keep: bool,
    /// 同设备同父级内的顺序，小的在前。
    pub sort: i64,
    /// 归档时间（Unix 毫秒）；未归档为 None。
    pub archived_at: Option<i64>,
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
                 to_id TEXT,
                 payload TEXT NOT NULL
             );
             CREATE TABLE IF NOT EXISTS meta (k TEXT PRIMARY KEY, v TEXT NOT NULL);
             CREATE TABLE IF NOT EXISTS trust (
                 slot INTEGER PRIMARY KEY CHECK (slot = 1),
                 user_id TEXT NOT NULL,
                 user_box_pub TEXT NOT NULL
             );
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
                 detail TEXT,
                 origin TEXT,
                 schedule TEXT,
                 replay INTEGER NOT NULL DEFAULT 0,
                 parent TEXT,
                 parent_device TEXT,
                 depth INTEGER NOT NULL DEFAULT 0,
                 keep INTEGER NOT NULL DEFAULT 1,
                 sort INTEGER NOT NULL DEFAULT 0,
                 archived_at INTEGER
             );
             CREATE TABLE IF NOT EXISTS schedules (
                 id TEXT PRIMARY KEY,
                 body TEXT NOT NULL,
                 next_run INTEGER,
                 last_run INTEGER,
                 last_worker TEXT,
                 last_error TEXT
             );",
        )
        .context("初始化数据库失败")?;
        // 旧库升级：`outbox` 后来才有收件人、`workers` 后来才有 origin / schedule / replay。SQLite 的
        // ADD COLUMN 不能重复执行，重跑时报的正是 duplicate column name。
        for ddl in [
            "ALTER TABLE outbox ADD COLUMN to_id TEXT",
            "ALTER TABLE workers ADD COLUMN origin TEXT",
            "ALTER TABLE workers ADD COLUMN schedule TEXT",
            "ALTER TABLE workers ADD COLUMN replay INTEGER NOT NULL DEFAULT 0",
            // 层级 / 排序 / 归档（§7.10）：老库只补列，不迁移旧状态。
            "ALTER TABLE workers ADD COLUMN parent TEXT",
            "ALTER TABLE workers ADD COLUMN parent_device TEXT",
            "ALTER TABLE workers ADD COLUMN depth INTEGER NOT NULL DEFAULT 0",
            "ALTER TABLE workers ADD COLUMN keep INTEGER NOT NULL DEFAULT 1",
            "ALTER TABLE workers ADD COLUMN sort INTEGER NOT NULL DEFAULT 0",
            "ALTER TABLE workers ADD COLUMN archived_at INTEGER",
        ] {
            if let Err(e) = conn.execute(ddl, []) {
                if !e.to_string().contains("duplicate column name") {
                    return Err(e).context("升级数据库表结构失败");
                }
            }
        }
        Ok(Self { conn: Mutex::new(conn) })
    }

    /// 读信任状态（只有一份）；未配对返回 `None`。
    pub fn trust(&self) -> Result<Option<Trust>> {
        let conn = self.conn.lock().unwrap();
        conn.query_row("SELECT user_id, user_box_pub FROM trust WHERE slot = 1", [], |r| {
            Ok(Trust { user_id: r.get(0)?, user_box_pub: r.get(1)? })
        })
        .optional()
        .context("读取信任状态失败")
    }

    /// 写入信任状态（重新配对直接替换）。名单是上一个手机签的，一并清掉（§7.6）。
    pub fn set_trust(&self, trust: &Trust) -> Result<()> {
        let conn = self.conn.lock().unwrap();
        conn.execute("DELETE FROM trust", []).context("清除旧信任状态失败")?;
        conn.execute("DELETE FROM meta WHERE k = 'roster'", []).context("清除设备名单失败")?;
        conn.execute(
            "INSERT INTO trust (slot, user_id, user_box_pub) VALUES (1, ?1, ?2)",
            params![trust.user_id, trust.user_box_pub],
        )
        .context("写入信任状态失败")?;
        Ok(())
    }

    /// 清掉信任状态，回到未配对；设备策略也一起回到默认值（新配对设备从 `roots + ask` 开始）。
    pub fn clear_trust(&self) -> Result<()> {
        let conn = self.conn.lock().unwrap();
        conn.execute("DELETE FROM trust", []).context("清除信任状态失败")?;
        conn.execute("DELETE FROM meta WHERE k IN ('policy', 'roster')", [])
            .context("清除设备策略与名单失败")?;
        Ok(())
    }

    /// 读设备权限（§7.5）；没设置过（新配对设备）返回默认值 `roots + ask`。
    pub fn policy(&self) -> Result<Policy> {
        match self.meta("policy")? {
            Some(text) => serde_json::from_str(&text).context("解析设备策略失败"),
            None => Ok(Policy::default()),
        }
    }

    /// 写设备权限：只存本地数据库，不写 `config.toml`（协议 §7.5）。
    pub fn set_policy(&self, p: &Policy) -> Result<()> {
        let text = serde_json::to_string(p).context("序列化设备策略失败")?;
        self.set_meta("policy", &text)
    }

    /// 读现在的设备名单（§7.6）；还没收到过就是 None。
    pub fn roster(&self) -> Result<Option<RosterPayload>> {
        let Some(text) = self.meta("roster")? else { return Ok(None) };
        serde_json::from_str(&text).map(Some).context("解析设备名单失败")
    }

    /// 整体替换设备名单（调用方已验过签名与签发时间）。
    pub fn set_roster(&self, roster: &RosterPayload) -> Result<()> {
        let text = serde_json::to_string(roster).context("序列化设备名单失败")?;
        self.set_meta("roster", &text)
    }

    /// 读当前待配对的 offer。
    pub fn pending_pair(&self) -> Result<Option<PendingPair>> {
        let Some(text) = self.meta("pending_pair")? else { return Ok(None) };
        let value: serde_json::Value = serde_json::from_str(&text).context("解析 pending_pair 失败")?;
        Ok(Some(PendingPair {
            pair_id: string_field(&value, "pair_id")?,
            pair_secret: string_field(&value, "pair_secret")?,
            expires_at: value
                .get("expires_at")
                .and_then(serde_json::Value::as_i64)
                .context("pending_pair 缺 expires_at")?,
        }))
    }

    /// 记住这次 offer（刷新二维码时直接覆盖）。
    pub fn set_pending_pair(&self, pair: &PendingPair) -> Result<()> {
        let value = serde_json::json!({
            "pair_id": pair.pair_id,
            "pair_secret": pair.pair_secret,
            "expires_at": pair.expires_at,
        });
        self.set_meta("pending_pair", &serde_json::to_string(&value)?)
    }

    /// 配对完成（或被新 offer 取代）后清掉 offer。
    pub fn clear_pending_pair(&self) -> Result<()> {
        let conn = self.conn.lock().unwrap();
        conn.execute("DELETE FROM meta WHERE k = 'pending_pair'", [])
            .context("清除 pending_pair 失败")?;
        Ok(())
    }

    /// 常驻服务的心跳时刻（Unix 毫秒，0 表示从没跑过）。
    pub fn beat(&self) -> Result<i64> {
        Ok(self.meta("beat")?.and_then(|v| v.parse().ok()).unwrap_or(0))
    }

    /// 记一次心跳。`pair` 靠它判断常驻服务在不在跑。
    pub fn set_beat(&self, at: i64) -> Result<()> {
        self.set_meta("beat", &at.to_string())
    }

    /// 把一条发给 `to`（信任的 user 或名单里的设备）的业务消息写进发件箱，返回它的 `id`。
    pub fn enqueue_out(&self, to: &str, msg: &serde_json::Value) -> Result<u64> {
        let payload = serde_json::to_string(msg).context("序列化业务消息失败")?;
        let conn = self.conn.lock().unwrap();
        conn.execute("INSERT INTO outbox (to_id, payload) VALUES (?1, ?2)", params![to, payload])
            .context("写发件箱失败")?;
        Ok(conn.last_insert_rowid() as u64)
    }

    /// 清空发件箱（对象没了：解绑、被删除）。已分配的 id 不回退，继续单调递增。
    pub fn clear_outbox(&self) -> Result<()> {
        let conn = self.conn.lock().unwrap();
        conn.execute("DELETE FROM outbox", []).context("清空发件箱失败")?;
        Ok(())
    }

    /// relay 已接受的最大 id 超过本地分配过的最大 id（本地库被清过）时，把未确认帧按原顺序重新编号到
    /// `last_id` 之后，并把自增计数推到新的最大值；否则什么都不做。见协议 §6.3。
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
        let rows: Vec<(Option<String>, String)> = {
            let mut stmt = tx.prepare("SELECT to_id, payload FROM outbox ORDER BY id").context("查询发件箱失败")?;
            let rows = stmt
                .query_map([], |r| Ok((r.get::<_, Option<String>>(0)?, r.get::<_, String>(1)?)))
                .context("读取发件箱失败")?;
            rows.collect::<rusqlite::Result<_>>().context("读取发件箱行失败")?
        };
        tx.execute("DELETE FROM outbox", []).context("清空发件箱失败")?;
        for (i, (to, payload)) in rows.iter().enumerate() {
            tx.execute(
                "INSERT INTO outbox (id, to_id, payload) VALUES (?1, ?2, ?3)",
                params![last_id as i64 + 1 + i as i64, to, payload],
            )
            .context("重写发件箱失败")?;
        }
        tx.execute("DELETE FROM sqlite_sequence WHERE name = 'outbox'", []).context("重置发件箱计数失败")?;
        tx.execute(
            "INSERT INTO sqlite_sequence (name, seq) VALUES ('outbox', ?1)",
            params![last_id as i64 + rows.len() as i64],
        )
        .context("推进发件箱计数失败")?;
        tx.commit().context("提交发件箱重编号失败")?;
        Ok(())
    }

    /// 取 `id > after_id` 的未确认帧，按 id 升序；`None` 收件人是旧版本留下的“发给 user”。
    pub fn pending_out(&self, after_id: u64, limit: usize) -> Result<Vec<(u64, Option<String>, String)>> {
        let conn = self.conn.lock().unwrap();
        let mut stmt = conn
            .prepare("SELECT id, to_id, payload FROM outbox WHERE id > ?1 ORDER BY id LIMIT ?2")
            .context("查询发件箱失败")?;
        let rows = stmt
            .query_map(params![after_id as i64, limit as i64], |r| {
                Ok((r.get::<_, i64>(0)? as u64, r.get::<_, Option<String>>(1)?, r.get::<_, String>(2)?))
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
        Ok(self.meta("max_seq")?.and_then(|v| v.parse().ok()).unwrap_or(0))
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
        // origin 没有时存 NULL，读回来直接是 None（不用再解析 "null"）。
        let origin = match &w.origin {
            Some(origin) => Some(serde_json::to_string(origin).context("序列化 Worker 来源失败")?),
            None => None,
        };
        let conn = self.conn.lock().unwrap();
        conn.execute(
            "INSERT INTO workers (id, agent, cwd, title, state, session_id, queue, needs_reload, detail, origin,
                                  schedule, replay, parent, parent_device, depth, keep, sort, archived_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13, ?14, ?15, ?16, ?17, ?18)
             ON CONFLICT(id) DO UPDATE SET
                 agent = excluded.agent, cwd = excluded.cwd, title = excluded.title,
                 state = excluded.state, session_id = excluded.session_id,
                 queue = excluded.queue, needs_reload = excluded.needs_reload,
                 detail = excluded.detail, origin = excluded.origin,
                 schedule = excluded.schedule, replay = excluded.replay,
                 parent = excluded.parent, parent_device = excluded.parent_device,
                 depth = excluded.depth, keep = excluded.keep, sort = excluded.sort,
                 archived_at = excluded.archived_at",
            params![
                w.id,
                w.agent,
                w.cwd,
                w.title,
                state,
                w.session_id,
                queue,
                if w.needs_reload { 1i64 } else { 0i64 },
                w.detail,
                origin,
                w.schedule,
                w.replay as i64,
                w.parent,
                w.parent_device,
                w.depth as i64,
                w.keep as i64,
                w.sort,
                w.archived_at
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
                "SELECT id, agent, cwd, title, state, session_id, queue, needs_reload, detail, origin,
                        schedule, replay, parent, parent_device, depth, keep, sort, archived_at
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
                    origin: r.get::<_, Option<String>>(9)?.and_then(|text| serde_json::from_str(&text).ok()),
                    schedule: r.get(10)?,
                    replay: r.get::<_, i64>(11)? != 0,
                    parent: r.get(12)?,
                    parent_device: r.get(13)?,
                    depth: r.get::<_, i64>(14)? as u32,
                    keep: r.get::<_, i64>(15)? != 0,
                    sort: r.get(16)?,
                    archived_at: r.get(17)?,
                })
            })
            .context("读取 Worker 失败")?;
        let mut out = Vec::new();
        for row in rows {
            out.push(row.context("读取 Worker 行失败")?);
        }
        Ok(out)
    }

    /// 取本机上挂在 `id` 下面的全部子孙，深的先（归档 / 删除都按这个顺序处理）。
    /// 只沿 `parent` 链走，跨设备的子孙不在这台机器的库里。
    pub fn descendants(&self, id: &str) -> Result<Vec<String>> {
        let rows = self.load_workers()?;
        let mut children: std::collections::HashMap<&str, Vec<&str>> = std::collections::HashMap::new();
        for row in &rows {
            if let Some(parent) = row.parent.as_deref() {
                children.entry(parent).or_default().push(row.id.as_str());
            }
        }
        let mut out = Vec::new();
        collect_descendants(&children, id, &mut out);
        Ok(out)
    }

    /// 删掉一个 Worker 行（事件序号、待发队列都在这一行里，跟着一起没）。
    pub fn delete_worker(&self, id: &str) -> Result<()> {
        let conn = self.conn.lock().unwrap();
        conn.execute("DELETE FROM workers WHERE id = ?1", params![id]).context("删除 Worker 失败")?;
        Ok(())
    }

    /// 同级末尾的 `sort`：这个父级下现有的最大值 + 10（新 Worker 排在同级最后）。
    pub fn next_sort(&self, parent: Option<&str>) -> Result<i64> {
        let rows = self.load_workers()?;
        let max = rows
            .iter()
            .filter(|w| w.parent.as_deref() == parent)
            .map(|w| w.sort)
            .max()
            .unwrap_or(0);
        Ok(max + 10)
    }

    /// 按给定顺序重写同一父级下的 `sort`（0, 10, 20 …）；没列出的同级排后面，相对顺序不变。
    /// 调用方已经校验过 `ids` 全是这个父级的本级 Worker。
    pub fn reorder(&self, parent: Option<&str>, ids: &[String]) -> Result<()> {
        let rows = self.load_workers()?;
        // 同级现有顺序：先按 sort，再按 id，保证结果稳定。
        let mut siblings: Vec<(String, i64)> = rows
            .into_iter()
            .filter(|w| w.parent.as_deref() == parent)
            .map(|w| (w.id, w.sort))
            .collect();
        siblings.sort_by(|a, b| a.1.cmp(&b.1).then_with(|| a.0.cmp(&b.0)));
        let mut order: Vec<String> = ids.iter().filter(|id| siblings.iter().any(|(s, _)| s == *id)).cloned().collect();
        for (id, _) in siblings {
            if !order.contains(&id) {
                order.push(id);
            }
        }
        let conn = self.conn.lock().unwrap();
        let tx = conn.unchecked_transaction().context("开启重排事务失败")?;
        for (i, id) in order.iter().enumerate() {
            tx.execute(
                "UPDATE workers SET sort = ?1 WHERE id = ?2",
                params![(i as i64) * 10, id],
            )
            .context("写 Worker 顺序失败")?;
        }
        tx.commit().context("提交 Worker 重排失败")?;
        Ok(())
    }

    /// 插入或整体替换一条定时任务（含运行情况）。
    pub fn save_schedule(&self, s: &ScheduleInfo) -> Result<()> {
        let body = serde_json::to_string(&s.schedule).context("序列化定时任务失败")?;
        let conn = self.conn.lock().unwrap();
        conn.execute(
            "INSERT INTO schedules (id, body, next_run, last_run, last_worker, last_error)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6)
             ON CONFLICT(id) DO UPDATE SET
                 body = excluded.body, next_run = excluded.next_run, last_run = excluded.last_run,
                 last_worker = excluded.last_worker, last_error = excluded.last_error",
            params![s.schedule.id, body, s.next_run, s.last_run, s.last_worker, s.last_error],
        )
        .context("保存定时任务失败")?;
        Ok(())
    }

    /// 全部定时任务，按 id 排序（`schedule.list` 的顺序）。
    pub fn load_schedules(&self) -> Result<Vec<ScheduleInfo>> {
        let conn = self.conn.lock().unwrap();
        let mut stmt = conn
            .prepare("SELECT body, next_run, last_run, last_worker, last_error FROM schedules ORDER BY id")
            .context("查询定时任务失败")?;
        let rows = stmt
            .query_map([], |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, Option<i64>>(1)?,
                    r.get::<_, Option<i64>>(2)?,
                    r.get::<_, Option<String>>(3)?,
                    r.get::<_, Option<String>>(4)?,
                ))
            })
            .context("读取定时任务失败")?;
        let mut out = Vec::new();
        for row in rows {
            let (body, next_run, last_run, last_worker, last_error) = row.context("读取定时任务行失败")?;
            let schedule = serde_json::from_str(&body).context("解析定时任务失败")?;
            out.push(ScheduleInfo { schedule, next_run, last_run, last_worker, last_error });
        }
        Ok(out)
    }

    /// 删一条定时任务；返回是否真的删到了。
    pub fn delete_schedule(&self, id: &str) -> Result<bool> {
        let conn = self.conn.lock().unwrap();
        let n = conn.execute("DELETE FROM schedules WHERE id = ?1", params![id]).context("删除定时任务失败")?;
        Ok(n > 0)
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

    /// 读一个 meta 字符串。
    fn meta(&self, key: &str) -> Result<Option<String>> {
        let conn = self.conn.lock().unwrap();
        conn.query_row("SELECT v FROM meta WHERE k = ?1", params![key], |r| r.get(0))
            .optional()
            .context("读取 meta 失败")
    }

    /// 写一个 meta 字符串。
    fn set_meta(&self, key: &str, value: &str) -> Result<()> {
        let conn = self.conn.lock().unwrap();
        conn.execute(
            "INSERT INTO meta (k, v) VALUES (?1, ?2)
             ON CONFLICT(k) DO UPDATE SET v = excluded.v",
            params![key, value],
        )
        .context("写 meta 失败")?;
        Ok(())
    }
}

/// 递归收集子孙（后序：先把子树走完再把自己放进结果，所以深的在前）。
fn collect_descendants(
    children: &std::collections::HashMap<&str, Vec<&str>>,
    id: &str,
    out: &mut Vec<String>,
) {
    if let Some(list) = children.get(id) {
        for child in list {
            collect_descendants(children, child, out);
            out.push(child.to_string());
        }
    }
}

/// 取 JSON 里的字符串字段。
fn string_field(value: &serde_json::Value, key: &str) -> Result<String> {
    value
        .get(key)
        .and_then(serde_json::Value::as_str)
        .map(str::to_string)
        .with_context(|| format!("pending_pair 缺 {key}"))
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
            let a = store.enqueue_out("u_test", &serde_json::json!({"type":"device.info"})).unwrap();
            let b = store.enqueue_out("u_test", &serde_json::json!({"type":"worker.state"})).unwrap();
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
        let c = store.enqueue_out("u_test", &serde_json::json!({"type":"device.info"})).unwrap();
        assert_eq!(c, 3);
        assert_eq!(store.max_seq().unwrap(), 12);
    }

    /// 本地库被删（计数从 1 重来）而 relay 记着更大的 last_id：未确认帧必须挪到 last_id 之后，后续分配接着走。
    #[test]
    fn rebase_moves_outbox_past_relay_last_id() {
        let dir = tempfile::tempdir().unwrap();
        let store = Store::open(&dir.path().join("daemon.db")).unwrap();
        store.enqueue_out("u_test", &serde_json::json!({"type":"a"})).unwrap();
        store.enqueue_out("u_test", &serde_json::json!({"type":"b"})).unwrap();
        store.rebase_outbox(2).unwrap();
        assert_eq!(store.pending_out(0, 10).unwrap().iter().map(|r| r.0).collect::<Vec<_>>(), vec![1, 2]);

        store.rebase_outbox(40).unwrap();
        let pending = store.pending_out(0, 10).unwrap();
        assert_eq!(pending.iter().map(|r| r.0).collect::<Vec<_>>(), vec![41, 42]);
        assert!(pending[0].2.contains("\"a\""));
        assert_eq!(store.enqueue_out("u_test", &serde_json::json!({"type":"c"})).unwrap(), 43);
    }

    /// 信任状态只有一份：重新配对直接替换，清掉后回到未配对；要跨重启保留。
    #[test]
    fn trust_holds_exactly_one_user() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("daemon.db");
        {
            let store = Store::open(&path).unwrap();
            assert!(store.trust().unwrap().is_none());
            store
                .set_trust(&Trust { user_id: "u_old".into(), user_box_pub: "OLD".into() })
                .unwrap();
            store
                .set_trust(&Trust { user_id: "u_new".into(), user_box_pub: "NEW".into() })
                .unwrap();
            let rows: i64 = store
                .conn
                .lock()
                .unwrap()
                .query_row("SELECT COUNT(*) FROM trust", [], |r| r.get(0))
                .unwrap();
            assert_eq!(rows, 1, "信任状态不能攒出多行");
            assert_eq!(store.trust().unwrap().unwrap().user_id, "u_new");
        }
        let store = Store::open(&path).unwrap();
        assert_eq!(store.trust().unwrap().unwrap().user_box_pub, "NEW");
        store.clear_trust().unwrap();
        assert!(store.trust().unwrap().is_none());
    }

    /// 待配对 offer 写完能被常驻服务读到，清掉后读到 None；心跳 0 表示从没跑过。
    #[test]
    fn pending_pair_roundtrip() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("daemon.db");
        {
            let store = Store::open(&path).unwrap();
            assert!(store.pending_pair().unwrap().is_none());
            assert_eq!(store.beat().unwrap(), 0);
            store.set_beat(1_763_750_000_000).unwrap();
            store
                .set_pending_pair(&PendingPair {
                    pair_id: "p_abc".into(),
                    pair_secret: "SECRET".into(),
                    expires_at: 1_763_750_600_000,
                })
                .unwrap();
        }
        let store = Store::open(&path).unwrap();
        let pending = store.pending_pair().unwrap().unwrap();
        assert_eq!(pending.pair_id, "p_abc");
        assert_eq!(pending.pair_secret, "SECRET");
        assert_eq!(pending.expires_at, 1_763_750_600_000);
        assert_eq!(store.beat().unwrap(), 1_763_750_000_000);
        store.clear_pending_pair().unwrap();
        assert!(store.pending_pair().unwrap().is_none());
    }

    /// 清空发件箱后 id 不回退（relay 按 id 幂等，重用会让新帧被当成旧帧）。
    #[test]
    fn clear_outbox_keeps_ids_monotonic() {
        let dir = tempfile::tempdir().unwrap();
        let store = Store::open(&dir.path().join("daemon.db")).unwrap();
        store.enqueue_out("u_test", &serde_json::json!({"type":"a"})).unwrap();
        store.clear_outbox().unwrap();
        assert!(store.pending_out(0, 10).unwrap().is_empty());
        assert_eq!(store.enqueue_out("u_test", &serde_json::json!({"type":"b"})).unwrap(), 2);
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
            origin: Some(Origin { device: "d_peer".into(), worker: "w_peer".into() }),
            schedule: None,
            replay: false,
            parent: None,
            parent_device: None,
            depth: 0,
            keep: true,
            sort: 0,
            archived_at: None,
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
        assert_eq!(loaded.origin, Some(Origin { device: "d_peer".into(), worker: "w_peer".into() }));
        assert_eq!(store.next_event_n("w_1").unwrap(), 3);
        assert_eq!(store.next_block_k("w_1").unwrap(), 2);
    }

    /// 子孙按 parent 链收集，深的先；同父级的 `sort` 重写只动本父级，未列出的排后面。
    #[test]
    fn descendants_sort_and_delete_respect_parent_chain() {
        let dir = tempfile::tempdir().unwrap();
        let store = Store::open(&dir.path().join("daemon.db")).unwrap();
        let row = |id: &str, parent: Option<&str>, depth: u32, sort: i64| WorkerRow {
            id: id.into(),
            agent: "omp".into(),
            cwd: "/tmp".into(),
            title: id.into(),
            state: WorkerState::Idle,
            session_id: None,
            queue: Vec::new(),
            needs_reload: false,
            detail: None,
            origin: None,
            schedule: None,
            replay: false,
            parent: parent.map(str::to_string),
            parent_device: parent.map(|_| "d_self".to_string()),
            depth,
            keep: true,
            sort,
            archived_at: None,
        };
        for r in [
            row("w_root", None, 0, 0),
            row("w_a", Some("w_root"), 1, 0),
            row("w_b", Some("w_root"), 1, 10),
            row("w_a1", Some("w_a"), 2, 0),
            row("w_other", None, 0, 10),
        ] {
            store.save_worker(&r).unwrap();
        }
        // 子孙深的先（孙在子前面）。
        assert_eq!(store.descendants("w_root").unwrap(), vec!["w_a1", "w_a", "w_b"]);
        assert!(store.descendants("w_a1").unwrap().is_empty());
        // 新 Worker 排在同级末尾：顶层最大 10、w_root 下最大 10。
        assert_eq!(store.next_sort(None).unwrap(), 20);
        assert_eq!(store.next_sort(Some("w_root")).unwrap(), 20);

        // 只重写 w_root 下面两个的顺序；没列出的（没有）不影响别的父级。
        store.reorder(Some("w_root"), &["w_b".into(), "w_a".into()]).unwrap();
        let sort_of = |id: &str| store.load_worker(id).unwrap().unwrap().sort;
        assert_eq!((sort_of("w_b"), sort_of("w_a")), (0, 10));
        assert_eq!(sort_of("w_root"), 0, "别的父级不该被动");

        // 未列出的同级排在列出的后面。
        store.reorder(Some("w_root"), &["w_a".into()]).unwrap();
        assert_eq!((sort_of("w_a"), sort_of("w_b")), (0, 10));

        // 删除只删这一行。
        store.delete_worker("w_a").unwrap();
        assert!(store.load_worker("w_a").unwrap().is_none());
        assert!(store.load_worker("w_b").unwrap().is_some());
        assert_eq!(store.descendants("w_root").unwrap(), vec!["w_b"]);
    }

    /// 设备名单整份替换、跨重启保留；重新配对（写信任）与解除配对都要清掉它。
    #[test]
    fn roster_survives_reopen_and_is_cleared_with_trust() {
        use nion_agent_protocol::crypto::{Identity, Role, RosterDevice, RosterPayload};

        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("daemon.db");
        let user = Identity::generate(Role::User);
        let device = Identity::generate(Role::Device);
        let roster = RosterPayload {
            v: 1,
            user: user.id(),
            user_sign_pub: user.sign_pub(),
            issued_at: 1_000,
            devices: vec![RosterDevice {
                id: device.id(),
                name: "mac".into(),
                os: "macos".into(),
                sign_pub: device.sign_pub(),
                box_pub: device.box_pub(),
                box_sig: device.box_sig(),
            }],
        };
        {
            let store = Store::open(&path).unwrap();
            assert!(store.roster().unwrap().is_none());
            store.set_roster(&roster).unwrap();
        }
        let store = Store::open(&path).unwrap();
        assert_eq!(store.roster().unwrap().unwrap(), roster);
        store
            .set_trust(&Trust { user_id: user.id(), user_box_pub: user.box_pub() })
            .unwrap();
        assert!(store.roster().unwrap().is_none(), "重新配对必须清掉上一个手机签的名单");
        store.set_roster(&roster).unwrap();
        store.clear_trust().unwrap();
        assert!(store.roster().unwrap().is_none(), "解除配对必须清掉名单");
    }

    /// 旧版本的库（outbox 没有收件人、workers 没有 origin）打开后要能用：旧帧按发给 user 处理。
    #[test]
    fn old_database_gains_recipient_and_origin_columns() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("daemon.db");
        {
            let conn = rusqlite::Connection::open(&path).unwrap();
            conn.execute_batch(
                "CREATE TABLE outbox (id INTEGER PRIMARY KEY AUTOINCREMENT, payload TEXT NOT NULL);
                 CREATE TABLE workers (
                     id TEXT PRIMARY KEY, agent TEXT NOT NULL, cwd TEXT NOT NULL, title TEXT NOT NULL,
                     state TEXT NOT NULL, session_id TEXT, next_n INTEGER NOT NULL DEFAULT 0,
                     next_k INTEGER NOT NULL DEFAULT 0, queue TEXT NOT NULL DEFAULT '[]',
                     needs_reload INTEGER NOT NULL DEFAULT 0, detail TEXT);",
            )
            .unwrap();
        }
        let store = Store::open(&path).unwrap();
        assert_eq!(
            store.enqueue_out("u_test", &serde_json::json!({ "type": "device.info" })).unwrap(),
            1
        );
        let pending = store.pending_out(0, 10).unwrap();
        assert_eq!(pending[0].1.as_deref(), Some("u_test"));
    }
}
