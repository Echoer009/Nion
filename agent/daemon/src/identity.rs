//! 设备长期身份：`~/.nion-daemon/identity.json` 里只有两枚 32 字节种子（base64url 无填充）。

use std::io::Write;
use std::path::Path;

use anyhow::{bail, Context, Result};
use nion_agent_protocol::crypto::{self, Identity, Role};
use serde::{Deserialize, Serialize};

use crate::config::Config;

/// 身份文件的 JSON 形状，见协议 §1。
#[derive(Serialize, Deserialize)]
struct Seeds {
    sign_seed: String,
    box_seed: String,
}

/// 读 `~/.nion-daemon/identity.json`；文件不存在就生成一份并落盘。
pub fn load_or_create() -> Result<Identity> {
    load_or_create_at(&Config::identity_path())
}

/// 读身份；还没生成过就是 `None`。
pub fn load() -> Result<Option<Identity>> {
    load_at(&Config::identity_path())
}

/// 指定路径的读或生成（测试用同一个实现，不另开分支）。
fn load_or_create_at(path: &Path) -> Result<Identity> {
    match load_at(path)? {
        Some(identity) => Ok(identity),
        None => {
            let identity = Identity::generate(Role::Device);
            save_at(path, &identity)?;
            Ok(identity)
        }
    }
}

/// 指定路径的只读加载。
fn load_at(path: &Path) -> Result<Option<Identity>> {
    if !path.exists() {
        return Ok(None);
    }
    let text = std::fs::read_to_string(path)
        .with_context(|| format!("读取身份文件失败：{}", path.display()))?;
    let seeds: Seeds =
        serde_json::from_str(&text).with_context(|| format!("解析身份文件失败：{}", path.display()))?;
    let (Some(sign_seed), Some(box_seed)) =
        (crypto::unb64_32(&seeds.sign_seed), crypto::unb64_32(&seeds.box_seed))
    else {
        bail!("身份文件里的种子不是 32 字节：{}", path.display());
    };
    Ok(Some(Identity::from_seeds(Role::Device, sign_seed, box_seed)))
}

/// 把两枚种子写进身份文件，unix 下权限 0600（Windows 靠用户目录 ACL）。
fn save_at(path: &Path, identity: &Identity) -> Result<()> {
    if let Some(dir) = path.parent() {
        std::fs::create_dir_all(dir).with_context(|| format!("创建目录失败：{}", dir.display()))?;
    }
    let body = serde_json::to_vec(&Seeds {
        sign_seed: crypto::b64(&identity.sign_seed()),
        box_seed: crypto::b64(&identity.box_seed()),
    })
    .context("序列化身份失败")?;

    let mut open = std::fs::OpenOptions::new();
    open.write(true).create_new(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        // 生成即只有自己能读：种子泄露等于身份泄露。
        open.mode(0o600);
    }
    let mut file =
        open.open(path).with_context(|| format!("创建身份文件失败：{}", path.display()))?;
    file.write_all(&body).with_context(|| format!("写身份文件失败：{}", path.display()))?;
    file.flush().context("刷新身份文件失败")?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 第一次调用生成新身份并落盘；第二次读回同一把身份（id 与 box 公钥都不变）。
    #[test]
    fn creates_once_then_reuses_the_same_identity() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("identity.json");
        let first = load_or_create_at(&path).unwrap();
        assert!(path.exists());
        let second = load_or_create_at(&path).unwrap();
        assert_eq!(first.id(), second.id());
        assert_eq!(first.box_pub(), second.box_pub());
        assert_eq!(first.sign_pub(), second.sign_pub());
        assert!(first.id().starts_with("d_"));
    }

    /// 种子不是 32 字节时必须报错，不能悄悄换一把身份（换身份 = 手机那边多出一台设备）。
    #[test]
    fn corrupt_seeds_are_rejected() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("identity.json");
        std::fs::write(&path, br#"{"sign_seed":"AAAA","box_seed":"AAAA"}"#).unwrap();
        let Err(err) = load_at(&path) else { panic!("坏种子必须报错") };
        assert!(err.to_string().contains("32 字节"), "{err:#}");
    }

    /// 新建的身份文件权限是 0600。
    #[cfg(unix)]
    #[test]
    fn created_file_is_owner_only() {
        use std::os::unix::fs::PermissionsExt;

        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("identity.json");
        load_or_create_at(&path).unwrap();
        let mode = std::fs::metadata(&path).unwrap().permissions().mode();
        assert_eq!(mode & 0o777, 0o600);
    }
}
