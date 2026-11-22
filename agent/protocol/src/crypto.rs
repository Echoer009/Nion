//! 身份、请求签名、端到端加密与登录断言（见 docs/super-agent/protocol.md §1、§2、§4、§10）。
//!
//! 所有二进制对外一律 base64url 无填充；本模块只做纯计算，不碰网络和磁盘。

use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use base64::Engine;
use chacha20poly1305::aead::{Aead, Payload};
use chacha20poly1305::{ChaCha20Poly1305, KeyInit, Nonce};
use ed25519_dalek::{Signature, Signer, SigningKey, Verifier, VerifyingKey};
use hkdf::Hkdf;
use rand_core::{OsRng, RngCore};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use x25519_dalek::{PublicKey as BoxPublic, StaticSecret};

/// 请求签名对象的第一行。
const AUTH_DOMAIN: &str = "nion-relay-auth-v2";
/// box 公钥背书的前缀。
const BOX_DOMAIN: &[u8] = b"nion-box-v2\n";
/// 会话密钥 HKDF 的 info。
const E2E_INFO: &[u8] = b"nion-e2e-v2";
/// 登录断言签名对象的前缀。
const ASSERTION_DOMAIN: &[u8] = b"nion-auth-assertion-v1\n";
/// 设备名单签名对象的前缀。
const ROSTER_DOMAIN: &[u8] = b"nion-roster-v1\n";

/// principal 的角色。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Role {
    /// 手机（Router）
    User,
    /// 电脑（daemon）
    Device,
}

impl Role {
    /// 签名对象与 `X-Nion-Role` 头里的写法。
    pub fn as_str(self) -> &'static str {
        match self {
            Role::User => "user",
            Role::Device => "device",
        }
    }

    /// 解析 `X-Nion-Role` 头。
    pub fn parse(s: &str) -> Option<Role> {
        match s {
            "user" => Some(Role::User),
            "device" => Some(Role::Device),
            _ => None,
        }
    }

    /// id 前缀。
    fn prefix(self) -> &'static str {
        match self {
            Role::User => "u_",
            Role::Device => "d_",
        }
    }
}

/// base64url 无填充编码。
pub fn b64(bytes: &[u8]) -> String {
    URL_SAFE_NO_PAD.encode(bytes)
}

/// base64url 无填充解码。
pub fn unb64(s: &str) -> Option<Vec<u8>> {
    URL_SAFE_NO_PAD.decode(s).ok()
}

/// 解码成定长 32 字节（公钥、种子）。
pub fn unb64_32(s: &str) -> Option<[u8; 32]> {
    unb64(s)?.try_into().ok()
}

/// 由 sign 公钥推出 principal id：前缀 + base32(sha256(pub)) 前 20 个字符小写。
pub fn principal_id(role: Role, sign_pub: &[u8; 32]) -> String {
    let digest = Sha256::digest(sign_pub);
    let b32 = data_encoding::BASE32_NOPAD.encode(&digest).to_ascii_lowercase();
    format!("{}{}", role.prefix(), &b32[..20])
}

/// 拼出请求签名对象（§2）。`path` 从 `/v2` 起，不含基址前缀和查询串。
pub fn auth_message(role: Role, method: &str, path: &str, ts_ms: i64, body: &[u8]) -> String {
    format!(
        "{AUTH_DOMAIN}\n{}\n{}\n{path}\n{ts_ms}\n{}",
        role.as_str(),
        method.to_ascii_uppercase(),
        hex::encode(Sha256::digest(body))
    )
}

/// 验证请求签名。`sign_pub`、`sig` 是头里的 base64url 原文。
pub fn verify_request(sign_pub: &str, sig: &str, role: Role, method: &str, path: &str, ts_ms: i64, body: &[u8]) -> bool {
    verify(sign_pub, auth_message(role, method, path, ts_ms, body).as_bytes(), sig)
}

/// 用对方 sign 公钥验它给 box 公钥的背书（§1）。
pub fn verify_box_sig(sign_pub: &str, box_pub: &str, box_sig: &str) -> bool {
    let Some(raw) = unb64_32(box_pub) else { return false };
    let mut msg = BOX_DOMAIN.to_vec();
    msg.extend_from_slice(&raw);
    verify(sign_pub, &msg, box_sig)
}

