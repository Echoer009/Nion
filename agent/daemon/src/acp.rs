//! ACP（Agent Client Protocol）客户端：换行分隔的 JSON-RPC 2.0 over stdio。
//!
//! 面很小，手写即可：请求 / 通知 / 响应 + 逐行解析。stderr 单独一个任务收进环形缓冲，
//! 绝不混进 stdout 的解析。

use std::collections::VecDeque;
use std::path::Path;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use anyhow::{anyhow, bail, Context, Result};
use serde_json::{json, Value};
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader, Lines};
use tokio::process::{Child, ChildStdin, ChildStdout};

use crate::agents::AgentSpec;
use crate::process;

/// stderr 只保留最后这么多行。
const STDERR_LINES: usize = 20;

/// ACP `initialize` 的参数：只声明 `elicitation.form` 能力，不提供 fs / terminal
/// （协议 §8.2）。agent 只有在看到 elicitation 能力时才会向用户提问。
pub fn initialize_params() -> Value {
    json!({
        "protocolVersion": 1,
        "clientCapabilities": {"elicitation": {"form": {}}},
    })
}

/// 一条解析后的 JSON-RPC 消息（请求 / 通知 / 响应统一表示）。
#[derive(Debug, Clone)]
pub struct Incoming {
    /// 请求或响应的 id；通知没有。
    pub id: Option<Value>,
    /// 请求 / 通知的方法名；响应没有。
    pub method: Option<String>,
    pub params: Option<Value>,
    pub result: Option<Value>,
    pub error: Option<Value>,
}

impl Incoming {
    /// 从原始 JSON 构造；三个语义字段都没有就当垃圾丢掉。
    pub fn from_value(v: &Value) -> Option<Self> {
        let id = v.get("id").filter(|i| !i.is_null()).cloned();
        let method = v.get("method").and_then(Value::as_str).map(str::to_string);
        let result = v.get("result").cloned();
        let error = v.get("error").cloned();
        if id.is_none() && method.is_none() && result.is_none() && error.is_none() {
            return None;
        }
        Some(Self { id, method, params: v.get("params").cloned(), result, error })
    }

    /// 是否是响应（没有 method）。
    pub fn is_response(&self) -> bool {
        self.method.is_none()
    }

    /// 响应的 id 转成 u64（ACP 用递增整数）。
    pub fn numeric_id(&self) -> Option<u64> {
        self.id.as_ref().and_then(Value::as_u64)
    }
}

/// 一个 agent 子进程 + 它的 stdio。
pub struct AcpChild {
    child: Child,
    stdin: ChildStdin,
    lines: Lines<BufReader<ChildStdout>>,
    stderr_tail: Arc<Mutex<VecDeque<String>>>,
}

impl AcpChild {
    /// 按配置启动 agent（cwd 已校验过）。
    pub async fn spawn(spec: &AgentSpec, cwd: &Path) -> Result<Self> {
        let (program, args) = spec
            .command
            .split_first()
            .ok_or_else(|| anyhow!("agent {} 的启动命令为空", spec.id))?;
        let mut cmd = process::build_command(program, args, &spec.env, cwd);
        let mut child = cmd
            .spawn()
            .with_context(|| format!("启动 agent 失败：{}", spec.command.join(" ")))?;
        let stdin = child.stdin.take().context("拿不到 agent stdin")?;
        let stdout = child.stdout.take().context("拿不到 agent stdout")?;
        let stderr = child.stderr.take().context("拿不到 agent stderr")?;
        let stderr_tail = Arc::new(Mutex::new(VecDeque::with_capacity(STDERR_LINES)));
        tokio::spawn(drain_stderr(stderr, stderr_tail.clone()));
        Ok(Self { child, stdin, lines: BufReader::new(stdout).lines(), stderr_tail })
    }

    /// 写一行 JSON。
    pub async fn send(&mut self, value: &Value) -> Result<()> {
        let mut line = serde_json::to_string(value).context("序列化 ACP 消息失败")?;
        line.push('\n');
        self.stdin.write_all(line.as_bytes()).await.context("写 agent stdin 失败")?;
        self.stdin.flush().await.context("刷新 agent stdin 失败")?;
        Ok(())
    }

    /// 发一个 JSON-RPC 请求。
    pub async fn request(&mut self, id: u64, method: &str, params: Value) -> Result<()> {
        self.send(&json!({"jsonrpc": "2.0", "id": id, "method": method, "params": params}))
            .await
    }

