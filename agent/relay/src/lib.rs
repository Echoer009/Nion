//! nion-relay：Super Agent 的存储转发中继（HTTP 配对接口 + WebSocket 通道）。
//!
//! 只解析信封（`send` / `ack`），业务消息原样透传。线协议见 `docs/super-agent/protocol.md`。

pub mod config;
pub mod db;
pub mod hub;
pub mod http;
pub mod ws;

use std::sync::Arc;

use axum::routing::{delete, get, post};
use axum::Router;
use rand::rngs::OsRng;
use rand::RngCore;
use sha2::{Digest, Sha256};

use crate::config::Config;
use crate::db::Db;
use crate::hub::Hub;

/// 全局状态：DB、在线连接表、配置（含 owner 密钥）。
pub struct AppState {
    pub db: Db,
    pub hub: Hub,
    pub config: Config,
}

/// 构造全部 HTTP 路由；测试和 `main` 用同一份。
pub fn build_router(state: Arc<AppState>) -> Router {
    Router::new()
        .route("/v1/health", get(http::health))
        .route("/v1/pair/start", post(http::pair_start))
        .route("/v1/pair/wait", post(http::pair_wait))
        .route("/v1/pair/claim", post(http::pair_claim))
        .route("/v1/devices", get(http::devices))
        .route("/v1/devices/{id}", delete(http::device_delete))
        .route("/v1/ws", get(ws::upgrade))
        .with_state(state)
}

/// 设备凭据的 SHA-256 十六进制摘要（relay 只存摘要，不存原文）。
pub fn token_hash(token: &str) -> String {
    let digest = Sha256::digest(token.as_bytes());
    let mut out = String::with_capacity(digest.len() * 2);
    for byte in digest {
        out.push_str(&format!("{byte:02x}"));
    }
    out
}

/// 生成 `dev_` + 12 位小写字母数字的设备 id。
pub fn new_device_id() -> String {
    let mut buf = [0u8; 12];
    OsRng.fill_bytes(&mut buf);
    const ALPHABET: &[u8] = b"abcdefghijklmnopqrstuvwxyz0123456789";
    let suffix: String = buf.iter().map(|b| ALPHABET[*b as usize % ALPHABET.len()] as char).collect();
    format!("dev_{suffix}")
}

/// 生成 `devtok_` + 32 位随机字母数字的设备凭据。
pub fn new_device_token() -> String {
    let mut buf = [0u8; 32];
    OsRng.fill_bytes(&mut buf);
    const ALPHABET: &[u8] =
        b"abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    let suffix: String = buf.iter().map(|b| ALPHABET[*b as usize % ALPHABET.len()] as char).collect();
    format!("devtok_{suffix}")
}

/// 生成 8 位配对码（无歧义字母表），返回内部形式（无横线）。
pub fn new_pair_code() -> String {
    let mut buf = [0u8; 8];
    OsRng.fill_bytes(&mut buf);
    const ALPHABET: &[u8] = b"ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    buf.iter().map(|b| ALPHABET[*b as usize % ALPHABET.len()] as char).collect()
}

/// 把内部配对码渲染成 `XXXX-XXXX`。
pub fn display_pair_code(code: &str) -> String {
    format!("{}-{}", &code[..4], &code[4..])
}

/// 归一化用户输入的配对码：去横线与空格、转大写。
pub fn normalize_pair_code(input: &str) -> String {
    input.chars().filter(|c| *c != '-' && !c.is_whitespace()).flat_map(|c| c.to_uppercase()).collect()
}

/// 常量时间比较，避免用响应耗时逐字节猜 owner 密钥。
pub fn secret_eq(a: &str, b: &str) -> bool {
    let (a, b) = (a.as_bytes(), b.as_bytes());
    if a.len() != b.len() {
        return false;
    }
    a.iter().zip(b).fold(0u8, |acc, (x, y)| acc | (x ^ y)) == 0
}
