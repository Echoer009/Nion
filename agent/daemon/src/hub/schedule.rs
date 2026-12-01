//! 定时任务（协议 §7.9）：存在 daemon 的库里，由这里的调度循环到点触发。
//!
//! 触发就是走现成的路径：`worker=null` 开新 Worker（和 `worker.spawn` 一样），否则往那个 Worker
//! `worker.send`。所以定时任务跑出来的就是普通 Worker，手机上的列表、通知、权限卡全都照常。

use std::sync::Arc;
use std::time::Duration;

use chrono::{Local, TimeZone};
use croner::parser::{CronParser, Seconds, Year};
use croner::Cron;
use nion_agent_protocol::{
    now_ms, Msg, OpErrorCode, Schedule, ScheduleInfo, ScheduleMode, Trigger, WorkerState,
};

use super::{state_msg, Hub, NewWorker};
use crate::peer;
use crate::process;
use crate::store::WorkerRow;
use crate::worker::WorkerCmd;

/// 调度循环最长睡这么久就醒来看一眼：电脑睡眠 / 改系统时间之后，单靠 sleep 到点不可靠。
const MAX_SLEEP: Duration = Duration::from_secs(60);

/// 解析 5 段标准 cron（分 时 日 月 周）；秒和年都不收，跟协议文档一致。
pub(crate) fn parse_cron(expr: &str) -> Result<Cron, String> {
    CronParser::builder()
        .seconds(Seconds::Disallowed)
        .year(Year::Disallowed)
        .build()
        .parse(expr.trim())
        .map_err(|e| format!("cron 解析不了：{e}"))
}

/// 从 `after`（Unix 毫秒，不含）往后的下一次触发时刻；`enabled=false` 或一次性任务跑过了就是 None。
///
/// cron 按电脑的本地时区算（用户说「每天 9 点」指的是这台电脑的 9 点）。
pub(crate) fn next_run(s: &Schedule, after: i64) -> Option<i64> {
    if !s.enabled {
        return None;
    }
    match &s.trigger {
        Trigger::At { ms } => Some(*ms),
        Trigger::Cron { expr } => {
            let cron = parse_cron(expr).ok()?;
            let start = Local.timestamp_millis_opt(after).single()?;
            cron.find_next_occurrence(&start, false).ok().map(|t| t.timestamp_millis())
        }
    }
}

impl Hub {
    /// 调度循环：睡到最近一条任务的触发时刻（最多 [`MAX_SLEEP`]），醒来把到点的都跑掉。
    ///
    /// 过点的任务（daemon 刚启动、电脑刚醒）也在这里补跑，错过多次只跑一次（协议 §7.9）。
    pub async fn run_schedules(self: Arc<Self>) {
        loop {
            let now = now_ms();
            let schedules = self.ctx.store.load_schedules().unwrap_or_else(|e| {
                eprintln!("[daemon] 读定时任务失败：{e:#}");
                Vec::new()
            });
            let mut fired = false;
            for info in schedules.iter().filter(|s| s.next_run.is_some_and(|t| t <= now)) {
                self.fire(info.clone(), true).await;
                fired = true;
            }
            if fired {
                self.emit_schedules(None);
            }
            let soonest = self
                .ctx
                .store
                .load_schedules()
                .unwrap_or_default()
                .into_iter()
                .filter_map(|s| s.next_run)
                .min();
            let wait = soonest
                .map(|t| Duration::from_millis(t.saturating_sub(now_ms()).max(0) as u64))
                .unwrap_or(MAX_SLEEP)
                .min(MAX_SLEEP);
            tokio::select! {
                _ = tokio::time::sleep(wait) => {}
                _ = self.schedule_wake.notified() => {}
            }
        }
    }

