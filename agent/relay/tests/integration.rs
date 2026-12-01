//! relay v2 集成测试：起真实 relay（随机端口 + 临时 sqlite），客户端用 `crypto::Identity` 签名。
//!
//! 只覆盖会真出错的行为：签名/时钟/角色校验、box 背书、扫码配对全部错误路径、转移与设备上限、
//! WS 收发与路由、离线队列补发与 ack、队列溢出的 gap 帧、断言兑换、Team 权限。

use std::net::SocketAddr;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::time::Duration;

use futures_util::{SinkExt, StreamExt};
use nion_agent_protocol::crypto::{self, AssertionPayload, Identity, Role};
use nion_agent_protocol::{
    now_ms, CLOSE_DEVICE_REMOVED, MAX_CLOCK_SKEW_MS, MAX_DEVICES_PER_USER, MAX_FRAME_BYTES,
};
use nion_relay::config::Config;
use nion_relay::db::Db;
use nion_relay::hub::Hub;
use nion_relay::{build_router, AppState};
use serde_json::{json, Value};
use tokio::net::TcpListener;
use tokio_tungstenite::tungstenite::client::IntoClientRequest;
use tokio_tungstenite::tungstenite::Message;
use tokio_tungstenite::{MaybeTlsStream, WebSocketStream};

/// 客户端连接类型。
type Ws = WebSocketStream<MaybeTlsStream<tokio::net::TcpStream>>;

/// 测试用 relay：一个真实 HTTP/WS 服务 + 独立临时数据库。
struct TestRelay {
    addr: SocketAddr,
    http: reqwest::Client,
    state: Arc<AppState>,
    /// 临时目录随 TestRelay 一起销毁。
    _dir: tempfile::TempDir,
}

impl TestRelay {
    /// 在随机端口启动 relay；`auth_pubkey` 为 nion-auth 公钥，`queue_limit` 决定投递队列上限。
    async fn start(auth_pubkey: Option<String>, queue_limit: usize) -> TestRelay {
        let dir = tempfile::tempdir().expect("创建临时目录");
        let config = Config {
            bind: "127.0.0.1:0".to_string(),
            db_path: dir.path().join("relay.db").to_string_lossy().into_owned(),
            auth_pubkey,
            invite_base: "https://echonion.org/t/".to_string(),
            queue_limit,
        };
        let db = Db::open(&config.db_path).expect("打开数据库");
        let state = Arc::new(AppState { db, hub: Hub::new(), config });
        let listener = TcpListener::bind("127.0.0.1:0").await.expect("绑定端口");
        let addr = listener.local_addr().expect("取本地地址");
        let app = build_router(state.clone());
        tokio::spawn(async move {
            axum::serve(listener, app).await.expect("relay 服务运行");
        });
        TestRelay { addr, http: reqwest::Client::new(), state, _dir: dir }
    }

    /// 建一个用给定身份签名的客户端。
    fn peer(&self, identity: Identity) -> Peer {
        Peer { identity, addr: self.addr, http: self.http.clone() }
    }

    /// `GET /v2/health`（不需要认证）。
    async fn health(&self) -> Value {
        self.http
            .get(format!("http://{}/v2/health", self.addr))
            .send()
            .await
            .expect("健康检查请求")
            .json()
            .await
            .expect("健康检查是 JSON")
    }

    /// 轮询等待某个条件成立（最多 3 秒），用于等 relay 处理完异步事件。
    async fn wait_until<F: Fn() -> bool>(&self, what: &str, cond: F) {
        for _ in 0..150 {
            if cond() {
                return;
            }
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
        panic!("等待超时：{what}");
    }
}

/// 一个带身份的客户端（手机或电脑）。
struct Peer {
    identity: Identity,
    addr: SocketAddr,
    http: reqwest::Client,
}

impl Peer {
    /// principal id（`u_…` / `d_…`）。
    fn id(&self) -> String {
        self.identity.id()
    }

    /// 签名并发出一个请求；`body` 为 None 时发空 body（GET/DELETE）。
    async fn call(&self, method: &str, path: &str, body: Option<&Value>) -> (reqwest::StatusCode, Value) {
        let bytes = body.map(|v| serde_json::to_vec(v).expect("请求体可序列化")).unwrap_or_default();
        let headers = self.identity.auth_headers(method, path, now_ms(), &bytes);
        self.call_signed(method, path, bytes, headers).await
    }

