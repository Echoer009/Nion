//! 配对用的只读本地页：`127.0.0.1` 随机端口，等手机扫码期间才监听。
//!
//! 页面只有一张卡片：SVG 二维码、`nion://pair?...` 链接、倒计时。不引任何外部资源，
//! 深色 / 浅色跟随 `prefers-color-scheme`。配对完成或超时后调用方直接 abort 掉监听任务。

use std::sync::{Arc, Mutex};
use std::time::Duration;

use anyhow::{Context, Result};
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
use tokio::net::{TcpListener, TcpStream};
use tokio::task::JoinHandle;

use crate::qr;

/// 配对页当前处在哪一步。
#[derive(Clone, Debug, PartialEq)]
pub enum Phase {
    /// 正在安装 / 等常驻服务连上 relay，还没有二维码。
    Preparing,
    /// 二维码已就绪，等手机扫。
    Qr,
    /// 已配对（刚扫完，或打开时就已经配对过）。
    Paired,
    /// 出错了，附一句给用户看的原因。
    Failed(String),
}

/// 配对页当前的状态。
#[derive(Clone)]
pub struct PageState {
    /// 当前步骤。
    pub phase: Phase,
    /// 二维码内容（`nion://pair?...`）。
    pub link: String,
    /// 当前 offer 的 pair_id；变了说明刷新过二维码，页面要换图。
    pub pair_id: String,
    /// Unix 毫秒。
    pub expires_at: i64,
}

/// 配对命令与页面服务共享的状态。
pub type Shared = Arc<Mutex<PageState>>;

/// 建一份共享状态，从「正在准备」开始。
pub fn shared() -> Shared {
    Arc::new(Mutex::new(PageState {
        phase: Phase::Preparing,
        link: String::new(),
        pair_id: String::new(),
        expires_at: 0,
    }))
}

/// 换成新的二维码（重新 offer 时调用），页面进入「扫码」。
pub fn update(state: &Shared, link: String, pair_id: String, expires_at: i64) {
    *state.lock().unwrap() = PageState { phase: Phase::Qr, link, pair_id, expires_at };
}

/// 只改步骤（已配对 / 出错）。
pub fn set_phase(state: &Shared, phase: Phase) {
    state.lock().unwrap().phase = phase;
}

/// 在 127.0.0.1 的随机端口起只读页面，返回端口与监听任务。
pub async fn serve(state: Shared) -> Result<(u16, JoinHandle<()>)> {
    let listener = TcpListener::bind(("127.0.0.1", 0)).await.context("监听配对页端口失败")?;
    let port = listener.local_addr().context("读取配对页端口失败")?.port();
    let task = tokio::spawn(async move {
        loop {
            let Ok((stream, _)) = listener.accept().await else { return };
            let state = state.clone();
            tokio::spawn(async move { handle(stream, state).await });
        }
    });
    Ok((port, task))
}

/// 处理一个 HTTP/1.1 请求：只认 `GET`，只读三个路径。
async fn handle(stream: TcpStream, state: Shared) {
    let (read, mut write) = stream.into_split();
    let mut reader = BufReader::new(read);
    let mut request = String::new();
    if reader.read_line(&mut request).await.is_err() {
        return;
    }
    let path = request.split_whitespace().nth(1).unwrap_or("/").to_string();
    // 请求头读掉即可（没有用到，但要让客户端把请求发完）。
    let mut header = String::new();
    while let Ok(n) = reader.read_line(&mut header).await {
        if n == 0 || header == "\r\n" || header == "\n" {
            break;
        }
        header.clear();
    }

    let (content_type, body) = match path.split('?').next().unwrap_or("/") {
        "/" => ("text/html; charset=utf-8", PAGE.to_string()),
        "/qr.svg" => ("image/svg+xml", qr::svg(&state.lock().unwrap().link).unwrap_or_default()),
        "/state" => ("application/json", state_json(&state)),
        _ => ("text/plain; charset=utf-8", String::new()),
    };
    let status = if body.is_empty() && content_type.starts_with("text/plain") { "404 Not Found" } else { "200 OK" };
    let head = format!(
        "HTTP/1.1 {status}\r\nContent-Type: {content_type}\r\nContent-Length: {}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n",
        body.len()
    );
    let _ = write.write_all(head.as_bytes()).await;
    let _ = write.write_all(body.as_bytes()).await;
    let _ = write.flush().await;
    // 让客户端先收到响应再断开。
    tokio::time::sleep(Duration::from_millis(5)).await;
}

