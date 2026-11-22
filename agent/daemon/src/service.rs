//! 开机自启注册 / 取消注册，以及 `status` 自检输出。
//!
//! 安装脚本约定：unix 二进制放 `~/.nion-daemon/bin/nion-daemon`、Windows 放
//! `%LOCALAPPDATA%\Nion\bin\nion-daemon.exe`；服务定义只用 `std::env::current_exe()`，
//! 这样重复执行 `install`（升级时先替换二进制）就等于“刷新定义并重启”。

use std::path::Path;
use std::process::Command;

use anyhow::{Context, Result};

use crate::agents::{self, Installed};
#[cfg(unix)]
use crate::config::home_dir;
use crate::config::Config;
use crate::identity;
use crate::registry;
use crate::store::Store;

/// systemd 的单元名 / Run 注册表项名。
#[cfg(any(target_os = "linux", windows))]
const SERVICE_NAME: &str = "nion-daemon";
/// macOS 的 label（反域名）。
#[cfg(target_os = "macos")]
const LAUNCHD_LABEL: &str = "org.echonion.nion-daemon";

/// 注册开机自启（`--relay` 顺带写配置）。重复执行 = 刷新服务定义并重启服务。
pub fn install(relay: Option<&str>) -> Result<()> {
    if let Some(relay) = relay {
        let mut cfg = Config::load()?;
        cfg.relay = relay.trim_end_matches('/').to_string();
        cfg.save()?;
        println!("relay：{}", cfg.base_url());
    }
    let exe = std::env::current_exe().context("拿不到当前可执行文件路径")?;
    install_platform(&exe)
}

/// 取消开机自启并删掉注册文件。
pub fn uninstall() -> Result<()> {
    uninstall_platform()
}

#[cfg(target_os = "macos")]
/// macOS 的注册实现。
pub fn install_platform(exe: &Path) -> Result<()> {
    install_macos(exe)
}

#[cfg(target_os = "linux")]
/// Linux 的注册实现。
pub fn install_platform(exe: &Path) -> Result<()> {
    install_linux(exe)
}

#[cfg(windows)]
/// Windows 的注册实现。
pub fn install_platform(exe: &Path) -> Result<()> {
    install_windows(exe)
}

#[cfg(not(any(target_os = "macos", target_os = "linux", windows)))]
/// 其它平台不支持自启注册。
pub fn install_platform(_exe: &Path) -> Result<()> {
    anyhow::bail!("当前平台不支持自动注册开机自启")
}

#[cfg(target_os = "macos")]
/// macOS 的反注册实现。
fn uninstall_platform() -> Result<()> {
    uninstall_macos()
}

#[cfg(target_os = "linux")]
/// Linux 的反注册实现。
fn uninstall_platform() -> Result<()> {
    uninstall_linux()
}

#[cfg(windows)]
/// Windows 的反注册实现。
fn uninstall_platform() -> Result<()> {
    uninstall_windows()
}

#[cfg(not(any(target_os = "macos", target_os = "linux", windows)))]
/// 其它平台不支持自启注册。
fn uninstall_platform() -> Result<()> {
    anyhow::bail!("当前平台不支持开机自启")
}