/// Ed25519 验签：公钥、签名都是 base64url。
fn verify(sign_pub: &str, msg: &[u8], sig: &str) -> bool {
    let (Some(pk), Some(sig)) = (unb64_32(sign_pub), unb64(sig)) else { return false };
    let (Ok(pk), Ok(sig)) = (VerifyingKey::from_bytes(&pk), Signature::from_slice(&sig)) else { return false };
    pk.verify(msg, &sig).is_ok()
}

/// 一个端点的长期身份：Ed25519 签名钥 + X25519 加密钥。
#[derive(Clone)]
pub struct Identity {
    role: Role,
    sign: SigningKey,
    boxk: StaticSecret,
}

impl Identity {
    /// 用两枚 32 字节种子还原身份（持久化格式就是这两枚种子）。
    pub fn from_seeds(role: Role, sign_seed: [u8; 32], box_seed: [u8; 32]) -> Identity {
        Identity { role, sign: SigningKey::from_bytes(&sign_seed), boxk: StaticSecret::from(box_seed) }
    }

    /// 生成新身份。
    pub fn generate(role: Role) -> Identity {
        let mut sign_seed = [0u8; 32];
        let mut box_seed = [0u8; 32];
        OsRng.fill_bytes(&mut sign_seed);
        OsRng.fill_bytes(&mut box_seed);
        Identity::from_seeds(role, sign_seed, box_seed)
    }

    /// 角色。
    pub fn role(&self) -> Role {
        self.role
    }

    /// 签名种子（持久化用）。
    pub fn sign_seed(&self) -> [u8; 32] {
        self.sign.to_bytes()
    }

    /// 加密种子（持久化用）。
    pub fn box_seed(&self) -> [u8; 32] {
        self.boxk.to_bytes()
    }

    /// sign 公钥（base64url），即 `X-Nion-Key` 和二维码里的 `k`。
    pub fn sign_pub(&self) -> String {
        b64(self.sign.verifying_key().as_bytes())
    }

    /// box 公钥（base64url）。
    pub fn box_pub(&self) -> String {
        b64(BoxPublic::from(&self.boxk).as_bytes())
    }

    /// 本身份的 principal id。
    pub fn id(&self) -> String {
        principal_id(self.role, self.sign.verifying_key().as_bytes())
    }

    /// 给自己的 box 公钥背书（`PUT /v2/me` 的 `box_sig`）。
    pub fn box_sig(&self) -> String {
        let mut msg = BOX_DOMAIN.to_vec();
        msg.extend_from_slice(BoxPublic::from(&self.boxk).as_bytes());
        b64(&self.sign.sign(&msg).to_bytes())
    }

    /// 生成一次请求的四个认证头：(`X-Nion-Role`, `X-Nion-Key`, `X-Nion-Ts`, `X-Nion-Sig`)。
    pub fn auth_headers(&self, method: &str, path: &str, ts_ms: i64, body: &[u8]) -> [(&'static str, String); 4] {
        let msg = auth_message(self.role, method, path, ts_ms, body);
        [
            ("X-Nion-Role", self.role.as_str().to_string()),
            ("X-Nion-Key", self.sign_pub()),
            ("X-Nion-Ts", ts_ms.to_string()),
            ("X-Nion-Sig", b64(&self.sign.sign(msg.as_bytes()).to_bytes())),
        ]
    }

    /// 和对端的会话密钥（§4）。`peer_box_pub` 必须已经验过背书。
    pub fn session(&self, peer_id: &str, peer_box_pub: &[u8; 32]) -> Session {
        let shared = self.boxk.diffie_hellman(&BoxPublic::from(*peer_box_pub));
        let me = self.id();
        Session { me: me.clone(), peer: peer_id.to_string(), key: session_key(shared.as_bytes(), &me, peer_id) }
    }
}

/// HKDF 派生会话密钥：salt 是两个 id 按字节序排好后用 `\n` 连接。
fn session_key(shared: &[u8; 32], a: &str, b: &str) -> [u8; 32] {
    let (lo, hi) = if a <= b { (a, b) } else { (b, a) };
    let salt = format!("{lo}\n{hi}");
    let mut key = [0u8; 32];
    Hkdf::<Sha256>::new(Some(salt.as_bytes()), shared).expand(E2E_INFO, &mut key).expect("32 字节在 HKDF 输出上限内");
    key
}

/// 一对端点之间的会话：加密自己发出的、解密对方发来的。
#[derive(Clone)]
pub struct Session {
    me: String,
    peer: String,
    key: [u8; 32],
}

impl Session {
    /// 加密一条发给对端的消息；`send_id` 是 send 帧的 id。
    pub fn seal(&self, send_id: u64, plaintext: &[u8]) -> String {
        let mut nonce = [0u8; 12];
        OsRng.fill_bytes(&mut nonce);
        self.seal_with_nonce(send_id, plaintext, nonce)
    }

