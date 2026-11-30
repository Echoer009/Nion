//! 设备文件与命令操作（协议 §7.4）：`fs.list` / `fs.read` / `fs.write` / `shell.exec`。
//!
//! 每个请求恰好回一条结果或一条 `op.error`，`req` 原样带回。路径先展开 `~`、再规范化
//! （解开符号链接，Windows 上去掉 `\\?\` 前缀），然后按设备策略做范围检查。

use std::collections::BTreeMap;
use std::ffi::OsString;
use std::io::{ErrorKind, Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::sync::Arc;
use std::time::{Duration, UNIX_EPOCH};

use base64::engine::general_purpose::STANDARD;
use base64::Engine as _;
use nion_agent_protocol::{
    Approve, DirEntry, EntryKind, Msg, OpErrorCode, Policy, Scope, EXEC_OUTPUT_MAX, EXEC_TIMEOUT_MAX_MS,
    FS_CHUNK_MAX, FS_LIST_MAX,
};
use tokio::io::AsyncReadExt;
use tokio::process::Child;

use crate::config::home_dir;
use crate::hub::Ctx;
use crate::process;

/// 处理一条手机发来的 `fs.*` / `shell.exec` 请求，把结果（或 `op.error`）放进发件箱。
pub async fn handle(ctx: Arc<Ctx>, msg: Msg) {
    let reply = run(&ctx, msg).await;
    ctx.emit(&reply);
}

/// 处理一条名单里设备发来的请求（§7.6）：先按 `approve` 请手机批准，再执行，结果回给那台设备。
pub async fn handle_device(ctx: Arc<Ctx>, from: String, msg: Msg) {
    let req = crate::peer::req_of(&msg).expect("§7.4 请求带 req").to_string();
    let policy = match ctx.store.policy() {
        Ok(policy) => policy,
        Err(e) => {
            let reply = error_msg(req, fail(OpErrorCode::Io, format!("读设备策略失败：{e:#}")));
            ctx.emit_to(&from, &reply);
            return;
        }
    };
    if needs_approval(&policy, &msg) {
        let Some(via) = crate::peer::via_of(&msg).cloned() else {
            let reply = error_msg(req, fail(OpErrorCode::BadRequest, "设备间请求必须带 via"));
            ctx.emit_to(&from, &reply);
            return;
        };
        let op = match crate::peer::approval_op(&msg) {
            Ok(op) => op,
            Err((code, message)) => {
                ctx.emit_to(&from, &error_msg(req, fail(code, message)));
                return;
            }
        };
        let approval = crate::peer::new_id("a_");
        if !crate::peer::ask_approval(&ctx, &approval, &from, &via, op).await {
            ctx.emit_to(&from, &error_msg(req, fail(OpErrorCode::Denied, "手机没有允许这次请求")));
            return;
        }
    }
    let reply = run(&ctx, msg).await;
    ctx.emit_to(&from, &reply);
}

/// 算出一条 §7.4 请求的结果（不落发件箱）：本机 MCP 直接用它，Relay 路径包一层发件箱。
pub async fn run(ctx: &Ctx, msg: Msg) -> Msg {
    match msg {
        Msg::FsList { req, path, .. } => list(ctx, req, path),
        Msg::FsRead { req, path, offset, limit, .. } => read(ctx, req, path, offset, limit),
        Msg::FsWrite { req, path, data, append, .. } => write(ctx, req, path, data, append),
        Msg::ShellExec { req, cwd, command, timeout_ms, .. } => exec(ctx, req, cwd, command, timeout_ms).await,
        _ => unreachable!("只处理 §7.4 的四种请求"),
    }
}

/// 这条请求在 `approve="ask"` 时是否需要先请手机批准：写文件、执行命令要，读不要（§7.6）。
fn needs_approval(policy: &Policy, msg: &Msg) -> bool {
    policy.approve == Approve::Ask && matches!(msg, Msg::FsWrite { .. } | Msg::ShellExec { .. })
}

/// 一次请求的失败，对应协议 §7.4 的 `op.error`。
struct Fail {
    code: OpErrorCode,
    message: String,
}

/// 造一个失败。
fn fail(code: OpErrorCode, message: impl Into<String>) -> Fail {
    Fail { code, message: message.into() }
}

/// 把失败包成发给手机的消息。
fn error_msg(req: String, f: Fail) -> Msg {
    Msg::OpError { req, code: f.code, message: f.message }
}

/// 路径不存在按 `not_found` 上报，其他 io 错误带系统原文。
fn io_code(e: &std::io::Error) -> OpErrorCode {
    if e.kind() == ErrorKind::NotFound {
        OpErrorCode::NotFound
    } else {
        OpErrorCode::Io
    }
}

/// 请求里的路径展开成绝对路径：`~` / `~/…` 是 home，其他相对路径相对 home。
fn expand(path: &str) -> PathBuf {
    if path == "~" {
        home_dir()
    } else if let Some(rest) = path.strip_prefix("~/") {
        home_dir().join(rest)
    } else if Path::new(path).is_absolute() {
        PathBuf::from(path)
    } else {
        home_dir().join(path)
    }
}

/// 规范化成绝对路径：解开符号链接与 `..`，Windows 上不带 `\\?\` 前缀。
fn canonical(path: &str) -> std::io::Result<PathBuf> {
    dunce::canonicalize(expand(path))
}

/// 目标可能还不存在（`fs.write` 新建文件）：规范化最近的已存在祖先，再把不存在的尾部拼回去。
///
/// 尾部里的 `..` 就地回落，避免 `roots/x/../../etc/passwd` 这种尚不存在的路径逃出 roots。
fn canonical_allow_missing(path: &str) -> std::io::Result<PathBuf> {
    let mut cur = expand(path);
    let mut tail: Vec<OsString> = Vec::new();
    loop {
        match dunce::canonicalize(&cur) {
            Ok(mut canon) => {
                for part in tail.iter().rev() {
                    if part == ".." {
                        canon.pop();
                    } else {
                        canon.push(part);
                    }
                }
                return Ok(canon);
            }
            Err(e) if e.kind() == ErrorKind::NotFound => {
                let Some(name) = cur.file_name().map(OsString::from) else { return Err(e) };
                tail.push(name);
                let Some(parent) = cur.parent() else { return Err(e) };
                cur = parent.to_path_buf();
            }
            Err(e) => return Err(e),
        }
    }
}

/// 把请求里的目录解析成规范化绝对路径并按策略检查：不存在是 `not_found`，越界是 `out_of_scope`。
pub fn check_dir(ctx: &Ctx, path: &str) -> Result<PathBuf, (OpErrorCode, String)> {
    let dir = canonical(path).map_err(|e| (io_code(&e), format!("工作目录：{e}")))?;
    if !dir.is_dir() {
        return Err((OpErrorCode::NotFound, format!("工作目录不存在：{}", dir.display())));
    }
    check_scope(ctx, &dir).map_err(|f| (f.code, f.message))?;
    Ok(dir)
}

/// 按设备策略检查规范化后的路径：`roots` 时必须落在某个 root 之下，`all` 不检查。
fn check_scope(ctx: &Ctx, canon: &Path) -> Result<(), Fail> {
    let policy = ctx
        .store
        .policy()
        .map_err(|e| fail(OpErrorCode::Io, format!("读设备策略失败：{e:#}")))?;
    if policy.scope == Scope::All {
        return Ok(());
    }
    for root in ctx.cfg().roots {
        // 规范化不了的 root 直接跳过：它本来就不可能是合法目标。
        let Ok(root) = dunce::canonicalize(&root) else { continue };
        if within(canon, &root) {
            return Ok(());
        }
    }
    Err(fail(
        OpErrorCode::OutOfScope,
        format!("路径不在允许的 roots 之下：{}", canon.display()),
    ))
}

/// 规范化路径是否等于 root 或在其之下；Windows 上不区分大小写。
///
/// `Path::starts_with` 按路径分量比较，所以 `/a/bc` 不算在 `/a/b` 之下。
fn within(canon: &Path, root: &Path) -> bool {
    if cfg!(windows) {
        let canon = canon.to_string_lossy().to_lowercase();
        let root = root.to_string_lossy().to_lowercase();
        Path::new(&canon).starts_with(Path::new(&root))
    } else {
        canon.starts_with(root)
    }
}

/// `fs.list`：按名字排序列目录，最多 `FS_LIST_MAX` 条。
fn list(ctx: &Ctx, req: String, path: String) -> Msg {
    let target = match canonical(&path) {
        Ok(target) => target,
        Err(e) => return error_msg(req, fail(io_code(&e), e.to_string())),
    };
    if let Err(f) = check_scope(ctx, &target) {
        return error_msg(req, f);
    }
    let meta = match std::fs::metadata(&target) {
        Ok(meta) => meta,
        Err(e) => return error_msg(req, fail(io_code(&e), e.to_string())),
    };
    if !meta.is_dir() {
        return error_msg(req, fail(OpErrorCode::NotDir, format!("不是目录：{}", target.display())));
    }
    let dir = match std::fs::read_dir(&target) {
        Ok(dir) => dir,
        Err(e) => return error_msg(req, fail(io_code(&e), e.to_string())),
    };
    let mut entries = Vec::new();
    for entry in dir {
        let entry = match entry {
            Ok(entry) => entry,
            Err(e) => return error_msg(req, fail(OpErrorCode::Io, e.to_string())),
        };
        let meta = match std::fs::symlink_metadata(entry.path()) {
            Ok(meta) => meta,
            Err(e) => return error_msg(req, fail(OpErrorCode::Io, e.to_string())),
        };
        let kind = entry_kind(&meta);
        entries.push(DirEntry {
            name: entry.file_name().to_string_lossy().into_owned(),
            kind,
            size: if kind == EntryKind::Dir { 0 } else { meta.len() },
            mtime: mtime_ms(&meta),
        });
    }
    entries.sort_by(|a, b| a.name.cmp(&b.name));
    let truncated = entries.len() > FS_LIST_MAX;
    entries.truncate(FS_LIST_MAX);
    Msg::FsListResult {
        req,
        path: target.to_string_lossy().into_owned(),
        entries,
        truncated,
    }
}

/// 目录项种类：符号链接优先（不跟随），剩下的按文件 / 目录 / 其他分。
fn entry_kind(meta: &std::fs::Metadata) -> EntryKind {
    let file_type = meta.file_type();
    if file_type.is_symlink() {
        EntryKind::Link
    } else if file_type.is_dir() {
        EntryKind::Dir
    } else if file_type.is_file() {
        EntryKind::File
    } else {
        EntryKind::Other
    }
}

/// 修改时间（Unix 毫秒）；拿不到就是 None。
fn mtime_ms(meta: &std::fs::Metadata) -> Option<i64> {
    let modified = meta.modified().ok()?;
    let since = modified.duration_since(UNIX_EPOCH).ok()?;
    Some(since.as_millis() as i64)
}

/// `fs.read`：读文件一段，`limit` 按 `FS_CHUNK_MAX` 截顶，`data` 是标准 base64。
fn read(ctx: &Ctx, req: String, path: String, offset: u64, limit: u64) -> Msg {
    let target = match canonical(&path) {
        Ok(target) => target,
        Err(e) => return error_msg(req, fail(io_code(&e), e.to_string())),
    };
    if let Err(f) = check_scope(ctx, &target) {
        return error_msg(req, f);
    }
    let mut file = match std::fs::File::open(&target) {
        Ok(file) => file,
        Err(e) => return error_msg(req, fail(io_code(&e), e.to_string())),
    };
    let meta = match file.metadata() {
        Ok(meta) => meta,
        Err(e) => return error_msg(req, fail(OpErrorCode::Io, e.to_string())),
    };
    if meta.is_dir() {
        return error_msg(req, fail(OpErrorCode::IsDir, format!("目标是目录：{}", target.display())));
    }
    let size = meta.len();
    let mut buf = vec![0u8; limit.min(FS_CHUNK_MAX as u64) as usize];
    if let Err(e) = file.seek(SeekFrom::Start(offset)) {
        return error_msg(req, fail(OpErrorCode::Io, e.to_string()));
    }
    let mut filled = 0;
    while filled < buf.len() {
        match file.read(&mut buf[filled..]) {
            Ok(0) => break,
            Ok(n) => filled += n,
            Err(e) if e.kind() == ErrorKind::Interrupted => continue,
            Err(e) => return error_msg(req, fail(OpErrorCode::Io, e.to_string())),
        }
    }
    buf.truncate(filled);
    Msg::FsReadResult {
        req,
        path: target.to_string_lossy().into_owned(),
        size,
        offset,
        data: STANDARD.encode(&buf),
        eof: offset + filled as u64 >= size,
    }
}

/// `fs.write`：写文件一段；`append=false` 创建或截断，`append=true` 追加，父目录自动创建。
fn write(ctx: &Ctx, req: String, path: String, data: String, append: bool) -> Msg {
    let bytes = match STANDARD.decode(data.as_bytes()) {
        Ok(bytes) => bytes,
        Err(e) => return error_msg(req, fail(OpErrorCode::BadRequest, format!("data 不是标准 base64：{e}"))),
    };
    if bytes.len() > FS_CHUNK_MAX {
        return error_msg(
            req,
            fail(OpErrorCode::TooLarge, format!("一块最多 {FS_CHUNK_MAX} 字节，收到 {}", bytes.len())),
        );
    }
    let target = match canonical_allow_missing(&path) {
        Ok(target) => target,
        Err(e) => return error_msg(req, fail(io_code(&e), e.to_string())),
    };
    if let Err(f) = check_scope(ctx, &target) {
        return error_msg(req, f);
    }
    if target.is_dir() {
        return error_msg(req, fail(OpErrorCode::IsDir, format!("目标是目录：{}", target.display())));
    }
    if let Some(parent) = target.parent() {
        if let Err(e) = std::fs::create_dir_all(parent) {
            return error_msg(req, fail(OpErrorCode::Io, e.to_string()));
        }
    }
    let mut file = match std::fs::OpenOptions::new()
        .write(true)
        .create(true)
        .append(append)
        .truncate(!append)
        .open(&target)
    {
        Ok(file) => file,
        Err(e) => return error_msg(req, fail(io_code(&e), e.to_string())),
    };
    if let Err(e) = file.write_all(&bytes) {
        return error_msg(req, fail(OpErrorCode::Io, e.to_string()));
    }
    match file.metadata() {
        Ok(meta) => Msg::FsWriteResult {
            req,
            path: target.to_string_lossy().into_owned(),
            size: meta.len(),
        },
        Err(e) => error_msg(req, fail(OpErrorCode::Io, e.to_string())),
    }
}

/// `shell.exec`：在 cwd 里跑一条命令；超时杀掉整棵进程树，stdout / stderr 各留前
/// `EXEC_OUTPUT_MAX` 字节（其余照读不误，免得子进程写满管道卡死）。
async fn exec(ctx: &Ctx, req: String, cwd: String, command: String, timeout_ms: u64) -> Msg {
    let dir = match canonical(&cwd) {
        Ok(dir) => dir,
        Err(e) => return error_msg(req, fail(io_code(&e), format!("工作目录：{e}"))),
    };
    if !dir.is_dir() {
        return error_msg(req, fail(OpErrorCode::NotFound, format!("工作目录不存在：{}", dir.display())));
    }
    if let Err(f) = check_scope(ctx, &dir) {
        return error_msg(req, f);
    }
    let (program, args) = shell_command(&command);
    let mut cmd = process::build_command(&program, &args, &BTreeMap::new(), &dir);
    // 长跑的命令不该悄悄读到 daemon 的 stdin（也不该等它）。
    cmd.stdin(Stdio::null());
    let mut child = match cmd.spawn() {
        Ok(child) => child,
        Err(e) => return error_msg(req, fail(OpErrorCode::Io, format!("启动命令失败：{e}"))),
    };
    let stdout = child.stdout.take().expect("build_command 已给 stdout 设管道");
    let stderr = child.stderr.take().expect("build_command 已给 stderr 设管道");
    let (out, err, (status, timed_out)) = tokio::join!(
        read_capped(stdout),
        read_capped(stderr),
        wait_with_timeout(&mut child, timeout_ms),
    );
    let (out, out_truncated) = out;
    let (err, err_truncated) = err;
    Msg::ShellExecResult {
        req,
        exit_code: status.and_then(|status| status.code()),
        stdout: String::from_utf8_lossy(&out).into_owned(),
        stderr: String::from_utf8_lossy(&err).into_owned(),
        truncated: out_truncated || err_truncated,
        timed_out,
    }
}

/// 各平台的 shell 启动方式（协议 §7.4）。
fn shell_command(command: &str) -> (String, Vec<String>) {
    if cfg!(windows) {
        (
            "powershell.exe".to_string(),
            vec![
                "-NoProfile".to_string(),
                "-NonInteractive".to_string(),
                "-Command".to_string(),
                command.to_string(),
            ],
        )
    } else {
        let shell = std::env::var("SHELL").unwrap_or_default();
        let shell = if shell.is_empty() { "/bin/sh".to_string() } else { shell };
        (shell, vec!["-lc".to_string(), command.to_string()])
    }
}

/// 读干一路输出，只留前 `EXEC_OUTPUT_MAX` 字节；返回（保留的字节, 是否被截断）。
async fn read_capped<R: tokio::io::AsyncRead + Unpin>(mut stream: R) -> (Vec<u8>, bool) {
    let mut kept = Vec::new();
    let mut buf = vec![0u8; 16 * 1024];
    let mut truncated = false;
    loop {
        match stream.read(&mut buf).await {
            Ok(0) => break,
            Ok(n) => {
                let room = EXEC_OUTPUT_MAX - kept.len();
                let take = room.min(n);
                kept.extend_from_slice(&buf[..take]);
                if take < n {
                    truncated = true;
                }
            }
            Err(e) => {
                eprintln!("[daemon] 读命令输出失败：{e}");
                break;
            }
        }
    }
    (kept, truncated)
}

/// 等进程结束；超时杀掉整棵进程树并返回 `timed_out=true`。
async fn wait_with_timeout(child: &mut Child, timeout_ms: u64) -> (Option<std::process::ExitStatus>, bool) {
    let limit = Duration::from_millis(timeout_ms.min(EXEC_TIMEOUT_MAX_MS));
    match tokio::time::timeout(limit, child.wait()).await {
        Ok(Ok(status)) => (Some(status), false),
        Ok(Err(e)) => {
            eprintln!("[daemon] 等命令结束失败：{e}");
            (None, false)
        }
        Err(_) => {
            process::kill_tree(child);
            let _ = child.wait().await;
            (None, true)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Arc;
    use std::time::Instant;

    use nion_agent_protocol::crypto::{Identity, Role};
    use nion_agent_protocol::{Approve, Policy, Via};
    use tokio::sync::mpsc;

    use crate::store::{Store, Trust};

    /// 建一个已配对的上下文（发件箱才有收件人），roots 与策略由调用方给。
    fn ctx_in(dir: &Path, roots: Vec<String>) -> Arc<Ctx> {
        let cfg = crate::config::Config {
            relay: "http://127.0.0.1:9".into(),
            name: "测试".into(),
            roots,
            tags: Vec::new(),
            agents: Vec::new(),
            auto_update: false,
        };
        let store = Arc::new(Store::open(&dir.join("daemon.db")).unwrap());
        store
            .set_trust(&Trust { user_id: "u_test".into(), user_box_pub: "BOX".into() })
            .unwrap();
        let (wake, _rx) = mpsc::unbounded_channel();
        Arc::new(Ctx::new(
            cfg,
            store,
            Arc::new(Identity::generate(Role::Device)),
            wake,
        ))
    }

    /// 允许整台机器。
    fn allow_all(ctx: &Ctx) {
        ctx.store
            .set_policy(&Policy { scope: Scope::All, approve: Approve::Ask, spawn: nion_agent_protocol::SpawnApproval::Never })
            .unwrap();
    }

    /// 发件箱里的最后一条业务消息（JSON 便于断言）。
    fn last_msg(ctx: &Ctx) -> serde_json::Value {
        let pending = ctx.store.pending_out(0, 1000).unwrap();
        let (_, _, payload) = pending.last().expect("必须回一条结果");
        serde_json::from_str(payload).unwrap()
    }

    /// 发件箱里的（收件人, 业务消息）。
    fn outbox(ctx: &Ctx) -> Vec<(Option<String>, serde_json::Value)> {
        ctx.store
            .pending_out(0, 1000)
            .unwrap()
            .into_iter()
            .map(|(_, to, payload)| (to, serde_json::from_str(&payload).unwrap()))
            .collect()
    }

    /// 等到发件箱里出现满足条件的消息（最多 10 秒）。
    async fn wait_outbox(
        ctx: &Ctx,
        what: &str,
        pred: impl Fn(Option<&str>, &serde_json::Value) -> bool,
    ) -> (Option<String>, serde_json::Value) {
        for _ in 0..500 {
            for (to, msg) in outbox(ctx) {
                if pred(to.as_deref(), &msg) {
                    return (to, msg);
                }
            }
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
        panic!("等待「{what}」超时，发件箱：{:#?}", outbox(ctx));
    }

    /// 设备间请求的 `via`。
    fn via() -> Via {
        Via { worker: "w_caller".into(), agent: "omp".into(), title: "发起方".into() }
    }

    /// roots 内放行；字符串前缀相同但其实是兄弟目录的拒绝；`..` 逃逸拒绝。
    #[tokio::test]
    async fn scope_roots_allow_inside_and_reject_escapes() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().join("a");
        let sibling = dir.path().join("ab");
        let outside = dir.path().join("outside");
        for path in [&root, &sibling, &outside] {
            std::fs::create_dir(path).unwrap();
        }
        std::fs::write(root.join("in.txt"), b"hi").unwrap();
        std::fs::write(sibling.join("in.txt"), b"hi").unwrap();
        let ctx = ctx_in(dir.path(), vec![root.to_string_lossy().into_owned()]);

        handle(
            ctx.clone(),
            Msg::FsRead {
                req: "r_ok".into(),
                path: root.join("in.txt").to_string_lossy().into_owned(),
                offset: 0,
                limit: 10,
                via: None,
            },
        )
        .await;
        assert_eq!(last_msg(&ctx)["type"], "fs.read_result");

        // `/…/ab` 和 root `/…/a` 只是字符串前缀相同，不构成父子关系。
        handle(
            ctx.clone(),
            Msg::FsRead {
                req: "r_sibling".into(),
                path: sibling.join("in.txt").to_string_lossy().into_owned(),
                offset: 0,
                limit: 10,
                via: None,
            },
        )
        .await;
        let msg = last_msg(&ctx);
        assert_eq!(msg["type"], "op.error");
        assert_eq!(msg["code"], "out_of_scope", "{msg}");

        // `..` 绕过 root 目录本身，规范化后就跑到 root 外面了。
        let escape = format!("{}/../outside/in.txt", root.display());
        std::fs::write(outside.join("in.txt"), b"hi").unwrap();
        handle(ctx.clone(), Msg::FsRead { req: "r_dots".into(), path: escape, offset: 0, limit: 10, via: None }).await;
        let msg = last_msg(&ctx);
        assert_eq!(msg["type"], "op.error");
        assert_eq!(msg["code"], "out_of_scope", "{msg}");
    }

    /// root 里的符号链接指向外面：规范化会跟过去，结果必须是 `out_of_scope`。
    #[cfg(unix)]
    #[tokio::test]
    async fn scope_roots_reject_symlink_pointing_outside() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().join("root");
        let outside = dir.path().join("outside");
        std::fs::create_dir(&root).unwrap();
        std::fs::create_dir(&outside).unwrap();
        std::fs::write(outside.join("secret.txt"), b"secret").unwrap();
        std::os::unix::fs::symlink(outside.join("secret.txt"), root.join("link")).unwrap();
        let ctx = ctx_in(dir.path(), vec![root.to_string_lossy().into_owned()]);

        handle(
            ctx.clone(),
            Msg::FsRead {
                req: "r_link".into(),
                path: root.join("link").to_string_lossy().into_owned(),
                offset: 0,
                limit: 10,
                via: None,
            },
        )
        .await;
        let msg = last_msg(&ctx);
        assert_eq!(msg["type"], "op.error");
        assert_eq!(msg["code"], "out_of_scope", "{msg}");
    }

    /// `scope=all` 时 roots 外的路径也放行。
    #[tokio::test]
    async fn scope_all_allows_outside_path() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().join("root");
        std::fs::create_dir(&root).unwrap();
        std::fs::write(dir.path().join("out.txt"), b"outside").unwrap();
        let ctx = ctx_in(dir.path(), vec![root.to_string_lossy().into_owned()]);
        allow_all(&ctx);

        handle(
            ctx.clone(),
            Msg::FsRead {
                req: "r_all".into(),
                path: dir.path().join("out.txt").to_string_lossy().into_owned(),
                offset: 0,
                limit: 100,
                via: None,
            },
        )
        .await;
        assert_eq!(last_msg(&ctx)["type"], "fs.read_result");
    }

    /// 分两块写（首块截断、次块追加），再分两块读：拼起来必须等于原始字节，`eof` 只在末尾为真。
    #[tokio::test]
    async fn fs_write_then_read_in_two_chunks() {
        let dir = tempfile::tempdir().unwrap();
        let ctx = ctx_in(dir.path(), vec![dir.path().to_string_lossy().into_owned()]);
        let data: Vec<u8> = (0..200_000u32).map(|i| (i % 251) as u8).collect();
        let (head, tail) = data.split_at(100_000);
        let path = dir.path().join("big.bin").to_string_lossy().into_owned();

        handle(
            ctx.clone(),
            Msg::FsWrite { req: "r_w1".into(), path: path.clone(), data: STANDARD.encode(head), append: false, via: None },
        )
        .await;
        let msg = last_msg(&ctx);
        assert_eq!(msg["type"], "fs.write_result", "{msg}");
        assert_eq!(msg["size"], 100_000);

        handle(
            ctx.clone(),
            Msg::FsWrite { req: "r_w2".into(), path: path.clone(), data: STANDARD.encode(tail), append: true, via: None },
        )
        .await;
        let msg = last_msg(&ctx);
        assert_eq!(msg["type"], "fs.write_result", "{msg}");
        assert_eq!(msg["size"], 200_000);

        handle(ctx.clone(), Msg::FsRead { req: "r_r1".into(), path: path.clone(), offset: 0, limit: 120_000, via: None }).await;
        let first = last_msg(&ctx);
        assert_eq!(first["type"], "fs.read_result", "{first}");
        assert_eq!(first["size"], 200_000);
        assert_eq!(first["offset"], 0);
        assert_eq!(first["eof"], false, "第一块之后还没到文件尾");
        let first_bytes = STANDARD.decode(first["data"].as_str().unwrap()).unwrap();

        handle(ctx.clone(), Msg::FsRead { req: "r_r2".into(), path, offset: 120_000, limit: 500_000, via: None }).await;
        let second = last_msg(&ctx);
        assert_eq!(second["type"], "fs.read_result", "{second}");
        assert_eq!(second["eof"], true, "读到文件尾必须报 eof");
        let second_bytes = STANDARD.decode(second["data"].as_str().unwrap()).unwrap();
        assert_eq!(second_bytes.len(), 80_000);

        let mut joined = first_bytes;
        joined.extend_from_slice(&second_bytes);
        assert_eq!(joined, data);
    }

    /// 解码后超过 512 KiB 的块必须回 `too_large`，并且不落盘。
    #[tokio::test]
    async fn fs_write_over_chunk_limit_is_too_large() {
        let dir = tempfile::tempdir().unwrap();
        let ctx = ctx_in(dir.path(), vec![dir.path().to_string_lossy().into_owned()]);
        let path = dir.path().join("huge.bin");
        let data = STANDARD.encode(vec![0u8; FS_CHUNK_MAX + 1]);

        handle(
            ctx.clone(),
            Msg::FsWrite { req: "r_big".into(), path: path.to_string_lossy().into_owned(), data, append: false, via: None },
        )
        .await;
        let msg = last_msg(&ctx);
        assert_eq!(msg["type"], "op.error", "{msg}");
        assert_eq!(msg["code"], "too_large", "{msg}");
        assert!(!path.exists(), "超限的块不该写出一半文件");
    }

    /// 输出超过上限：只留前 `EXEC_OUTPUT_MAX` 字节，`truncated=true`，进程本身照常跑完。
    #[cfg(unix)]
    #[tokio::test]
    async fn shell_exec_truncates_long_output() {
        let dir = tempfile::tempdir().unwrap();
        let ctx = ctx_in(dir.path(), vec![dir.path().to_string_lossy().into_owned()]);
        // awk 一次写完 552000 字节就正常退出：不靠管道杀上游，`pipefail` 之类的 shell 设置也不影响退出码。
        let command = r#"awk 'BEGIN{for(i=0;i<8000;i++)print "0123456789012345678901234567890123456789012345678901234567890123456789"}'"#;

        handle(
            ctx.clone(),
            Msg::ShellExec {
                req: "r_out".into(),
                cwd: dir.path().to_string_lossy().into_owned(),
                command: command.into(),
                timeout_ms: 60_000,
                via: None,
            },
        )
        .await;
        let msg = last_msg(&ctx);
        assert_eq!(msg["type"], "shell.exec_result", "{msg}");
        assert_eq!(msg["truncated"], true, "{msg}");
        assert_eq!(msg["timed_out"], false);
        assert_eq!(msg["stdout"].as_str().unwrap().len(), EXEC_OUTPUT_MAX);
        assert_eq!(msg["exit_code"], 0);
    }

    /// 超时要杀整棵进程树并立刻返回，不能等到命令自己结束。
    #[cfg(unix)]
    #[tokio::test]
    async fn shell_exec_timeout_kills_tree() {
        let dir = tempfile::tempdir().unwrap();
        let ctx = ctx_in(dir.path(), vec![dir.path().to_string_lossy().into_owned()]);

        let started = Instant::now();
        handle(
            ctx.clone(),
            Msg::ShellExec {
                req: "r_sleep".into(),
                cwd: dir.path().to_string_lossy().into_owned(),
                command: "sleep 5".into(),
                timeout_ms: 300,
                via: None,
            },
        )
        .await;
        let elapsed = started.elapsed();
        let msg = last_msg(&ctx);
        assert_eq!(msg["type"], "shell.exec_result", "{msg}");
        assert_eq!(msg["timed_out"], true, "{msg}");
        assert!(msg["exit_code"].is_null(), "{msg}");
        assert!(elapsed < Duration::from_secs(3), "超时后必须马上返回，实际 {elapsed:?}");
    }

    /// `approve=ask` 时别的设备 `shell.exec` 先出 `mesh.approval`（`op` 带原命令、不带 req/via），
    /// 手机同意后才执行，结果回给发起的设备。
    #[tokio::test]
    async fn peer_exec_needs_approval_then_runs() {
        let dir = tempfile::tempdir().unwrap();
        let ctx = ctx_in(dir.path(), vec![dir.path().to_string_lossy().into_owned()]);
        let marker = dir.path().join("ran");
        let command = format!("touch {}", marker.display());
        let msg = Msg::ShellExec {
            req: "r_exec".into(),
            cwd: dir.path().to_string_lossy().into_owned(),
            command: command.clone(),
            timeout_ms: 5_000,
            via: Some(via()),
        };

        let task = tokio::spawn({
            let ctx = ctx.clone();
            async move { handle_device(ctx, "d_peer".into(), msg).await }
        });
        let (to, card) = wait_outbox(&ctx, "审批卡片", |_, m| m["type"] == "mesh.approval").await;
        assert_eq!(to.as_deref(), Some("u_test"), "审批卡片发给手机");
        assert_eq!(card["from"], "d_peer");
        assert_eq!(card["via"]["worker"], "w_caller");
        assert_eq!(card["op"]["type"], "shell.exec");
        assert_eq!(card["op"]["command"], command.as_str());
        assert!(card["op"].get("req").is_none(), "op 里不能带 req：{card}");
        assert!(card["op"].get("via").is_none(), "op 里不能带 via：{card}");
        assert!(!marker.exists(), "手机同意之前不能执行");
        assert!(!task.is_finished());

        assert!(ctx.approvals.decide(card["approval"].as_str().unwrap(), true));
        task.await.unwrap();
        let (to, result) = wait_outbox(&ctx, "执行结果", |_, m| m["type"] == "shell.exec_result").await;
        assert_eq!(to.as_deref(), Some("d_peer"), "结果回给发起的设备");
        assert_eq!(result["exit_code"], 0, "{result}");
        assert!(marker.exists(), "同意之后必须真的执行");
    }

    /// 手机拒绝 → `op.error denied`，命令不能执行。
    #[tokio::test]
    async fn peer_exec_denied_is_op_error() {
        let dir = tempfile::tempdir().unwrap();
        let ctx = ctx_in(dir.path(), vec![dir.path().to_string_lossy().into_owned()]);
        let marker = dir.path().join("ran");
        let msg = Msg::ShellExec {
            req: "r_deny".into(),
            cwd: dir.path().to_string_lossy().into_owned(),
            command: format!("touch {}", marker.display()),
            timeout_ms: 5_000,
            via: Some(via()),
        };
        let task = tokio::spawn({
            let ctx = ctx.clone();
            async move { handle_device(ctx, "d_peer".into(), msg).await }
        });
        let (_, card) = wait_outbox(&ctx, "审批卡片", |_, m| m["type"] == "mesh.approval").await;
        ctx.approvals.decide(card["approval"].as_str().unwrap(), false);
        task.await.unwrap();

        let (to, error) = wait_outbox(&ctx, "拒绝", |_, m| m["type"] == "op.error").await;
        assert_eq!(to.as_deref(), Some("d_peer"));
        assert_eq!(error["code"], "denied", "{error}");
        assert!(!marker.exists(), "拒绝之后不能执行");
    }

    /// 读文件不审批、直接回结果；写文件的审批卡片里 `data` 换成解码后的 `size`。
    #[tokio::test]
    async fn peer_read_needs_no_approval_and_write_card_has_size() {
        let dir = tempfile::tempdir().unwrap();
        let ctx = ctx_in(dir.path(), vec![dir.path().to_string_lossy().into_owned()]);
        let file = dir.path().join("a.txt");
        std::fs::write(&file, b"hello").unwrap();

        handle_device(
            ctx.clone(),
            "d_peer".into(),
            Msg::FsRead {
                req: "r_read".into(),
                path: file.to_string_lossy().into_owned(),
                offset: 0,
                limit: 100,
                via: Some(via()),
            },
        )
        .await;
        let (to, result) = wait_outbox(&ctx, "读结果", |_, m| m["type"] == "fs.read_result").await;
        assert_eq!(to.as_deref(), Some("d_peer"));
        assert_eq!(result["req"], "r_read");
        assert!(
            !outbox(&ctx).iter().any(|(_, m)| m["type"] == "mesh.approval"),
            "读文件不需要审批"
        );

        // 写文件：卡片里是 size，没有 data；同意后落盘。
        let data = STANDARD.encode("内容".as_bytes());
        let task = tokio::spawn({
            let ctx = ctx.clone();
            let path = dir.path().join("b.txt").to_string_lossy().into_owned();
            async move {
                handle_device(
                    ctx,
                    "d_peer".into(),
                    Msg::FsWrite { req: "r_write".into(), path, data, append: false, via: Some(via()) },
                )
                .await
            }
        });
        let (_, card) = wait_outbox(&ctx, "写审批", |_, m| m["type"] == "mesh.approval").await;
        assert_eq!(card["op"]["type"], "fs.write");
        assert_eq!(card["op"]["size"], 6, "size 是解码后的字节数：{card}");
        assert!(card["op"].get("data").is_none(), "卡片里不能带 data：{card}");
        assert!(!dir.path().join("b.txt").exists());
        ctx.approvals.decide(card["approval"].as_str().unwrap(), true);
        task.await.unwrap();
        assert_eq!(std::fs::read_to_string(dir.path().join("b.txt")).unwrap(), "内容");
    }
}
