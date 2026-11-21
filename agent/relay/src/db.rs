//! relay 的 sqlite 持久层：设备、配对码、每个接收方的投递队列、每个发送方的已接受最大 id。
//!
//! 单进程单连接，所有操作都在 `Mutex<Connection>` 下同步执行（sqlite 本地写是微秒级，
//! 不值得为它引入连接池或 spawn_blocking）。调用方不得在 await 期间持有该锁。

use std::sync::{Mutex, MutexGuard};

use nion_agent_protocol::DeviceSummary;
use rusqlite::{params, Connection, OptionalExtension, Row};

/// 建表语句；带 `IF NOT EXISTS`，启动时执行一次即可。
const SCHEMA: &str = r#"
PRAGMA journal_mode = WAL;
PRAGMA synchronous = NORMAL;
PRAGMA busy_timeout = 5000;

CREATE TABLE IF NOT EXISTS devices (
    id         TEXT PRIMARY KEY,
    name       TEXT NOT NULL,
    os         TEXT NOT NULL,
    token_hash TEXT NOT NULL UNIQUE,
    approved   INTEGER NOT NULL DEFAULT 0,
    paired_at  INTEGER NOT NULL DEFAULT 0,
    last_seen  INTEGER,
    created_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS pair_codes (
    code       TEXT PRIMARY KEY,
    device_id  TEXT NOT NULL,
    expires_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS pair_codes_device ON pair_codes(device_id);

CREATE TABLE IF NOT EXISTS queue (
    recipient TEXT NOT NULL,
    seq       INTEGER NOT NULL,
    sender    TEXT NOT NULL,
    at        INTEGER NOT NULL,
    msg       TEXT NOT NULL,
    is_gap    INTEGER NOT NULL DEFAULT 0,
    dropped   INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (recipient, seq)
);

CREATE TABLE IF NOT EXISTS sender_state (
    sender TEXT PRIMARY KEY,
    max_id INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS recipient_state (
    recipient TEXT PRIMARY KEY,
    next_seq  INTEGER NOT NULL
);
"#;

/// 一条设备记录（含尚未批准的）。
#[derive(Debug, Clone, PartialEq)]
pub struct DeviceRow {
    pub id: String,
    pub name: String,
    pub os: String,
    pub token_hash: String,
    pub approved: bool,
    pub paired_at: i64,
    pub last_seen: Option<i64>,
}

impl DeviceRow {
    /// 转成 owner 看到的摘要；`online` 由在线连接表决定，不由 DB 决定。
    pub fn summary(&self, online: bool) -> DeviceSummary {
        DeviceSummary {
            id: self.id.clone(),
            name: self.name.clone(),
            os: self.os.clone(),
            online,
            last_seen: self.last_seen,
            paired_at: self.paired_at,
        }
    }

    /// 从查询结果列构造（列顺序：id,name,os,token_hash,approved,paired_at,last_seen）。
    fn from_row(row: &Row<'_>) -> rusqlite::Result<DeviceRow> {
        Ok(DeviceRow {
            id: row.get(0)?,
            name: row.get(1)?,
            os: row.get(2)?,
            token_hash: row.get(3)?,
            approved: row.get::<_, i64>(4)? != 0,
            paired_at: row.get(5)?,
            last_seen: row.get(6)?,
        })
    }
}

/// 配对码 claim 的结果。
pub enum Claim {
    /// 成功：返回已批准设备。
    Ok(DeviceRow),
    /// 没有这个码（从未存在或已被用过）。
    NotFound,
    /// 码存在但已过期。
    Expired,
}

/// 一次配对轮询看到的状态。
pub struct PairStatus {
    pub approved: bool,
    /// 配对码过期时间（Unix 毫秒）；没有码时是 0。
    pub expires_at: i64,
}

/// 队列里待投递的一行。
pub struct QueueRow {
    pub seq: u64,
    pub sender: String,
    pub at: i64,
    /// 业务消息 JSON；gap 行是 `{"type":"relay.gap","dropped":N}`。
    pub msg: serde_json::Value,
}

/// 发送结果：新入队，还是重复 id 被幂等吞掉。
pub enum SendOutcome {
    Enqueued,
    Duplicate,
}

/// relay 的 sqlite 句柄。
pub struct Db {
    conn: Mutex<Connection>,
}

impl Db {
    /// 打开（或创建）数据库并建表。
    pub fn open(path: &str) -> rusqlite::Result<Db> {
        let conn = Connection::open(path)?;
        conn.execute_batch(SCHEMA)?;
        Ok(Db { conn: Mutex::new(conn) })
    }

    /// 取连接锁；锁中毒说明之前有 panic，直接放弃（不写防御性恢复逻辑）。
    fn lock(&self) -> MutexGuard<'_, Connection> {
        self.conn.lock().expect("relay db mutex poisoned")
    }

    /// 写入新的一次配对：未批准设备 + 配对码。
    pub fn create_pairing(
        &self,
        device_id: &str,
        name: &str,
        os: &str,
        token_hash: &str,
        code: &str,
        expires_at: i64,
        now: i64,
    ) -> rusqlite::Result<()> {
        let mut conn = self.lock();
        let tx = conn.transaction()?;
        tx.execute(
            "INSERT INTO devices (id, name, os, token_hash, approved, paired_at, created_at)
             VALUES (?1, ?2, ?3, ?4, 0, 0, ?5)",
            params![device_id, name, os, token_hash, now],
        )?;
        tx.execute(
            "INSERT INTO pair_codes (code, device_id, expires_at) VALUES (?1, ?2, ?3)",
            params![code, device_id, expires_at],
        )?;
        tx.commit()
    }

    /// 按凭据哈希查设备（未批准的也能查到，用于 pair/wait）。
    pub fn device_by_token_hash(&self, hash: &str) -> rusqlite::Result<Option<DeviceRow>> {
        self.lock()
            .query_row(
                "SELECT id, name, os, token_hash, approved, paired_at, last_seen
                 FROM devices WHERE token_hash = ?1",
                params![hash],
                DeviceRow::from_row,
            )
            .optional()
    }

    /// 按设备 id 查设备。
    pub fn device_by_id(&self, id: &str) -> rusqlite::Result<Option<DeviceRow>> {
        self.lock()
            .query_row(
                "SELECT id, name, os, token_hash, approved, paired_at, last_seen
                 FROM devices WHERE id = ?1",
                params![id],
                DeviceRow::from_row,
            )
            .optional()
    }

    /// 查询配对状态；设备不存在返回 `None`。
    pub fn pair_status(&self, device_id: &str) -> rusqlite::Result<Option<PairStatus>> {
        self.lock()
            .query_row(
                "SELECT d.approved,
                        COALESCE((SELECT expires_at FROM pair_codes WHERE device_id = d.id), 0)
                 FROM devices d WHERE d.id = ?1",
                params![device_id],
                |row| {
                    Ok(PairStatus {
                        approved: row.get::<_, i64>(0)? != 0,
                        expires_at: row.get(1)?,
                    })
                },
            )
            .optional()
    }

    /// 用配对码批准设备；成功后设备立即可连 WS。
    pub fn claim_code(&self, code: &str, now: i64) -> rusqlite::Result<Claim> {
        let mut conn = self.lock();
        let tx = conn.transaction()?;
        let found: Option<(String, i64)> = tx
            .query_row(
                "SELECT device_id, expires_at FROM pair_codes WHERE code = ?1",
                params![code],
                |row| Ok((row.get(0)?, row.get(1)?)),
            )
            .optional()?;
        let Some((device_id, expires_at)) = found else {
            return Ok(Claim::NotFound);
        };
        if expires_at <= now {
            // 过期的码直接清掉，之后再 claim 就是 code_not_found。
            tx.execute("DELETE FROM pair_codes WHERE code = ?1", params![code])?;
            tx.commit()?;
            return Ok(Claim::Expired);
        }
        tx.execute(
            "UPDATE devices SET approved = 1, paired_at = ?2 WHERE id = ?1",
            params![device_id, now],
        )?;
        tx.execute("DELETE FROM pair_codes WHERE device_id = ?1", params![device_id])?;
        let device = tx.query_row(
            "SELECT id, name, os, token_hash, approved, paired_at, last_seen
             FROM devices WHERE id = ?1",
            params![device_id],
            DeviceRow::from_row,
        )?;
        tx.commit()?;
        Ok(Claim::Ok(device))
    }

    /// 列出所有已批准设备，按配对时间排序。
    pub fn list_devices(&self) -> rusqlite::Result<Vec<DeviceRow>> {
        let conn = self.lock();
        let mut stmt = conn.prepare(
            "SELECT id, name, os, token_hash, approved, paired_at, last_seen
             FROM devices WHERE approved = 1 ORDER BY paired_at, id",
        )?;
        let rows = stmt.query_map([], DeviceRow::from_row)?;
        rows.collect()
    }

    /// 删除设备及其配对码、队列、发送/接收进度；返回是否真的删掉了设备行。
    pub fn delete_device(&self, id: &str) -> rusqlite::Result<bool> {
        let mut conn = self.lock();
        let tx = conn.transaction()?;
        let removed = tx.execute("DELETE FROM devices WHERE id = ?1", params![id])? > 0;
        tx.execute("DELETE FROM pair_codes WHERE device_id = ?1", params![id])?;
        tx.execute("DELETE FROM queue WHERE recipient = ?1", params![id])?;
        tx.execute("DELETE FROM sender_state WHERE sender = ?1", params![id])?;
        tx.execute("DELETE FROM recipient_state WHERE recipient = ?1", params![id])?;
        tx.commit()?;
        Ok(removed)
    }

    /// 记录设备最后一次在线时间（连接/断开时写）。
    pub fn touch_device(&self, id: &str, at: i64) -> rusqlite::Result<()> {
        self.lock()
            .execute("UPDATE devices SET last_seen = ?2 WHERE id = ?1", params![id, at])?;
        Ok(())
    }

    /// relay 已接受的该发送方最大 id（没有记录时为 0），放进 hello 供客户端发现计数被重置。
    pub fn sender_max_id(&self, sender: &str) -> rusqlite::Result<u64> {
        let conn = self.lock();
        Ok(conn
            .query_row("SELECT max_id FROM sender_state WHERE sender = ?1", params![sender], |row| row.get::<_, i64>(0))
            .optional()?
            .unwrap_or(0) as u64)
    }

    /// 接受一条 `send`：同一事务内做 id 幂等判断 + 入队 + 记录已接受的最大 id。
    ///
    /// `id <= max_id` 说明这条之前已经处理过（重连重发），直接回 accepted 不重复入队。
    pub fn accept_send(
        &self,
        sender: &str,
        id: u64,
        to: &str,
        at: i64,
        msg: &serde_json::Value,
        queue_limit: usize,
    ) -> rusqlite::Result<SendOutcome> {
        assert!(queue_limit >= 2, "队列上限至少 2");
        let mut conn = self.lock();
        let tx = conn.transaction()?;
        let max_id: u64 = tx
            .query_row("SELECT max_id FROM sender_state WHERE sender = ?1", params![sender], |row| {
                row.get::<_, i64>(0)
            })
            .optional()?
            .unwrap_or(0) as u64;
        if id <= max_id {
            return Ok(SendOutcome::Duplicate);
        }
        enqueue(&tx, to, sender, at, msg, queue_limit)?;
        tx.execute(
            "INSERT INTO sender_state (sender, max_id) VALUES (?1, ?2)
             ON CONFLICT(sender) DO UPDATE SET max_id = excluded.max_id",
            params![sender, id as i64],
        )?;
        tx.commit()?;
        Ok(SendOutcome::Enqueued)
    }

    /// 读出接收方 `after_seq` 之后的待投递行，按 seq 升序。
    pub fn pending_rows(&self, recipient: &str, after_seq: u64) -> rusqlite::Result<Vec<QueueRow>> {
        let conn = self.lock();
        let mut stmt = conn.prepare(
            "SELECT seq, sender, at, msg, is_gap, dropped FROM queue
             WHERE recipient = ?1 AND seq > ?2 ORDER BY seq",
        )?;
        let rows = stmt.query_map(params![recipient, after_seq as i64], |row| {
            let is_gap: bool = row.get::<_, i64>(4)? != 0;
            let msg: String = row.get(3)?;
            let dropped: i64 = row.get(5)?;
            // gap 行的业务消息按协议现场拼，避免把 dropped 冗余进 JSON 列。
            let msg = if is_gap {
                serde_json::json!({"type": "relay.gap", "dropped": dropped})
            } else {
                serde_json::from_str(&msg).unwrap_or(serde_json::Value::Null)
            };
            Ok(QueueRow { seq: row.get::<_, i64>(0)? as u64, sender: row.get(1)?, at: row.get(2)?, msg })
        })?;
        rows.collect()
    }

    /// 累计确认：删掉 `seq` 及之前的所有待投递行。
    pub fn ack(&self, recipient: &str, seq: u64) -> rusqlite::Result<()> {
        self.lock().execute(
            "DELETE FROM queue WHERE recipient = ?1 AND seq <= ?2",
            params![recipient, seq as i64],
        )?;
        Ok(())
    }
}

/// 在给定事务里为 `recipient` 入队一条消息，返回分配的 seq。
///
/// 队列超限时丢最旧的若干条，并在新消息之前插入/合并一条 `relay.gap`，
/// 让接收方知道这段序号丢了东西。
fn enqueue(
    tx: &rusqlite::Transaction<'_>,
    recipient: &str,
    sender: &str,
    at: i64,
    msg: &serde_json::Value,
    queue_limit: usize,
) -> rusqlite::Result<u64> {
    tx.execute(
        "INSERT INTO recipient_state (recipient, next_seq) VALUES (?1, 1)
         ON CONFLICT(recipient) DO NOTHING",
        params![recipient],
    )?;
    let mut next_seq: i64 = tx.query_row(
        "SELECT next_seq FROM recipient_state WHERE recipient = ?1",
        params![recipient],
        |row| row.get(0),
    )?;
    let count: i64 =
        tx.query_row("SELECT COUNT(*) FROM queue WHERE recipient = ?1", params![recipient], |row| row.get(0))?;

    if count >= queue_limit as i64 {
        // 队尾是否已经是 gap 行：是就合并（不再占一个槽），否则要额外腾一个槽给它。
        let tail_is_gap: bool = tx
            .query_row(
                "SELECT is_gap FROM queue WHERE recipient = ?1 ORDER BY seq DESC LIMIT 1",
                params![recipient],
                |row| row.get::<_, i64>(0),
            )
            .map(|v| v != 0)
            .unwrap_or(false);
        let mut drop = count - queue_limit as i64 + 1;
        if !tail_is_gap {
            drop += 1;
        }
        // 统计要丢的行里真正的消息数（gap 行把自己记录的 dropped 带下来，保持计数准确）。
        let mut lost: i64 = 0;
        {
            let mut stmt =
                tx.prepare("SELECT is_gap, dropped FROM queue WHERE recipient = ?1 ORDER BY seq LIMIT ?2")?;
            let victims = stmt.query_map(params![recipient, drop], |row| {
                Ok((row.get::<_, i64>(0)? != 0, row.get::<_, i64>(1)?))
            })?;
            for victim in victims {
                let (is_gap, dropped) = victim?;
                lost += if is_gap { dropped } else { 1 };
            }
        }
        // 删掉最旧的 `drop` 行（先取出这些行的 seq）。
        let cutoff: i64 = tx.query_row(
            "SELECT seq FROM queue WHERE recipient = ?1 ORDER BY seq LIMIT 1 OFFSET ?2",
            params![recipient, drop - 1],
            |row| row.get(0),
        )?;
        tx.execute(
            "DELETE FROM queue WHERE recipient = ?1 AND seq <= ?2",
            params![recipient, cutoff],
        )?;
        if tail_is_gap {
            tx.execute(
                "UPDATE queue SET dropped = dropped + ?2 WHERE recipient = ?1 AND seq =
                    (SELECT seq FROM queue WHERE recipient = ?1 ORDER BY seq DESC LIMIT 1)",
                params![recipient, lost],
            )?;
        } else {
            tx.execute(
                "INSERT INTO queue (recipient, seq, sender, at, msg, is_gap, dropped)
                 VALUES (?1, ?2, 'relay', ?3, '{\"type\":\"relay.gap\"}', 1, ?4)",
                params![recipient, next_seq, at, lost],
            )?;
            next_seq += 1;
        }
    }

    tx.execute(
        "INSERT INTO queue (recipient, seq, sender, at, msg, is_gap, dropped)
         VALUES (?1, ?2, ?3, ?4, ?5, 0, 0)",
        params![recipient, next_seq, sender, at, serde_json::to_string(msg).expect("msg 序列化不会失败")],
    )?;
    tx.execute(
        "UPDATE recipient_state SET next_seq = ?2 WHERE recipient = ?1",
        params![recipient, next_seq + 1],
    )?;
    Ok(next_seq as u64)
}
