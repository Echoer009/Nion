//! relay 集成测试：起真实 relay（随机端口 + 临时 sqlite），用 tokio-tungstenite 当客户端。
//!
//! 只覆盖会真出错的行为：排队补发、ack 后不重发、send id 幂等、配对流程、
//! 删除设备/顶号关闭码、双向往来与 presence、队列超限的 relay.gap、超大帧。

use std::net::SocketAddr;
use std::sync::Arc;
use std::time::Duration;

use futures_util::{SinkExt, StreamExt};
use nion_agent_protocol::{CLOSE_DEVICE_REMOVED, CLOSE_REPLACED, MAX_FRAME_BYTES};
use nion_relay::config::Config;
use nion_relay::db::Db;
use nion_relay::hub::Hub;
use nion_relay::{build_router, AppState};
use serde_json::{json, Value};
use tokio::net::TcpListener;
use tokio_tungstenite::tungstenite::Message;
use tokio_tungstenite::{MaybeTlsStream, WebSocketStream};

use tokio_tungstenite::tungstenite::client::IntoClientRequest;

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
    /// 在随机端口启动 relay；`queue_limit` 决定投递队列上限。
    async fn start(queue_limit: usize) -> TestRelay {
        let dir = tempfile::tempdir().expect("创建临时目录");
        let config = Config {
            bind: "127.0.0.1:0".to_string(),
            db_path: dir.path().join("relay.db").to_string_lossy().into_owned(),
            owner_secret: "test-owner-secret".to_string(),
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

    /// owner 密钥（与启动配置一致）。
    fn owner(&self) -> &'static str {
        "test-owner-secret"
    }

    /// HTTP 地址。
    fn url(&self, path: &str) -> String {
        format!("http://{}{path}", self.addr)
    }

    /// 带凭据的 POST，返回状态码与 JSON 体（204 时体为空值）。
    async fn post(&self, path: &str, bearer: Option<&str>, body: Value) -> (reqwest::StatusCode, Value) {
        let mut req = self.http.post(self.url(path)).json(&body);
        if let Some(token) = bearer {
            req = req.bearer_auth(token);
        }
        let resp = req.send().await.expect("HTTP 请求");
        let status = resp.status();
        let value = resp.json().await.unwrap_or(Value::Null);
        (status, value)
    }

    /// 带凭据的 GET。
    async fn get(&self, path: &str, bearer: &str) -> (reqwest::StatusCode, Value) {
        let resp = self.http.get(self.url(path)).bearer_auth(bearer).send().await.expect("HTTP 请求");
        let status = resp.status();
        (status, resp.json().await.unwrap_or(Value::Null))
    }

    /// 带凭据的 DELETE。
    async fn delete(&self, path: &str, bearer: &str) -> reqwest::StatusCode {
        self.http.delete(self.url(path)).bearer_auth(bearer).send().await.expect("HTTP 请求").status()
    }

    /// 发起配对，返回 (device_id, device_token, 展示用配对码)。
    async fn pair_start(&self, name: &str) -> (String, String, String) {
        let (status, body) =
            self.post("/v1/pair/start", None, json!({"name": name, "os": "macos"})).await;
        assert_eq!(status, reqwest::StatusCode::OK, "pair/start 应成功：{body}");
        (
            body["device_id"].as_str().expect("device_id").to_string(),
            body["device_token"].as_str().expect("device_token").to_string(),
            body["code"].as_str().expect("code").to_string(),
        )
    }

    /// 完成一次完整配对，返回 (device_id, device_token)。
    async fn pair_device(&self, name: &str) -> (String, String) {
        let (id, token, code) = self.pair_start(name).await;
        let (status, body) = self.post("/v1/pair/claim", Some(self.owner()), json!({"code": code})).await;
        assert_eq!(status, reqwest::StatusCode::OK, "claim 应成功：{body}");
        assert_eq!(body["device"]["id"], id);
        (id, token)
    }

    /// 用凭据连 WS，握手失败直接 panic。
    async fn ws(&self, token: &str) -> Ws {
        let request = http_request(self.addr, token);
        let (stream, _) =
            tokio_tungstenite::connect_async(request).await.unwrap_or_else(|e| panic!("WS 连接失败：{e}"));
        stream
    }

    /// 尝试用凭据连 WS，返回握手 HTTP 状态码（成功 101）。
    async fn ws_status(&self, token: &str) -> u16 {
        let request = http_request(self.addr, token);
        match tokio_tungstenite::connect_async(request).await {
            Ok((stream, _)) => {
                drop(stream);
                101
            }
            Err(tokio_tungstenite::tungstenite::Error::Http(resp)) => resp.status().as_u16(),
            Err(e) => panic!("WS 握手出现意外错误：{e}"),
        }
    }

    /// 阻塞轮询等待某个条件成立（最多 3 秒），用于等 relay 处理完异步事件。
    async fn wait_for<F: Fn() -> bool>(&self, what: &str, cond: F) {
        for _ in 0..150 {
            if cond() {
                return;
            }
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
        panic!("等待超时：{what}");
    }
}

/// 构造带 Authorization 头的 WS 握手请求（凭据不进 URL）。
fn http_request(addr: SocketAddr, token: &str) -> tokio_tungstenite::tungstenite::handshake::client::Request {
    // 先让 tungstenite 生成标准握手头（Sec-WebSocket-Key 等），再补上凭据。
    let mut request = format!("ws://{addr}/v1/ws").into_client_request().expect("构造 WS 请求");
    request.headers_mut().insert(
        axum::http::header::AUTHORIZATION,
        format!("Bearer {token}").parse().expect("Authorization 头"),
    );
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
            Message::Close(Some(frame)) => return frame.code.into(),
            Message::Close(None) => panic!("Close 帧没有关闭码"),
            Message::Text(text) => panic!("等 Close 却收到文本帧：{text}"),
            Message::Ping(_) | Message::Pong(_) => continue,
            other => panic!("意外的帧：{other:?}"),
        }
    }
}

