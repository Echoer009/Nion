//! 扫码配对（协议 §5）：`nion-daemon pair` 打印二维码，常驻服务收到 `pair.confirm` 后建立信任。
//!
//! 二维码里带设备 sign 公钥（手机据此验 `box_sig`）和 32 字节 `pair_secret`（只有二维码知道，
//! relay 看不到）。常驻服务对任何带 `box` 的 deliver 用 `deliver.box` 试解，只认 secret 与
//! 当前 offer 相符的那条。

use std::process::Command;
use std::sync::Arc;
use std::time::Duration;

use anyhow::{bail, Result};
use nion_agent_protocol::crypto::{self, Identity};
use nion_agent_protocol::{now_ms, Msg};

use crate::api::Api;
use crate::config::Config;
use crate::identity;
use crate::pairpage;
use crate::qr;
use crate::store::{PendingPair, Store, Trust};

/// 常驻服务心跳超过这么久就认为没在跑（它 15 秒跳一次）。
pub const BEAT_STALE_MS: i64 = 60_000;
/// `pair` 最多陪跑这么久。
const PAIR_WINDOW_MS: i64 = 30 * 60 * 1000;
/// 轮询信任状态的间隔。
const POLL: Duration = Duration::from_millis(500);
/// 配对前最多等常驻服务连上 relay 这么久。
const SERVICE_WAIT_MS: i64 = 60_000;

/// `nion-daemon pair`：`if_unpaired` 时已配对就直接返回，否则一直刷新二维码等手机扫码。
pub async fn run(if_unpaired: bool) -> Result<()> {
    let cfg = Config::load()?;
    let store = Arc::new(Store::open(&Config::db_path())?);
    if if_unpaired {
        if let Some(trust) = store.trust()? {
            println!("已配对：{}", trust.user_id);
            return Ok(());
        }
    }

    let page = pairpage::shared();
    let (port, server) = pairpage::serve(page.clone()).await?;
    let url = format!("http://127.0.0.1:{port}/");
    println!("配对页：{url}");

    let outcome = pair_with_page(&cfg, &store, &page, || open_browser(&url)).await;
    server.abort();
    outcome
}

/// 等常驻服务连上 relay，再循环出二维码直到配对成功；进度写进 `page`。
///
/// `on_qr` 在第一张二维码就绪时调用一次（`pair` 用它打开浏览器）。
pub async fn pair_with_page(
    cfg: &Config,
    store: &Store,
    page: &pairpage::Shared,
    on_qr: impl FnOnce(),
) -> Result<()> {
    // pair.confirm 要从 relay 转到常驻服务手里，所以它必须在跑；刚装好时它还在连，等一等。
    wait_service(store).await?;
    let identity = Arc::new(identity::load_or_create()?);
    let api = Api::new(&cfg.base_url(), identity.clone())?;
    // 先登记 box 公钥：`POST /v2/pair/offer` 在没登记时会回 409 no_box_key。
    api.put_me().await?;
    pairing_loop(&api, store, &identity, page, cfg, on_qr).await
}

/// 等常驻服务的心跳变新鲜（连上了 relay），最多 [`SERVICE_WAIT_MS`]。
async fn wait_service(store: &Store) -> Result<()> {
    let deadline = now_ms() + SERVICE_WAIT_MS;
    loop {
        let beat = store.beat()?;
        if beat != 0 && now_ms() - beat <= BEAT_STALE_MS {
            return Ok(());
        }
        if now_ms() >= deadline {
            bail!(
                "常驻服务 {} 秒内没连上 echonion：检查网络后重试。没装过的话先运行 nion-daemon install。",
                SERVICE_WAIT_MS / 1000
            );
        }
        tokio::time::sleep(POLL).await;
    }
}

/// `nion-daemon unpair`：让 relay 解绑，清掉本地信任状态。
pub async fn unpair() -> Result<()> {
    let cfg = Config::load()?;
    let identity = Arc::new(identity::load_or_create()?);
    let store = Arc::new(Store::open(&Config::db_path())?);
    let api = Api::new(&cfg.base_url(), identity)?;
    api.unpair().await?;
    store.clear_trust()?;
    store.clear_pending_pair()?;
    store.clear_outbox()?;
    println!("已解除绑定：这台电脑不再属于任何手机（运行 nion-daemon pair 可以重新配对）");
    Ok(())
}

