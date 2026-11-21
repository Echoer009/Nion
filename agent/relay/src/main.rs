//! nion-relay 可执行入口：读环境变量 → 打开 sqlite → 起 axum。

use std::sync::Arc;

use nion_relay::config::Config;
use nion_relay::db::Db;
use nion_relay::hub::Hub;
use nion_relay::{build_router, AppState};
use tokio::net::TcpListener;
use tracing_subscriber::EnvFilter;

#[tokio::main]
async fn main() {
    // 日志级别用 RUST_LOG 调，默认 info。
    tracing_subscriber::fmt()
        .with_env_filter(EnvFilter::try_from_default_env().unwrap_or_else(|_| EnvFilter::new("info")))
        .init();

    let config = match Config::from_env() {
        Ok(config) => config,
        Err(e) => {
            eprintln!("配置错误：{e}");
            std::process::exit(1);
        }
    };
    let db = match Db::open(&config.db_path) {
        Ok(db) => db,
        Err(e) => {
            eprintln!("打开数据库 {} 失败：{e}", config.db_path);
            std::process::exit(1);
        }
    };
    tracing::info!(
        bind = %config.bind,
        db = %config.db_path,
        login = config.auth_pubkey.is_some(),
        invite_base = %config.invite_base,
        "nion-relay 启动"
    );
    let bind = config.bind.clone();
    let state = Arc::new(AppState { db, hub: Hub::new(), config });
    let app = build_router(state);

    let listener = match TcpListener::bind(&bind).await {
        Ok(listener) => listener,
        Err(e) => {
            eprintln!("监听 {bind} 失败：{e}");
            std::process::exit(1);
        }
    };
    tracing::info!(bind = %bind, "开始接受连接");
    if let Err(e) = axum::serve(listener, app).with_graceful_shutdown(shutdown_signal()).await {
        eprintln!("服务异常退出：{e}");
    }
}

/// 收到 SIGINT/SIGTERM 时优雅退出，让 docker stop 有时间关连接。
async fn shutdown_signal() {
    let ctrl_c = async {
        let _ = tokio::signal::ctrl_c().await;
    };
    #[cfg(unix)]
    let terminate = async {
        if let Ok(mut signal) = tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate()) {
            signal.recv().await;
        }
    };
    #[cfg(not(unix))]
    let terminate = std::future::pending::<()>();
    tokio::select! {
        _ = ctrl_c => {}
        _ = terminate => {}
    }
    tracing::info!("收到退出信号，正在关闭");
}