    /// 用给定的四个签名头发请求（测试签名错误、时钟偏差用）。
    async fn call_signed(
        &self,
        method: &str,
        path: &str,
        body: Vec<u8>,
        headers: [(&'static str, String); 4],
    ) -> (reqwest::StatusCode, Value) {
        let mut req = self
            .http
            .request(reqwest::Method::from_bytes(method.as_bytes()).expect("HTTP 方法"), format!("http://{}{path}", self.addr));
        for (name, value) in headers {
            req = req.header(name, value);
        }
        if !body.is_empty() {
            req = req.header("content-type", "application/json").body(body);
        }
        let resp = req.send().await.expect("HTTP 请求");
        let status = resp.status();
        (status, resp.json().await.unwrap_or(Value::Null))
    }

    /// `PUT /v2/me` 登记 box 公钥与背书。
    async fn put_me(&self) -> (reqwest::StatusCode, Value) {
        let body = json!({"box_pub": self.identity.box_pub(), "box_sig": self.identity.box_sig()});
        self.call("PUT", "/v2/me", Some(&body)).await
    }

    /// `POST /v2/pair/offer`，返回 pair_id。
    async fn offer(&self) -> String {
        let (status, body) = self.call("POST", "/v2/pair/offer", Some(&json!({}))).await;
        assert_eq!(status, reqwest::StatusCode::OK, "pair/offer 应成功：{body}");
        body["pair_id"].as_str().expect("pair_id").to_string()
    }

    /// 用签名 GET 连 WS，握手失败直接 panic。
    async fn ws(&self) -> Ws {
        let request = ws_request(self.addr, &self.identity, now_ms());
        let (stream, _) = tokio_tungstenite::connect_async(request)
            .await
            .unwrap_or_else(|e| panic!("WS 连接失败：{e}"));
        stream
    }
}

/// 让设备登记 box 公钥并出示 offer，返回 pair_id。
async fn offer_from(device: &Peer) -> String {
    let (status, body) = device.put_me().await;
    assert_eq!(status, reqwest::StatusCode::OK, "PUT /v2/me 应成功：{body}");
    device.offer().await
}

/// 完整走一遍扫码配对：设备登记并出示 offer，手机 claim。
async fn pair(user: &Peer, device: &Peer) {
    let pair_id = offer_from(device).await;
    let (status, body) = user.call("POST", "/v2/pair/claim", Some(&json!({"pair_id": pair_id}))).await;
    assert_eq!(status, reqwest::StatusCode::OK, "claim 应成功：{body}");
}

/// 构造带四个认证头的 WS 握手请求。
fn ws_request(
    addr: SocketAddr,
    identity: &Identity,
    ts: i64,
) -> tokio_tungstenite::tungstenite::handshake::client::Request {
    let mut request = format!("ws://{addr}/v2/ws").into_client_request().expect("构造 WS 请求");
    for (name, value) in identity.auth_headers("GET", "/v2/ws", ts, b"") {
        request.headers_mut().insert(name, value.parse().expect("认证头"));
    }
    request
}

/// 发一帧 JSON。
async fn send(ws: &mut Ws, frame: Value) {
    ws.send(Message::Text(frame.to_string().into())).await.expect("发送帧");
}

/// 读下一帧 JSON（跳过 ping/pong），5 秒超时。
async fn read_json(ws: &mut Ws) -> Value {
    loop {
        let msg = tokio::time::timeout(Duration::from_secs(5), ws.next())
            .await
            .expect("读帧超时")
            .expect("连接提前结束")
            .expect("读帧失败");
        match msg {
            Message::Text(text) => return serde_json::from_str(text.as_str()).expect("帧是 JSON"),
            Message::Ping(_) | Message::Pong(_) => continue,
            other => panic!("意外的帧：{other:?}"),
        }
    }
}

/// 断言在给定时间内没有新帧（跳过 ping/pong）。
async fn expect_silence(ws: &mut Ws, wait: Duration) {
    let deadline = tokio::time::Instant::now() + wait;
    loop {
        let left = deadline.saturating_duration_since(tokio::time::Instant::now());
        if left.is_zero() {
            return;
        }
        match tokio::time::timeout(left, ws.next()).await {
            Err(_) => return,
            Ok(None) => panic!("连接提前结束"),
            Ok(Some(Err(e))) => panic!("读帧失败：{e}"),
            Ok(Some(Ok(Message::Ping(_)))) | Ok(Some(Ok(Message::Pong(_)))) => continue,
            Ok(Some(Ok(other))) => panic!("本不该收到帧：{other:?}"),
        }
    }
}

/// 读到 Close 帧，返回关闭码。
async fn read_close_code(ws: &mut Ws) -> u16 {
    loop {
        let msg = tokio::time::timeout(Duration::from_secs(5), ws.next())
            .await
            .expect("等 Close 超时")
            .expect("连接提前结束")
            .expect("读帧失败");
        match msg {
            Message::Close(Some(frame)) => return u16::from(frame.code),
            Message::Ping(_) | Message::Pong(_) => continue,
            other => panic!("等 Close 时收到别的帧：{other:?}"),
        }
    }
}

/// 一张给 `principal` 的断言（10 分钟有效，jti 唯一）。
fn assertion_for(issuer: &Identity, principal: &str, provider: &str, subject: &str) -> String {
    assertion_expiring_at(issuer, principal, provider, subject, now_ms() + 10 * 60 * 1000)
}

/// 一张指定过期时间的断言。
fn assertion_expiring_at(issuer: &Identity, principal: &str, provider: &str, subject: &str, exp: i64) -> String {
    static JTI: AtomicU64 = AtomicU64::new(1);
    let payload = AssertionPayload {
        v: 1,
        jti: format!("jti-{}", JTI.fetch_add(1, Ordering::Relaxed)),
        provider: provider.to_string(),
        subject: subject.to_string(),
        display: subject.to_string(),
        principal: principal.to_string(),
        exp,
    };
    crypto::sign_assertion(&issuer.sign_seed(), &payload)
}

/// 兑换断言登录，返回 account id。
async fn login(peer: &Peer, issuer: &Identity) -> String {
    let assertion = assertion_for(issuer, &peer.id(), "email", &format!("{}@example.com", peer.id()));
    let (status, body) = peer.call("POST", "/v2/login/redeem", Some(&json!({"assertion": assertion}))).await;
    assert_eq!(status, reqwest::StatusCode::OK, "登录应成功：{body}");
    body["account"]["id"].as_str().expect("account id").to_string()
}

/// 取错误码。
fn code(value: &Value) -> &str {
    value["error"].as_str().unwrap_or("")
}

/// 错误签名、时钟偏差、角色冲突都必须在认证处被拒绝。
#[tokio::test]
async fn auth_rejects_bad_signature_skew_and_role_mismatch() {
    let relay = TestRelay::start(None, 20_000).await;
    let user = relay.peer(Identity::generate(Role::User));

    // 正常签名能通过，并顺手创建 principal。
    let (status, me) = user.call("GET", "/v2/me", None).await;
    assert_eq!(status, reqwest::StatusCode::OK);
    assert_eq!(me["id"].as_str(), Some(user.id().as_str()));

    // 签名对象绑定了 path：拿另一个 path 的签名重放。
    let wrong = user.identity.auth_headers("GET", "/v2/devices", now_ms(), b"");
    let (status, err) = user.call_signed("GET", "/v2/me", Vec::new(), wrong).await;
    assert_eq!(status, reqwest::StatusCode::UNAUTHORIZED);
    assert_eq!(code(&err), "bad_signature");

    // 时间戳超出 ±5 分钟，即使签名本身正确。
    let stale = now_ms() - MAX_CLOCK_SKEW_MS - 1000;
    let headers = user.identity.auth_headers("GET", "/v2/me", stale, b"");
    let (status, err) = user.call_signed("GET", "/v2/me", Vec::new(), headers).await;
    assert_eq!(status, reqwest::StatusCode::UNAUTHORIZED);
    assert_eq!(code(&err), "clock_skew");

    // 同一把钥匙先以 user 注册，再用 device 角色签名 → role_mismatch。
    let twin = Identity::from_seeds(Role::Device, user.identity.sign_seed(), user.identity.box_seed());
    let (status, err) = relay.peer(twin).call("GET", "/v2/me", None).await;
    assert_eq!(status, reqwest::StatusCode::UNAUTHORIZED);
    assert_eq!(code(&err), "role_mismatch");

    // 完全没带认证头。
    let resp = relay
        .http
        .get(format!("http://{}/v2/me", relay.addr))
        .send()
        .await
        .expect("HTTP 请求");
    assert_eq!(resp.status(), reqwest::StatusCode::UNAUTHORIZED);
    assert_eq!(code(&resp.json().await.unwrap()), "bad_signature");
}

/// `PUT /v2/me` 必须验 box 背书；没登记 box 公钥不能出示 offer。
#[tokio::test]
async fn put_me_validates_box_sig_and_offer_needs_box_key() {
    let relay = TestRelay::start(None, 20_000).await;
    let device = relay.peer(Identity::generate(Role::Device));

    // 还没 PUT /v2/me。
    let (status, err) = device.call("POST", "/v2/pair/offer", Some(&json!({}))).await;
    assert_eq!(status, reqwest::StatusCode::CONFLICT);
    assert_eq!(code(&err), "no_box_key");

    // 用另一把私钥给设备的 box 公钥背书。
    let other = Identity::generate(Role::Device);
    let forged = json!({"box_pub": device.identity.box_pub(), "box_sig": other.box_sig()});
    let (status, err) = device.call("PUT", "/v2/me", Some(&forged)).await;
    assert_eq!(status, reqwest::StatusCode::BAD_REQUEST);
    assert_eq!(code(&err), "bad_box_sig");

    // 正确背书能通过并回显。
    let (status, me) = device.put_me().await;
    assert_eq!(status, reqwest::StatusCode::OK);
    assert_eq!(me["box_pub"].as_str(), Some(device.identity.box_pub().as_str()));
    assert_eq!(me["role"].as_str(), Some("device"));
}

/// claim 的错误路径：not_found / claimed / expired。
#[tokio::test]
async fn pair_claim_covers_not_found_claimed_and_expired() {
    let relay = TestRelay::start(None, 20_000).await;
    let user = relay.peer(Identity::generate(Role::User));
    let device = relay.peer(Identity::generate(Role::Device));
    let (status, _) = device.put_me().await;
    assert_eq!(status, reqwest::StatusCode::OK);

    // 不存在的 offer。
    let (status, err) =
        user.call("POST", "/v2/pair/claim", Some(&json!({"pair_id": "p_aaaaaaaaaaaaaaaa"}))).await;
    assert_eq!(status, reqwest::StatusCode::NOT_FOUND);
    assert_eq!(code(&err), "not_found");

    // 正常领取，返回的设备摘要与设备身份一致。
    let pair_id = device.offer().await;
    let (status, body) = user.call("POST", "/v2/pair/claim", Some(&json!({"pair_id": pair_id}))).await;
    assert_eq!(status, reqwest::StatusCode::OK, "claim 应成功：{body}");
    let claimed = &body["device"];
    assert_eq!(claimed["id"].as_str(), Some(device.id().as_str()));
    assert_eq!(claimed["sign_pub"].as_str(), Some(device.identity.sign_pub().as_str()));
    assert_eq!(claimed["box_pub"].as_str(), Some(device.identity.box_pub().as_str()));
    assert_eq!(claimed["box_sig"].as_str(), Some(device.identity.box_sig().as_str()));
    assert_eq!(claimed["online"], false);

    // 同一个 offer 再 claim 一次 → claimed。
    let (status, err) = user.call("POST", "/v2/pair/claim", Some(&json!({"pair_id": pair_id}))).await;
    assert_eq!(status, reqwest::StatusCode::CONFLICT);
    assert_eq!(code(&err), "claimed");

    // 过期 offer（直接写库，过期时间在过去）。
    let past = now_ms() - 20 * 60 * 1000;
    let expired_id = relay.state.db.create_offer(&device.id(), past, past + 1000).expect("写入过期 offer");
    let (status, err) = user.call("POST", "/v2/pair/claim", Some(&json!({"pair_id": expired_id}))).await;
    assert_eq!(status, reqwest::StatusCode::GONE);
    assert_eq!(code(&err), "expired");
}

/// 每个 user 最多 MAX_DEVICES_PER_USER 台；claim 自己已绑的不占名额。
#[tokio::test]
async fn pair_device_limit_and_reclaim_does_not_count() {
    let relay = TestRelay::start(None, 20_000).await;
    let user = relay.peer(Identity::generate(Role::User));
    let mut devices = Vec::new();
    for _ in 0..MAX_DEVICES_PER_USER {
        let device = relay.peer(Identity::generate(Role::Device));
        pair(&user, &device).await;
        devices.push(device);
    }

    // 超出上限的那台被拒。
    let extra = relay.peer(Identity::generate(Role::Device));
    let pair_id = offer_from(&extra).await;
    let (status, err) = user.call("POST", "/v2/pair/claim", Some(&json!({"pair_id": pair_id}))).await;
    assert_eq!(status, reqwest::StatusCode::CONFLICT);
    assert_eq!(code(&err), "device_limit");

    // 已绑的设备重新扫码不算新增。
    let again = offer_from(&devices[0]).await;
    let (status, body) = user.call("POST", "/v2/pair/claim", Some(&json!({"pair_id": again}))).await;
    assert_eq!(status, reqwest::StatusCode::OK, "重新 claim 应成功：{body}");
    assert_eq!(body["device"]["id"].as_str(), Some(devices[0].id().as_str()));

    let (_, list) = user.call("GET", "/v2/devices", None).await;
    assert_eq!(list["devices"].as_array().expect("devices 数组").len(), MAX_DEVICES_PER_USER);
}

/// 设备被转移时旧连接以 4403 关闭，旧 user 的设备列表里不再有它。
#[tokio::test]
async fn pair_transfer_kicks_old_connection() {
    let relay = TestRelay::start(None, 20_000).await;
    let alice = relay.peer(Identity::generate(Role::User));
    let bob = relay.peer(Identity::generate(Role::User));
    let device = relay.peer(Identity::generate(Role::Device));
    pair(&alice, &device).await;

    let mut device_ws = device.ws().await;
    assert_eq!(read_json(&mut device_ws).await["t"], "hello");

    let pair_id = offer_from(&device).await;
    let (status, body) = bob.call("POST", "/v2/pair/claim", Some(&json!({"pair_id": pair_id}))).await;
    assert_eq!(status, reqwest::StatusCode::OK, "转移应成功：{body}");
    assert_eq!(read_close_code(&mut device_ws).await, CLOSE_DEVICE_REMOVED);

    let (_, list) = alice.call("GET", "/v2/devices", None).await;
    assert!(list["devices"].as_array().expect("devices 数组").is_empty(), "旧 user 不该再看到这台设备");
    let (_, list) = bob.call("GET", "/v2/devices", None).await;
    assert_eq!(list["devices"][0]["id"].as_str(), Some(device.id().as_str()));
}

/// 转移会作废旧 user 发往这台设备的未投递消息。
#[tokio::test]
async fn pair_transfer_voids_old_queue() {
    let relay = TestRelay::start(None, 20_000).await;
    let alice = relay.peer(Identity::generate(Role::User));
    let bob = relay.peer(Identity::generate(Role::User));
    let device = relay.peer(Identity::generate(Role::Device));
    pair(&alice, &device).await;

    // 设备离线时 alice 发一条，进设备队列。
    let mut alice_ws = alice.ws().await;
    assert_eq!(read_json(&mut alice_ws).await["t"], "hello");
    send(&mut alice_ws, json!({"t":"send","id":1,"to":device.id(),"ciphertext":"AAAA"})).await;
    assert_eq!(read_json(&mut alice_ws).await["t"], "accepted");

    let pair_id = offer_from(&device).await;
    let (status, _) = bob.call("POST", "/v2/pair/claim", Some(&json!({"pair_id": pair_id}))).await;
    assert_eq!(status, reqwest::StatusCode::OK);

    // 设备连上只收到 hello：alice 的旧消息已经作废。
    let mut device_ws = device.ws().await;
    assert_eq!(read_json(&mut device_ws).await["t"], "hello");
    expect_silence(&mut device_ws, Duration::from_millis(300)).await;
}

/// WS 收发密文：deliver 带回发送方 id、send id 与 box，接收方能解出明文；presence 只发给 user。
#[tokio::test]
async fn ws_delivers_ciphertext_with_sender_id_and_box() {
    let relay = TestRelay::start(None, 20_000).await;
    let user = relay.peer(Identity::generate(Role::User));
    let device = relay.peer(Identity::generate(Role::Device));
    pair(&user, &device).await;

    let mut user_ws = user.ws().await;
    let hello = read_json(&mut user_ws).await;
    assert_eq!(hello["t"], "hello");
    assert_eq!(hello["you"].as_str(), Some(user.id().as_str()));
    assert_eq!(hello["devices"][0]["id"].as_str(), Some(device.id().as_str()));
    assert_eq!(hello["devices"][0]["online"], false);

    let mut device_ws = device.ws().await;
    assert_eq!(read_json(&mut device_ws).await["t"], "hello");
    // 设备上线只通知 user。
    let presence = read_json(&mut user_ws).await;
    assert_eq!(presence["t"], "presence");
    assert_eq!(presence["device"].as_str(), Some(device.id().as_str()));
    assert_eq!(presence["online"], true);
    expect_silence(&mut device_ws, Duration::from_millis(150)).await;

    // 手机加密一条 pair.confirm（带 box），设备用会话密钥解出明文。
    let device_box = crypto::unb64_32(&device.identity.box_pub()).expect("设备 box 公钥");
    let user_box = crypto::unb64_32(&user.identity.box_pub()).expect("手机 box 公钥");
    let user_side = user.identity.session(&device.id(), &device_box);
    let device_side = device.identity.session(&user.id(), &user_box);
    let plaintext = br#"{"type":"pair.confirm","pair_secret":"AAAA","name":"phone"}"#;
    let ciphertext = user_side.seal(7, plaintext);
    send(
        &mut user_ws,
        json!({"t":"send","id":7,"to":device.id(),"box":user.identity.box_pub(),"ciphertext":ciphertext}),
    )
    .await;
    let accepted = read_json(&mut user_ws).await;
    assert_eq!(accepted["t"], "accepted");
    assert_eq!(accepted["id"].as_u64(), Some(7));

    let deliver = read_json(&mut device_ws).await;
    assert_eq!(deliver["t"], "deliver");
    assert_eq!(deliver["seq"].as_u64(), Some(1));
    assert_eq!(deliver["from"].as_str(), Some(user.id().as_str()));
    assert_eq!(deliver["id"].as_u64(), Some(7));
    assert_eq!(deliver["box"].as_str(), Some(user.identity.box_pub().as_str()));
    assert_eq!(deliver["ciphertext"].as_str(), Some(ciphertext.as_str()));
    let opened = device_side.open(deliver["id"].as_u64().expect("send id"), deliver["ciphertext"].as_str().expect("密文"));
    assert_eq!(opened, Some(plaintext.to_vec()));

    // ack 之后不再重发。
    send(&mut device_ws, json!({"t":"ack","seq":1})).await;
    relay
        .wait_until("ack 落地", || relay.state.db.pending_rows(&device.id(), 0).unwrap().is_empty())
        .await;
    expect_silence(&mut device_ws, Duration::from_millis(150)).await;
}

/// 未绑定的收件人一律 rejected unknown_recipient。
#[tokio::test]
async fn ws_send_to_unbound_recipient_is_rejected() {
    let relay = TestRelay::start(None, 20_000).await;
    let user = relay.peer(Identity::generate(Role::User));
    let device = relay.peer(Identity::generate(Role::Device));
    let stranger = relay.peer(Identity::generate(Role::User));
    pair(&user, &device).await;
    // 让旁观者也有 principal，确认"存在但不是我的设备"也会被拒。
    let (status, _) = stranger.call("GET", "/v2/me", None).await;
    assert_eq!(status, reqwest::StatusCode::OK);

    let mut user_ws = user.ws().await;
    assert_eq!(read_json(&mut user_ws).await["t"], "hello");
    send(&mut user_ws, json!({"t":"send","id":1,"to":"d_aaaaaaaaaaaaaaaaaaaa","ciphertext":"AAAA"})).await;
    let rejected = read_json(&mut user_ws).await;
    assert_eq!(rejected["t"], "rejected");
    assert_eq!(rejected["error"].as_str(), Some("unknown_recipient"));
    send(&mut user_ws, json!({"t":"send","id":2,"to":stranger.id(),"ciphertext":"AAAA"})).await;
    let rejected = read_json(&mut user_ws).await;
    assert_eq!(rejected["id"].as_u64(), Some(2));
    assert_eq!(rejected["error"].as_str(), Some("unknown_recipient"));

    // 设备只能发给绑定它的 user。
    let mut device_ws = device.ws().await;
    assert_eq!(read_json(&mut device_ws).await["t"], "hello");
    send(&mut device_ws, json!({"t":"send","id":1,"to":stranger.id(),"ciphertext":"AAAA"})).await;
    let rejected = read_json(&mut device_ws).await;
    assert_eq!(rejected["t"], "rejected");
    assert_eq!(rejected["error"].as_str(), Some("unknown_recipient"));
}

/// 同一 user 名下的设备可以互发；别人的设备、自己发给自己都拒。
#[tokio::test]
async fn devices_of_same_owner_can_message_each_other() {
    let relay = TestRelay::start(None, 20_000).await;
    let user = relay.peer(Identity::generate(Role::User));
    let other_user = relay.peer(Identity::generate(Role::User));
    let a = relay.peer(Identity::generate(Role::Device));
    let b = relay.peer(Identity::generate(Role::Device));
    let foreign = relay.peer(Identity::generate(Role::Device));
    pair(&user, &a).await;
    pair(&user, &b).await;
    pair(&other_user, &foreign).await;

    let mut a_ws = a.ws().await;
    assert_eq!(read_json(&mut a_ws).await["t"], "hello");
    let mut b_ws = b.ws().await;
    assert_eq!(read_json(&mut b_ws).await["t"], "hello");

    send(&mut a_ws, json!({"t":"send","id":1,"to":b.id(),"ciphertext":"AAAA"})).await;
    assert_eq!(read_json(&mut a_ws).await["t"], "accepted");
    let got = read_json(&mut b_ws).await;
    assert_eq!(got["t"], "deliver");
    assert_eq!(got["from"].as_str(), Some(a.id().as_str()));

    for (id, to) in [(2, foreign.id()), (3, a.id())] {
        send(&mut a_ws, json!({"t":"send","id":id,"to":to,"ciphertext":"AAAA"})).await;
        let rejected = read_json(&mut a_ws).await;
        assert_eq!(rejected["error"].as_str(), Some("unknown_recipient"), "to {to}");
    }
}

/// 设备先连上 WS 再被认领（daemon 的常态）：同一条连接上就能发给新 user，断开时 user 收到离线。
#[tokio::test]
async fn device_connected_before_claim_can_send_to_new_owner() {
    let relay = TestRelay::start(None, 20_000).await;
    let user = relay.peer(Identity::generate(Role::User));
    let device = relay.peer(Identity::generate(Role::Device));
    let pair_id = offer_from(&device).await;

    let mut device_ws = device.ws().await;
    assert_eq!(read_json(&mut device_ws).await["t"], "hello");
    let (status, body) = user.call("POST", "/v2/pair/claim", Some(&json!({"pair_id": pair_id}))).await;
    assert_eq!(status, reqwest::StatusCode::OK, "claim 应成功：{body}");
    let mut user_ws = user.ws().await;
    assert_eq!(read_json(&mut user_ws).await["t"], "hello");

    send(&mut device_ws, json!({"t":"send","id":1,"to":user.id(),"ciphertext":"AAAA"})).await;
    let accepted = read_json(&mut device_ws).await;
    assert_eq!(accepted["t"], "accepted", "认领后的第一帧不应被拒：{accepted}");
    let deliver = read_json(&mut user_ws).await;
    assert_eq!(deliver["t"], "deliver");

    drop(device_ws);
    let presence = read_json(&mut user_ws).await;
    assert_eq!(presence["t"], "presence");
    assert_eq!(presence["online"], false);
}

/// 离线队列：连上先 hello 再按 seq 补发，ack 过的部分不重发。
#[tokio::test]
async fn ws_offline_queue_redelivered_until_acked() {
    let relay = TestRelay::start(None, 20_000).await;
    let user = relay.peer(Identity::generate(Role::User));
    let device = relay.peer(Identity::generate(Role::Device));
    pair(&user, &device).await;

    let mut user_ws = user.ws().await;
    assert_eq!(read_json(&mut user_ws).await["t"], "hello");
    for id in [1, 2] {
        send(&mut user_ws, json!({"t":"send","id":id,"to":device.id(),"ciphertext":format!("ct{id}")})).await;
        let accepted = read_json(&mut user_ws).await;
        assert_eq!(accepted["t"], "accepted");
        assert_eq!(accepted["id"].as_u64(), Some(id));
    }

    let mut device_ws = device.ws().await;
    let hello = read_json(&mut device_ws).await;
    assert_eq!(hello["t"], "hello");
    assert_eq!(hello["you"].as_str(), Some(device.id().as_str()));
    assert_eq!(hello["last_id"].as_u64(), Some(0));
    let first = read_json(&mut device_ws).await;
    assert_eq!(first["seq"].as_u64(), Some(1));
    assert_eq!(first["id"].as_u64(), Some(1));
    let second = read_json(&mut device_ws).await;
    assert_eq!(second["seq"].as_u64(), Some(2));
    assert_eq!(second["id"].as_u64(), Some(2));

    // ack 1 后重连，只剩 seq 2。
    send(&mut device_ws, json!({"t":"ack","seq":1})).await;
    relay
        .wait_until("ack 落地", || relay.state.db.pending_rows(&device.id(), 0).unwrap().len() == 1)
        .await;
    device_ws.close(None).await.ok();
    drop(device_ws);

    let mut again = device.ws().await;
    assert_eq!(read_json(&mut again).await["t"], "hello");
    let only = read_json(&mut again).await;
    assert_eq!(only["t"], "deliver");
    assert_eq!(only["seq"].as_u64(), Some(2));
    expect_silence(&mut again, Duration::from_millis(200)).await;
}

/// 队列溢出时先收到 gap 帧（带丢弃条数），再收到最新的一条。
#[tokio::test]
async fn ws_queue_overflow_emits_gap_frame() {
    let relay = TestRelay::start(None, 3).await;
    let user = relay.peer(Identity::generate(Role::User));
    let device = relay.peer(Identity::generate(Role::Device));
    pair(&user, &device).await;

    let mut user_ws = user.ws().await;
    assert_eq!(read_json(&mut user_ws).await["t"], "hello");
    for id in 1..=5 {
        send(&mut user_ws, json!({"t":"send","id":id,"to":device.id(),"ciphertext":format!("ct{id}")})).await;
        assert_eq!(read_json(&mut user_ws).await["t"], "accepted");
    }

    let mut device_ws = device.ws().await;
    assert_eq!(read_json(&mut device_ws).await["t"], "hello");
    // 队尾保留最新两条：id 4、id 5；它们之间的 gap 帧报告丢了 3 条。
    let kept = read_json(&mut device_ws).await;
    assert_eq!(kept["t"], "deliver");
    assert_eq!(kept["id"].as_u64(), Some(4));
    let gap = read_json(&mut device_ws).await;
    assert_eq!(gap["t"], "gap");
    assert_eq!(gap["dropped"].as_u64(), Some(3));
    let last = read_json(&mut device_ws).await;
    assert_eq!(last["t"], "deliver");
    assert_eq!(last["id"].as_u64(), Some(5));
    assert!(kept["seq"].as_u64().unwrap() < gap["seq"].as_u64().unwrap());
    assert!(gap["seq"].as_u64().unwrap() < last["seq"].as_u64().unwrap());
}

/// WS 握手本身就是一次签名 GET：没签名/时间戳过期都 401，不升级。
#[tokio::test]
async fn ws_handshake_requires_valid_signature() {
    let relay = TestRelay::start(None, 20_000).await;
    let user = relay.peer(Identity::generate(Role::User));

    let bare = format!("ws://{}/v2/ws", relay.addr).into_client_request().expect("构造 WS 请求");
    match tokio_tungstenite::connect_async(bare).await {
        Err(tokio_tungstenite::tungstenite::Error::Http(resp)) => {
            assert_eq!(resp.status().as_u16(), 401);
        }
        other => panic!("未签名的握手必须失败：{:?}", other.map(|_| ())),
    }

    let stale = ws_request(relay.addr, &user.identity, now_ms() - MAX_CLOCK_SKEW_MS - 1000);
    match tokio_tungstenite::connect_async(stale).await {
        Err(tokio_tungstenite::tungstenite::Error::Http(resp)) => {
            assert_eq!(resp.status().as_u16(), 401);
        }
        other => panic!("过期签名的握手必须失败：{:?}", other.map(|_| ())),
    }

    let mut ws = user.ws().await;
    assert_eq!(read_json(&mut ws).await["t"], "hello");
}

/// 断言兑换：账号建立、jti 一次性、principal 吻合、过期、未配置公钥。
#[tokio::test]
async fn redeem_covers_replay_mismatch_expiry_and_disabled_login() {
    let issuer = Identity::generate(Role::User);
    let relay = TestRelay::start(Some(issuer.sign_pub()), 20_000).await;
    assert_eq!(relay.health().await["login"], true);

    let user = relay.peer(Identity::generate(Role::User));
    let assertion = assertion_for(&issuer, &user.id(), "email", "a@b.c");
    let (status, body) = user.call("POST", "/v2/login/redeem", Some(&json!({"assertion": assertion}))).await;
    assert_eq!(status, reqwest::StatusCode::OK, "兑换应成功：{body}");
    let account_id = body["account"]["id"].as_str().expect("account id").to_string();
    assert_eq!(body["account"]["provider"].as_str(), Some("email"));
    assert_eq!(body["account"]["display"].as_str(), Some("a@b.c"));

    // 账号挂到 principal 上。
    let (_, me) = user.call("GET", "/v2/me", None).await;
    assert_eq!(me["account"]["id"].as_str(), Some(account_id.as_str()));

    // 同一张断言再兑换一次 → jti 已用。
    let (status, err) = user.call("POST", "/v2/login/redeem", Some(&json!({"assertion": assertion}))).await;
    assert_eq!(status, reqwest::StatusCode::CONFLICT);
    assert_eq!(code(&err), "assertion_used");

    // 断言里的 principal 不是调用者。
    let other = relay.peer(Identity::generate(Role::User));
    let foreign = assertion_for(&issuer, &user.id(), "email", "a@b.c");
    let (status, err) = other.call("POST", "/v2/login/redeem", Some(&json!({"assertion": foreign}))).await;
    assert_eq!(status, reqwest::StatusCode::FORBIDDEN);
    assert_eq!(code(&err), "principal_mismatch");

    // 过期断言。
    let expired = assertion_expiring_at(&issuer, &other.id(), "email", "x@y.z", now_ms() - 1000);
    let (status, err) = other.call("POST", "/v2/login/redeem", Some(&json!({"assertion": expired}))).await;
    assert_eq!(status, reqwest::StatusCode::UNAUTHORIZED);
    assert_eq!(code(&err), "assertion_expired");

    // 签名被改坏。
    let mut broken = assertion_for(&issuer, &other.id(), "email", "x@y.z");
    broken.push('A');
    let (status, err) = other.call("POST", "/v2/login/redeem", Some(&json!({"assertion": broken}))).await;
    assert_eq!(status, reqwest::StatusCode::BAD_REQUEST);
    assert_eq!(code(&err), "bad_assertion");

    // 没配公钥的 relay：health login=false，redeem 与 Team 都是 login_disabled。
    let plain = TestRelay::start(None, 20_000).await;
    assert_eq!(plain.health().await["login"], false);
    let anon = plain.peer(Identity::generate(Role::User));
    let fresh = assertion_for(&issuer, &anon.id(), "email", "a@b.c");
    let (status, err) = anon.call("POST", "/v2/login/redeem", Some(&json!({"assertion": fresh}))).await;
    assert_eq!(status, reqwest::StatusCode::NOT_FOUND);
    assert_eq!(code(&err), "login_disabled");
    let (status, err) = anon.call("GET", "/v2/teams", None).await;
    assert_eq!(status, reqwest::StatusCode::NOT_FOUND);
    assert_eq!(code(&err), "login_disabled");
}

/// Team：建、邀请、加入、成员权限、退出与 owner 不能退出。
#[tokio::test]
async fn team_lifecycle_and_permissions() {
    let issuer = Identity::generate(Role::User);
    let relay = TestRelay::start(Some(issuer.sign_pub()), 20_000).await;
    let owner = relay.peer(Identity::generate(Role::User));
    let member = relay.peer(Identity::generate(Role::User));
    let outsider = relay.peer(Identity::generate(Role::User));

    // 未登录不能碰 Team。
    let (status, err) = owner.call("GET", "/v2/teams", None).await;
    assert_eq!(status, reqwest::StatusCode::UNAUTHORIZED);
    assert_eq!(code(&err), "login_required");

    let owner_account = login(&owner, &issuer).await;
    login(&member, &issuer).await;
    login(&outsider, &issuer).await;

    // 建 Team，调用者是 owner。
    let (status, team) = owner.call("POST", "/v2/teams", Some(&json!({"name":"我们的团队"}))).await;
    assert_eq!(status, reqwest::StatusCode::OK, "建 Team 应成功：{team}");
    assert_eq!(team["name"].as_str(), Some("我们的团队"));
    assert_eq!(team["role"].as_str(), Some("owner"));
    let team_id = team["id"].as_str().expect("team id").to_string();

    // 非成员看不到成员、发不了邀请。
    let path = format!("/v2/teams/{team_id}/members");
    let (status, err) = outsider.call("GET", &path, None).await;
    assert_eq!(status, reqwest::StatusCode::NOT_FOUND);
    assert_eq!(code(&err), "not_found");
    let invites = format!("/v2/teams/{team_id}/invites");
    let (status, err) = outsider.call("POST", &invites, Some(&json!({}))).await;
    assert_eq!(status, reqwest::StatusCode::NOT_FOUND);
    assert_eq!(code(&err), "not_found");

    // owner 发邀请：url = invite_base + token，7 天有效。
    let (status, invite) = owner.call("POST", &invites, Some(&json!({}))).await;
    assert_eq!(status, reqwest::StatusCode::OK, "发邀请应成功：{invite}");
    let token = invite["token"].as_str().expect("token").to_string();
    assert_eq!(invite["url"].as_str(), Some(format!("https://echonion.org/t/{token}").as_str()));
    assert!(invite["expires_at"].as_i64().expect("expires_at") > now_ms() + 6 * 24 * 60 * 60 * 1000);

    // 成员用邀请加入；重复加入报 already_member。
    let (status, joined) = member.call("POST", "/v2/teams/join", Some(&json!({"token": token}))).await;
    assert_eq!(status, reqwest::StatusCode::OK, "加入应成功：{joined}");
    assert_eq!(joined["role"].as_str(), Some("member"));
    assert_eq!(joined["id"].as_str(), Some(team_id.as_str()));
    let (status, err) = member.call("POST", "/v2/teams/join", Some(&json!({"token": token}))).await;
    assert_eq!(status, reqwest::StatusCode::CONFLICT);
    assert_eq!(code(&err), "already_member");

    // 成员能看成员列表，但不能做 owner 操作。
    let (status, members) = member.call("GET", &path, None).await;
    assert_eq!(status, reqwest::StatusCode::OK);
    assert_eq!(members["members"].as_array().expect("members 数组").len(), 2);
    let (status, err) = member.call("POST", &invites, Some(&json!({}))).await;
    assert_eq!(status, reqwest::StatusCode::FORBIDDEN);
    assert_eq!(code(&err), "forbidden");
    let team_path = format!("/v2/teams/{team_id}");
    let (status, err) = member.call("DELETE", &team_path, None).await;
    assert_eq!(status, reqwest::StatusCode::FORBIDDEN);
    assert_eq!(code(&err), "forbidden");

    // owner 不能删自己；成员不能删别人。
    let member_account = members["members"]
        .as_array()
        .expect("members 数组")
        .iter()
        .find(|m| m["role"] == "member")
        .expect("成员行")["account_id"]
        .as_str()
        .expect("成员 account id")
        .to_string();
    let remove_owner = format!("{path}/{owner_account}");
    let (status, err) = owner.call("DELETE", &remove_owner, None).await;
    assert_eq!(status, reqwest::StatusCode::CONFLICT);
    assert_eq!(code(&err), "owner_cannot_leave");
    let (status, err) = member.call("DELETE", &remove_owner, None).await;
    assert_eq!(status, reqwest::StatusCode::FORBIDDEN);
    assert_eq!(code(&err), "forbidden");

    // 成员退出：204，Team 列表变空。
    let remove_self = format!("{path}/{member_account}");
    let (status, _) = member.call("DELETE", &remove_self, None).await;
    assert_eq!(status, reqwest::StatusCode::NO_CONTENT);
    let (_, teams) = member.call("GET", "/v2/teams", None).await;
    assert!(teams["teams"].as_array().expect("teams 数组").is_empty());

    // 重新加入后由 owner 踢掉。
    let (_, invite) = owner.call("POST", &invites, Some(&json!({}))).await;
    let token = invite["token"].as_str().expect("token").to_string();
    let (status, _) = member.call("POST", "/v2/teams/join", Some(&json!({"token": token}))).await;
    assert_eq!(status, reqwest::StatusCode::OK);
    let (status, _) = owner.call("DELETE", &remove_self, None).await;
    assert_eq!(status, reqwest::StatusCode::NO_CONTENT);
    let (_, members) = owner.call("GET", &path, None).await;
    assert_eq!(members["members"].as_array().expect("members 数组").len(), 1);

    // 登出后 Team 立即不可见。
    let (status, _) = owner.call("POST", "/v2/logout", None).await;
    assert_eq!(status, reqwest::StatusCode::NO_CONTENT);
    let (status, err) = owner.call("GET", "/v2/teams", None).await;
    assert_eq!(status, reqwest::StatusCode::UNAUTHORIZED);
    assert_eq!(code(&err), "login_required");

    // 重新登录后 owner 能删掉 Team。
    login(&owner, &issuer).await;
    let (status, _) = owner.call("DELETE", &team_path, None).await;
    assert_eq!(status, reqwest::StatusCode::NO_CONTENT);
    let (_, teams) = owner.call("GET", "/v2/teams", None).await;
    assert!(teams["teams"].as_array().expect("teams 数组").is_empty());
}

/// 手机删除设备：204、设备连接 4403 关闭、设备列表清空。
#[tokio::test]
async fn device_delete_unbinds_and_kicks() {
    let relay = TestRelay::start(None, 20_000).await;
    let user = relay.peer(Identity::generate(Role::User));
    let device = relay.peer(Identity::generate(Role::Device));
    pair(&user, &device).await;

    let mut device_ws = device.ws().await;
    assert_eq!(read_json(&mut device_ws).await["t"], "hello");

    let (status, _) = user.call("DELETE", &format!("/v2/devices/{}", device.id()), None).await;
    assert_eq!(status, reqwest::StatusCode::NO_CONTENT);
    assert_eq!(read_close_code(&mut device_ws).await, CLOSE_DEVICE_REMOVED);
    let (_, list) = user.call("GET", "/v2/devices", None).await;
    assert!(list["devices"].as_array().expect("devices 数组").is_empty());

    // 删别人的设备回 404。
    let stranger = relay.peer(Identity::generate(Role::User));
    let (status, err) = stranger.call("DELETE", &format!("/v2/devices/{}", device.id()), None).await;
    assert_eq!(status, reqwest::StatusCode::NOT_FOUND);
    assert_eq!(code(&err), "not_found");
}

/// 设备自己解绑（`DELETE /v2/me/owner`）：204，并且列表里消失。
#[tokio::test]
async fn device_unpairs_itself() {
    let relay = TestRelay::start(None, 20_000).await;
    let user = relay.peer(Identity::generate(Role::User));
    let device = relay.peer(Identity::generate(Role::Device));
    pair(&user, &device).await;

    let (status, _) = device.call("DELETE", "/v2/me/owner", None).await;
    assert_eq!(status, reqwest::StatusCode::NO_CONTENT);
    let (_, list) = user.call("GET", "/v2/devices", None).await;
    assert!(list["devices"].as_array().expect("devices 数组").is_empty());

    // 解绑后设备不能发消息给旧 user。
    let mut device_ws = device.ws().await;
    assert_eq!(read_json(&mut device_ws).await["t"], "hello");
    send(&mut device_ws, json!({"t":"send","id":1,"to":user.id(),"ciphertext":"AAAA"})).await;
    let rejected = read_json(&mut device_ws).await;
    assert_eq!(rejected["t"], "rejected");
    assert_eq!(rejected["error"].as_str(), Some("unknown_recipient"));
}

/// 超过 1 MiB 的帧按协议以 1009 关闭。
#[tokio::test]
async fn ws_oversized_frame_closes_with_1009() {
    let relay = TestRelay::start(None, 20_000).await;
    let user = relay.peer(Identity::generate(Role::User));
    let mut ws = user.ws().await;
    assert_eq!(read_json(&mut ws).await["t"], "hello");

    let padding = "x".repeat(MAX_FRAME_BYTES + 1);
    let frame = json!({"t":"ack","seq":0,"pad":padding}).to_string();
    ws.send(Message::Text(frame.into())).await.expect("发送超大帧");
    assert_eq!(read_close_code(&mut ws).await, 1009);
}