/// 打印身份、relay、配对状态、数据库里的 Worker 与本机识别到的 agent。
pub async fn status() -> Result<()> {
    let cfg = Config::load()?;
    println!("配置：{}", Config::path().display());
    println!("  relay      : {}", cfg.base_url());
    match identity::load()? {
        Some(identity) => {
            println!("  device id  : {}", identity.id());
            println!("  box 公钥   : {}", identity.box_pub());
        }
        None => println!("  device id  : （还没生成，运行 nion-daemon run 或 pair 会生成）"),
    }
    println!("  name       : {}", cfg.name);
    println!("  roots      : {}", cfg.roots.join(", "));
    println!(
        "  tags       : {}",
        if cfg.tags.is_empty() { "（无）".to_string() } else { cfg.tags.join(", ") }
    );
    println!("  database   : {}", Config::db_path().display());

    println!("\n配对：");
    if Config::db_path().exists() {
        let store = Store::open(&Config::db_path())?;
        match store.trust()? {
            Some(trust) => println!("  已配对：信任 {}", trust.user_id),
            None => println!("  未配对：运行 nion-daemon pair 扫码"),
        }
        if let Some(pending) = store.pending_pair()? {
            println!("  正在等待配对：{}（{} 过期）", pending.pair_id, pending.expires_at);
        }
        let workers = store.load_workers()?;
        println!("\nWorker（本地记录 {} 个）：", workers.len());
        for w in workers {
            println!("  {}  state={:?}  agent={}  cwd={}", w.id, w.state, w.agent, w.cwd);
        }
    } else {
        println!("  未配对：运行 nion-daemon pair 扫码");
    }

    println!("\nagent（注册表 + 内置补充表 + config.toml）：");
    let installed = Installed::detect().await;
    let registry = registry::load().await;
    let specs = agents::specs(&cfg, &registry, &installed);
    if specs.is_empty() {
        println!("  一个都没识别到。可以装：omp、Claude Code、Gemini CLI、dsh（DeepSeek Harness）");
    }
    for spec in specs {
        let probe = agents::probe_one(&spec).await;
        let version = probe.info.version.clone().unwrap_or_else(|| "-".to_string());
        let readiness = if probe.info.ready { "可用" } else { "不可用" };
        println!("  {:<20} {:<14} {:<8} {}", spec.id, spec.name, readiness, version);
        if let Some(note) = probe.info.note {
            println!("  {:<20} note: {note}", "");
        }
    }
    Ok(())
}

/// plist 里的文本转义。
#[cfg(target_os = "macos")]
fn xml_escape(text: &str) -> String {
    text.replace('&', "&amp;").replace('<', "&lt;").replace('>', "&gt;")
}

/// 用户登录 shell 里的 PATH。双击启动的进程只有系统默认 PATH，找不到装在
/// `~/.bun/bin`、`/opt/homebrew/bin` 这类目录里的 omp / claude / opencode。
#[cfg(target_os = "macos")]
fn login_path() -> String {
    // SAFETY: getpwuid 返回进程内静态缓冲区，这里只读一次 pw_shell 并立刻复制。
    let shell = unsafe {
        let pw = libc::getpwuid(libc::getuid());
        std::ffi::CStr::from_ptr((*pw).pw_shell).to_string_lossy().into_owned()
    };
    // -i 让 .zshrc / .bashrc 也生效（多数安装器把 PATH 写在那里）；前缀标记跳过 rc 文件自己的输出。
    let out = Command::new(&shell)
        .args(["-ilc", "printf '__NION_PATH__%s' \"$PATH\""])
        .stdin(std::process::Stdio::null())
        .output();
    out.ok()
        .and_then(|o| String::from_utf8_lossy(&o.stdout).rsplit_once("__NION_PATH__").map(|(_, p)| p.trim().to_string()))
        .filter(|p| !p.is_empty())
        .unwrap_or_else(|| std::env::var("PATH").unwrap_or_default())
}

