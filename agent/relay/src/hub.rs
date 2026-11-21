//! 在线连接表：身份（`owner` / `dev_…`）→ 当前唯一的 WebSocket 连接。

use std::collections::HashMap;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Mutex;

use nion_agent_protocol::ServerFrame;
use tokio::sync::mpsc::{unbounded_channel, UnboundedSender};

/// 发给某条连接内部任务的动作。
pub enum Out {
    /// 直接写一帧（presence 等即时帧）。
    Frame(ServerFrame),
    /// 提示"有新消息待投递"，由连接任务去队列里按 seq 补发。
    Nudge,
    /// 以指定关闭码关闭这条连接。
    Close(u16),
}

/// 一条在线连接。
struct Conn {
    tx: UnboundedSender<Out>,
    /// 连接代数；只有代数匹配的注销才真正生效，避免旧连接顶掉新连接。
    generation: u64,
}

/// 在线连接表。
pub struct Hub {
    conns: Mutex<HashMap<String, Conn>>,
    next_generation: AtomicU64,
}

impl Hub {
    /// 建空表。
    pub fn new() -> Hub {
        Hub { conns: Mutex::new(HashMap::new()), next_generation: AtomicU64::new(1) }
    }

    /// 注册一条连接；同身份已有连接时给它发 4409（被顶掉），返回新连接的代数。
    pub fn register(&self, id: &str, tx: UnboundedSender<Out>) -> u64 {
        let generation = self.next_generation.fetch_add(1, Ordering::Relaxed);
        let mut conns = self.conns.lock().expect("relay hub mutex poisoned");
        if let Some(old) = conns.insert(id.to_string(), Conn { tx, generation }) {
            let _ = old.tx.send(Out::Close(nion_agent_protocol::CLOSE_REPLACED));
        }
        generation
    }

    /// 注销连接；只有当前登记的还是这条连接（代数一致）时才移除并返回 true。
    pub fn unregister(&self, id: &str, generation: u64) -> bool {
        let mut conns = self.conns.lock().expect("relay hub mutex poisoned");
        match conns.get(id) {
            Some(conn) if conn.generation == generation => {
                conns.remove(id);
                true
            }
            _ => false,
        }
    }

    /// 某身份当前是否在线。
    pub fn is_online(&self, id: &str) -> bool {
        self.conns.lock().expect("relay hub mutex poisoned").contains_key(id)
    }

    /// 通知某身份"有新消息"，让它的连接任务去队列补发；不在线则什么都不做。
    pub fn notify(&self, id: &str) {
        let conns = self.conns.lock().expect("relay hub mutex poisoned");
        if let Some(conn) = conns.get(id) {
            let _ = conn.tx.send(Out::Nudge);
        }
    }

    /// 直接给某身份发一帧；不在线则丢弃（presence 只对在线 owner 有意义）。
    pub fn push(&self, id: &str, frame: ServerFrame) {
        let conns = self.conns.lock().expect("relay hub mutex poisoned");
        if let Some(conn) = conns.get(id) {
            let _ = conn.tx.send(Out::Frame(frame));
        }
    }

    /// 以指定关闭码断开某身份的连接（设备被删除时用）。
    pub fn close(&self, id: &str, code: u16) {
        let mut conns = self.conns.lock().expect("relay hub mutex poisoned");
        if let Some(conn) = conns.remove(id) {
            let _ = conn.tx.send(Out::Close(code));
        }
    }
}

impl Default for Hub {
    /// 默认就是空表；为 `Arc<Hub>` 之外的场景提供。
    fn default() -> Hub {
        Hub::new()
    }
}

/// 给一条新连接建通道：返回发送端和接收端，接收端交给连接任务。
pub fn channel() -> (UnboundedSender<Out>, tokio::sync::mpsc::UnboundedReceiver<Out>) {
    unbounded_channel()
}
