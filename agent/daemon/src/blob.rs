//! 图片分片重组（协议 §7.7）。
//!
//! 手机把一张图按 ≤ 512 KiB 切片，每片刻进一条 `worker.blob`；最后一条 `worker.send`
//! 用 blob id 引用它们。这里按 blob id 收片，收齐后交给 Worker 一次性取走。
//!
//! - 重复片幂等（relay 重投 / 手机重发都不影响）；
//! - 乱序无所谓，按 `seq` 放 BTreeMap，收齐才可用；
//! - 没被引用的分片 10 分钟后丢弃；内存总量也有上限，超了先丢最旧的。

use std::collections::{BTreeMap, HashMap};
use std::sync::Mutex;
use std::time::{Duration, Instant};

use anyhow::{bail, Result};

/// 一张图重组后的上限（手机压到长边 2560 的 JPEG，留足余量）。
pub const MAX_IMAGE_BYTES: usize = 8 * 1024 * 1024;
/// 单片解码后的上限（协议 §7.7）。
pub const MAX_CHUNK_BYTES: usize = 512 * 1024;
/// 一张图最多切多少片（8 MiB / 512 KiB 的 4 倍余量）。
const MAX_CHUNKS: u32 = 64;
/// 所有未取走分片的总内存上限。
const MAX_TOTAL_BYTES: usize = 64 * 1024 * 1024;
/// 分片多久没被引用就丢弃。
const TTL: Duration = Duration::from_secs(10 * 60);

/// 重组好的一张图。
pub struct Image {
    pub mime: String,
    pub data: Vec<u8>,
}

/// 一张图的分片。
struct Entry {
    worker: String,
    mime: String,
    total: u32,
    chunks: BTreeMap<u32, Vec<u8>>,
    bytes: usize,
    at: Instant,
}

#[derive(Default)]
struct Inner {
    blobs: HashMap<String, Entry>,
    bytes: usize,
}

/// 图片分片表。所有方法都自己加锁，可以在任意任务里调用。
#[derive(Default)]
pub struct Blobs {
    inner: Mutex<Inner>,
}

impl Blobs {
    /// 新建一张空表。
    pub fn new() -> Self {
        Self::default()
    }

    /// 收一片；同一片重复到达直接忽略。
    pub fn insert(&self, worker: &str, blob: &str, seq: u32, total: u32, mime: &str, data: Vec<u8>) -> Result<()> {
        self.insert_at(worker, blob, seq, total, mime, data, Instant::now())
    }

    /// [`Blobs::insert`] 的实现，`now` 供测试控制过期。
    fn insert_at(
        &self,
        worker: &str,
        blob: &str,
        seq: u32,
        total: u32,
        mime: &str,
        data: Vec<u8>,
        now: Instant,
    ) -> Result<()> {
        if total == 0 || total > MAX_CHUNKS {
            bail!("图片分片数不合法：total={total}");
        }
        if seq >= total {
            bail!("图片分片序号越界：seq={seq} total={total}");
        }
        if data.len() > MAX_CHUNK_BYTES {
            bail!("图片分片太大：{} 字节", data.len());
        }
        let mut inner = self.inner.lock().unwrap();
        inner.gc(now);
        let bytes = data.len();
        let entry = match inner.blobs.get_mut(blob) {
            Some(entry) => entry,
            None => {
                inner.blobs.insert(
                    blob.to_string(),
                    Entry {
                        worker: worker.to_string(),
                        mime: mime.to_string(),
                        total,
                        chunks: BTreeMap::new(),
                        bytes: 0,
                        at: now,
                    },
                );
                inner.blobs.get_mut(blob).expect("刚插入")
            }
        };
        if entry.worker != worker {
            bail!("图片 {blob} 属于别的 Worker");
        }
        if entry.total != total {
            bail!("图片 {blob} 的 total 前后不一致：{} != {total}", entry.total);
        }
        if entry.chunks.contains_key(&seq) {
            return Ok(());
        }
        if entry.bytes + bytes > MAX_IMAGE_BYTES {
            inner.blobs.remove(blob);
            bail!("图片 {blob} 超过 {MAX_IMAGE_BYTES} 字节");
        }
        entry.bytes += bytes;
        entry.chunks.insert(seq, data);
        inner.bytes += bytes;
        inner.enforce_cap();
        Ok(())
    }

    /// 收齐了就取走整张图（并从表里删掉）；没收齐返回 `None`。
    pub fn take(&self, worker: &str, blob: &str) -> Option<Image> {
        let mut inner = self.inner.lock().unwrap();
        let entry = inner.blobs.get(blob)?;
        if entry.worker != worker || entry.total == 0 || entry.chunks.len() != entry.total as usize {
            return None;
        }
        let entry = inner.blobs.remove(blob)?;
        inner.bytes -= entry.bytes;
        Some(Image { mime: entry.mime, data: entry.chunks.into_values().flatten().collect() })
    }

