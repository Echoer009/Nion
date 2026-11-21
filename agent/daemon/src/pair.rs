//! 配对：`POST /v1/pair/start` 拿码，长轮询 `pair/wait` 等手机批准，成功后写配置。

use std::time::Duration;

use anyhow::{bail, Context, Result};
use serde_json::{json, Value};

use crate::banner;
use crate::config::{host_name, os_name, Config};

/// 长轮询的超时要比 relay 的 50 秒上限长一点。
const WAIT_TIMEOUT: Duration = Duration::from_secs(70);

/// 完整配对流程。
pub async fn run(relay: &str, name: Option<String>) -> Result<()> {
    let base = relay.trim_end_matches('/').to_string();
    let client = reqwest::Client::builder()
        .timeout(Duration::from_secs(30))
        .build()
        .context("创建 HTTP 客户端失败")?;

    let mut cfg = Config::load()?;
    let name = name.unwrap_or_else(|| {
        if cfg.name.is_empty() {
            host_name()
        } else {
            cfg.name.clone()
        }
    });

    let resp = client
        .post(format!("{base}/v1/pair/start"))
        .json(&json!({"name": name, "os": os_name()}))
        .send()
        .await
        .with_context(|| format!("请求 {base}/v1/pair/start 失败"))?;
    if !resp.status().is_success() {
        let status = resp.status();
        let body = resp.text().await.unwrap_or_default();
        bail!("relay 拒绝配对请求（{status}）：{body}");
    }
    let started: Value = resp.json().await.context("解析配对响应失败")?;
    let device_id = started
        .get("device_id")
        .and_then(Value::as_str)
        .ok_or_else(|| anyhow::anyhow!("配对响应缺少 device_id"))?
        .to_string();
    let device_token = started
        .get("device_token")
        .and_then(Value::as_str)
        .ok_or_else(|| anyhow::anyhow!("配对响应缺少 device_token"))?
        .to_string();
    let code = started
        .get("code")
        .and_then(Value::as_str)
        .ok_or_else(|| anyhow::anyhow!("配对响应缺少 code"))?
        .to_string();

    banner::print_code(&code);
    println!("等待手机确认…（Ctrl-C 可放弃）");

    // 长轮询到 approved / expired。
    loop {
        let resp = client
            .post(format!("{base}/v1/pair/wait"))
            .bearer_auth(&device_token)
            .json(&json!({}))
            .timeout(WAIT_TIMEOUT)
            .send()
            .await
            .context("长轮询 pair/wait 失败")?;
        if !resp.status().is_success() {
            let status = resp.status();
            let body = resp.text().await.unwrap_or_default();
            bail!("pair/wait 失败（{status}）：{body}");
        }
        let body: Value = resp.json().await.context("解析 pair/wait 响应失败")?;
        match body.get("status").and_then(Value::as_str) {
            Some("approved") => break,
            Some("expired") => bail!("配对码已过期，请重新运行 nion-daemon pair"),
            // pending：relay 的长轮询到点了，继续等。
            _ => continue,
        }
    }

    cfg.name = name;
    cfg.set_pairing(&base, &device_id, &device_token);
    cfg.save()?;
    println!();
    println!("配对成功：{device_id}（{}）", cfg.name);
    println!("配置已写入 {}", Config::path().display());
    println!("接下来：nion-daemon run（常驻）或 nion-daemon install（注册开机自启）");
    Ok(())
}