/// `/state`：页面每秒拉一次，按 phase 切换显示，pair_id 变了就换二维码。
fn state_json(state: &Shared) -> String {
    let state = state.lock().unwrap();
    let (phase, message) = match &state.phase {
        Phase::Preparing => ("preparing", ""),
        Phase::Qr => ("qr", ""),
        Phase::Paired => ("paired", ""),
        Phase::Failed(message) => ("failed", message.as_str()),
    };
    serde_json::json!({
        "phase": phase,
        "message": message,
        "pair_id": state.pair_id,
        "expires_at": state.expires_at,
    })
    .to_string()
}

/// 配对页模板（双击安装的小窗口和 `pair` 打开的浏览器页共用）：内容全由 `/state` 驱动，
/// 配色取自 App 默认主题「珊瑚」（与 echonion.org 的 nion.css 一致）。
const PAGE: &str = r#"<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>Nion</title>
<style>
  :root {
    --primary: #e07a4f; --primary-container: #ffdbc7; --on-primary-container: #8b4a25;
    --bg: #f5f0e8; --surface: #ffffff; --on-bg: #1c1b18; --muted: #49453f; --outline: #cbc5bd; --error: #ba1a1a;
    color-scheme: light dark;
  }
  @media (prefers-color-scheme: dark) {
    :root {
      --primary: #f0956e; --primary-container: #6b3518; --on-primary-container: #ffdbc7;
      --bg: #1c1b18; --surface: #2a2724; --on-bg: #f5f0eb; --muted: #cdc5bb; --outline: #4d4741; --error: #ffb4ab;
    }
  }
  * { box-sizing: border-box; }
  html, body { height: 100%; }
  body {
    margin: 0; display: flex; align-items: center; justify-content: center; padding: 16px;
    background: var(--bg); color: var(--on-bg); -webkit-user-select: none; user-select: none;
    font: 15px/1.6 -apple-system, BlinkMacSystemFont, "Segoe UI", "PingFang SC", "Microsoft YaHei", sans-serif;
  }
  .card {
    background: var(--surface); border-radius: 24px; padding: 28px 24px 24px;
    width: 100%; max-width: 360px; text-align: center;
  }
  .brand { display: inline-flex; align-items: center; gap: 8px; font-weight: 600; color: var(--primary); margin-bottom: 14px; }
  .brand-dot { width: 10px; height: 10px; border-radius: 50%; background: var(--primary); }
  h1 { font-size: 20px; margin: 0 0 6px; font-weight: 600; }
  p.sub { margin: 0; color: var(--muted); font-size: 13.5px; }
  .qr { background: #fff; border-radius: 16px; padding: 12px; display: inline-block; line-height: 0; margin-top: 20px; }
  .qr img { width: 220px; height: 220px; }
  .timer { font-size: 12.5px; color: var(--muted); margin-top: 12px; }
  .badge {
    width: 72px; height: 72px; border-radius: 50%; margin: 18px auto 16px; display: flex;
    align-items: center; justify-content: center; font-size: 36px;
    background: var(--primary-container); color: var(--on-primary-container);
  }
  .badge.error { color: var(--error); }
  .spinner {
    width: 36px; height: 36px; margin: 26px auto 18px; border-radius: 50%;
    border: 3px solid var(--primary-container); border-top-color: var(--primary); animation: spin 0.9s linear infinite;
  }
  @keyframes spin { to { transform: rotate(360deg); } }
  [hidden] { display: none !important; }
</style>
</head>
<body>
  <div class="card">
    <div class="brand"><span class="brand-dot"></span>Nion</div>
    <section id="preparing">
      <div class="spinner"></div>
      <h1>正在准备</h1>
      <p class="sub">第一次打开要等十几秒</p>
    </section>
    <section id="qr" hidden>
      <h1>用手机 Nion 扫一扫</h1>
      <p class="sub">手机上打开 Nion → Agent → 连接你的电脑 → 扫码</p>
      <div class="qr"><img id="qr-img" alt="配对二维码" width="220" height="220"></div>
      <div class="timer" id="timer"></div>
    </section>
    <section id="paired" hidden>
      <div class="badge">✓</div>
      <h1>已连接</h1>
      <p class="sub">现在可以在手机上使用这台电脑了</p>
    </section>
    <section id="failed" hidden>
      <div class="badge error">!</div>
      <h1>没连上</h1>
      <p class="sub" id="message"></p>
    </section>
  </div>
<script>
  let pairId = '';
  let expiresAt = 0;
  // 按当前步骤显示对应的一块。
  function show(phase) {
    for (const id of ['preparing', 'qr', 'paired', 'failed']) {
      document.getElementById(id).hidden = id !== phase;
    }
  }
  // 刷新二维码剩余时间。
  function tick() {
    const left = Math.max(0, expiresAt - Date.now());
    const m = Math.floor(left / 60000);
    const s = Math.floor((left % 60000) / 1000);
    document.getElementById('timer').textContent =
      left === 0 ? '二维码过期了，正在换新的…' : `二维码还有 ${m}:${String(s).padStart(2, '0')} 有效`;
  }
  // 拉一次 /state，切换步骤；换了 offer 就换图。
  async function poll() {
    try {
      const s = await (await fetch('/state', { cache: 'no-store' })).json();
      if (s.pair_id && s.pair_id !== pairId) {
        pairId = s.pair_id;
        document.getElementById('qr-img').src = '/qr.svg?p=' + encodeURIComponent(pairId);
      }
      expiresAt = s.expires_at;
      document.getElementById('message').textContent = s.message;
      show(s.phase);
    } catch (e) {}
  }
  poll();
  setInterval(poll, 1000);
  setInterval(tick, 1000);
</script>
</body>
</html>
"#;

#[cfg(test)]
mod tests {
    use super::*;

    /// 本地页只有三个只读路径，端口绑在 127.0.0.1；/state 反映步骤与当前 offer。
    #[tokio::test]
    async fn serves_read_only_pairing_page() {
        let link = "nion://pair?r=https%3A%2F%2Fx&p=p_1&k=KEY&s=SECRET".to_string();
        let state = shared();
        let (port, task) = serve(state.clone()).await.unwrap();

        let mut state_body = String::new();
        read_http(port, "/state", &mut state_body).await;
        assert!(state_body.contains("\"preparing\""), "{state_body}");

        update(&state, link.clone(), "p_1".into(), 1_763_750_600_000);
        let mut page = String::new();
        read_http(port, "/", &mut page).await;
        assert!(page.starts_with("HTTP/1.1 200 OK"), "{page}");
        assert!(page.contains("用手机 Nion 扫一扫"));
        assert!(!page.contains("<script src") && !page.contains("<link"), "不能引外部资源");

        let mut svg = String::new();
        read_http(port, "/qr.svg?p=p_1", &mut svg).await;
        assert!(svg.contains("<svg"));

        let mut state_body = String::new();
        read_http(port, "/state", &mut state_body).await;
        assert!(state_body.contains("\"qr\"") && state_body.contains("\"p_1\""), "{state_body}");

        let mut missing = String::new();
        read_http(port, "/etc/passwd", &mut missing).await;
        assert!(missing.starts_with("HTTP/1.1 404"), "{missing}");

        set_phase(&state, Phase::Failed("连不上".into()));
        let mut state_body = String::new();
        read_http(port, "/state", &mut state_body).await;
        assert!(state_body.contains("\"failed\"") && state_body.contains("连不上"), "{state_body}");
        task.abort();
    }

    /// 发一个极简 GET，把完整响应读回来。
    async fn read_http(port: u16, path: &str, out: &mut String) {
        let mut stream = TcpStream::connect(("127.0.0.1", port)).await.unwrap();
        stream
            .write_all(format!("GET {path} HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n").as_bytes())
            .await
            .unwrap();
        let mut reader = BufReader::new(stream);
        let mut line = String::new();
        while reader.read_line(&mut line).await.unwrap_or(0) > 0 {
            out.push_str(&line);
            line.clear();
        }
    }
}