    /// 丢掉过期的分片（`now` 供测试控制）。
    #[cfg(test)]
    fn gc_at(&self, now: Instant) {
        self.inner.lock().unwrap().gc(now);
    }
}

impl Inner {
    /// 过期清理由每次收片顺带做：没有后台任务，也不会因为没人收片一直占内存。
    fn gc(&mut self, now: Instant) {
        let expired: Vec<String> = self
            .blobs
            .iter()
            .filter(|(_, entry)| now.saturating_duration_since(entry.at) > TTL)
            .map(|(blob, _)| blob.clone())
            .collect();
        for blob in expired {
            if let Some(entry) = self.blobs.remove(&blob) {
                self.bytes -= entry.bytes;
            }
        }
    }

    /// 总量超了先丢最旧的，直到回到上限内。
    fn enforce_cap(&mut self) {
        while self.bytes > MAX_TOTAL_BYTES && !self.blobs.is_empty() {
            let oldest = self
                .blobs
                .iter()
                .min_by_key(|(_, entry)| entry.at)
                .map(|(blob, _)| blob.clone());
            let Some(blob) = oldest else { break };
            if let Some(entry) = self.blobs.remove(&blob) {
                self.bytes -= entry.bytes;
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 乱序 + 重复片都能正确重组，取走后表里不再留。
    #[test]
    fn reassembles_out_of_order_and_ignores_duplicates() {
        let blobs = Blobs::new();
        blobs.insert("w_1", "b_1", 2, 3, "image/jpeg", b"CCC".to_vec()).unwrap();
        blobs.insert("w_1", "b_1", 0, 3, "image/jpeg", b"AAA".to_vec()).unwrap();
        // 重复片：内容不同也只认第一份
        blobs.insert("w_1", "b_1", 0, 3, "image/jpeg", b"XXX".to_vec()).unwrap();
        assert!(blobs.take("w_1", "b_1").is_none(), "少一片时不能取走");
        blobs.insert("w_1", "b_1", 1, 3, "image/jpeg", b"BBB".to_vec()).unwrap();
        let image = blobs.take("w_1", "b_1").expect("收齐后应能取走");
        assert_eq!(image.mime, "image/jpeg");
        assert_eq!(image.data, b"AAABBBCCC");
        assert!(blobs.take("w_1", "b_1").is_none(), "取走后不能再取一次");
    }

    /// 没被引用的分片在 TTL 之后丢弃。
    #[test]
    fn drops_unreferenced_chunks_after_ttl() {
        let blobs = Blobs::new();
        let start = Instant::now();
        blobs.insert_at("w_1", "b_old", 0, 2, "image/jpeg", b"AA".to_vec(), start).unwrap();
        blobs
            .insert_at("w_1", "b_old", 1, 2, "image/jpeg", b"BB".to_vec(), start)
            .unwrap();
        blobs.gc_at(start + TTL - Duration::from_secs(1));
        assert!(blobs.take("w_1", "b_old").is_some(), "TTL 内仍然有效");
        blobs.insert_at("w_1", "b_old", 0, 2, "image/jpeg", b"AA".to_vec(), start).unwrap();
        blobs.gc_at(start + TTL + Duration::from_secs(1));
        assert!(blobs.take("w_1", "b_old").is_none(), "过期后必须丢弃");
    }

    /// 分片归属别的 Worker 或参数不合法时拒收，不会污染已有的图。
    #[test]
    fn rejects_foreign_chunks_and_bad_parameters() {
        let blobs = Blobs::new();
        blobs.insert("w_1", "b_1", 0, 2, "image/jpeg", b"AA".to_vec()).unwrap();
        assert!(blobs.insert("w_2", "b_1", 1, 2, "image/jpeg", b"BB".to_vec()).is_err());
        assert!(blobs.insert("w_1", "b_1", 2, 2, "image/jpeg", b"CC".to_vec()).is_err(), "seq 越界");
        assert!(blobs.insert("w_1", "b_2", 0, 0, "image/jpeg", b"AA".to_vec()).is_err(), "total 为 0");
        let big = vec![0u8; MAX_CHUNK_BYTES + 1];
        assert!(blobs.insert("w_1", "b_3", 0, 1, "image/jpeg", big).is_err(), "单片超限");
        blobs.insert("w_1", "b_1", 1, 2, "image/jpeg", b"BB".to_vec()).unwrap();
        assert_eq!(blobs.take("w_1", "b_1").expect("仍然是完整的一张").data, b"AABB");
    }
}
