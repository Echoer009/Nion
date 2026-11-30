//! `nion-daemon`：手机上的伙伴当 Router，本机 agent 当 Worker。
//!
//! 子命令：`pair`（扫码配对）/ `unpair`（解绑）/ `run`（常驻）/ `install` / `uninstall`（开机自启）/
//! `status`（自检）；不带子命令时在 Windows / macOS 上是双击安装（见 `desktop`）。

#![cfg_attr(windows, windows_subsystem = "windows")]

mod acp;
mod agents;
mod api;
mod ask;
mod blob;
mod config;
#[cfg(any(windows, target_os = "macos"))]
mod desktop;
mod hub;
mod identity;
mod mcp;
mod mesh;
mod pair;
mod pairpage;
mod peer;
mod process;
mod qr;
mod registry;
mod relay;
mod service;
mod sessions;
mod store;
mod update;
mod worker;

use std::sync::Arc;

use anyhow::Result;
use clap::{Parser, Subcommand};
use tokio::sync::mpsc;

use crate::config::Config;
use crate::hub::{Ctx, Hub};
use crate::store::Store;

/// 命令行参数。
#[derive(Parser, Debug)]
#[command(name = "nion-daemon", version, about = "Nion Super Agent 本机 daemon")]
struct Cli {
    /// 不带子命令：Windows / macOS 上是双击安装（装好 + 弹配对窗口），Linux 上打印帮助
    #[command(subcommand)]
    command: Option<Cmd>,
}

/// 子命令。
#[derive(Subcommand, Debug)]
enum Cmd {
    /// 扫码配对：打印二维码并在浏览器打开本地配对页
    Pair {
        /// 已经配对时只打印信任的 user id 后退出（安装脚本用）
        #[arg(long)]
        if_unpaired: bool,
    },
    /// 解除与本机的手机绑定（relay 与本地同时清掉）
    Unpair,
    /// 常驻运行：连 relay，按协议驱动本机 agent
    Run,
    /// 注册开机自启（重复执行 = 刷新服务定义并重启）
    Install {
        /// relay 基址，例如 https://echonion.org/agent（默认 echonion）
        #[arg(long)]
        relay: Option<String>,
    },
    /// 取消开机自启
    Uninstall,
    /// 打印身份、配对状态与识别到的 agent
    Status,
    /// MCP stdio 服务（daemon 给 agent 子进程挂的那个，不手动运行）
    Mcp,
}

fn main() -> Result<()> {
    let cli = Cli::parse();
    // Windows 上是 GUI 子系统（双击和开机自启都不弹黑框）；用户在终端里敲的命令接回父进程的控制台，
    // 常驻的 run 和走管道的 mcp 不接。
    #[cfg(windows)]
    if matches!(cli.command, Some(Cmd::Pair { .. } | Cmd::Unpair | Cmd::Install { .. } | Cmd::Uninstall | Cmd::Status)) {
        unsafe {
            windows_sys::Win32::System::Console::AttachConsole(windows_sys::Win32::System::Console::ATTACH_PARENT_PROCESS);
        }
    }
    let Some(command) = cli.command else {
        #[cfg(any(windows, target_os = "macos"))]
        return desktop::run();
        #[cfg(not(any(windows, target_os = "macos")))]
        {
            use clap::CommandFactory;
            Cli::command().print_help()?;
            return Ok(());
        }
    };
    let runtime = tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build()?;
    runtime.block_on(async move {
        match command {
            Cmd::Pair { if_unpaired } => pair::run(if_unpaired).await,
            Cmd::Unpair => pair::unpair().await,
            Cmd::Run => run_daemon().await,
            Cmd::Install { relay } => service::install(relay.as_deref()),
            Cmd::Uninstall => service::uninstall(),
            Cmd::Status => service::status().await,
            Cmd::Mcp => mcp::stdio(),
        }
    })
}

/// `run`：装配身份、持久化、Hub 与 relay 客户端，常驻到进程退出。
async fn run_daemon() -> Result<()> {
    let cfg = Config::load()?;
    let identity = Arc::new(identity::load_or_create()?);
    eprintln!(
        "[daemon] 启动 nion-daemon {}（{}，relay {}，设备 {}）",
        env!("CARGO_PKG_VERSION"),
        config::os_name(),
        cfg.base_url(),
        identity.id()
    );

    let store = Arc::new(Store::open(&Config::db_path())?);
    if store.trust()?.is_none() {
        eprintln!("[daemon] 还没配对：另开一个终端运行 nion-daemon pair 扫码");
    }
    let (wake_tx, wake_rx) = mpsc::unbounded_channel();
    let ctx = Arc::new(Ctx::new(cfg, store, identity, wake_tx));
    let hub = Arc::new(Hub::new(ctx.clone()));

    // 给 agent 用的本机 MCP 桥（§8.4）：随机端口 + 随机 token，只在内存里。
    match mcp::serve_bridge(ctx.clone(), hub.clone()).await {
        Ok(bridge) => ctx.set_mcp(bridge),
        Err(e) => eprintln!("[daemon] 起 MCP 桥失败，agent 将拿不到 nion_* 工具：{e:#}"),
    }

    // 上次没跑完的 Worker：能恢复的等下次会话时恢复，不能恢复的标 failed。
    if let Err(e) = hub.restore().await {
        eprintln!("[daemon] 恢复上次的 Worker 失败：{e:#}");
    }
    // 装上 / 卸掉 agent 不用重启 daemon，手机上的列表一分钟内跟着变
    tokio::spawn(hub.clone().watch_agents());
    // 定时任务：手机不在线也照常到点触发（§7.9）
    tokio::spawn(hub.clone().run_schedules());
    // 自动更新（§11）：config.toml 里 auto_update = false 时不启动
    if ctx.cfg().auto_update {
        tokio::spawn(update::run(hub.clone()));
    }

    relay::run(ctx, hub, wake_rx).await
}
