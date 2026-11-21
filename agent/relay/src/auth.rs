//! 请求认证（协议 §2）：四个签名头推出 principal，HTTP 与 WS 握手共用。
//!
//! `path` 用 relay 实际看到的 URI path（反代已剥掉 `/agent` 前缀），即 `/v2/…`。

use std::sync::Arc;

use axum::body::{Body, Bytes};
use axum::extract::FromRequest;
use axum::http::request::Parts;
use axum::http::Request;
use nion_agent_protocol::crypto::{self, Role};
use nion_agent_protocol::{now_ms, MAX_FRAME_BYTES, MAX_CLOCK_SKEW_MS};

use crate::db::{Principal, PrincipalOutcome};
use crate::error::ApiError;
use crate::AppState;

/// 认证后的请求：principal + 原始 body 字节（验签用的就是它，handler 直接解析）。
pub struct Auth {
    /// 调用者的 principal（第一次认证成功时已创建）。
    pub principal: Principal,
    /// 请求体原始字节。
    pub body: Bytes,
    /// 全局状态：handler 不再单独抽 `State`。
    pub state: Arc<AppState>,
}

impl FromRequest<Arc<AppState>> for Auth {
    type Rejection = ApiError;

    /// 读 body 原始字节 → 验签 → 取/建 principal。
    async fn from_request(req: Request<Body>, state: &Arc<AppState>) -> Result<Auth, ApiError> {
        let (parts, body) = req.into_parts();
        let body = axum::body::to_bytes(body, MAX_FRAME_BYTES)
            .await
            .map_err(|_| ApiError::payload_too_large())?;
        let principal = verify(state, &parts, &body)?;
        Ok(Auth { principal, body, state: state.clone() })
    }
}

/// 四个认证头（协议 §2）。
struct Credentials {
    /// 声明自己是谁。
    role: Role,
    /// sign 公钥（b64）。
    sign_pub: String,
    /// 毫秒时间戳。
    ts: i64,
    /// 签名（b64）。
    sig: String,
}

/// 从请求头取出四个认证头；缺字段或格式不对按签名无效处理（协议只定义了 bad_signature）。
fn credentials(parts: &Parts) -> Result<Credentials, ApiError> {
    let header = |name: &'static str| -> Result<&str, ApiError> {
        parts
            .headers
            .get(name)
            .ok_or_else(|| ApiError::unauthorized("bad_signature"))?
            .to_str()
            .map_err(|_| ApiError::unauthorized("bad_signature"))
    };
    let role = Role::parse(header("X-Nion-Role")?).ok_or_else(|| ApiError::unauthorized("bad_signature"))?;
    let ts: i64 = header("X-Nion-Ts")?
        .parse()
        .map_err(|_| ApiError::unauthorized("bad_signature"))?;
    Ok(Credentials {
        role,
        sign_pub: header("X-Nion-Key")?.to_string(),
        ts,
        sig: header("X-Nion-Sig")?.to_string(),
    })
}

/// 验一个请求：时钟偏差 → 签名 → principal（首次创建，角色不可改）。
fn verify(state: &AppState, parts: &Parts, body: &[u8]) -> Result<Principal, ApiError> {
    let creds = credentials(parts)?;
    if (now_ms() - creds.ts).abs() > MAX_CLOCK_SKEW_MS {
        return Err(ApiError::unauthorized("clock_skew"));
    }
    let Some(sign_pub) = crypto::unb64_32(&creds.sign_pub) else {
        return Err(ApiError::unauthorized("bad_signature"));
    };
    let ok = crypto::verify_request(
        &creds.sign_pub,
        &creds.sig,
        creds.role,
        parts.method.as_str(),
        parts.uri.path(),
        creds.ts,
        body,
    );
    if !ok {
        return Err(ApiError::unauthorized("bad_signature"));
    }
    let id = crypto::principal_id(creds.role, &sign_pub);
    match state.db.principal_or_create(&id, creds.role, &creds.sign_pub, now_ms()).map_err(ApiError::db)? {
        PrincipalOutcome::Ok(principal) => Ok(principal),
        PrincipalOutcome::RoleMismatch => Err(ApiError::unauthorized("role_mismatch")),
    }
}