    /// 跑一次任务并落盘运行情况。`advance=true` 是到点触发：顺带算下一次（一次性任务跑完就停用）；
    /// `schedule.run` 手动触发时不动下次时间。
    async fn fire(self: &Arc<Self>, mut info: ScheduleInfo, advance: bool) {
        let now = now_ms();
        let result = self.start_run(&info.schedule, now).await;
        info.last_run = Some(now);
        match result {
            Ok(worker) => {
                info.last_worker = Some(worker);
                info.last_error = None;
            }
            Err(e) => {
                eprintln!("[daemon] 定时任务「{}」没有跑起来：{e}", info.schedule.title);
                info.last_error = Some(e);
            }
        }
        if advance {
            if matches!(info.schedule.trigger, Trigger::At { .. }) {
                info.schedule.enabled = false;
            }
            info.next_run = next_run(&info.schedule, now);
        }
        if let Err(e) = self.ctx.store.save_schedule(&info) {
            eprintln!("[daemon] 保存定时任务失败：{e:#}");
        }
    }

    /// 真正开跑：`same` 模式往固定 Worker 发一句，`new` 模式开新 Worker，返回跑在哪个 Worker 上。
    ///
    /// 开新 Worker 之前先看 agent 可不可用：不可用的原因要记进 `last_error` 给手机看，
    /// 而 `spawn` 只会把失败写成那个 Worker 的状态。
    async fn start_run(self: &Arc<Self>, s: &Schedule, now: i64) -> Result<String, String> {
        // 目标 Worker 非空就续到它（`same` 模式的正常路径，也是旧库里只有 worker 没有 mode 的任务的兼容路径）；
        // `same` 模式却找不到目标 Worker 属于数据坏了，这次不跑并记 last_error。
        if let Some(worker) = &s.worker {
            let row = self
                .ctx
                .store
                .load_worker(worker)
                .map_err(|e| format!("读 Worker 失败：{e:#}"))?
                .ok_or_else(|| "目标 Worker 已经不在了".to_string())?;
            if matches!(row.state, WorkerState::Archived | WorkerState::Failed) {
                return Err("目标 Worker 已经归档或失败".to_string());
            }
            self.dispatch(worker, WorkerCmd::Send { text: s.prompt.clone(), images: Vec::new() }).await;
            return Ok(worker.clone());
        }
        if s.mode == ScheduleMode::Same {
            return Err("same 模式的任务没有默认 Worker".to_string());
        }

        if self.probes.lock().unwrap().is_empty() {
            self.probe_all_agents(false).await;
        }
        let probe = self.probes.lock().unwrap().get(&s.agent).cloned();
        match probe {
            Some(p) if p.info.ready => {}
            Some(p) => return Err(format!("agent 不可用：{}", p.info.note.unwrap_or_else(|| "不可用".to_string()))),
            None => return Err(format!("本机没有 agent {}", s.agent)),
        }
        let worker = peer::new_id("w_");
        let stamp = Local
            .timestamp_millis_opt(now)
            .single()
            .map(|t| t.format("%m-%d %H:%M").to_string())
            .unwrap_or_default();
        self.spawn(NewWorker {
            worker: worker.clone(),
            agent: s.agent.clone(),
            cwd: s.cwd.clone(),
            title: format!("{} · {stamp}", s.title),
            prompt: s.prompt.clone(),
            ask_req: None,
            origin: None,
            schedule: Some(s.id.clone()),
            // 定时任务开的是顶层 Worker（§7.10）
            parent: None,
            parent_device: None,
            depth: 0,
            keep: true,
        })
        .await;
        // 新 Worker 行已经落盘：把这条任务留下、未归档的 Worker 按新旧排一遍，超出 keep 的从最旧的开始归档。
        // 归档走现成的 `Hub::archive`，子孙一起收掉，手机照常收到 archived 状态。
        self.archive_excess_scheduled(&s.id, s.keep);
        Ok(worker)
    }

    /// 把一条 `new` 模式任务开出来、还没归档的 Worker 只保留最近 `keep` 个，更早的归档。
    ///
    /// 「新旧」用顶层 Worker 的 `sort` 判断：`next_sort` 每次发一个更大的值，所以 sort 越小越早。
    /// 排序时同 sort 用 id 兜底，保证同一批数据每次选出来的人都一样。
    fn archive_excess_scheduled(&self, schedule: &str, keep: u32) {
        let Ok(rows) = self.ctx.store.load_workers() else { return };
        let mut mine: Vec<WorkerRow> = rows
            .into_iter()
            .filter(|w| w.schedule.as_deref() == Some(schedule) && w.state != WorkerState::Archived)
            .collect();
        mine.sort_by(|a, b| a.sort.cmp(&b.sort).then_with(|| a.id.cmp(&b.id)));
        let keep = keep as usize;
        if mine.len() <= keep {
            return;
        }
        // 只归档最早的那几个；刚开出来的 Worker sort 最大，永远留在保留集合里。
        let excess = mine.len() - keep;
        for row in mine.into_iter().take(excess) {
            self.archive(&row.id);
        }
    }

