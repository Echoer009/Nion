//! relay 的签名 HTTP 客户端（协议 §2、§3）。
//!
//! 每个请求带四个认证头；签名对象里的 path 从 `/v2` 起，不含 relay 基址前缀（`https://echonion.org/agent`
//! 的 `/agent` 不算）和查询串，所以这里把 path 单独传，不拼基址。

use std::sync::Arc;
use std::time::Duration;

use anyhow::{bail, Context, Result};
use nion_agent_protocol::crypto::Identity;
use nion_agent_protocol::{now_ms, ApiError, Me, PairOffer, PutMe};
use reqwest::{Method, StatusCode};

/// 单个请求的超时。
const TIMEOUT: Duration = Duration::from_secs(30);

/// 连 relay 的签名 HTTP 客户端。
pub struct Api {
    client: reqwest::Client,
    /// 去掉结尾斜杠的基址，例如 `https://echonion.org/agent`。
    base: String,
    identity: Arc<Identity>,
}

impl Api {
    /// 建客户端。`base` 是 relay 基址（可以带路径前缀）。
    pub fn new(base: &str, identity: Arc<Identity>) -> Result<Self> {
        let client = reqwest::Client::builder()
            .timeout(TIMEOUT)
            .build()
            .context("创建 HTTP 客户端失败")?;
        Ok(Self { client, base: base.trim_end_matches('/').to_string(), identity })
    }

    /// `PUT /v2/me`：登记 box 公钥与背书。每次启动都可以重放（幂等）。
    pub async fn put_me(&self) -> Result<Me> {
        let body = serde_json::to_vec(&PutMe {
            box_pub: self.identity.box_pub(),
            box_sig: self.identity.box_sig(),
        })
        .context("序列化 PutMe 失败")?;
        let bytes = self.authed(Method::PUT, "/v2/me", &body).await?;
        serde_json::from_slice(&bytes).context("解析 /v2/me 响应失败")
    }

    /// `POST /v2/pair/offer`：拿一个 10 分钟有效的 pair_id。
    pub async fn pair_offer(&self) -> Result<PairOffer> {
        let bytes = self.authed(Method::POST, "/v2/pair/offer", b"{}").await?;
        serde_json::from_slice(&bytes).context("解析 /v2/pair/offer 响应失败")
    }

    /// `DELETE /v2/me/owner`：设备自己解绑（`nion-daemon unpair`）。
    pub async fn unpair(&self) -> Result<()> {
        self.authed(Method::DELETE, "/v2/me/owner", &[]).await.map(|_| ())
    }

    /// 发一个带签名头的请求，成功时返回响应体字节（`204` 返回空）。
    async fn authed(&self, method: Method, path: &str, body: &[u8]) -> Result<Vec<u8>> {
        let mut request = self
            .client
            .request(method.clone(), format!("{}{path}", self.base))
            .header("content-type", "application/json");
        for (name, value) in self.identity.auth_headers(method.as_str(), path, now_ms(), body) {
            request = request.header(name, value);
        }
        let resp = request
            .body(body.to_vec())
            .send()
            .await
            .with_context(|| format!("请求 {method} {path} 失败"))?;
        let status = resp.status();
        let bytes = resp.bytes().await.with_context(|| format!("读取 {path} 响应失败"))?;
        if !status.is_success() {
            let code = serde_json::from_slice::<ApiError>(&bytes)
                .map(|e| e.error)
                .unwrap_or_else(|_| String::from_utf8_lossy(&bytes).into_owned());
            bail!("relay 拒绝 {method} {path}（{status}）：{code}");
        }
        if status == StatusCode::NO_CONTENT {
            return Ok(Vec::new());
        }
        Ok(bytes.to_vec())
    }
}
