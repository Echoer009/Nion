//! HTTP 接口（协议 §2）：健康检查、配对、设备管理。WebSocket 在 [`crate::ws`]。

use std::sync::Arc;
use std::time::{Duration, Instant};

use axum::extract::{Path, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::Json;
use nion_agent_protocol::{now_ms, DeviceSummary, OWNER_ID};
use serde::Deserialize;
use serde_json::{json, Value};

use crate::db::{Claim, DeviceRow};
use crate::{display_pair_code, new_device_id, new_device_token, new_pair_code, normalize_pair_code, secret_eq, token_hash, AppState};

/// 配对码有效期：10 分钟。
const PAIR_TTL_MS: i64 = 10 * 60 * 1000;

/// `pair/wait` 长轮询上限 50 秒（协议要求 ≤50s，留一点余量给反代超时）。
const PAIR_WAIT_LIMIT: Duration = Duration::from_secs(50);

/// `pair/wait` 轮询间隔。
const PAIR_WAIT_POLL: Duration = Duration::from_millis(500);

/// 统一的错误响应：状态码 + `{"error":"…"}`。
pub struct ApiError(StatusCode, &'static str);

impl ApiError {
    /// 401：凭据无效。
    fn unauthorized() -> ApiError {
        ApiError(StatusCode::UNAUTHORIZED, "unauthorized")
    }
}

impl IntoResponse for ApiError {
    /// 错误体固定是 `{"error": code}`，客户端按 code 分支。
    fn into_response(self) -> Response {
        (self.0, Json(json!({"error": self.1}))).into_response()
    }
}

/// 请求身份：owner 或已批准设备。
#[derive(Debug, Clone)]
pub enum Role {
    Owner,
    Device(DeviceRow),
}

impl Role {
    /// 身份 id：owner 固定 `owner`，设备是自己的 `dev_…`。
    pub fn id(&self) -> &str {
        match self {
            Role::Owner => OWNER_ID,
            Role::Device(d) => &d.id,
        }
    }
}

/// 取 `Authorization: Bearer <凭据>`。
fn bearer(headers: &HeaderMap) -> Option<&str> {
    let value = headers.get(axum::http::header::AUTHORIZATION)?.to_str().ok()?;
    value.strip_prefix("Bearer ").map(|s| s.trim())
}

/// 判定请求身份：owner 密钥或已批准设备凭据，其余一律 401。
pub fn authenticate(state: &AppState, headers: &HeaderMap) -> Result<Role, ApiError> {
    let token = bearer(headers).ok_or_else(ApiError::unauthorized)?;
    if secret_eq(token, &state.config.owner_secret) {
        return Ok(Role::Owner);
    }
    let device = state
        .db
        .device_by_token_hash(&token_hash(token))
        .map_err(|_| ApiError(StatusCode::INTERNAL_SERVER_ERROR, "db_error"))?
        .filter(|d| d.approved)
        .ok_or_else(ApiError::unauthorized)?;
    Ok(Role::Device(device))
}

/// 按设备凭据查设备；未批准的也能查到（`pair/wait` 用）。
fn device_from_token(state: &AppState, headers: &HeaderMap) -> Result<DeviceRow, ApiError> {
    let token = bearer(headers).ok_or_else(ApiError::unauthorized)?;
    state
        .db
        .device_by_token_hash(&token_hash(token))
        .map_err(|_| ApiError(StatusCode::INTERNAL_SERVER_ERROR, "db_error"))?
        .ok_or_else(ApiError::unauthorized)
}

/// 让 owner 看到的设备摘要；在线状态取自连接表。
fn summaries(state: &AppState) -> Result<Vec<DeviceSummary>, ApiError> {
    let devices = state
        .db
        .list_devices()
        .map_err(|_| ApiError(StatusCode::INTERNAL_SERVER_ERROR, "db_error"))?;
    Ok(devices.into_iter().map(|d| d.summary(state.hub.is_online(&d.id))).collect())
}

/// `GET /v1/health`：探活，不需要认证。
pub async fn health() -> Json<Value> {
    Json(json!({"ok": true, "version": env!("CARGO_PKG_VERSION")}))
}

/// `pair/start` 请求体。
#[derive(Deserialize)]
pub struct PairStartReq {
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub os: String,
}

/// `POST /v1/pair/start`：未配对设备自报门面，relay 发凭据 + 配对码。
pub async fn pair_start(
    State(state): State<Arc<AppState>>,
    Json(req): Json<PairStartReq>,
) -> Result<Json<Value>, ApiError> {
    let now = now_ms();
    let device_id = new_device_id();
    let token = new_device_token();
    let code = new_pair_code();
    let expires_at = now + PAIR_TTL_MS;
    // 名称/系统缺失时给个占位，保证 owner 的设备列表有东西可显示。
    let name = if req.name.trim().is_empty() { "未命名设备".to_string() } else { req.name.trim().to_string() };
    let os = if req.os.trim().is_empty() { "unknown".to_string() } else { req.os.trim().to_string() };
    state
        .db
        .create_pairing(&device_id, &name, &os, &token_hash(&token), &code, expires_at, now)
        .map_err(|_| ApiError(StatusCode::INTERNAL_SERVER_ERROR, "db_error"))?;
    tracing::info!(device = %device_id, "配对开始");
    Ok(Json(json!({
        "device_id": device_id,
        "device_token": token,
        "code": display_pair_code(&code),
        "expires_at": expires_at,
    })))
}

/// `POST /v1/pair/wait`：长轮询直到 owner 批准、码过期或 50 秒超时。
pub async fn pair_wait(
    State(state): State<Arc<AppState>>,
    headers: HeaderMap,
) -> Result<Json<Value>, ApiError> {
    let device = device_from_token(&state, &headers)?;
    let deadline = Instant::now() + PAIR_WAIT_LIMIT;
    loop {
        let Some(status) = state
            .db
            .pair_status(&device.id)
            .map_err(|_| ApiError(StatusCode::INTERNAL_SERVER_ERROR, "db_error"))?
        else {
            // 等待期间设备被 owner 删了，凭据随之失效。
            return Err(ApiError::unauthorized());
        };
        if status.approved {
            return Ok(Json(json!({"status": "approved"})));
        }
        if status.expires_at > 0 && now_ms() >= status.expires_at {
            return Ok(Json(json!({"status": "expired"})));
        }
        if Instant::now() >= deadline {
            return Ok(Json(json!({"status": "pending"})));
        }
        tokio::time::sleep(PAIR_WAIT_POLL).await;
    }
}

/// `pair/claim` 请求体。
#[derive(Deserialize)]
pub struct ClaimReq {
    #[serde(default)]
    pub code: String,
}

/// `POST /v1/pair/claim`：owner 输入配对码批准设备。
pub async fn pair_claim(
    State(state): State<Arc<AppState>>,
    headers: HeaderMap,
    Json(req): Json<ClaimReq>,
) -> Result<Json<Value>, ApiError> {
    let role = authenticate(&state, &headers)?;
    if !matches!(role, Role::Owner) {
        return Err(ApiError::unauthorized());
    }
    let code = normalize_pair_code(&req.code);
    match state
        .db
        .claim_code(&code, now_ms())
        .map_err(|_| ApiError(StatusCode::INTERNAL_SERVER_ERROR, "db_error"))?
    {
        Claim::Ok(device) => {
            tracing::info!(device = %device.id, "配对完成");
            Ok(Json(json!({"device": device.summary(false)})))
        }
        Claim::Expired => Err(ApiError(StatusCode::GONE, "code_expired")),
        Claim::NotFound => Err(ApiError(StatusCode::NOT_FOUND, "code_not_found")),
    }
}

/// `GET /v1/devices`：owner 查看已配对设备。
pub async fn devices(
    State(state): State<Arc<AppState>>,
    headers: HeaderMap,
) -> Result<Json<Value>, ApiError> {
    let role = authenticate(&state, &headers)?;
    if !matches!(role, Role::Owner) {
        return Err(ApiError::unauthorized());
    }
    Ok(Json(json!({"devices": summaries(&state)?})))
}

/// `DELETE /v1/devices/{id}`：删除设备，凭据立即失效，在线连接以 4403 关闭。
pub async fn device_delete(
    State(state): State<Arc<AppState>>,
    headers: HeaderMap,
    Path(id): Path<String>,
) -> Result<StatusCode, ApiError> {
    let role = authenticate(&state, &headers)?;
    if !matches!(role, Role::Owner) {
        return Err(ApiError::unauthorized());
    }
    state
        .db
        .delete_device(&id)
        .map_err(|_| ApiError(StatusCode::INTERNAL_SERVER_ERROR, "db_error"))?;
    // 先踢连接再返回：手机收到 204 时对端已经断开。
    state.hub.close(&id, nion_agent_protocol::CLOSE_DEVICE_REMOVED);
    tracing::info!(device = %id, "设备已删除");
    Ok(StatusCode::NO_CONTENT)
}
