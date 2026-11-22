//! 双击安装（Windows / macOS）：不带子命令启动时，把自己装进用户目录、注册开机自启，
//! 再弹一个小窗口显示配对二维码；手机扫完窗口显示「已连接」，几秒后自己关掉。
//!
//! 窗口是系统自带的 WebView（Windows WebView2、macOS WKWebView），加载的就是 `pair`
//! 用的那张本地配对页，所以两条路径只有一份页面和一份配对逻辑。

use std::path::{Path, PathBuf};
use std::time::Duration;

use anyhow::{Context, Result};
use tao::dpi::LogicalSize;
use tao::event::{Event, WindowEvent};
use tao::event_loop::{ControlFlow, EventLoopBuilder};
use tao::window::WindowBuilder;
use wry::{WebContext, WebViewBuilder};

use crate::config::Config;
use crate::pairpage::{self, Phase};
use crate::store::Store;
use crate::{pair, service};

/// 已连接后窗口再停留这么久，让用户看清「已连接」。
const CLOSE_AFTER_PAIRED: Duration = Duration::from_secs(3);

/// 双击入口：主线程跑窗口事件循环，后台线程跑安装与配对。
pub fn run() -> Result<()> {
    let event_loop = EventLoopBuilder::<()>::with_user_event().build();
    let proxy = event_loop.create_proxy();
    let (port_tx, port_rx) = std::sync::mpsc::channel();

    std::thread::spawn(move || {
        let runtime = tokio::runtime::Builder::new_multi_thread().enable_all().build().unwrap();
        runtime.block_on(async move {
            let page = pairpage::shared();
            let Ok((port, _server)) = pairpage::serve(page.clone()).await else { return };
            let _ = port_tx.send(port);
            if let Err(e) = setup(&page).await {
                pairpage::set_phase(&page, Phase::Failed(format!("{e:#}")));
            }
            if page.lock().unwrap().phase == Phase::Paired {
                tokio::time::sleep(CLOSE_AFTER_PAIRED).await;
                let _ = proxy.send_event(());
            }
            // 出错时窗口停在错误页，页面服务得一直在，直到用户关窗口。
            std::future::pending::<()>().await;
        });
    });

    let port = port_rx.recv().context("起本地配对页失败")?;
    let window = WindowBuilder::new()
        .with_title("Nion")
        .with_inner_size(LogicalSize::new(380.0, 560.0))
        .with_resizable(false)
        .build(&event_loop)
        .context("创建窗口失败")?;
    // WebView2 默认把缓存写在 exe 旁边（下载目录里），改到 daemon 自己的目录。
    let mut web_context = WebContext::new(Some(Config::dir().join("webview")));
    let webview = WebViewBuilder::new_with_web_context(&mut web_context)
        .with_url(format!("http://127.0.0.1:{port}/"))
        .build(&window)
        .context("创建 WebView 失败")?;
    // 双击后窗口要在最前面，不然会被浏览器压在下面，用户以为没反应。
    window.set_focus();

    event_loop.run(move |event, _, control_flow| {
        // 窗口和 WebView 要活到事件循环结束。
        let _ = (&window, &webview, &web_context);
        *control_flow = ControlFlow::Wait;
        match event {
            Event::UserEvent(()) | Event::WindowEvent { event: WindowEvent::CloseRequested, .. } => {
                *control_flow = ControlFlow::Exit;
            }
            _ => {}
        }
    })
}

/// 安装（复制自己 + 注册开机自启并重启服务），没配对就出二维码等手机扫。
async fn setup(page: &pairpage::Shared) -> Result<()> {
    let target = installed_exe();
    let current = std::env::current_exe().context("拿不到当前可执行文件路径")?;
    if dunce::canonicalize(&current)? != dunce::canonicalize(&target).unwrap_or_default() {
        copy_self(&current, &target)?;
    }
    service::install_platform(&target)?;

    let cfg = Config::load()?;
    let store = Store::open(&Config::db_path())?;
    if store.trust()?.is_some() {
        pairpage::set_phase(page, Phase::Paired);
        return Ok(());
    }
    pair::pair_with_page(&cfg, &store, page, || {}).await
}

/// 装好后的可执行文件位置（与安装脚本一致）。
fn installed_exe() -> PathBuf {
    #[cfg(windows)]
    {
        dirs::data_local_dir().unwrap_or_else(crate::config::home_dir).join("Nion\\bin\\nion-daemon.exe")
    }
    #[cfg(target_os = "macos")]
    {
        Config::dir().join("bin/nion-daemon")
    }
}

/// Windows：正在跑的旧版本不能被覆盖，但能改名，所以先挪开再复制。
#[cfg(windows)]
fn copy_self(current: &Path, target: &Path) -> Result<()> {
    std::fs::create_dir_all(target.parent().unwrap())?;
    let old = target.with_extension("exe.old");
    let _ = std::fs::remove_file(&old);
    if target.exists() {
        std::fs::rename(target, &old).with_context(|| format!("挪开旧版本失败：{}", target.display()))?;
    }
    std::fs::copy(current, target).with_context(|| format!("复制到 {} 失败", target.display()))?;
    Ok(())
}

/// macOS：复制到临时名再改名（不影响正在跑的旧版本），并去掉下载带来的隔离标记，
/// 否则 launchd 拉起它时会被 Gatekeeper 拦下。
#[cfg(target_os = "macos")]
fn copy_self(current: &Path, target: &Path) -> Result<()> {
    std::fs::create_dir_all(target.parent().unwrap())?;
    let tmp = target.with_extension("new");
    std::fs::copy(current, &tmp).with_context(|| format!("复制到 {} 失败", tmp.display()))?;
    let _ = std::process::Command::new("xattr").args(["-d", "com.apple.quarantine"]).arg(&tmp).output();
    std::fs::rename(&tmp, target).with_context(|| format!("替换 {} 失败", target.display()))?;
    Ok(())
}
