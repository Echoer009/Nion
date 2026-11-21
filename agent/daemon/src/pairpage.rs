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

/// 配对页当前的二维码内容。
#[derive(Clone)]
pub struct PageState {
    /// 二维码内容（`nion://pair?...`）。
    pub link: String,
    /// 当前 offer 的 pair_id；变了说明刷新过二维码，页面要重载。
    pub pair_id: String,
    /// Unix 毫秒。
    pub expires_at: i64,
}

/// 配对命令与页面服务共享的状态。
pub type Shared = Arc<Mutex<PageState>>;

/// 建一份共享状态。
pub fn shared(link: String, pair_id: String, expires_at: i64) -> Shared {
    Arc::new(Mutex::new(PageState { link, pair_id, expires_at }))
}

/// 更新成新的二维码（配对命令重新 offer 时调用）。
pub fn update(state: &Shared, link: String, pair_id: String, expires_at: i64) {
    *state.lock().unwrap() = PageState { link, pair_id, expires_at };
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
        "/" => ("text/html; charset=utf-8", page(&state)),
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

/// `/state`：页面用来看是否刷新过二维码、还剩多少时间。
fn state_json(state: &Shared) -> String {
    let state = state.lock().unwrap();
    serde_json::json!({
        "pair_id": state.pair_id,
        "expires_at": state.expires_at,
    })
    .to_string()
}

/// 配对页 HTML。
fn page(state: &Shared) -> String {
    let state = state.lock().unwrap();
    let link = state.link.replace('&', "&amp;");
    format!(
        r#"<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>连接电脑 · Nion</title>
<style>
  :root {{
    --bg: #f5f6f8; --card: #ffffff; --fg: #17181a; --muted: #6b7280; --line: #e5e7eb; --accent: #3b6cf6;
  }}
  @media (prefers-color-scheme: dark) {{
    :root {{ --bg: #101114; --card: #1a1b1f; --fg: #f2f3f5; --muted: #9aa0aa; --line: #2a2c31; --accent: #6c8cff; }}
  }}
  * {{ box-sizing: border-box; }}
  body {{
    margin: 0; min-height: 100vh; display: flex; align-items: center; justify-content: center;
    background: var(--bg); color: var(--fg);
    font: 15px/1.6 -apple-system, BlinkMacSystemFont, "Segoe UI", "PingFang SC", "Microsoft YaHei", sans-serif;
    padding: 24px;
  }}
  .card {{
    background: var(--card); border: 1px solid var(--line); border-radius: 18px;
    padding: 28px 28px 24px; max-width: 400px; width: 100%; text-align: center;
  }}
  h1 {{ font-size: 19px; margin: 0 0 6px; font-weight: 600; }}
  p.sub {{ margin: 0 0 22px; color: var(--muted); font-size: 13.5px; }}
  .qr {{ background: #fff; border-radius: 12px; padding: 12px; display: inline-block; line-height: 0; }}
  .qr svg {{ width: 240px; height: 240px; }}
  .link {{
    display: block; margin: 20px 0 8px; font-size: 12.5px; color: var(--accent);
    word-break: break-all; text-decoration: none;
  }}
  .timer {{ font-size: 13px; color: var(--muted); margin-top: 14px; }}
  .hint {{ font-size: 12.5px; color: var(--muted); margin-top: 18px; border-top: 1px solid var(--line); padding-top: 16px; }}
  code {{ font-family: ui-monospace, SFMono-Regular, Menlo, monospace; font-size: 12px; }}
</style>
</head>
<body>
  <div class="card">
    <h1>用手机 Nion 扫一扫</h1>
    <p class="sub">配对后这台电脑上的 agent 就能被手机使用</p>
    <div class="qr"><img src="/qr.svg" alt="配对二维码" width="240" height="240"></div>
    <a class="link" href="{link}">{link}</a>
    <div class="timer" id="timer">二维码有效 10 分钟</div>
    <div class="hint">
      手机打不开摄像头时，可以点上面的链接；也可以在本机终端里扫同样的二维码。
      配对完成后这个页面会自动失效，可以关闭。
    </div>
  </div>
<script>
  const state = {{ pairId: "{pair_id}", expiresAt: {expires_at} }};
  const timer = document.getElementById('timer');
  function render() {{
    const left = Math.max(0, state.expiresAt - Date.now());
    const m = Math.floor(left / 60000);
    const s = Math.floor((left % 60000) / 1000);
    timer.textContent = left === 0 ? '二维码已过期，正在刷新…' : `二维码还有 ${{m}}:${{String(s).padStart(2, '0')}} 有效`;
  }}
  render();
  setInterval(render, 1000);
  // 刷新过二维码（pair_id 变了）就整页重载，拿到新的图片与链接。
  setInterval(async () => {{
    try {{
      const next = await (await fetch('/state', {{ cache: 'no-store' }})).json();
      if (next.pair_id !== state.pairId) location.reload();
    }} catch (e) {{}}
  }}, 2000);
</script>
</body>
</html>
"#,
        link = link,
        pair_id = state.pair_id,
        expires_at = state.expires_at,
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 本地页只有两个只读路径，端口绑在 127.0.0.1；页面自带二维码与链接，不引外部资源。
    #[tokio::test]
    async fn serves_read_only_pairing_page() {
        let link = "nion://pair?r=https%3A%2F%2Fx&p=p_1&k=KEY&s=SECRET".to_string();
        let state = shared(link.clone(), "p_1".into(), 1_763_750_600_000);
        let (port, task) = serve(state.clone()).await.unwrap();

        let mut page = String::new();
        read_http(port, "/", &mut page).await;
        assert!(page.starts_with("HTTP/1.1 200 OK"), "{page}");
        assert!(page.contains("用手机 Nion 扫一扫"));
        assert!(page.contains("/qr.svg"));
        assert!(page.contains("nion://pair?r=https%3A%2F%2Fx&amp;p=p_1"), "链接要转义 &");
        assert!(!page.contains("http://") || !page.contains("<script src"), "不能引外部资源");

        let mut svg = String::new();
        read_http(port, "/qr.svg", &mut svg).await;
        assert!(svg.contains("<svg"));

        let mut state_body = String::new();
        read_http(port, "/state", &mut state_body).await;
        assert!(state_body.contains("\"p_1\""));

        let mut missing = String::new();
        read_http(port, "/etc/passwd", &mut missing).await;
        assert!(missing.starts_with("HTTP/1.1 404"), "{missing}");

        // 重新 offer 后 /state 反映新的 pair_id（页面靠它决定是否重载）。
        update(&state, link, "p_2".into(), 1_763_750_700_000);
        let mut state_body = String::new();
        read_http(port, "/state", &mut state_body).await;
        assert!(state_body.contains("\"p_2\""));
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
