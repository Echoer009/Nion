//! 业务错误的统一响应：状态码 + `{"error":"<code>"}`（协议 §3）。

use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::Json;
use nion_agent_protocol::ApiError as ApiErrorBody;

/// 一个业务错误：HTTP 状态 + 协议里的错误码。
#[derive(Debug, Clone, Copy)]
pub struct ApiError {
    /// 响应状态码。
    pub status: StatusCode,
    /// 协议定义的错误码，写进 `{"error": …}`。
    pub code: &'static str,
}

impl ApiError {
    /// 400：请求体或参数不合规。
    pub fn bad_request(code: &'static str) -> ApiError {
        ApiError { status: StatusCode::BAD_REQUEST, code }
    }

    /// 401：认证失败（时钟偏差、签名不对、角色冲突、未登录）。
    pub fn unauthorized(code: &'static str) -> ApiError {
        ApiError { status: StatusCode::UNAUTHORIZED, code }
    }

    /// 403：已认证但没有这个操作的权限。
    pub fn forbidden(code: &'static str) -> ApiError {
        ApiError { status: StatusCode::FORBIDDEN, code }
    }

    /// 404：对象不存在或对该调用者不可见。
    pub fn not_found(code: &'static str) -> ApiError {
        ApiError { status: StatusCode::NOT_FOUND, code }
    }

    /// 409：与当前状态冲突（已 claim、超设备上限、jti 已用、已是成员）。
    pub fn conflict(code: &'static str) -> ApiError {
        ApiError { status: StatusCode::CONFLICT, code }
    }

    /// 410：对象曾经存在但已过期。
    pub fn gone(code: &'static str) -> ApiError {
        ApiError { status: StatusCode::GONE, code }
    }

    /// 413：请求体超过上限。
    pub fn payload_too_large() -> ApiError {
        ApiError { status: StatusCode::PAYLOAD_TOO_LARGE, code: "body_too_large" }
    }

    /// 500：sqlite 出错；错误细节只进日志，不回给客户端。
    pub fn db(e: rusqlite::Error) -> ApiError {
        tracing::error!(error = %e, "sqlite 操作失败");
        ApiError { status: StatusCode::INTERNAL_SERVER_ERROR, code: "db_error" }
    }
}

impl IntoResponse for ApiError {
    /// 错误体固定是 `{"error": code}`，客户端按 code 分支。
    fn into_response(self) -> Response {
        (self.status, Json(ApiErrorBody { error: self.code.to_string() })).into_response()
    }
}