/// 不断 offer、显示二维码，直到配对成功或超过 30 分钟。
async fn pairing_loop(
    api: &Api,
    store: &Store,
    identity: &Identity,
    page: &pairpage::Shared,
    cfg: &Config,
    on_qr: impl FnOnce(),
) -> Result<()> {
    let deadline = now_ms() + PAIR_WINDOW_MS;
    let mut on_qr = Some(on_qr);
    loop {
        let offer = api.pair_offer().await?;
        let secret = crypto::b64(&crypto::random32());
        store.set_pending_pair(&PendingPair {
            pair_id: offer.pair_id.clone(),
            pair_secret: secret.clone(),
            expires_at: offer.expires_at,
        })?;
        let link = pair_link(&cfg.base_url(), &offer.pair_id, &identity.sign_pub(), &secret);
        pairpage::update(page, link.clone(), offer.pair_id.clone(), offer.expires_at);
        // 等二维码进了页面再开浏览器，免得用户看到一张空图。
        if let Some(on_qr) = on_qr.take() {
            on_qr();
        }
        print_qr(&link);

        loop {
            // 常驻服务接受配对时会清掉 offer，这就是成功的信号（重新配对同一个手机也一样）。
            if store.pending_pair()?.is_none() {
                if let Some(trust) = store.trust()? {
                    pairpage::set_phase(page, pairpage::Phase::Paired);
                    println!();
                    println!("配对成功：{}（这台电脑：{}）", trust.user_id, cfg.name);
                    println!("配置：{}", Config::path().display());
                    return Ok(());
                }
                // 被 4403 顺手清掉了（设备在别处被解绑）：重新 offer。
                break;
            }
            if now_ms() >= offer.expires_at {
                println!("二维码过期，正在刷新…");
                break;
            }
            if now_ms() >= deadline {
                store.clear_pending_pair()?;
                bail!("等了 30 分钟还没配对成功。重新运行 nion-daemon pair 生成新的二维码。");
            }
            tokio::time::sleep(POLL).await;
        }
    }
}

/// 二维码内容（所有值都 URL 编码），协议 §5。
pub fn pair_link(relay: &str, pair_id: &str, sign_pub: &str, pair_secret: &str) -> String {
    format!(
        "nion://pair?r={}&p={}&k={}&s={}",
        urlencode(relay),
        urlencode(pair_id),
        urlencode(sign_pub),
        urlencode(pair_secret)
    )
}

/// 只保留 URI 的 unreserved 字符，其余按 UTF-8 逐字节 `%XX`。
fn urlencode(value: &str) -> String {
    let mut out = String::with_capacity(value.len());
    for byte in value.bytes() {
        match byte {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => out.push(byte as char),
            _ => out.push_str(&format!("%{byte:02X}")),
        }
    }
    out
}

/// 打印终端二维码和链接。
fn print_qr(link: &str) {
    println!();
    match qr::terminal(link) {
        Ok(art) => print!("{art}"),
        // 二维码生成失败不该挡住配对：链接和本地页面还在。
        Err(e) => eprintln!("[daemon] 生成终端二维码失败：{e:#}"),
    }
    println!();
    println!("用手机 Nion 扫码，或打开上面的配对页。二维码 10 分钟有效（过期自动刷新）。");
    println!("配对链接：{link}");
    println!();
}

/// 用系统浏览器打开本地配对页；打不开就只留终端二维码。
fn open_browser(url: &str) {
    let (program, args): (&str, Vec<&str>) = if cfg!(target_os = "macos") {
        ("open", vec![url])
    } else if cfg!(windows) {
        ("cmd", vec!["/c", "start", "", url])
    } else {
        ("xdg-open", vec![url])
    };
    if let Err(e) = Command::new(program).args(args).spawn() {
        eprintln!("[daemon] 打不开浏览器（{e}）：直接点上面的配对页地址");
    }
}

/// 处理一条带 `box` 的 deliver：只有 `pair_secret` 与当前 offer 相符且未过期才算配对成功。
///
/// 成功后写入信任状态（只信这把手机 box 公钥）并清掉 offer。
pub fn accept_confirm(
    store: &Store,
    identity: &Identity,
    from: &str,
    box_pub: &str,
    send_id: u64,
    ciphertext: &str,
) -> bool {
    let Ok(Some(pending)) = store.pending_pair() else { return false };
    if pending.expires_at <= now_ms() {
        eprintln!("[daemon] 收到配对确认但二维码已过期，丢弃");
        return false;
    }
    let Some(box_pub_raw) = crypto::unb64_32(box_pub) else {
        eprintln!("[daemon] 配对确认里的 box 公钥不是 32 字节，丢弃");
        return false;
    };
    let session = identity.session(from, &box_pub_raw);
    let Some(plain) = session.open(send_id, ciphertext) else { return false };
    let Ok(Msg::PairConfirm { pair_secret, .. }) = serde_json::from_slice::<Msg>(&plain) else {
        eprintln!("[daemon] 带 box 的投递不是 pair.confirm，丢弃");
        return false;
    };
    if pair_secret != pending.pair_secret {
        eprintln!("[daemon] 配对确认的 pair_secret 与当前二维码不符，丢弃");
        return false;
    }
    if let Err(e) = store.set_trust(&Trust { user_id: from.to_string(), user_box_pub: crypto::b64(&box_pub_raw) }) {
        eprintln!("[daemon] 写入信任状态失败：{e:#}");
        return false;
    }
    if let Err(e) = store.clear_pending_pair() {
        eprintln!("[daemon] 清除 pending_pair 失败：{e:#}");
    }
    true
}

#[cfg(test)]
mod tests {
    use std::path::Path;

    use super::*;
    use nion_agent_protocol::crypto::Role;