#[cfg(target_os = "macos")]
/// macOS：写 LaunchAgent plist，并（重新）加载它。
fn install_macos(exe: &Path) -> Result<()> {
    let plist = home_dir().join("Library/LaunchAgents").join(format!("{LAUNCHD_LABEL}.plist"));
    let log = Config::dir().join("daemon.log");
    std::fs::create_dir_all(Config::dir())?;
    if let Some(dir) = plist.parent() {
        std::fs::create_dir_all(dir)?;
    }
    let path_env = login_path();
    let home = home_dir();
    let body = format!(
        r#"<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>Label</key><string>{label}</string>
    <key>ProgramArguments</key>
    <array><string>{exe}</string><string>run</string></array>
    <key>RunAtLoad</key><true/>
    <key>KeepAlive</key>
    <dict><key>SuccessfulExit</key><false/></dict>
    <key>WorkingDirectory</key><string>{home}</string>
    <key>StandardOutPath</key><string>{log}</string>
    <key>StandardErrorPath</key><string>{log}</string>
    <key>EnvironmentVariables</key>
    <dict>
        <key>PATH</key><string>{path}</string>
        <key>HOME</key><string>{home}</string>
    </dict>
</dict>
</plist>
"#,
        label = LAUNCHD_LABEL,
        exe = xml_escape(&exe.to_string_lossy()),
        home = xml_escape(&home.to_string_lossy()),
        log = xml_escape(&log.to_string_lossy()),
        path = xml_escape(&path_env),
    );
    std::fs::write(&plist, body).with_context(|| format!("写 plist 失败：{}", plist.display()))?;
    // 先卸掉旧的（可能不存在），再加载：重复执行就等于重启服务。
    let _ = Command::new("launchctl").args(["unload", "-w"]).arg(&plist).output();
    let out = Command::new("launchctl").arg("load").arg("-w").arg(&plist).output()?;
    if !out.status.success() {
        eprintln!("[daemon] launchctl load 失败：{}", String::from_utf8_lossy(&out.stderr).trim());
        eprintln!("[daemon] plist 已写好：{}（可手动 launchctl load -w 加载）", plist.display());
    } else {
        println!("已注册并启动 LaunchAgent：{}", plist.display());
    }
    println!("日志：{}", log.display());
    Ok(())
}

#[cfg(target_os = "macos")]
/// macOS：卸载并删除 plist。
fn uninstall_macos() -> Result<()> {
    let plist = home_dir().join("Library/LaunchAgents").join(format!("{LAUNCHD_LABEL}.plist"));
    if plist.exists() {
        let _ = Command::new("launchctl").args(["unload", "-w"]).arg(&plist).output();
        std::fs::remove_file(&plist).with_context(|| format!("删除 plist 失败：{}", plist.display()))?;
        println!("已卸载并删除：{}", plist.display());
    } else {
        println!("没有注册过 LaunchAgent（{}）", plist.display());
    }
    Ok(())
}

#[cfg(target_os = "linux")]
/// Linux：写 systemd --user 单元，并 enable + restart。
fn install_linux(exe: &Path) -> Result<()> {
    let unit = systemd_unit_path();
    if let Some(dir) = unit.parent() {
        std::fs::create_dir_all(dir)?;
    }
    let path_env = std::env::var("PATH").unwrap_or_else(|_| "/usr/local/bin:/usr/bin:/bin".to_string());
    let body = format!(
        "[Unit]\nDescription=Nion Super Agent daemon\nAfter=network-online.target\n\n\
[Service]\nType=simple\nExecStart=\"{exe}\" run\nRestart=on-failure\nRestartSec=5\n\
Environment=PATH={path}\nEnvironment=HOME={home}\n\n\
[Install]\nWantedBy=default.target\n",
        exe = exe.display(),
        path = path_env,
        home = home_dir().display(),
    );
    std::fs::write(&unit, body).with_context(|| format!("写 unit 失败：{}", unit.display()))?;
    // restart 让升级后重跑新二进制；服务本来没在跑时 restart 会失败，所以先 enable --now。
    let script = format!(
        "systemctl --user daemon-reload && systemctl --user enable --now {SERVICE_NAME}.service \
         && systemctl --user restart {SERVICE_NAME}.service"
    );
    match Command::new("sh").arg("-c").arg(&script).output() {
        Ok(out) if out.status.success() => println!("已注册并重启 systemd --user 单元：{}", unit.display()),
        Ok(out) => eprintln!(
            "[daemon] systemctl 失败：{}（unit 已写好：{}）",
            String::from_utf8_lossy(&out.stderr).trim(),
            unit.display()
        ),
        Err(e) => eprintln!("[daemon] 找不到 systemctl：{e}（unit 已写好：{}）", unit.display()),
    }
    Ok(())
}

