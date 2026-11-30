//! 自动更新（协议 §11）：定期查 echonion 上签过名的清单，有新版就下载、核对、替换自己，
//! 等没有正在跑的 Worker 时重启成新版本。

use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Duration;

use anyhow::{anyhow, bail, Context, Result};
use base64::engine::general_purpose::STANDARD as BASE64;
use base64::Engine as _;
use ed25519_dalek::{Signature, Verifier, VerifyingKey};
use nion_agent_protocol::WorkerState;
use serde::Deserialize;
use sha2::{Digest, Sha256};

use crate::hub::Hub;

/// 安装包目录（`publish-daemon.sh` 上传到这里）。
const FILES_URL: &str = "https://echonion.org/pc/files/";
/// 发布签名公钥（Ed25519，标准 base64）；私钥在发布者电脑的 `~/.nion-release/daemon-sign.key`。
const RELEASE_PUB: &str = "720KhIdmsH4d0qyJ+nIunG++uKKKI1xLiBZli4AXxh8=";
/// 启动后多久查第一次：别和启动时的 agent 探测、relay 重连挤在一起。
const FIRST_CHECK: Duration = Duration::from_secs(120);
/// 之后多久查一次。
const CHECK_INTERVAL: Duration = Duration::from_secs(6 * 3600);
/// 新版已就位但有 Worker 在跑时，多久再看一次。
const BUSY_RETRY: Duration = Duration::from_secs(300);
/// 交给 launchd / systemd 重启的退出码（非 0 才会被拉起，见 service.rs 的服务定义）。
#[cfg(unix)]
const RESTART_EXIT: i32 = 75;

/// 签过名的清单：每个平台一项（文件名同安装脚本）。
#[derive(Debug, Deserialize)]
struct Manifest {
    assets: std::collections::BTreeMap<String, Asset>,
}

/// 清单里一个平台的二进制。
#[derive(Debug, Deserialize)]
struct Asset {
    version: String,
    /// 小写 hex
    sha256: String,
}

/// 本平台二进制在清单 / 下载目录里的名字；不在发布矩阵里的平台返回 None（不自动更新）。
fn asset_name() -> Option<&'static str> {
    match (std::env::consts::OS, std::env::consts::ARCH) {
        ("macos", "aarch64") => Some("nion-daemon-macos-arm64"),
        ("macos", "x86_64") => Some("nion-daemon-macos-x64"),
        ("linux", "x86_64") => Some("nion-daemon-linux-x64"),
        ("linux", "aarch64") => Some("nion-daemon-linux-arm64"),
        ("windows", "x86_64") => Some("nion-daemon-windows-x64.exe"),
        _ => None,
    }
}

/// `remote` 是否比 `local` 新：按 `X.Y.Z` 逐段数字比较，解析不了的一律当作不新（不冒险升级）。
fn is_newer(remote: &str, local: &str) -> bool {
    let parse = |v: &str| -> Option<Vec<u64>> { v.trim().split('.').map(|p| p.parse().ok()).collect() };
    match (parse(remote), parse(local)) {
        (Some(r), Some(l)) => r > l,
        _ => false,
    }
}

/// 用编译进来的公钥验清单签名（签名是对清单原始字节的 Ed25519，标准 base64）。
fn verify(manifest: &[u8], sig_b64: &str, pub_b64: &str) -> Result<()> {
    let key: [u8; 32] = BASE64
        .decode(pub_b64)?
        .try_into()
        .map_err(|_| anyhow!("发布公钥长度不对"))?;
    let key = VerifyingKey::from_bytes(&key).context("发布公钥无效")?;
    let sig: [u8; 64] = BASE64
        .decode(sig_b64.trim())
        .context("签名不是合法 base64")?
        .try_into()
        .map_err(|_| anyhow!("签名长度不对"))?;
    key.verify(manifest, &Signature::from_bytes(&sig)).context("清单签名不对")
}

/// 常驻：首查 → 每 6 小时查一次；装好新版后等空闲重启。debug 构建（本地开发）不自动更新。
pub async fn run(hub: Arc<Hub>) {
    if cfg!(debug_assertions) {
        return;
    }
    tokio::time::sleep(FIRST_CHECK).await;
    loop {
        match check_and_install().await {
            Ok(Some(version)) => {
                eprintln!("[daemon] 已下载新版本 {version}，等没有正在跑的 Worker 时重启");
                wait_idle(&hub).await;
                restart(&hub).await;
            }
            Ok(None) => {}
            Err(e) => eprintln!("[daemon] 检查更新失败：{e:#}"),
        }
        tokio::time::sleep(CHECK_INTERVAL).await;
    }
}

