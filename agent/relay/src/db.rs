//! relay 的 sqlite 持久层（协议 v2）：principal、账号、配对 offer、Team、投递队列。
//!
//! 单进程单连接，所有操作都在 `Mutex<Connection>` 下同步执行（sqlite 本地写是微秒级，
//! 不值得为它引入连接池或 spawn_blocking）。调用方不得在 await 期间持有该锁。
//! v1 的表结构（devices / pair_codes / token）不迁移，直接用新表名。

use std::sync::{Mutex, MutexGuard};

use nion_agent_protocol::crypto::Role;
use nion_agent_protocol::{Account, DeviceSummary, Member, Team, TeamRole, MAX_DEVICES_PER_USER};
use rand::rngs::OsRng;
use rand::RngCore;
use rusqlite::{params, Connection, OptionalExtension, Row};

/// 建表语句；带 `IF NOT EXISTS`，启动时执行一次即可。
const SCHEMA: &str = r#"
PRAGMA journal_mode = WAL;
PRAGMA synchronous = NORMAL;
PRAGMA busy_timeout = 5000;

CREATE TABLE IF NOT EXISTS accounts (
    id         TEXT PRIMARY KEY,
    provider   TEXT NOT NULL,
    subject    TEXT NOT NULL,
    display    TEXT NOT NULL,
    created_at INTEGER NOT NULL,
    UNIQUE (provider, subject)
);