    /// `schedule.set`：校验 → 规范化 cwd →（same 模式补默认 Worker）→ 算下次时间 → 落盘（保留原来的运行记录）。
    pub(super) async fn set_schedule(&self, mut s: Schedule) -> Result<(), (OpErrorCode, String)> {
        let bad = |m: String| (OpErrorCode::BadRequest, m);
        let now = now_ms();
        // keep 只约束 new 模式的保留数量；范围写死在协议里，越界直接拒绝，免得库里的值被后续归档逻辑误用。
        if !(1..=50).contains(&s.keep) {
            return Err(bad(format!("keep 只能在 1 到 50 之间，收到 {}", s.keep)));
        }
        match &s.trigger {
            Trigger::Cron { expr } => {
                parse_cron(expr).map_err(bad)?;
            }
            // 停用状态下存一条过去的一次性任务没意义，启用时更不能立刻补跑
            Trigger::At { ms } => {
                if *ms <= now {
                    return Err(bad("触发时间已经过去了".to_string()));
                }
            }
        }
        if !self.specs().await.iter().any(|spec| spec.id == s.agent) {
            return Err(bad(format!("未知 agent：{}", s.agent)));
        }
        let cwd = process::validate_cwd(&s.cwd, &self.ctx.cfg().roots)
            .map_err(|e| (OpErrorCode::OutOfScope, format!("{e:#}")))?;
        s.cwd = cwd.to_string_lossy().into_owned();
        // 兼容旧手机 / 旧库：只带了 worker 没带 mode 的任务，旧语义就是“每次发到那个 Worker”，按 same 处理。
        // 反之 new 模式不需要 worker，手机要新开 Worker 清空 worker 即可。
        if s.worker.is_some() {
            s.mode = ScheduleMode::Same;
        }

        let old = self
            .ctx
            .store
            .load_schedules()
            .map_err(|e| (OpErrorCode::Io, format!("{e:#}")))?
            .into_iter()
            .find(|o| o.schedule.id == s.id);
        // same 模式整体替换时手机可能把 worker 传空（编辑表单只改标题等）：先看旧任务是不是 same、
        // 它原来的固定 Worker 还在不在（归档 / 失败也算还在，交给 start_run 记 last_error）。
        // 在就沿用，避免每次保存都多建一个空跑不起来的默认 Worker；只有新任务或旧 Worker 已被删才新建。
        let reusable_worker = old
            .as_ref()
            .filter(|o| o.schedule.mode == ScheduleMode::Same)
            .and_then(|o| o.schedule.worker.clone())
            .filter(|worker| matches!(self.ctx.store.load_worker(worker), Ok(Some(_))));
        let mut info = ScheduleInfo {
            next_run: next_run(&s, now),
            last_run: old.as_ref().and_then(|o| o.last_run),
            last_worker: old.as_ref().and_then(|o| o.last_worker.clone()),
            last_error: old.and_then(|o| o.last_error),
            schedule: s,
        };

        // same 模式必须有一个固定目标：能沿用旧的就沿用，否则现在建一个属于这条任务的默认 Worker。
        // 只落一行 idle、没有 session、不起 agent 进程；第一次触发时 worker.send 会走 revive →
        // ensure_ready 拉起进程并 session/new，之后就一直续在这个 Worker 上。
        // 行里带 `schedule` 标记，手机列表把它归到这条任务下；删任务时不删它（用户还要看结果）。
        if info.schedule.mode == ScheduleMode::Same && info.schedule.worker.is_none() {
            if let Some(worker) = reusable_worker {
                info.schedule.worker = Some(worker);
            } else {
                let row = WorkerRow {
                    id: peer::new_id("w_"),
                    agent: info.schedule.agent.clone(),
                    cwd: info.schedule.cwd.clone(),
                    // 默认 Worker 的标题就是任务标题本身（不是每次触发那种带时间的标题）
                    title: info.schedule.title.clone(),
                    state: WorkerState::Idle,
                    session_id: None,
                    queue: Vec::new(),
                    needs_reload: false,
                    detail: None,
                    origin: None,
                    schedule: Some(info.schedule.id.clone()),
                    replay: false,
                    // 定时任务开的都是顶层 Worker（§7.10）
                    parent: None,
                    parent_device: None,
                    depth: 0,
                    keep: true,
                    sort: self
                        .ctx
                        .store
                        .next_sort(None)
                        .map_err(|e| (OpErrorCode::Io, format!("{e:#}")))?,
                    archived_at: None,
                };
                self.ctx.store.save_worker(&row).map_err(|e| (OpErrorCode::Io, format!("{e:#}")))?;
                info.schedule.worker = Some(row.id.clone());
                // 手机列表要立刻出现这个 Worker（它就是这条任务的入口）
                self.ctx.emit(&state_msg(&row, WorkerState::Idle, None, None));
            }
        }

        self.ctx.store.save_schedule(&info).map_err(|e| (OpErrorCode::Io, format!("{e:#}")))?;
        self.schedule_wake.notify_one();
        Ok(())
    }

