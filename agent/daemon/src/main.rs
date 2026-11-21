//! `nion-daemon`：手机上的伙伴当 Router，本机 agent 当 Worker。
//!
//! 子命令：`pair`（配对）/ `run`（常驻）/ `install` / `uninstall`（开机自启）/ `status`（自检）。

mod acp;
mod agents;
mod banner;
mod config;
mod hub;
mod pair;
mod process;
mod relay;
mod service;
mod store;
mod worker;

use std::sync::Arc;

use anyhow::{bail, Result};
use clap::{Parser, Subcommand};
use tokio::sync::mpsc;

use crate::config::Config;
use crate::hub::{Ctx, Hub};
use crate::store::Store;

/// 命令行参数。
#[derive(Parser, Debug)]
#[command(name = "nion-daemon", version, about = "Nion Super Agent 本机 daemon")]
struct Cli {
    #[command(subcommand)]
    command: Cmd,
}

/// 子命令。
#[derive(Subcommand, Debug)]
enum Cmd {
    /// 与手机配对：打印配对码，批准后把凭据写进配置
    Pair {
        /// relay 基址，例如 https://echonion.org/agent
        #[arg(long)]
        relay: String,
        /// 设备显示名（默认用主机名）
        #[arg(long)]
        name: Option<String>,
    },
    /// 常驻运行：连 relay，按协议驱动本机 agent
    Run,
    /// 注册开机自启
    Install,
    /// 取消开机自启
    Uninstall,
    /// 打印配置、探测到的 agent 与本地 Worker
    Status,
}

fn main() -> Result<()> {
    let cli = Cli::parse();
    let runtime = tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build()?;
    runtime.block_on(async move {
        match cli.command {
            Cmd::Pair { relay, name } => pair::run(&relay, name).await,
            Cmd::Run => run_daemon().await,
            Cmd::Install => service::install(),
            Cmd::Uninstall => service::uninstall(),
            Cmd::Status => service::status().await,
        }
    })
}

/// `run`：装配持久化、Hub 与 relay 客户端，常驻到进程退出。
async fn run_daemon() -> Result<()> {
    let cfg = Config::load()?;
    if cfg.device_token.is_empty() {
        bail!("还没配对：先运行 nion-daemon pair --relay <url>");
    }
    eprintln!(
        "[daemon] 启动 nion-daemon {}（{}，relay {}）",
        env!("CARGO_PKG_VERSION"),
        config::os_name(),
        cfg.base_url()
    );

    let store = Arc::new(Store::open(&Config::db_path())?);
    let (wake_tx, wake_rx) = mpsc::unbounded_channel();
    let ctx = Arc::new(Ctx::new(cfg, store, wake_tx));
    let hub = Arc::new(Hub::new(ctx.clone()));

    // 上次没跑完的 Worker：能恢复的等下次发言恢复会话，不能恢复的标 failed。
    if let Err(e) = hub.restore().await {
        eprintln!("[daemon] 恢复上次的 Worker 失败：{e:#}");
    }

    relay::run(ctx, hub, wake_rx).await
}