#[cfg(target_os = "linux")]
/// Linux：停用并删除 unit。
fn uninstall_linux() -> Result<()> {
    let unit = systemd_unit_path();
    let script = format!(
        "systemctl --user disable --now {SERVICE_NAME}.service 2>/dev/null; systemctl --user daemon-reload"
    );
    let _ = Command::new("sh").arg("-c").arg(&script).output();
    if unit.exists() {
        std::fs::remove_file(&unit)?;
        println!("已删除：{}", unit.display());
    } else {
        println!("没有注册过 systemd 单元（{}）", unit.display());
    }
    Ok(())
}

#[cfg(target_os = "linux")]
/// systemd --user 单元文件路径。
fn systemd_unit_path() -> std::path::PathBuf {
    dirs::config_dir()
        .unwrap_or_else(|| home_dir().join(".config"))
        .join("systemd/user")
        .join(format!("{SERVICE_NAME}.service"))
}

#[cfg(windows)]
/// 开机自启写在这个注册表键里（当前用户，不需要管理员权限）。
const RUN_KEY: &str = r"HKCU\Software\Microsoft\Windows\CurrentVersion\Run";

#[cfg(windows)]
/// Windows：写当前用户的 Run 注册表项（登录时启动），再停掉旧进程、拉起新的。
///
/// 不用计划任务：普通权限的进程建「登录时运行」任务会被拒绝访问，只有管理员终端里才成功。
fn install_windows(exe: &Path) -> Result<()> {
    use std::os::windows::process::CommandExt;

    let value = format!("\"{}\" run", exe.display());
    let out = Command::new("reg")
        .args(["add", RUN_KEY, "/v", SERVICE_NAME, "/t", "REG_SZ", "/d"])
        .arg(&value)
        .arg("/f")
        .creation_flags(CREATE_NO_WINDOW)
        .output()
        .context("调用 reg 失败")?;
    if !out.status.success() {
        anyhow::bail!("写开机自启失败：{}", String::from_utf8_lossy(&out.stderr).trim());
    }
    // 升级场景：停掉旧的常驻进程（排除自己：从命令行 install 时自己也叫 nion-daemon.exe）。
    let _ = Command::new("taskkill")
        .args(["/F", "/IM", "nion-daemon.exe", "/FI"])
        .arg(format!("PID ne {}", std::process::id()))
        .creation_flags(CREATE_NO_WINDOW)
        .output();
    Command::new(exe)
        .arg("run")
        .creation_flags(CREATE_NO_WINDOW | DETACHED_PROCESS)
        .spawn()
        .with_context(|| format!("启动常驻服务失败：{}", exe.display()))?;
    println!("已注册开机自启并启动：{value}");
    Ok(())
}

#[cfg(windows)]
/// 子进程不建控制台窗口。
const CREATE_NO_WINDOW: u32 = 0x0800_0000;
#[cfg(windows)]
/// 子进程不继承父进程的控制台（关掉终端不会连带杀掉常驻服务）。
const DETACHED_PROCESS: u32 = 0x0000_0008;

#[cfg(windows)]
/// Windows：删掉 Run 注册表项并停掉常驻进程。
fn uninstall_windows() -> Result<()> {
    use std::os::windows::process::CommandExt;

    let out = Command::new("reg")
        .args(["delete", RUN_KEY, "/v", SERVICE_NAME, "/f"])
        .creation_flags(CREATE_NO_WINDOW)
        .output()
        .context("调用 reg 失败")?;
    let _ = Command::new("taskkill")
        .args(["/F", "/IM", "nion-daemon.exe", "/FI"])
        .arg(format!("PID ne {}", std::process::id()))
        .creation_flags(CREATE_NO_WINDOW)
        .output();
    if out.status.success() {
        println!("已取消开机自启并停掉常驻服务");
    } else {
        println!("没有注册过开机自启");
    }
    Ok(())
}