    /// `schedule.delete`。
    pub(super) fn delete_schedule(&self, id: &str) -> Result<(), (OpErrorCode, String)> {
        let deleted = self.ctx.store.delete_schedule(id).map_err(|e| (OpErrorCode::Io, format!("{e:#}")))?;
        if !deleted {
            return Err((OpErrorCode::BadRequest, format!("没有这条定时任务：{id}")));
        }
        self.schedule_wake.notify_one();
        Ok(())
    }

    /// `schedule.run`：立刻跑一次，不改下次触发时间（停用的任务也能手动跑）。
    pub(super) async fn run_schedule_now(self: &Arc<Self>, id: &str) -> Result<(), (OpErrorCode, String)> {
        let info = self
            .ctx
            .store
            .load_schedules()
            .map_err(|e| (OpErrorCode::Io, format!("{e:#}")))?
            .into_iter()
            .find(|s| s.schedule.id == id)
            .ok_or_else(|| (OpErrorCode::BadRequest, format!("没有这条定时任务：{id}")))?;
        self.fire(info, false).await;
        Ok(())
    }

    /// 回答一次 `schedule.*` 请求：成功回带 `req` 的全量列表，失败回 `op.error`。
    pub(super) fn answer_schedule(&self, req: String, result: Result<(), (OpErrorCode, String)>) {
        match result {
            Ok(()) => self.emit_schedules(Some(req)),
            Err((code, message)) => self.ctx.emit(&Msg::OpError { req, code, message }),
        }
    }

    /// 发一次全量 `schedule.list`。
    pub(super) fn emit_schedules(&self, req: Option<String>) {
        match self.ctx.store.load_schedules() {
            Ok(schedules) => self.ctx.emit(&Msg::ScheduleList { req, schedules }),
            Err(e) => eprintln!("[daemon] 读定时任务失败：{e:#}"),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// cron 按电脑本地时区算、严格晚于起点；停用的没有下次；6 段（带秒）的不收。
    #[test]
    fn next_run_uses_local_time() {
        let s = Schedule {
            id: "s".into(),
            title: "t".into(),
            agent: "a".into(),
            cwd: "/".into(),
            prompt: "p".into(),
            trigger: Trigger::Cron { expr: "30 9 * * *".into() },
            enabled: true,
            worker: None,
            mode: ScheduleMode::New,
            keep: 3,
        };
        let start = Local.with_ymd_and_hms(2026, 11, 27, 9, 30, 0).unwrap().timestamp_millis();
        let expected = Local.with_ymd_and_hms(2026, 11, 28, 9, 30, 0).unwrap().timestamp_millis();
        assert_eq!(next_run(&s, start), Some(expected));
        assert_eq!(next_run(&Schedule { enabled: false, ..s.clone() }, start), None);
        assert!(parse_cron("0 30 9 * * *").is_err());
    }
}