/// 接收方离线时消息进队列；上线后先 hello 再按 seq 补发。
#[tokio::test(flavor = "multi_thread")]
async fn offline_messages_queue_then_replay_in_order() {
    let relay = TestRelay::start(20_000).await;
    let (device_id, token) = relay.pair_device("MacBook").await;

    let mut owner = relay.ws(relay.owner()).await;
    let hello = read_json(&mut owner).await;
    assert_eq!(hello["t"], "hello");
    assert_eq!(hello["you"], "owner");
    assert_eq!(hello["devices"][0]["id"], device_id);
    assert_eq!(hello["devices"][0]["online"], false);

    for (id, text) in [(1u64, "第一条"), (2, "第二条")] {
        send(&mut owner, json!({"t":"send","id":id,"to":device_id,"msg":{"type":"worker.send","worker":"w_1","text":text}})).await;
        assert_eq!(read_json(&mut owner).await, json!({"t":"accepted","id":id}));
    }

    let mut device = relay.ws(&token).await;
    assert_eq!(read_json(&mut device).await, json!({"t":"hello","you": device_id,"last_id":0}));
    let first = read_json(&mut device).await;
    assert_eq!(first["t"], "deliver");
    assert_eq!(first["seq"], 1);
    assert_eq!(first["from"], "owner");
    assert_eq!(first["msg"]["text"], "第一条");
    let second = read_json(&mut device).await;
    assert_eq!(second["seq"], 2);
    assert_eq!(second["msg"]["text"], "第二条");

    // owner 重连：hello 报出 relay 已接受的最大 id，客户端据此发现本地计数被重置。
    drop(owner);
    let mut owner = relay.ws(relay.owner()).await;
    assert_eq!(read_json(&mut owner).await["last_id"], 2);
}

/// ack 是累计确认：确认过的行不会再补发。
#[tokio::test(flavor = "multi_thread")]
async fn acked_messages_are_not_redelivered() {
    let relay = TestRelay::start(20_000).await;
    let (device_id, token) = relay.pair_device("MacBook").await;

    let mut owner = relay.ws(relay.owner()).await;
    read_json(&mut owner).await;
    for id in 1..=3u64 {
        send(&mut owner, json!({"t":"send","id":id,"to":device_id,"msg":{"type":"worker.cancel","worker":"w_1"}})).await;
        read_json(&mut owner).await;
    }

    let mut device = relay.ws(&token).await;
    read_json(&mut device).await;
    for _ in 0..3 {
        assert_eq!(read_json(&mut device).await["t"], "deliver");
    }
    // 累计确认前两条。
    send(&mut device, json!({"t":"ack","seq":2})).await;
    relay.wait_for("ack 落库", || relay.state.db.pending_rows(&device_id, 0).unwrap().len() == 1).await;
    drop(device);

    // 重连后只剩没确认的那条。
    let mut device = relay.ws(&token).await;
    read_json(&mut device).await;
    let only = read_json(&mut device).await;
    assert_eq!(only["seq"], 3);
    expect_silence(&mut device, Duration::from_millis(300)).await;
}