    /// 用指定 nonce 加密（测试向量用；正常发送走 [`Session::seal`]）。
    pub fn seal_with_nonce(&self, send_id: u64, plaintext: &[u8], nonce: [u8; 12]) -> String {
        let aad = aad(&self.me, &self.peer, send_id);
        let ct = ChaCha20Poly1305::new(&self.key.into())
            .encrypt(Nonce::from_slice(&nonce), Payload { msg: plaintext, aad: aad.as_bytes() })
            .expect("ChaCha20-Poly1305 加密不会失败");
        let mut out = nonce.to_vec();
        out.extend_from_slice(&ct);
        b64(&out)
    }

    /// 解密对端发来的消息；`send_id` 取 deliver 帧的 `id`。被篡改、改投或密钥不对时返回 None。
    pub fn open(&self, send_id: u64, ciphertext: &str) -> Option<Vec<u8>> {
        let raw = unb64(ciphertext)?;
        if raw.len() < 12 {
            return None;
        }
        let (nonce, ct) = raw.split_at(12);
        let aad = aad(&self.peer, &self.me, send_id);
        ChaCha20Poly1305::new(&self.key.into()).decrypt(Nonce::from_slice(nonce), Payload { msg: ct, aad: aad.as_bytes() }).ok()
    }
}

/// AAD = from_id \n to_id \n send_id。
fn aad(from: &str, to: &str, send_id: u64) -> String {
    format!("{from}\n{to}\n{send_id}")
}

/// 登录断言的载荷（§10）。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct AssertionPayload {
    pub v: u32,
    pub jti: String,
    /// `email` / `discord`
    pub provider: String,
    /// 邮箱（小写）或 Discord user id
    pub subject: String,
    pub display: String,
    /// 断言签给哪个 user principal
    pub principal: String,
    /// 过期时间（Unix 毫秒）
    pub exp: i64,
}

/// 断言校验失败的原因，与 `/v2/login/redeem` 的错误码对应。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum AssertionError {
    /// 格式或签名不对 → `bad_assertion`
    Bad,
    /// 已过期 → `assertion_expired`
    Expired,
}

/// 用 nion-auth 公钥验断言并解出载荷（不检查 principal 和 jti，那是 relay 的状态）。
pub fn verify_assertion(issuer_pub: &str, assertion: &str, now_ms: i64) -> Result<AssertionPayload, AssertionError> {
    let (payload_b64, sig) = assertion.split_once('.').ok_or(AssertionError::Bad)?;
    let payload = unb64(payload_b64).ok_or(AssertionError::Bad)?;
    let mut msg = ASSERTION_DOMAIN.to_vec();
    msg.extend_from_slice(&payload);
    if !verify(issuer_pub, &msg, sig) {
        return Err(AssertionError::Bad);
    }
    let p: AssertionPayload = serde_json::from_slice(&payload).map_err(|_| AssertionError::Bad)?;
    if p.exp <= now_ms {
        return Err(AssertionError::Expired);
    }
    Ok(p)
}

/// 用 nion-auth 私钥签发断言（nion-auth 与测试用）。
pub fn sign_assertion(issuer_seed: &[u8; 32], payload: &AssertionPayload) -> String {
    let json = serde_json::to_vec(payload).expect("断言载荷可序列化");
    let mut msg = ASSERTION_DOMAIN.to_vec();
    msg.extend_from_slice(&json);
    let sig = SigningKey::from_bytes(issuer_seed).sign(&msg);
    format!("{}.{}", b64(&json), b64(&sig.to_bytes()))
}

/// 设备名单里的一台设备（§7.6）。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct RosterDevice {
    pub id: String,
    pub name: String,
    /// `macos` / `windows` / `linux`
    pub os: String,
    pub sign_pub: String,
    pub box_pub: String,
    pub box_sig: String,
}

