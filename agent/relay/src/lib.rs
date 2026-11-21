//! nion-relay：Super Agent 的存储转发中继（HTTP 接口 + WebSocket 通道），协议 v2。
//!
//! relay 靠签名认人、按绑定关系路由，只转发密文。线协议见 `docs/super-agent/protocol.md`。

pub mod auth;
pub mod config;
pub mod db;
pub mod error;
pub mod hub;
pub mod http;
pub mod ws;

use std::sync::Arc;

use axum::routing::{delete, get, post};
use axum::Router;

use crate::config::Config;
use crate::db::Db;
use crate::hub::Hub;

/// 全局状态：DB、在线连接表、配置。
pub struct AppState {
    /// sqlite 持久层。
    pub db: Db,
    /// 在线连接表。
    pub hub: Hub,
    /// 运行配置。
    pub config: Config,
}

/// 构造全部 HTTP 路由；测试和 `main` 用同一份。
pub fn build_router(state: Arc<AppState>) -> Router {
    Router::new()
        .route("/v2/health", get(http::health))
        .route("/v2/me", get(http::get_me).put(http::put_me))
        .route("/v2/me/owner", delete(http::device_unpair))
        .route("/v2/pair/offer", post(http::pair_offer))
        .route("/v2/pair/claim", post(http::pair_claim))
        .route("/v2/devices", get(http::devices))
        .route("/v2/devices/{id}", delete(http::device_delete))
        .route("/v2/login/redeem", post(http::redeem))
        .route("/v2/logout", post(http::logout))
        .route("/v2/teams", get(http::teams).post(http::team_create))
        .route("/v2/teams/join", post(http::team_join))
        .route("/v2/teams/{id}", delete(http::team_delete))
        .route("/v2/teams/{id}/invites", post(http::team_invite))
        .route("/v2/teams/{id}/members", get(http::team_members))
        .route("/v2/teams/{id}/members/{account_id}", delete(http::team_remove_member))
        .route("/v2/ws", get(ws::upgrade))
        .with_state(state)
}