/// 重复的 send id 幂等：只入队一次，但仍然回 accepted。
#[tokio::test(flavor = "multi_thread")]
async fn duplicate_send_id_is_idempotent() {
    let relay = TestRelay::start(20_000).await;
    let (device_id, token) = relay.pair_device("MacBook").await;

    let mut owner = relay.ws(relay.owner()).await;
    read_json(&mut owner).await;

    send(&mut owner, json!({"t":"send","id":1,"to":device_id,"msg":{"type":"worker.cancel","worker":"w_1"}})).await;
    assert_eq!(read_json(&mut owner).await, json!({"t":"accepted","id":1}));
    // 同一个 id 换一份内容重发（模拟 accepted 丢包后的重连重发）。
    send(&mut owner, json!({"t":"send","id":1,"to":device_id,"msg":{"type":"worker.stop","worker":"w_1"}})).await;
    assert_eq!(read_json(&mut owner).await, json!({"t":"accepted","id":1}));

    let queued = relay.state.db.pending_rows(&device_id, 0).unwrap();
    assert_eq!(queued.len(), 1, "重复 id 不应重复入队");
    assert_eq!(queued[0].msg["type"], "worker.cancel");

    let mut device = relay.ws(&token).await;
    read_json(&mut device).await;
    let deliver = read_json(&mut device).await;
    assert_eq!(deliver["msg"]["type"], "worker.cancel");
    expect_silence(&mut device, Duration::from_millis(300)).await;
}

/// 配对全流程：start → 未批准不能连 WS → owner claim → wait 变 approved → 能连 WS。
#[tokio::test(flavor = "multi_thread")]
async fn pair_start_claim_wait_then_connect() {
    let relay = TestRelay::start(20_000).await;
    let (device_id, token, code) = relay.pair_start("MacBook").await;
    assert_eq!(code.len(), 9, "配对码显示为 XXXX-XXXX");
    assert_eq!(&code[4..5], "-");
    assert_eq!(relay.ws_status(&token).await, 401, "未批准设备不能连 WS");

    // 后台长轮询，owner 批准后应立刻返回 approved。
    let url = relay.url("/v1/pair/wait");
    let client = relay.http.clone();
    let wait_token = token.clone();
    let waiting = tokio::spawn(async move {
        let resp = client.post(url).bearer_auth(wait_token).json(&json!({})).send().await.expect("pair/wait 请求");
        resp.json::<Value>().await.expect("pair/wait 响应")
    });
    tokio::time::sleep(Duration::from_millis(300)).await;

    // claim 忽略大小写与横线。
    let lower = code.replace('-', "").to_lowercase();
    let (status, body) = relay.post("/v1/pair/claim", Some(relay.owner()), json!({"code": lower})).await;
    assert_eq!(status, reqwest::StatusCode::OK, "{body}");
    assert_eq!(body["device"]["id"], device_id);

    let waited = tokio::time::timeout(Duration::from_secs(5), waiting).await.expect("pair/wait 应尽快返回");
    assert_eq!(waited.expect("等待任务"), json!({"status": "approved"}));

    let (status, devices) = relay.get("/v1/devices", relay.owner()).await;
    assert_eq!(status, reqwest::StatusCode::OK);
    assert_eq!(devices["devices"][0]["id"], device_id);
    assert_eq!(devices["devices"][0]["name"], "MacBook");

    let mut device = relay.ws(&token).await;
    assert_eq!(read_json(&mut device).await, json!({"t":"hello","you": device_id,"last_id":0}));
}

/// 删除设备：在线连接以 4403 关闭，凭据立即失效。
#[tokio::test(flavor = "multi_thread")]
async fn deleted_device_closes_with_4403_and_token_dies() {
    let relay = TestRelay::start(20_000).await;
    let (device_id, token) = relay.pair_device("MacBook").await;

    let mut owner = relay.ws(relay.owner()).await;
    read_json(&mut owner).await;
    let mut device = relay.ws(&token).await;
    read_json(&mut device).await;
    assert_eq!(read_json(&mut owner).await["online"], true, "owner 应收到上线 presence");

    let status = relay.delete(&format!("/v1/devices/{device_id}"), relay.owner()).await;
    assert_eq!(status, reqwest::StatusCode::NO_CONTENT);
    assert_eq!(read_close_code(&mut device).await, CLOSE_DEVICE_REMOVED);
    assert_eq!(relay.ws_status(&token).await, 401, "删除后的凭据必须失效");

    let (_, devices) = relay.get("/v1/devices", relay.owner()).await;
    assert_eq!(devices["devices"].as_array().expect("设备数组").len(), 0);
}

/// 同身份新连接顶掉旧连接：旧连接收到 4409，新连接照常工作。
#[tokio::test(flavor = "multi_thread")]
async fn new_connection_replaces_old_with_4409() {
    let relay = TestRelay::start(20_000).await;
    let (device_id, token) = relay.pair_device("MacBook").await;

    let mut first = relay.ws(&token).await;
    read_json(&mut first).await;
    let mut second = relay.ws(&token).await;
    read_json(&mut second).await;
    assert_eq!(read_close_code(&mut first).await, CLOSE_REPLACED);

    // 新连接仍然可用：owner 发的消息能被它收到。
    let mut owner = relay.ws(relay.owner()).await;
    read_json(&mut owner).await;
    send(&mut owner, json!({"t":"send","id":1,"to":device_id,"msg":{"type":"worker.cancel","worker":"w_1"}})).await;
    read_json(&mut owner).await;
    assert_eq!(read_json(&mut second).await["t"], "deliver");
}