/// 手机签发的设备名单载荷（§7.6）。字段顺序即签名字节顺序。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct RosterPayload {
    pub v: u32,
    /// 签发者 user id
    pub user: String,
    pub user_sign_pub: String,
    /// 签发时间（Unix 毫秒），设备只接受比已存更新的
    pub issued_at: i64,
    pub devices: Vec<RosterDevice>,
}

impl Identity {
    /// 签发设备名单：`b64(payload_json).b64(sig)`（手机用；Rust 侧只在测试里用到）。
    pub fn sign_roster(&self, payload: &RosterPayload) -> String {
        let json = serde_json::to_vec(payload).expect("名单可序列化");
        let mut msg = ROSTER_DOMAIN.to_vec();
        msg.extend_from_slice(&json);
        format!("{}.{}", b64(&json), b64(&self.sign.sign(&msg).to_bytes()))
    }
}

/// 验名单本身：签名、`user` 与 `user_sign_pub` 相符、每台设备的 id 与 box 背书。
/// 不检查「签发者是不是我信任的 user」和 `issued_at` 新旧，那是 daemon 的状态。
pub fn verify_roster(roster: &str) -> Option<RosterPayload> {
    let (payload_b64, sig) = roster.split_once('.')?;
    let json = unb64(payload_b64)?;
    let p: RosterPayload = serde_json::from_slice(&json).ok()?;
    let mut msg = ROSTER_DOMAIN.to_vec();
    msg.extend_from_slice(&json);
    let user_pub = unb64_32(&p.user_sign_pub)?;
    let ok = principal_id(Role::User, &user_pub) == p.user
        && verify(&p.user_sign_pub, &msg, sig)
        && p.devices.iter().all(|d| {
            unb64_32(&d.sign_pub).is_some_and(|k| principal_id(Role::Device, &k) == d.id)
                && verify_box_sig(&d.sign_pub, &d.box_pub, &d.box_sig)
        });
    ok.then_some(p)
}