    /// 一套未配对的设备 + 一台待配对的手机。
    fn setup(dir: &Path) -> (Store, Identity, Identity) {
        let store = Store::open(&dir.join("daemon.db")).unwrap();
        (store, Identity::generate(Role::Device), Identity::generate(Role::User))
    }

    /// 手机侧发一条 `pair.confirm`（send id 就是 AAD 里的序号）。
    fn confirm(device: &Identity, user: &Identity, secret: &str, send_id: u64) -> String {
        let session = user.session(&device.id(), &crypto::unb64_32(&device.box_pub()).unwrap());
        let body = Msg::PairConfirm { pair_secret: secret.to_string(), name: "我的手机".into() };
        session.seal(send_id, serde_json::to_vec(&body).unwrap().as_slice())
    }

    /// 出示正确的 secret：写入信任状态（含手机 box 公钥）并清掉 offer。
    #[test]
    fn correct_secret_establishes_trust() {
        let dir = tempfile::tempdir().unwrap();
        let (store, device, user) = setup(dir.path());
        store
            .set_pending_pair(&PendingPair {
                pair_id: "p_1".into(),
                pair_secret: "SECRET".into(),
                expires_at: now_ms() + 60_000,
            })
            .unwrap();

        let ciphertext = confirm(&device, &user, "SECRET", 7);
        assert!(accept_confirm(&store, &device, &user.id(), &user.box_pub(), 7, &ciphertext));

        let trust = store.trust().unwrap().expect("必须写入信任状态");
        assert_eq!(trust.user_id, user.id());
        assert_eq!(trust.user_box_pub, user.box_pub());
        assert!(store.pending_pair().unwrap().is_none(), "配对成功后要清掉 offer");
    }

    /// secret 不对（另一个二维码 / 别人的确认）：不建立信任，offer 留着继续等。
    #[test]
    fn wrong_secret_is_rejected() {
        let dir = tempfile::tempdir().unwrap();
        let (store, device, user) = setup(dir.path());
        store
            .set_pending_pair(&PendingPair {
                pair_id: "p_1".into(),
                pair_secret: "SECRET".into(),
                expires_at: now_ms() + 60_000,
            })
            .unwrap();

        let ciphertext = confirm(&device, &user, "另一个二维码的 secret", 7);
        assert!(!accept_confirm(&store, &device, &user.id(), &user.box_pub(), 7, &ciphertext));
        assert!(store.trust().unwrap().is_none());
        assert!(store.pending_pair().unwrap().is_some());
    }

    /// 过期的 offer 不再接受确认。
    #[test]
    fn expired_offer_is_rejected() {
        let dir = tempfile::tempdir().unwrap();
        let (store, device, user) = setup(dir.path());
        store
            .set_pending_pair(&PendingPair {
                pair_id: "p_1".into(),
                pair_secret: "SECRET".into(),
                expires_at: now_ms() - 1,
            })
            .unwrap();

        let ciphertext = confirm(&device, &user, "SECRET", 7);
        assert!(!accept_confirm(&store, &device, &user.id(), &user.box_pub(), 7, &ciphertext));
        assert!(store.trust().unwrap().is_none());
    }

    /// 没有 offer 时（没在配对）任何带 box 的投递都不认，也不能顺手建立信任。
    #[test]
    fn confirm_without_pending_offer_is_rejected() {
        let dir = tempfile::tempdir().unwrap();
        let (store, device, user) = setup(dir.path());
        let ciphertext = confirm(&device, &user, "SECRET", 7);
        assert!(!accept_confirm(&store, &device, &user.id(), &user.box_pub(), 7, &ciphertext));
        assert!(store.trust().unwrap().is_none());
    }

    /// 不是 pair.confirm 的业务消息（冒充已配对）不能建立信任。
    #[test]
    fn non_confirm_message_is_rejected() {
        let dir = tempfile::tempdir().unwrap();
        let (store, device, user) = setup(dir.path());
        store
            .set_pending_pair(&PendingPair {
                pair_id: "p_1".into(),
                pair_secret: "SECRET".into(),
                expires_at: now_ms() + 60_000,
            })
            .unwrap();

        let session = user.session(&device.id(), &crypto::unb64_32(&device.box_pub()).unwrap());
        let body = serde_json::json!({"type": "worker.send", "worker": "w_1", "text": "hi"});
        let ciphertext = session.seal(7, body.to_string().as_bytes());
        assert!(!accept_confirm(&store, &device, &user.id(), &user.box_pub(), 7, &ciphertext));
        assert!(store.trust().unwrap().is_none());
    }

    /// 二维码里的每个值都要 URL 编码（relay 基址含 `:` `/`，secret 可能含 `+` `/` `=`）。
    #[test]
    fn pair_link_url_encodes_every_value() {
        let link = pair_link("https://echonion.org/agent", "p_abc", "K+-/=_", "S+E/C=");
        assert_eq!(
            link,
            "nion://pair?r=https%3A%2F%2Fechonion.org%2Fagent&p=p_abc&k=K%2B-%2F%3D_&s=S%2BE%2FC%3D"
        );
    }
}