/// device → owner 投递，以及 owner 收到的上线/离线 presence。
#[tokio::test(flavor = "multi_thread")]
async fn device_to_owner_delivery_and_presence() {
    let relay = TestRelay::start(20_000).await;
    let (device_id, token) = relay.pair_device("MacBook").await;

    let mut owner = relay.ws(relay.owner()).await;
    read_json(&mut owner).await;

    let mut device = relay.ws(&token).await;
    read_json(&mut device).await;
    let online = read_json(&mut owner).await;
    assert_eq!(online["t"], "presence");
    assert_eq!(online["device"], device_id);
    assert_eq!(online["online"], true);

    send(&mut device, json!({"t":"send","id":1,"to":"owner","msg":{"type":"device.info","name":"MacBook"}})).await;
    assert_eq!(read_json(&mut device).await, json!({"t":"accepted","id":1}));
    let deliver = read_json(&mut owner).await;
    assert_eq!(deliver["t"], "deliver");
    assert_eq!(deliver["from"], device_id);
    assert_eq!(deliver["msg"]["type"], "device.info");

    drop(device);
    let offline = read_json(&mut owner).await;
    assert_eq!(offline["t"], "presence");
    assert_eq!(offline["online"], false);
}

/// 收件人必须合法：owner 发给未知设备、device 发给别的 device 都被拒。
#[tokio::test(flavor = "multi_thread")]
async fn invalid_recipients_are_rejected() {
    let relay = TestRelay::start(20_000).await;
    let (_, token_a) = relay.pair_device("A").await;
    let (device_b, _) = relay.pair_device("B").await;

    let mut owner = relay.ws(relay.owner()).await;
    read_json(&mut owner).await;
    send(&mut owner, json!({"t":"send","id":1,"to":"dev_nope","msg":{"type":"device.refresh"}})).await;
    assert_eq!(read_json(&mut owner).await, json!({"t":"rejected","id":1,"error":"unknown_recipient"}));

    let mut device = relay.ws(&token_a).await;
    read_json(&mut device).await;
    send(&mut device, json!({"t":"send","id":1,"to":device_b,"msg":{"type":"device.refresh"}})).await;
    assert_eq!(read_json(&mut device).await, json!({"t":"rejected","id":1,"error":"unknown_recipient"}));
}

/// 队列超限：丢最旧的，并在后面的消息之前插一条 relay.gap。
#[tokio::test(flavor = "multi_thread")]
async fn queue_overflow_emits_relay_gap() {
    let relay = TestRelay::start(3).await;
    let (device_id, token) = relay.pair_device("MacBook").await;

    let mut owner = relay.ws(relay.owner()).await;
    read_json(&mut owner).await;
    for id in 1..=5u64 {
        send(&mut owner, json!({"t":"send","id":id,"to":device_id,"msg":{"type":"worker.send","worker":"w_1","text":format!("m{id}")}})).await;
        assert_eq!(read_json(&mut owner).await, json!({"t":"accepted","id":id}));
    }

    let mut device = relay.ws(&token).await;
    read_json(&mut device).await;

    // 上限 3：seq5=m4，seq6=gap，seq7=m5。
    let first = read_json(&mut device).await;
    assert_eq!((first["seq"].as_u64(), first["msg"]["text"].as_str()), (Some(5), Some("m4")));
    let gap = read_json(&mut device).await;
    assert_eq!(gap["seq"], 6);
    assert_eq!(gap["from"], "relay");
    assert_eq!(gap["msg"], json!({"type": "relay.gap", "dropped": 3}));
    let last = read_json(&mut device).await;
    assert_eq!((last["seq"].as_u64(), last["msg"]["text"].as_str()), (Some(7), Some("m5")));
    expect_silence(&mut device, Duration::from_millis(300)).await;
}

/// 超过 1 MiB 的帧以 1009 关闭。
#[tokio::test(flavor = "multi_thread")]
async fn oversized_frame_closes_with_1009() {
    let relay = TestRelay::start(20_000).await;
    let (_, token) = relay.pair_device("MacBook").await;
    let mut device = relay.ws(&token).await;
    read_json(&mut device).await;

    let huge = "x".repeat(MAX_FRAME_BYTES + 1);
    device.send(Message::Text(huge.into())).await.expect("发送超大帧");
    assert_eq!(read_close_code(&mut device).await, 1009);
}