    /// 发一个 JSON-RPC 通知。
    pub async fn notify(&mut self, method: &str, params: Value) -> Result<()> {
        self.send(&json!({"jsonrpc": "2.0", "method": method, "params": params}))
            .await
    }

    /// 回一个成功响应。
    pub async fn respond_result(&mut self, id: &Value, result: Value) -> Result<()> {
        self.send(&json!({"jsonrpc": "2.0", "id": id, "result": result})).await
    }

    /// 回一个错误响应（不支持的能力都走这里）。
    pub async fn respond_error(&mut self, id: &Value, code: i64, message: &str) -> Result<()> {
        self.send(&json!({"jsonrpc": "2.0", "id": id, "error": {"code": code, "message": message}}))
            .await
    }

    /// 读下一条消息；`None` 表示 agent 的 stdout 已关闭。
    pub async fn next_message(&mut self) -> Option<Incoming> {
        loop {
            match self.lines.next_line().await {
                Ok(Some(line)) => {
                    let line = line.trim();
                    if line.is_empty() {
                        continue;
                    }
                    match serde_json::from_str::<Value>(line) {
                        Ok(v) => {
                            if let Some(m) = Incoming::from_value(&v) {
                                return Some(m);
                            }
                        }
                        Err(e) => eprintln!("[daemon] 忽略 agent 的非 JSON 输出（{e}）"),
                    }
                }
                Ok(None) => return None,
                Err(e) => {
                    eprintln!("[daemon] 读 agent 输出失败：{e}");
                    return None;
                }
            }
        }
    }

    /// 等某个请求的响应（只用于 initialize / session-new 这类必须同步拿结果的调用）。
    pub async fn await_response(&mut self, id: u64, timeout: Duration) -> Result<Value> {
        tokio::time::timeout(timeout, self.await_response_inner(id))
            .await
            .map_err(|_| anyhow!("等待 agent 响应超时（{} 秒）", timeout.as_secs()))?
    }

    /// `await_response` 的实际循环：期间 agent 发来的请求一律回“不支持”。
    async fn await_response_inner(&mut self, id: u64) -> Result<Value> {
        loop {
            let msg = self.next_message().await.ok_or_else(|| anyhow!("agent 进程已退出"))?;
            if msg.is_response() {
                if msg.numeric_id() == Some(id) {
                    if let Some(err) = msg.error {
                        bail!("agent 返回错误：{err}");
                    }
                    return Ok(msg.result.unwrap_or(Value::Null));
                }
                continue;
            }
            if let Some(req_id) = msg.id.clone() {
                self.respond_error(&req_id, -32601, "nion-daemon 不提供该能力").await?;
            }
        }
    }

    /// stderr 末尾若干行，用于失败说明。
    pub fn stderr_tail(&self, lines: usize) -> String {
        let tail = self.stderr_tail.lock().unwrap();
        let start = tail.len().saturating_sub(lines);
        tail.iter().skip(start).cloned().collect::<Vec<_>>().join(" | ")
    }

    /// 取退出状态（刚 EOF 时子进程可能还没被回收，稍等一下）。
    pub async fn exit_status(&mut self) -> Option<std::process::ExitStatus> {
        for _ in 0..10 {
            match self.child.try_wait() {
                Ok(Some(status)) => return Some(status),
                Ok(None) => tokio::time::sleep(Duration::from_millis(30)).await,
                Err(_) => return None,
            }
        }
        None
    }

    /// 杀掉整棵进程树。
    pub fn kill(&mut self) {
        process::kill_tree(&mut self.child);
    }
}

impl Drop for AcpChild {
    /// 兜底：worker 任务被丢弃时不留孤儿进程。
    fn drop(&mut self) {
        process::kill_tree(&mut self.child);
    }
}

/// 后台把 stderr 逐行收进环形缓冲。
async fn drain_stderr(stderr: tokio::process::ChildStderr, tail: Arc<Mutex<VecDeque<String>>>) {
    let mut lines = BufReader::new(stderr).lines();
    while let Ok(Some(line)) = lines.next_line().await {
        let line = line.trim();
        if line.is_empty() {
            continue;
        }
        let mut tail = tail.lock().unwrap();
        if tail.len() == STDERR_LINES {
            tail.pop_front();
        }
        tail.push_back(line.to_string());
    }
}