CREATE TABLE IF NOT EXISTS principals (
    id         TEXT PRIMARY KEY,
    role       TEXT NOT NULL,
    sign_pub   TEXT NOT NULL UNIQUE,
    box_pub    TEXT,
    box_sig    TEXT,
    account_id TEXT,
    owner_id   TEXT,
    paired_at  INTEGER,
    last_seen  INTEGER,
    created_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS principals_owner ON principals(owner_id);

CREATE TABLE IF NOT EXISTS used_jtis (
    jti TEXT PRIMARY KEY,
    exp INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS pair_offers (
    pair_id    TEXT PRIMARY KEY,
    device_id  TEXT NOT NULL,
    created_at INTEGER NOT NULL,
    expires_at INTEGER NOT NULL,
    claimed_at INTEGER
);
CREATE INDEX IF NOT EXISTS pair_offers_device ON pair_offers(device_id);

CREATE TABLE IF NOT EXISTS teams (
    id         TEXT PRIMARY KEY,
    name       TEXT NOT NULL,
    owner_id   TEXT NOT NULL,
    created_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS team_members (
    team_id    TEXT NOT NULL,
    account_id TEXT NOT NULL,
    role       TEXT NOT NULL,
    joined_at  INTEGER NOT NULL,
    PRIMARY KEY (team_id, account_id)
);
CREATE INDEX IF NOT EXISTS team_members_account ON team_members(account_id);

CREATE TABLE IF NOT EXISTS team_invites (
    token      TEXT PRIMARY KEY,
    team_id    TEXT NOT NULL,
    created_at INTEGER NOT NULL,
    expires_at INTEGER NOT NULL
);

-- 预留：谁能给谁的设备派活、哪些 Router 能互联。1.0 只建表，不读写。
CREATE TABLE IF NOT EXISTS grants (
    id         INTEGER PRIMARY KEY AUTOINCREMENT,
    grantor    TEXT NOT NULL,
    grantee    TEXT NOT NULL,
    scope      TEXT NOT NULL,
    created_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS queue (
    recipient  TEXT NOT NULL,
    seq        INTEGER NOT NULL,
    sender     TEXT NOT NULL,
    send_id    INTEGER NOT NULL,
    at         INTEGER NOT NULL,
    box_pub    TEXT,
    ciphertext TEXT NOT NULL,
    is_gap     INTEGER NOT NULL DEFAULT 0,
    dropped    INTEGER NOT NULL DEFAULT 0,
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

/// 随机 base32 字母表（RFC 4648 转小写）；256 是 32 的整数倍，取模无偏。
const BASE32_LOWER: &[u8; 32] = b"abcdefghijklmnopqrstuvwxyz234567";

/// 生成 `n` 个随机 base32 小写字符（pair_id、account id、邀请 token 用）。
fn random_base32(n: usize) -> String {
    let mut buf = vec![0u8; n];
    OsRng.fill_bytes(&mut buf);
    buf.iter().map(|b| BASE32_LOWER[(*b as usize) % 32] as char).collect()
}

/// 一行 principal：手机（user）或电脑（device）。
#[derive(Debug, Clone, PartialEq)]
pub struct Principal {
    /// `u_…` / `d_…`
    pub id: String,
    /// 角色，创建后不可改。
    pub role: Role,
    /// sign 公钥（b64），即 `X-Nion-Key` 与二维码里的 `k`。
    pub sign_pub: String,
    /// box 公钥（b64），`PUT /v2/me` 登记。
    pub box_pub: Option<String>,
    /// box 公钥的 Ed25519 背书（b64）。
    pub box_sig: Option<String>,
    /// 已登录账号（Team 用）。
    pub account_id: Option<String>,
    /// 设备绑定的 user principal id；未绑定或 user 自己为 None。
    pub owner_id: Option<String>,
    /// 配对时间（Unix 毫秒）。
    pub paired_at: Option<i64>,
    /// 最后一次在线（Unix 毫秒）。
    pub last_seen: Option<i64>,
}

impl Principal {
    /// relay 存的一行转成 `DeviceSummary`；`online` 由在线连接表决定，不由 DB 决定。
    pub fn summary(&self, online: bool) -> DeviceSummary {
        DeviceSummary {
            id: self.id.clone(),
            sign_pub: self.sign_pub.clone(),
            box_pub: self.box_pub.clone().expect("已绑定设备必然登记过 box 公钥"),
            box_sig: self.box_sig.clone().expect("已绑定设备必然登记过 box 背书"),
            online,
            last_seen: self.last_seen,
            paired_at: self.paired_at.unwrap_or(0),
        }
    }

    /// 从查询结果列构造（列顺序见各条 SELECT）。
    fn from_row(row: &Row<'_>) -> rusqlite::Result<Principal> {
        let role: String = row.get(1)?;
        Ok(Principal {
            id: row.get(0)?,
            role: Role::parse(&role).unwrap_or_else(|| panic!("库里的 principal role 非法：{role}")),
            sign_pub: row.get(2)?,
            box_pub: row.get(3)?,
            box_sig: row.get(4)?,
            account_id: row.get(5)?,
            owner_id: row.get(6)?,
            paired_at: row.get(7)?,
            last_seen: row.get(8)?,
        })
    }
}

/// 首次认证时认领/创建 principal 的结果。
pub enum PrincipalOutcome {
    /// 该密钥的 principal（新建或已存在）。
    Ok(Principal),
    /// 同一把密钥之前以另一个角色注册过。
    RoleMismatch,
}

/// `POST /v2/pair/claim` 的结果。
pub enum ClaimOutcome {
    /// 绑定成功；`previous_owner` 是被转移走的旧 user（有的话）。
    Ok { device: Box<Principal>, previous_owner: Option<String> },
    /// 没有这个 offer。
    NotFound,
    /// offer 已过期。
    Expired,
    /// offer 已被 claim 过。
    Claimed,
    /// 该 user 已经绑满 5 台。
    DeviceLimit,
}

/// 一条要入队的密文及其信封字段。
pub struct Outgoing<'a> {
    /// 发送方 principal id。
    pub sender: &'a str,
    /// 发送方 send 帧的 id（接收方拼 AAD 用）。
    pub send_id: u64,
    /// 接收方 principal id。
    pub to: &'a str,
    /// relay 收到的时间（Unix 毫秒）。
    pub at: i64,
    /// 发送方的 box 公钥（只有 `pair.confirm` 带）。
    pub box_pub: Option<&'a str>,
    /// 密文。
    pub ciphertext: &'a str,
}

/// 一次 send 的处理结果：新入队，还是重复 id 被幂等吞掉。
pub enum SendOutcome {
    /// 新入队并分配了接收方 seq。
    Enqueued(u64),
    /// `id` 不大于已接受的最大 id，之前已经入过队。
    Duplicate,
}

/// 队列里待投递的一行；gap 行（队列溢出占位）的 `dropped` 有值。
pub struct QueueRow {
    /// 接收方自增序号。
    pub seq: u64,
    /// 发送方 principal id；gap 行是 `relay`。
    pub from: String,
    /// 发送方 send 帧的 id（接收方拼 AAD 用）。
    pub send_id: u64,
    /// relay 收到的时间（Unix 毫秒）。
    pub at: i64,
    /// 发送方的 box 公钥（只有 `pair.confirm` 带）。
    pub box_pub: Option<String>,
    /// 密文；gap 行为空串。
    pub ciphertext: String,
    /// gap 行丢掉的消息数。
    pub dropped: Option<u64>,
}

/// `POST /v2/teams/join` 的结果。
pub enum JoinOutcome {
    /// 加入成功，返回调用者视角的 Team（role=member）。
    Ok(Team),
    /// 没有这个 token。
    NotFound,
    /// token 已过期。
    Expired,
    /// 已经是成员。
    AlreadyMember,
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

    // ------------------------------------------------------------ principal

    /// 按 sign 公钥取 principal；第一次成功认证时用 `id` 创建。
    /// 同一把钥匙之前用另一个角色注册过时返回 [`PrincipalOutcome::RoleMismatch`]（角色以第一次为准）。
    pub fn principal_or_create(&self, id: &str, role: Role, sign_pub: &str, now: i64) -> rusqlite::Result<PrincipalOutcome> {
        let mut conn = self.lock();
        let tx = conn.transaction()?;
        let existing = tx
            .query_row(
                "SELECT id, role, sign_pub, box_pub, box_sig, account_id, owner_id, paired_at, last_seen
                 FROM principals WHERE sign_pub = ?1",
                params![sign_pub],
                Principal::from_row,
            )
            .optional()?;
        let outcome = match existing {
            Some(principal) if principal.role != role => PrincipalOutcome::RoleMismatch,
            Some(principal) => PrincipalOutcome::Ok(principal),
            None => {
                tx.execute(
                    "INSERT INTO principals (id, role, sign_pub, created_at) VALUES (?1, ?2, ?3, ?4)",
                    params![id, role.as_str(), sign_pub, now],
                )?;
                let principal = tx.query_row(
                    "SELECT id, role, sign_pub, box_pub, box_sig, account_id, owner_id, paired_at, last_seen
                     FROM principals WHERE id = ?1",
                    params![id],
                    Principal::from_row,
                )?;
                PrincipalOutcome::Ok(principal)
            }
        };
        tx.commit()?;
        Ok(outcome)
    }

    /// 按 id 查 principal。
    pub fn principal_by_id(&self, id: &str) -> rusqlite::Result<Option<Principal>> {
        self.lock()
            .query_row(
                "SELECT id, role, sign_pub, box_pub, box_sig, account_id, owner_id, paired_at, last_seen
                 FROM principals WHERE id = ?1",
                params![id],
                Principal::from_row,
            )
            .optional()
    }

    /// 登记（或替换）principal 的 box 公钥与背书。
    pub fn set_box(&self, id: &str, box_pub: &str, box_sig: &str) -> rusqlite::Result<()> {
        self.lock().execute(
            "UPDATE principals SET box_pub = ?2, box_sig = ?3 WHERE id = ?1",
            params![id, box_pub, box_sig],
        )?;
        Ok(())
    }

    /// 记录最后一次在线时间（连接/断开时写）。
    pub fn touch_last_seen(&self, id: &str, at: i64) -> rusqlite::Result<()> {
        self.lock().execute("UPDATE principals SET last_seen = ?2 WHERE id = ?1", params![id, at])?;
        Ok(())
    }

    // ------------------------------------------------------------- 配对

    /// 为设备生成一个 10 分钟有效的配对 offer，返回 `pair_id`。
    pub fn create_offer(&self, device_id: &str, now: i64, expires_at: i64) -> rusqlite::Result<String> {
        let pair_id = format!("p_{}", random_base32(16));
        self.lock().execute(
            "INSERT INTO pair_offers (pair_id, device_id, created_at, expires_at) VALUES (?1, ?2, ?3, ?4)",
            params![pair_id, device_id, now, expires_at],
        )?;
        Ok(pair_id)
    }

    /// user 领取一个 offer：绑定设备、作废旧 user 发往它的队列；一台设备同一时刻只属于一个 user。
    pub fn claim_offer(&self, pair_id: &str, user_id: &str, now: i64) -> rusqlite::Result<ClaimOutcome> {
        let mut conn = self.lock();
        let tx = conn.transaction()?;
        let offer: Option<(String, i64, Option<i64>)> = tx
            .query_row(
                "SELECT device_id, expires_at, claimed_at FROM pair_offers WHERE pair_id = ?1",
                params![pair_id],
                |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)),
            )
            .optional()?;
        let Some((device_id, expires_at, claimed_at)) = offer else {
            return Ok(ClaimOutcome::NotFound);
        };
        if claimed_at.is_some() {
            return Ok(ClaimOutcome::Claimed);
        }
        if expires_at <= now {
            return Ok(ClaimOutcome::Expired);
        }
        let Some(device) = tx
            .query_row(
                "SELECT id, role, sign_pub, box_pub, box_sig, account_id, owner_id, paired_at, last_seen
                 FROM principals WHERE id = ?1",
                params![device_id],
                Principal::from_row,
            )
            .optional()?
        else {
            return Ok(ClaimOutcome::NotFound);
        };
        let already_mine = device.owner_id.as_deref() == Some(user_id);
        let previous_owner = if already_mine { None } else { device.owner_id.clone() };
        if !already_mine {
            // claim 自己已绑的设备不占名额。
            let bound: i64 = tx.query_row(
                "SELECT COUNT(*) FROM principals WHERE owner_id = ?1",
                params![user_id],
                |row| row.get(0),
            )?;
            if bound >= MAX_DEVICES_PER_USER as i64 {
                return Ok(ClaimOutcome::DeviceLimit);
            }
        }
        tx.execute(
            "UPDATE principals SET owner_id = ?2, paired_at = ?3 WHERE id = ?1",
            params![device.id, user_id, now],
        )?;
        tx.execute("UPDATE pair_offers SET claimed_at = ?2 WHERE pair_id = ?1", params![pair_id, now])?;
        if let Some(old) = &previous_owner {
            // §6.2：设备被转移后，旧 user 发往它的未投递消息作废。
            tx.execute("DELETE FROM queue WHERE recipient = ?1 AND sender = ?2", params![device.id, old])?;
        }
        let device = tx.query_row(
            "SELECT id, role, sign_pub, box_pub, box_sig, account_id, owner_id, paired_at, last_seen
             FROM principals WHERE id = ?1",
            params![device_id],
            Principal::from_row,
        )?;
        tx.commit()?;
        Ok(ClaimOutcome::Ok { device: Box::new(device), previous_owner })
    }

    /// 列出某 user 绑定的设备，按配对时间排序。
    pub fn devices_of(&self, owner_id: &str) -> rusqlite::Result<Vec<Principal>> {
        let conn = self.lock();
        let mut stmt = conn.prepare(
            "SELECT id, role, sign_pub, box_pub, box_sig, account_id, owner_id, paired_at, last_seen
             FROM principals WHERE owner_id = ?1 ORDER BY paired_at, id",
        )?;
        let rows = stmt.query_map(params![owner_id], Principal::from_row)?;
        rows.collect()
    }

    /// 解除设备绑定：清掉所有待投递配对 offer；只有仍绑在 `owner_id` 名下才生效。
    /// 返回是否真的解绑（false 表示设备不存在或不属于该 user）。
    pub fn unbind_owned(&self, device_id: &str, owner_id: &str) -> rusqlite::Result<bool> {
        let mut conn = self.lock();
        let tx = conn.transaction()?;
        let bound: Option<String> = tx
            .query_row("SELECT owner_id FROM principals WHERE id = ?1", params![device_id], |row| row.get(0))
            .optional()?
            .flatten();
        if bound.as_deref() != Some(owner_id) {
            return Ok(false);
        }
        let previous = unbind_in_tx(&tx, device_id)?;
        tx.commit()?;
        Ok(previous.is_some())
    }

    /// 设备自己解绑（`DELETE /v2/me/owner`）；返回解绑前的 owner id。
    pub fn unbind(&self, device_id: &str) -> rusqlite::Result<Option<String>> {
        let mut conn = self.lock();
        let tx = conn.transaction()?;
        let previous = unbind_in_tx(&tx, device_id)?;
        tx.commit()?;
        Ok(previous)
    }

    // ------------------------------------------------------------- 账号

    /// 按 id 查账号。
    pub fn account_by_id(&self, id: &str) -> rusqlite::Result<Option<Account>> {
        self.lock()
            .query_row(
                "SELECT id, provider, display FROM accounts WHERE id = ?1",
                params![id],
                account_row,
            )
            .optional()
    }

    /// 记下已兑换的 jti；返回是否是第一次（false 表示重放）。
    pub fn record_jti(&self, jti: &str, exp: i64) -> rusqlite::Result<bool> {
        let inserted = self
            .lock()
            .execute("INSERT OR IGNORE INTO used_jtis (jti, exp) VALUES (?1, ?2)", params![jti, exp])?;
        Ok(inserted == 1)
    }

    /// 账号由 `(provider, subject)` 唯一确定，第一次兑换时创建，之后刷新 display。
    pub fn upsert_account(&self, provider: &str, subject: &str, display: &str, now: i64) -> rusqlite::Result<Account> {
        let mut conn = self.lock();
        let tx = conn.transaction()?;
        let existing = tx
            .query_row(
                "SELECT id, provider, display FROM accounts WHERE provider = ?1 AND subject = ?2",
                params![provider, subject],
                account_row,
            )
            .optional()?;
        if let Some(account) = existing {
            tx.execute("UPDATE accounts SET display = ?2 WHERE id = ?1", params![account.id, display])?;
            tx.commit()?;
            return Ok(Account { display: display.to_string(), ..account });
        }
        let id = format!("a_{}", random_base32(16));
        tx.execute(
            "INSERT INTO accounts (id, provider, subject, display, created_at) VALUES (?1, ?2, ?3, ?4, ?5)",
            params![id, provider, subject, display, now],
        )?;
        tx.commit()?;
        Ok(Account { id, provider: provider.to_string(), display: display.to_string() })
    }

    /// 把 principal 与账号挂钩（`None` 即登出脱钩）。
    pub fn link_account(&self, principal_id: &str, account_id: Option<&str>) -> rusqlite::Result<()> {
        self.lock().execute(
            "UPDATE principals SET account_id = ?2 WHERE id = ?1",
            params![principal_id, account_id],
        )?;
        Ok(())
    }

    // ------------------------------------------------------------- Team

    /// 列出账号所在的 Team，附上它在各 Team 里的角色。
    pub fn teams_of(&self, account_id: &str) -> rusqlite::Result<Vec<Team>> {
        let conn = self.lock();
        let mut stmt = conn.prepare(
            "SELECT t.id, t.name, m.role, t.created_at
             FROM team_members m JOIN teams t ON t.id = m.team_id
             WHERE m.account_id = ?1 ORDER BY t.created_at, t.id",
        )?;
        let rows = stmt.query_map(params![account_id], |row| {
            let role: String = row.get(2)?;
            Ok(Team { id: row.get(0)?, name: row.get(1)?, role: parse_team_role(&role), created_at: row.get(3)? })
        })?;
        rows.collect()
    }

    /// 建 Team，调用者为 owner。
    pub fn create_team(&self, name: &str, owner_id: &str, now: i64) -> rusqlite::Result<Team> {
        let id = format!("t_{}", random_base32(16));
        let mut conn = self.lock();
        let tx = conn.transaction()?;
        tx.execute(
            "INSERT INTO teams (id, name, owner_id, created_at) VALUES (?1, ?2, ?3, ?4)",
            params![id, name, owner_id, now],
        )?;
        tx.execute(
            "INSERT INTO team_members (team_id, account_id, role, joined_at) VALUES (?1, ?2, 'owner', ?3)",
            params![id, owner_id, now],
        )?;
        tx.commit()?;
        Ok(Team { id, name: name.to_string(), role: TeamRole::Owner, created_at: now })
    }

    /// 调用者在 Team 里的角色；Team 不存在或不是成员都为 `None`（对外都回 404）。
    pub fn member_role(&self, team_id: &str, account_id: &str) -> rusqlite::Result<Option<TeamRole>> {
        let role: Option<String> = self
            .lock()
            .query_row(
                "SELECT m.role FROM team_members m JOIN teams t ON t.id = m.team_id
                 WHERE m.team_id = ?1 AND m.account_id = ?2",
                params![team_id, account_id],
                |row| row.get(0),
            )
            .optional()?;
        Ok(role.map(|r| parse_team_role(&r)))
    }

    /// 删除 Team 及其成员与邀请。
    pub fn delete_team(&self, team_id: &str) -> rusqlite::Result<()> {
        let mut conn = self.lock();
        let tx = conn.transaction()?;
        tx.execute("DELETE FROM teams WHERE id = ?1", params![team_id])?;
        tx.execute("DELETE FROM team_members WHERE team_id = ?1", params![team_id])?;
        tx.execute("DELETE FROM team_invites WHERE team_id = ?1", params![team_id])?;
        tx.commit()?;
        Ok(())
    }

    /// 生成一个 Team 邀请 token（7 天内可多次使用）。
    pub fn create_invite(&self, team_id: &str, now: i64, expires_at: i64) -> rusqlite::Result<String> {
        let token = random_base32(24);
        self.lock().execute(
            "INSERT INTO team_invites (token, team_id, created_at, expires_at) VALUES (?1, ?2, ?3, ?4)",
            params![token, team_id, now, expires_at],
        )?;
        Ok(token)
    }

    /// 用邀请 token 加入 Team。
    pub fn join_team(&self, token: &str, account_id: &str, now: i64) -> rusqlite::Result<JoinOutcome> {
        let mut conn = self.lock();
        let tx = conn.transaction()?;
        let invite: Option<(String, i64)> = tx
            .query_row(
                "SELECT team_id, expires_at FROM team_invites WHERE token = ?1",
                params![token],
                |row| Ok((row.get(0)?, row.get(1)?)),
            )
            .optional()?;
        let Some((team_id, expires_at)) = invite else {
            return Ok(JoinOutcome::NotFound);
        };
        if expires_at <= now {
            return Ok(JoinOutcome::Expired);
        }
        let already: Option<String> = tx
            .query_row(
                "SELECT role FROM team_members WHERE team_id = ?1 AND account_id = ?2",
                params![team_id, account_id],
                |row| row.get(0),
            )
            .optional()?;
        if already.is_some() {
            return Ok(JoinOutcome::AlreadyMember);
        }
        tx.execute(
            "INSERT INTO team_members (team_id, account_id, role, joined_at) VALUES (?1, ?2, 'member', ?3)",
            params![team_id, account_id, now],
        )?;
        let (name, created_at): (String, i64) = tx.query_row(
            "SELECT name, created_at FROM teams WHERE id = ?1",
            params![team_id],
            |row| Ok((row.get(0)?, row.get(1)?)),
        )?;
        tx.commit()?;
        Ok(JoinOutcome::Ok(Team { id: team_id, name, role: TeamRole::Member, created_at }))
    }

    /// 列出 Team 成员（带账号的显示名与来源）。
    pub fn members_of(&self, team_id: &str) -> rusqlite::Result<Vec<Member>> {
        let conn = self.lock();
        let mut stmt = conn.prepare(
            "SELECT m.account_id, a.display, a.provider, m.role, m.joined_at
             FROM team_members m JOIN accounts a ON a.id = m.account_id
             WHERE m.team_id = ?1 ORDER BY m.joined_at, m.account_id",
        )?;
        let rows = stmt.query_map(params![team_id], |row| {
            let role: String = row.get(3)?;
            Ok(Member {
                account_id: row.get(0)?,
                display: row.get(1)?,
                provider: row.get(2)?,
                role: parse_team_role(&role),
                joined_at: row.get(4)?,
            })
        })?;
        rows.collect()
    }

    /// 把某账号移出 Team；返回是否真的移除了。
    pub fn remove_member(&self, team_id: &str, account_id: &str) -> rusqlite::Result<bool> {
        let removed = self.lock().execute(
            "DELETE FROM team_members WHERE team_id = ?1 AND account_id = ?2",
            params![team_id, account_id],
        )?;
        Ok(removed > 0)
    }

    // ------------------------------------------------------------- 队列

    /// relay 已接受的该发送方最大 id（没有记录时为 0），放进 hello 供客户端发现计数被重置。
    pub fn sender_max_id(&self, sender: &str) -> rusqlite::Result<u64> {
        let max: Option<i64> = self
            .lock()
            .query_row("SELECT max_id FROM sender_state WHERE sender = ?1", params![sender], |row| row.get(0))
            .optional()?;
        Ok(max.unwrap_or(0) as u64)
    }

    /// 接受一条 `send`：同一事务内做 id 幂等判断 + 入队 + 记录已接受的最大 id。
    ///
    /// `id <= max_id` 说明这条之前已经处理过（重连重发），直接回 accepted 不重复入队。
    pub fn accept_send(&self, msg: &Outgoing<'_>, queue_limit: usize) -> rusqlite::Result<SendOutcome> {
        let mut conn = self.lock();
        let tx = conn.transaction()?;
        let max_id: Option<i64> = tx
            .query_row("SELECT max_id FROM sender_state WHERE sender = ?1", params![msg.sender], |row| row.get(0))
            .optional()?;
        if msg.send_id <= max_id.unwrap_or(0) as u64 {
            return Ok(SendOutcome::Duplicate);
        }
        let seq = enqueue(&tx, msg, queue_limit)?;
        tx.execute(
            "INSERT INTO sender_state (sender, max_id) VALUES (?1, ?2)
             ON CONFLICT(sender) DO UPDATE SET max_id = excluded.max_id",
            params![msg.sender, msg.send_id as i64],
        )?;
        tx.commit()?;
        Ok(SendOutcome::Enqueued(seq))
    }

    /// 读出接收方 `after_seq` 之后的待投递行，按 seq 升序。
    pub fn pending_rows(&self, recipient: &str, after_seq: u64) -> rusqlite::Result<Vec<QueueRow>> {
        let conn = self.lock();
        let mut stmt = conn.prepare(
            "SELECT seq, sender, send_id, at, box_pub, ciphertext, is_gap, dropped FROM queue
             WHERE recipient = ?1 AND seq > ?2 ORDER BY seq",
        )?;
        let rows = stmt.query_map(params![recipient, after_seq as i64], |row| {
            let is_gap = row.get::<_, i64>(6)? != 0;
            Ok(QueueRow {
                seq: row.get::<_, i64>(0)? as u64,
                from: row.get(1)?,
                send_id: row.get::<_, i64>(2)? as u64,
                at: row.get(3)?,
                box_pub: row.get(4)?,
                ciphertext: row.get(5)?,
                dropped: is_gap.then(|| row.get::<_, i64>(7).map(|d| d as u64)).transpose()?,
            })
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

/// 在给定事务里解绑设备：清 owner、清配对时间、作废 offer 与旧 user 发往它的队列。
/// 返回解绑前的 owner id。
fn unbind_in_tx(tx: &rusqlite::Transaction<'_>, device_id: &str) -> rusqlite::Result<Option<String>> {
    let owner: Option<String> = tx
        .query_row("SELECT owner_id FROM principals WHERE id = ?1", params![device_id], |row| row.get(0))
        .optional()?
        .flatten();
    tx.execute(
        "UPDATE principals SET owner_id = NULL, paired_at = NULL WHERE id = ?1",
        params![device_id],
    )?;
    tx.execute("DELETE FROM pair_offers WHERE device_id = ?1", params![device_id])?;
    if let Some(old) = &owner {
        tx.execute("DELETE FROM queue WHERE recipient = ?1 AND sender = ?2", params![device_id, old])?;
    }
    Ok(owner)
}

/// 账号行的固定列顺序。
fn account_row(row: &Row<'_>) -> rusqlite::Result<Account> {
    Ok(Account { id: row.get(0)?, provider: row.get(1)?, display: row.get(2)? })
}

/// 解析库里的 Team 角色字符串。
fn parse_team_role(s: &str) -> TeamRole {
    match s {
        "owner" => TeamRole::Owner,
        "member" => TeamRole::Member,
        other => panic!("库里的 team role 非法：{other}"),
    }
}

/// 在给定事务里为 `recipient` 入队一条密文，返回分配的 seq。
///
/// 队列超限时丢最旧的若干条，并在新消息之前插入/合并一条 gap 行，
/// 让接收方知道这段序号丢了东西。
fn enqueue(tx: &rusqlite::Transaction<'_>, msg: &Outgoing<'_>, queue_limit: usize) -> rusqlite::Result<u64> {
    assert!(queue_limit >= 2, "队列上限至少 2");
    let recipient = msg.to;
    tx.execute(
        "INSERT INTO recipient_state (recipient, next_seq) VALUES (?1, 1)
         ON CONFLICT(recipient) DO NOTHING",
        params![recipient],
    )?;
    let mut next_seq: i64 =
        tx.query_row("SELECT next_seq FROM recipient_state WHERE recipient = ?1", params![recipient], |row| {
            row.get(0)
        })?;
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
            .optional()?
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
        let cutoff: i64 = tx.query_row(
            "SELECT seq FROM queue WHERE recipient = ?1 ORDER BY seq LIMIT 1 OFFSET ?2",
            params![recipient, drop - 1],
            |row| row.get(0),
        )?;
        tx.execute("DELETE FROM queue WHERE recipient = ?1 AND seq <= ?2", params![recipient, cutoff])?;
        if tail_is_gap {
            tx.execute(
                "UPDATE queue SET dropped = dropped + ?2 WHERE recipient = ?1 AND seq =
                    (SELECT seq FROM queue WHERE recipient = ?1 ORDER BY seq DESC LIMIT 1)",
                params![recipient, lost],
            )?;
        } else {
            tx.execute(
                "INSERT INTO queue (recipient, seq, sender, send_id, at, ciphertext, is_gap, dropped)
                 VALUES (?1, ?2, 'relay', 0, ?3, '', 1, ?4)",
                params![recipient, next_seq, msg.at, lost],
            )?;
            next_seq += 1;
        }
    }

    tx.execute(
        "INSERT INTO queue (recipient, seq, sender, send_id, at, box_pub, ciphertext, is_gap, dropped)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, 0, 0)",
        params![
            recipient,
            next_seq,
            msg.sender,
            msg.send_id as i64,
            msg.at,
            msg.box_pub,
            msg.ciphertext
        ],
    )?;
    tx.execute(
        "UPDATE recipient_state SET next_seq = ?2 WHERE recipient = ?1",
        params![recipient, next_seq + 1],
    )?;
    Ok(next_seq as u64)
}