/// 查一次清单；有新版就下载、核对并替换当前可执行文件，返回新版本号。
async fn check_and_install() -> Result<Option<String>> {
    let Some(name) = asset_name() else { return Ok(None) };
    let client = reqwest::Client::builder().timeout(Duration::from_secs(600)).build()?;
    let manifest = fetch(&client, "manifest.json").await?;
    let sig = fetch(&client, "manifest.json.sig").await?;
    verify(&manifest, &String::from_utf8_lossy(&sig), RELEASE_PUB)?;
    let manifest: Manifest = serde_json::from_slice(&manifest).context("解析更新清单失败")?;
    let Some(asset) = manifest.assets.get(name) else { return Ok(None) };
    if !is_newer(&asset.version, env!("CARGO_PKG_VERSION")) {
        return Ok(None);
    }
    let bytes = fetch(&client, name).await?;
    let digest: String = Sha256::digest(&bytes).iter().map(|b| format!("{b:02x}")).collect();
    if !digest.eq_ignore_ascii_case(asset.sha256.trim()) {
        bail!("下载的 {name} 校验和不对（{digest}）");
    }
    let exe = std::env::current_exe().context("拿不到当前可执行文件路径")?;
    replace_exe(&dunce::canonicalize(&exe).unwrap_or(exe), &bytes)?;
    Ok(Some(asset.version.clone()))
}

/// 下载安装包目录里的一个文件。
async fn fetch(client: &reqwest::Client, name: &str) -> Result<Vec<u8>> {
    let resp = client
        .get(format!("{FILES_URL}{name}"))
        .send()
        .await
        .with_context(|| format!("下载 {name} 失败"))?
        .error_for_status()
        .with_context(|| format!("下载 {name} 失败"))?;
    Ok(resp.bytes().await.with_context(|| format!("下载 {name} 中断"))?.to_vec())
}

/// 用新内容替换正在运行的可执行文件：先写到旁边的临时名，再改名换上。
///
/// unix 上改名不影响正在跑的旧进程（它持有旧 inode）；Windows 正在运行的 exe 不能覆盖但能改名，
/// 所以先把旧的挪成 `.old`（下次更新时删掉）。
fn replace_exe(exe: &Path, bytes: &[u8]) -> Result<()> {
    let tmp = sibling(exe, "download");
    std::fs::write(&tmp, bytes).with_context(|| format!("写 {} 失败", tmp.display()))?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        std::fs::set_permissions(&tmp, std::fs::Permissions::from_mode(0o755))?;
    }
    #[cfg(windows)]
    {
        let old = sibling(exe, "old");
        let _ = std::fs::remove_file(&old);
        std::fs::rename(exe, &old).with_context(|| format!("挪开旧版本失败：{}", exe.display()))?;
    }
    std::fs::rename(&tmp, exe).with_context(|| format!("替换 {} 失败", exe.display()))?;
    Ok(())
}

/// 可执行文件旁边的同名临时文件（`nion-daemon.download` / `nion-daemon.exe.old`）。
fn sibling(exe: &Path, suffix: &str) -> PathBuf {
    let mut name = exe.file_name().unwrap_or_default().to_os_string();
    name.push(format!(".{suffix}"));
    exe.with_file_name(name)
}

/// 等到没有 `starting` / `running` / `waiting` 的 Worker：不打断正在跑的一轮。
async fn wait_idle(hub: &Hub) {
    loop {
        let busy = hub.ctx.store.load_workers().map(|rows| {
            rows.iter()
                .any(|w| matches!(w.state, WorkerState::Starting | WorkerState::Running | WorkerState::Waiting))
        });
        if !busy.unwrap_or(true) {
            return;
        }
        tokio::time::sleep(BUSY_RETRY).await;
    }
}

/// 换成新版本：先让所有 Worker 收尾（杀掉 agent 子进程，别留孤儿），再退出交给服务管理器拉起；
/// Windows 没有服务管理器，自己拉起新进程再退出。
async fn restart(hub: &Hub) {
    hub.release_workers();
    // Worker 任务看到通道关闭后才杀进程，给它们一点时间
    tokio::time::sleep(Duration::from_secs(2)).await;
    eprintln!("[daemon] 重启到新版本");
    #[cfg(unix)]
    std::process::exit(RESTART_EXIT);
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        // 不建控制台窗口、不继承控制台（同 service.rs 的开机自启）
        const FLAGS: u32 = 0x0800_0000 | 0x0000_0008;
        if let Ok(exe) = std::env::current_exe() {
            if let Err(e) = std::process::Command::new(exe).arg("run").creation_flags(FLAGS).spawn() {
                eprintln!("[daemon] 拉起新版本失败：{e}");
                return;
            }
        }
        std::process::exit(0);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 版本比较按数字逐段，不按字符串（0.10.0 比 0.9.9 新）；解析不了的不升级。
    #[test]
    fn newer_compares_numerically() {
        assert!(is_newer("0.10.0", "0.9.9"));
        assert!(is_newer("0.2.0", "0.1.0"));
        assert!(!is_newer("0.1.0", "0.1.0"));
        assert!(!is_newer("0.1.0", "0.2.0"));
        assert!(!is_newer("0.2.0-beta", "0.1.0"));
    }

    /// 清单被改过一个字节就验不过。
    #[test]
    fn tampered_manifest_fails_verification() {
        use ed25519_dalek::{Signer, SigningKey};
        let key = SigningKey::from_bytes(&[7u8; 32]);
        let pub_b64 = BASE64.encode(key.verifying_key().to_bytes());
        let manifest = br#"{"assets":{}}"#;
        let sig = BASE64.encode(key.sign(manifest).to_bytes());
        verify(manifest, &sig, &pub_b64).unwrap();
        assert!(verify(br#"{"assets":{"x":1}}"#, &sig, &pub_b64).is_err());
    }
}