/// 32 字节随机值（pair_secret 等）。
pub fn random32() -> [u8; 32] {
    let mut b = [0u8; 32];
    OsRng.fill_bytes(&mut b);
    b
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 读 docs/super-agent/test-vectors.json。
    fn vectors() -> serde_json::Value {
        let path = concat!(env!("CARGO_MANIFEST_DIR"), "/../../docs/super-agent/test-vectors.json");
        serde_json::from_str(&std::fs::read_to_string(path).unwrap()).unwrap()
    }

    /// 取字符串字段。
    fn s<'a>(v: &'a serde_json::Value, k: &str) -> &'a str {
        v[k].as_str().unwrap()
    }

    /// 取 32 字节 hex 种子。
    fn seed(v: &serde_json::Value, k: &str) -> [u8; 32] {
        hex::decode(s(v, k)).unwrap().try_into().unwrap()
    }

    /// 测试向量里的两个身份。
    fn pair(v: &serde_json::Value) -> (Identity, Identity) {
        (
            Identity::from_seeds(Role::User, seed(v, "user_sign_seed"), seed(v, "user_box_seed")),
            Identity::from_seeds(Role::Device, seed(v, "device_sign_seed"), seed(v, "device_box_seed")),
        )
    }

    /// 公钥、id、box 背书都和向量逐字节一致。
    #[test]
    fn identity_matches_vectors() {
        let v = vectors();
        let (user, device) = pair(&v);
        assert_eq!(user.sign_pub(), s(&v, "user_sign_pub"));
        assert_eq!(user.box_pub(), s(&v, "user_box_pub"));
        assert_eq!(device.sign_pub(), s(&v, "device_sign_pub"));
        assert_eq!(device.box_pub(), s(&v, "device_box_pub"));
        assert_eq!(user.id(), s(&v, "user_id"));
        assert_eq!(device.id(), s(&v, "device_id"));
        assert_eq!(user.box_sig(), s(&v, "user_box_sig"));
        assert_eq!(device.box_sig(), s(&v, "device_box_sig"));
        assert!(verify_box_sig(s(&v, "device_sign_pub"), s(&v, "device_box_pub"), s(&v, "device_box_sig")));
        // 换一把 box 公钥（relay 掉包）必须验不过
        assert!(!verify_box_sig(s(&v, "device_sign_pub"), s(&v, "user_box_pub"), s(&v, "device_box_sig")));
    }

    /// 两侧推出同一把会话密钥；加密与向量逐字节一致，对端能解开，改投就解不开。
    #[test]
    fn e2e_matches_vectors() {
        let v = vectors();
        let (user, device) = pair(&v);
        let device_box = unb64_32(s(&v, "device_box_pub")).unwrap();
        let user_box = unb64_32(s(&v, "user_box_pub")).unwrap();
        let to_device = user.session(&device.id(), &device_box);
        let to_user = device.session(&user.id(), &user_box);
        assert_eq!(hex::encode(to_device.key), s(&v, "session_key"));
        assert_eq!(to_device.key, to_user.key);

        let id = v["send_id"].as_u64().unwrap();
        let nonce: [u8; 12] = hex::decode(s(&v, "nonce")).unwrap().try_into().unwrap();
        let env = to_device.seal_with_nonce(id, s(&v, "plaintext").as_bytes(), nonce);
        assert_eq!(env, s(&v, "envelope"));
        assert_eq!(to_user.open(id, &env).unwrap(), s(&v, "plaintext").as_bytes());
        assert!(to_user.open(id + 1, &env).is_none());
        // 方向反了（AAD 的 from/to 对不上）也解不开
        assert!(to_device.open(id, &env).is_none());
    }

    /// 请求签名对象与签名都和向量一致，改一个字节就验不过。
    #[test]
    fn auth_matches_vectors() {
        let v = vectors();
        let (user, _) = pair(&v);
        let ts = v["auth_ts"].as_i64().unwrap();
        let body = s(&v, "auth_body").as_bytes();
        assert_eq!(auth_message(Role::User, "POST", "/v2/pair/claim", ts, body), s(&v, "auth_message"));
        let headers = user.auth_headers("POST", "/v2/pair/claim", ts, body);
        assert_eq!(headers[3].1, s(&v, "auth_sig"));
        assert!(verify_request(s(&v, "user_sign_pub"), s(&v, "auth_sig"), Role::User, "POST", "/v2/pair/claim", ts, body));
        assert!(!verify_request(s(&v, "user_sign_pub"), s(&v, "auth_sig"), Role::Device, "POST", "/v2/pair/claim", ts, body));
        assert!(!verify_request(s(&v, "user_sign_pub"), s(&v, "auth_sig"), Role::User, "POST", "/v2/pair/claim", ts, b"{}"));
    }

    /// 向量里的断言能验过并解出载荷；过期、换公钥都会被拒。
    #[test]
    fn assertion_matches_vectors() {
        let v = vectors();
        let issuer = SigningKey::from_bytes(&seed(&v, "auth_issuer_seed"));
        assert_eq!(b64(issuer.verifying_key().as_bytes()), s(&v, "auth_issuer_pub"));
        let p = verify_assertion(s(&v, "auth_issuer_pub"), s(&v, "assertion"), 1_763_750_000_000).unwrap();
        assert_eq!(p.principal, s(&v, "user_id"));
        assert_eq!(sign_assertion(&seed(&v, "auth_issuer_seed"), &p), s(&v, "assertion"));
        assert_eq!(verify_assertion(s(&v, "auth_issuer_pub"), s(&v, "assertion"), p.exp), Err(AssertionError::Expired));
        assert_eq!(verify_assertion(s(&v, "user_sign_pub"), s(&v, "assertion"), 0), Err(AssertionError::Bad));
    }

    /// 名单：签发逐字节等于向量；验签通过；改一个设备名或换签发者都验不过。
    #[test]
    fn roster_matches_vectors() {
        let v = vectors();
        let (user, device) = pair(&v);
        let p: RosterPayload = serde_json::from_str(s(&v, "roster_payload")).unwrap();
        assert_eq!(user.sign_roster(&p), s(&v, "roster"));
        assert_eq!(verify_roster(s(&v, "roster")), Some(p.clone()));

        let mut renamed = p.clone();
        renamed.devices[0].name = "Evil".into();
        let (_, sig) = s(&v, "roster").split_once('.').unwrap();
        let forged = format!("{}.{sig}", b64(&serde_json::to_vec(&renamed).unwrap()));
        assert_eq!(verify_roster(&forged), None);

        // 设备拿自己的钥签同一份载荷：签名对不上载荷里的 user_sign_pub。
        assert_eq!(verify_roster(&device.sign_roster(&p)), None);
    }
}
