package com.echonion.nion.agent

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * 发件箱里的一行 —— 存的是**明文**业务消息，写帧时才加密。
 *
 * 这样 hello 里 `last_id` 触发重新编号时，AAD 变了也能重新加密（协议 §6.3 第 1 条）。
 *
 * @property id 发送序号（relay 幂等用的 id，也是 AAD 里的序号）
 * @property to 收件身份（device id）
 * @property msg 业务消息 JSON 明文
 * @property withBox 是否在 send 帧里带发送方 box 公钥（只有 pair.confirm 带）
 */
data class OutboxRow(val id: Long, val to: String, val msg: String, val withBox: Boolean)

/**
 * Super Agent 的本地存储 —— 独立的 `nion_agent.db`，不碰 Rust core 的 `nion.db`。
 *
 * 为什么不复用 nion.db：Agent 数据由 Kotlin 侧独占，表结构随协议演进较快；独立库既不
 * 影响 Rust 端 schema，也不会让两边迁移互相阻塞。
 *
 * v1（owner 密钥/配对码）从未发布给用户，所以 v2 直接升版重建，不写迁移。
 *
 * 线程约定：所有方法都是阻塞的 SQLite 调用，调用方必须保证在 Dispatchers.IO 上执行
 * （[AgentHub] 内已统一包在 IO 上下文里）。
 *
 * @param context 任意 Context（内部取 applicationContext）
 */
class AgentStore(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, VERSION) {

    /**
     * 建表 —— 首次打开库（或从 v1 重建）时执行一次。
     *
     * @param db 可写库
     */
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE config(key TEXT PRIMARY KEY, value TEXT NOT NULL)")
        db.execSQL(
            "CREATE TABLE devices(" +
                "id TEXT PRIMARY KEY, sign_pub TEXT NOT NULL, box_pub TEXT NOT NULL, box_sig TEXT NOT NULL, " +
                "online INTEGER NOT NULL DEFAULT 0, last_seen INTEGER, paired_at INTEGER NOT NULL, info TEXT, " +
                // sort：抽屉里的手动顺序；NULL = 没拖过，排在拖过的后面、按配对时间
                "sort INTEGER)",
        )
        db.execSQL(
            "CREATE TABLE workers(" +
                "id TEXT PRIMARY KEY, device_id TEXT NOT NULL, agent TEXT NOT NULL, cwd TEXT NOT NULL, " +
                "title TEXT NOT NULL, state TEXT NOT NULL, summary TEXT, detail TEXT, origin TEXT NOT NULL, " +
                // origin_device / origin_worker：经 agent.ask 开的 Worker 是别的设备上哪个 Worker 开的（协议 §7.6）
                "origin_device TEXT, origin_worker TEXT, " +
                "created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL, " +
                // last_n：该 Worker 已应用的最大事件序号，按 (worker, n) 去重
                "last_n INTEGER NOT NULL DEFAULT 0, " +
                // report_pending：Router 派的 Worker 结算了但伙伴还没读到汇报
                "report_pending INTEGER NOT NULL DEFAULT 0, " +
                // schedule：这个 Worker 是哪条定时任务开的（协议 §7.2，s_…），普通 Worker 为 NULL
                "schedule TEXT, " +
                HIERARCHY_COLUMNS + ")",
        )
        db.execSQL(
            "CREATE TABLE blocks(" +
                "worker_id TEXT NOT NULL, block TEXT NOT NULL, kind TEXT NOT NULL, text TEXT, " +
                "title TEXT, status TEXT, entries TEXT, at_ms INTEGER NOT NULL, ord INTEGER NOT NULL, " +
                // images：user 块的图片 blob id 列表（JSON 数组，协议 §7.7）
                "images TEXT, " +
                "PRIMARY KEY(worker_id, block))",
        )
        db.execSQL(
            "CREATE TABLE permissions(" +
                "worker_id TEXT NOT NULL, request_id TEXT NOT NULL, title TEXT NOT NULL, detail TEXT, " +
                "options TEXT NOT NULL, at_ms INTEGER NOT NULL, PRIMARY KEY(worker_id, request_id))",
        )
        db.execSQL(
            "CREATE TABLE asks(" +
                "worker_id TEXT NOT NULL, request_id TEXT NOT NULL, questions TEXT NOT NULL, " +
                "at_ms INTEGER NOT NULL, PRIMARY KEY(worker_id, request_id))",
        )
        db.execSQL(
            "CREATE TABLE outbox(" +
                "id INTEGER PRIMARY KEY, to_id TEXT NOT NULL, msg TEXT NOT NULL, " +
                "with_box INTEGER NOT NULL DEFAULT 0)",
        )
        db.execSQL("CREATE TABLE inbox_state(k TEXT PRIMARY KEY, v INTEGER NOT NULL)")
        createMeshApprovals(db)
        createSchedules(db)
    }

    /**
     * 建定时任务表（协议 §7.9）：存每台设备最近一次的 `schedule.list` 快照。
     *
     * 任务的真身在 daemon 的库里，这里只是让手机重启、电脑离线时还能看到上次已知的列表；
     * 主键 (device_id, id) —— 任务 id 由手机生成，跨设备可能重复，所以要带设备。
     * 触发方式整块存 JSON（`trigger` 列，与协议的 trigger 对象同形），不拆成 cron/at 两列：
     * 以后加 `event` 之类的新 kind 时不用再改表结构。
     * `mode` / `keep`（协议 §7.9）是普通字段：旧版本的快照没有它们，升级时按 new / 3 补上。
     *
     * @param db 可写库
     */
    private fun createSchedules(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE schedules(" +
                "device_id TEXT NOT NULL, id TEXT NOT NULL, title TEXT NOT NULL, agent TEXT NOT NULL, " +
                "cwd TEXT NOT NULL, prompt TEXT NOT NULL, trigger TEXT NOT NULL, enabled INTEGER NOT NULL, " +
                "worker TEXT, mode TEXT NOT NULL DEFAULT 'new', keep INTEGER NOT NULL DEFAULT 3, " +
                "next_run INTEGER, last_run INTEGER, last_worker TEXT, last_error TEXT, " +
                "PRIMARY KEY(device_id, id))",
        )
    }

    /**
     * 建设备间审批表（只存 DEVICE_OP：SETTING 审批挂在内存里的协程上，重启后无人可接）。
     *
     * @param db 可写库
     */
    private fun createMeshApprovals(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE mesh_approvals(" +
                "id TEXT PRIMARY KEY, from_device TEXT NOT NULL, target_device TEXT NOT NULL, " +
                "via_worker TEXT NOT NULL, via_agent TEXT NOT NULL, via_title TEXT NOT NULL, " +
                "title TEXT NOT NULL, detail TEXT, at_ms INTEGER NOT NULL)",
        )
    }

    /**
     * 升级库 —— 2 → 3 补列、3 → 4 加审批表、4 → 5 给块加图片列、5 → 6 加定时任务，
     * 都保留数据；v1 的 owner 密钥/配对码库直接丢弃重建（v1 从未发布给用户）。
     *
     * @param db 可写库
     * @param oldVersion 旧版本号
     * @param newVersion 新版本号
     */
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // 只加列 / 加表：保留配对、Worker 与发件箱（删表会让手机忘掉仍信任它的设备）
        if (oldVersion >= 2) {
            if (oldVersion == 2) {
                db.execSQL("ALTER TABLE workers ADD COLUMN origin_device TEXT")
                db.execSQL("ALTER TABLE workers ADD COLUMN origin_worker TEXT")
            }
            if (oldVersion <= 3) {
                createMeshApprovals(db)
            }
            if (oldVersion <= 4) {
                // user 块的图片引用（协议 §7.7）
                db.execSQL("ALTER TABLE blocks ADD COLUMN images TEXT")
            }
            if (oldVersion <= 5) {
                // 定时任务开的 Worker 带 schedule id（协议 §7.2）+ 定时任务快照表（协议 §7.9）
                db.execSQL("ALTER TABLE workers ADD COLUMN schedule TEXT")
                createSchedules(db)
            }
            if (oldVersion <= 6) {
                // Worker 层级、排序、归档、删除中（协议 §7.10）；旧行按顶层处理
                HIERARCHY_COLUMNS.split(", ").forEach { db.execSQL("ALTER TABLE workers ADD COLUMN $it") }
            }
            if (oldVersion <= 7) {
                // 定时任务新增 mode / keep（协议 §7.9）；旧快照按 new / 3 补齐
                db.execSQL("ALTER TABLE schedules ADD COLUMN mode TEXT NOT NULL DEFAULT 'new'")
                db.execSQL("ALTER TABLE schedules ADD COLUMN keep INTEGER NOT NULL DEFAULT 3")
            }
            if (oldVersion <= 8) {
                // 设备手动排序；旧行为 NULL，仍按配对时间排
                db.execSQL("ALTER TABLE devices ADD COLUMN sort INTEGER")
            }
            return
        }
        // 1 是 v1 协议（owner 密钥）的库，与 v2 不兼容，整库重建
        db.execSQL("DROP TABLE IF EXISTS config")
        db.execSQL("DROP TABLE IF EXISTS devices")
        db.execSQL("DROP TABLE IF EXISTS workers")
        db.execSQL("DROP TABLE IF EXISTS blocks")
        db.execSQL("DROP TABLE IF EXISTS permissions")
        db.execSQL("DROP TABLE IF EXISTS asks")
        db.execSQL("DROP TABLE IF EXISTS outbox")
        db.execSQL("DROP TABLE IF EXISTS inbox_state")
        db.execSQL("DROP TABLE IF EXISTS mesh_approvals")
        db.execSQL("DROP TABLE IF EXISTS schedules")
        onCreate(db)
    }

    // ------------------------------------------------------------------ 配置

    /**
     * 读取服务器地址。
     *
     * @return 用户填的 relay 基址；没改过时返回 [DEFAULT_SERVER_URL]
     */
    fun readServerUrl(): String =
        readableDatabase.rawQuery("SELECT value FROM config WHERE key=?", arrayOf(KEY_SERVER_URL)).use { c ->
            if (c.moveToFirst()) c.getString(0).takeIf { it.isNotBlank() } ?: DEFAULT_SERVER_URL else DEFAULT_SERVER_URL
        }

    /**
     * 保存服务器地址。
     *
     * @param url relay 基址（已去掉末尾斜杠）
     */
    fun writeServerUrl(url: String) {
        writableDatabase.insertWithOnConflict(
            "config", null,
            ContentValues().apply {
                put("key", KEY_SERVER_URL)
                put("value", url)
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    /**
     * 读派生审批的全局默认（协议 §7.10）。
     *
     * @return 没设过时为 NEVER
     */
    fun readSpawnApprovalDefault(): SpawnApproval =
        AgentProtocol.parseSpawnApproval(readConfigValue(KEY_SPAWN_DEFAULT)) ?: SpawnApproval.NEVER

    /**
     * 存派生审批的全局默认。
     *
     * @param value 档位
     */
    fun writeSpawnApprovalDefault(value: SpawnApproval) =
        writeConfigValue(KEY_SPAWN_DEFAULT, AgentProtocol.spawnApprovalName(value))

    /**
     * 读每台设备的派生审批覆盖。存成一条 config：`设备id=档位` 用换行分隔。
     *
     * @return 设备 id → 档位；没有覆盖的设备不在里面
     */
    fun readSpawnApprovalOverrides(): Map<String, SpawnApproval> =
        readConfigValue(KEY_SPAWN_OVERRIDES).orEmpty().lineSequence().mapNotNull { line ->
            val (id, raw) = line.split('=', limit = 2).takeIf { it.size == 2 } ?: return@mapNotNull null
            AgentProtocol.parseSpawnApproval(raw)?.let { id to it }
        }.toMap()

    /**
     * 整体写入每台设备的派生审批覆盖。
     *
     * @param overrides 设备 id → 档位
     */
    fun writeSpawnApprovalOverrides(overrides: Map<String, SpawnApproval>) =
        writeConfigValue(
            KEY_SPAWN_OVERRIDES,
            overrides.entries.joinToString("\n") { "${it.key}=${AgentProtocol.spawnApprovalName(it.value)}" },
        )

    /**
     * 读 config 表里的一项。
     *
     * @param key 键
     * @return 值；没有为 null
     */
    private fun readConfigValue(key: String): String? =
        readableDatabase.rawQuery("SELECT value FROM config WHERE key=?", arrayOf(key)).use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }

    /**
     * 写 config 表里的一项（覆盖）。
     *
     * @param key 键
     * @param value 值
     */
    private fun writeConfigValue(key: String, value: String) {
        writableDatabase.insertWithOnConflict(
            "config", null,
            ContentValues().apply {
                put("key", key)
                put("value", value)
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    /**
     * 换服务器时清空全部从旧服务器来的数据：设备、Worker、块、权限、提问、发件箱与队列游标。
     *
     * 身份密钥不动（同一把钥匙在新服务器上就是新的匿名 principal）。
     */
    fun clearServerData() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("devices", null, null)
            db.delete("workers", null, null)
            db.delete("blocks", null, null)
            db.delete("permissions", null, null)
            db.delete("asks", null, null)
            db.delete("outbox", null, null)
            db.delete("inbox_state", null, null)
            db.delete("mesh_approvals", null, null)
            db.delete("schedules", null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    // ------------------------------------------------------------- 序号计数器

    /**
     * 读取持久化的计数器（已处理的最大 seq / 用的最大发送 id）。
     *
     * @param key 计数器名
     * @return 计数值；从未写过时返回 0
     */
    fun readCounter(key: String): Long =
        readableDatabase.rawQuery("SELECT v FROM inbox_state WHERE k=?", arrayOf(key)).use { c ->
            if (c.moveToFirst()) c.getLong(0) else 0L
        }

    /**
     * 写入计数器。
     *
     * @param key 计数器名
     * @param value 计数值
     */
    fun writeCounter(key: String, value: Long) {
        writableDatabase.insertWithOnConflict(
            "inbox_state", null,
            ContentValues().apply {
                put("k", key)
                put("v", value)
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    // ------------------------------------------------------------------ 设备

    /**
     * 读出全部已配对设备。
     *
     * @return 拖过的按手动顺序在前，没拖过的（含新配对的）按配对时间接在后面
     */
    fun devices(): List<AgentDevice> =
        readableDatabase.rawQuery(
            "SELECT id, sign_pub, box_pub, online, last_seen, paired_at, info FROM devices " +
                "ORDER BY sort IS NULL, sort ASC, paired_at ASC",
            null,
        ).use { c -> buildList { while (c.moveToNext()) add(readDevice(c)) } }

    /**
     * 写设备抽屉的手动顺序（一个事务内整列重写）。
     *
     * @param orderedIds 全部设备 id 的新顺序
     */
    fun writeDeviceOrder(orderedIds: List<String>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            orderedIds.forEachIndexed { i, id ->
                db.execSQL("UPDATE devices SET sort=? WHERE id=?", arrayOf<Any>(i.toLong(), id))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * 按 id 读一台设备。
     *
     * @param deviceId 设备 id
     * @return 设备；不存在时返回 null
     */
    fun device(deviceId: String): AgentDevice? =
        readableDatabase.rawQuery(
            "SELECT id, sign_pub, box_pub, online, last_seen, paired_at, info FROM devices WHERE id=?",
            arrayOf(deviceId),
        ).use { c -> if (c.moveToFirst()) readDevice(c) else null }

    /**
     * 读出每台设备的 box 背书（签发名单时用，协议 §7.6）。
     *
     * @return 设备 id → box_sig（b64）
     */
    fun deviceBoxSigs(): Map<String, String> =
        readableDatabase.rawQuery("SELECT id, box_sig FROM devices", null).use { c ->
            buildMap { while (c.moveToNext()) put(c.getString(0), c.getString(1)) }
        }

    /**
     * 写入/更新一台设备的信任公钥与在线状态（保留已有的 info 列）。
     *
     * @param summary relay 给的设备摘要
     */
    fun upsertDevice(summary: DeviceSummary) {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("sign_pub", summary.signPub)
            put("box_pub", summary.boxPub)
            put("box_sig", summary.boxSig)
            put("online", if (summary.online) 1 else 0)
            put("paired_at", summary.pairedAt)
            put("last_seen", summary.lastSeen)
        }
        if (db.update("devices", values, "id=?", arrayOf(summary.id)) == 0) {
            values.put("id", summary.id)
            db.insertWithOnConflict("devices", null, values, SQLiteDatabase.CONFLICT_IGNORE)
        }
    }

    /**
     * 只更新在线状态与最后在线时间（hello / presence 里 relay 权威的那部分）。
     *
     * @param deviceId 设备 id
     * @param online 是否在线
     * @param lastSeen 最后在线时间（Unix 毫秒），可为 null
     */
    fun setDeviceOnline(deviceId: String, online: Boolean, lastSeen: Long?) {
        val values = ContentValues().apply {
            put("online", if (online) 1 else 0)
            put("last_seen", lastSeen)
        }
        writableDatabase.update("devices", values, "id=?", arrayOf(deviceId))
    }

    /**
     * 写入 daemon 申报的设备详情（device.info，密文里来的）。
     *
     * @param deviceId 设备 id
     * @param message 解析后的 device.info
     */
    fun setDeviceInfo(deviceId: String, message: DeviceInfoMsg) {
        writableDatabase.update(
            "devices",
            ContentValues().apply { put("info", encodeDeviceInfo(message.info)) },
            "id=?",
            arrayOf(deviceId),
        )
    }

    /**
     * 删除一台设备及其全部 Worker / 块 / 权限 / 提问。
     *
     * @param deviceId 设备 id
     */
    fun deleteDevice(deviceId: String) {
        val db = writableDatabase
        val workerIds = db.rawQuery("SELECT id FROM workers WHERE device_id=?", arrayOf(deviceId)).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }
        db.beginTransaction()
        try {
            workerIds.forEach { deleteWorker(it) }
            db.delete("schedules", "device_id=?", arrayOf(deviceId))
            db.delete("devices", "id=?", arrayOf(deviceId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * 把游标当前行读成 [AgentDevice]。
     *
     * @param c 指向 devices 查询结果的行
     * @return 设备
     */
    private fun readDevice(c: Cursor) = AgentDevice(
        id = c.getString(0),
        signPub = c.getString(1),
        boxPub = c.getString(2),
        online = c.getLong(3) != 0L,
        lastSeen = c.longOrNull(4),
        pairedAt = c.getLong(5),
        info = c.stringOrNull(6)?.let { decodeDeviceInfo(it) },
    )

    // ----------------------------------------------------------------- Worker

    /**
     * 读出全部 Worker。
     *
     * @return 按 updatedAt 降序（最近动的在前）
     */
    fun workers(): List<AgentWorker> =
        readableDatabase.rawQuery(
            "SELECT id, device_id, agent, cwd, title, state, summary, detail, origin, created_at, updated_at, " +
                "origin_device, origin_worker, schedule, parent, parent_device, depth, keep, sort, archived_at " +
                // pending_delete=1 的已经被用户删了，只等设备回执，不再显示
                "FROM workers WHERE pending_delete=0 ORDER BY updated_at DESC",
            null,
        ).use { c -> buildList { while (c.moveToNext()) add(readWorker(c)) } }

    /**
     * 按 id 读一个 Worker。
     *
     * @param workerId Worker id
     * @return Worker；不存在时返回 null
     */
    fun worker(workerId: String): AgentWorker? =
        readableDatabase.rawQuery(
            "SELECT id, device_id, agent, cwd, title, state, summary, detail, origin, created_at, updated_at, " +
                "origin_device, origin_worker, schedule, parent, parent_device, depth, keep, sort, archived_at " +
                "FROM workers WHERE id=?",
            arrayOf(workerId),
        ).use { c -> if (c.moveToFirst()) readWorker(c) else null }

    /**
     * 插入一张新的 Worker 卡（spawn 时本地先行）。
     *
     * @param workerId 本地生成的 `w_...`
     * @param deviceId 所属设备
     * @param agent agent id
     * @param cwd 工作目录
     * @param title 卡片标题
     * @param state 初始状态
     * @param origin 用户手开还是伙伴派
     * @param at 创建时间
     * @param requestedBy 经 agent.ask 开的 Worker 的发起者（哪台设备上哪个 Worker），没有为 null
     * @param schedule 这个 Worker 是哪条定时任务开的（协议 §7.2），普通 Worker 为 null
     */
    fun insertWorker(
        workerId: String,
        deviceId: String,
        agent: String,
        cwd: String,
        title: String,
        state: WorkerState,
        origin: WorkerOrigin,
        at: Long,
        requestedBy: WorkerRequester? = null,
        schedule: String? = null,
    ) {
        val values = ContentValues().apply {
            put("id", workerId)
            put("device_id", deviceId)
            put("agent", agent)
            put("cwd", cwd)
            put("title", title)
            put("state", AgentProtocol.workerStateName(state))
            put("origin", origin.name)
            requestedBy?.let {
                put("origin_device", it.deviceId)
                put("origin_worker", it.workerId)
            }
            put("schedule", schedule)
            put("created_at", at)
            put("updated_at", at)
        }
        // 已存在时保留原行（尤其是 last_n / report_pending）
        writableDatabase.insertWithOnConflict("workers", null, values, SQLiteDatabase.CONFLICT_IGNORE)
    }

    /**
     * 用 daemon 汇报的 worker.state 更新一张 Worker 卡。
     *
     * @param workerId Worker id
     * @param agent agent id
     * @param cwd 工作目录
     * @param title 卡片标题
     * @param state 新状态
     * @param summary 本轮结束时的摘要（仅 idle 有）
     * @param detail 失败原因等
     * @param at 状态变更时间
     * @param requestedBy 经 agent.ask 开的 Worker 的发起者；null 表示这次上报没带，保留原值
     * @param schedule 定时任务 id（协议 §7.2）；null 表示这次上报没带，保留原值
     */
    fun updateWorkerState(
        workerId: String,
        agent: String,
        cwd: String,
        title: String,
        state: WorkerState,
        summary: String?,
        detail: String?,
        at: Long,
        requestedBy: WorkerRequester? = null,
        schedule: String? = null,
    ) {
        val values = ContentValues().apply {
            put("agent", agent)
            put("cwd", cwd)
            put("title", title)
            put("state", AgentProtocol.workerStateName(state))
            put("summary", summary)
            put("detail", detail)
            requestedBy?.let {
                put("origin_device", it.deviceId)
                put("origin_worker", it.workerId)
            }
            // 普通 Worker 的 status 上报不带 schedule，不能把已有值清掉
            if (schedule != null) put("schedule", schedule)
            put("updated_at", at)
        }
        writableDatabase.update("workers", values, "id=?", arrayOf(workerId))
    }

    /**
     * 读取该 Worker 已应用的最大事件序号。
     *
     * @param workerId Worker id
     * @return 最大 n；Worker 不存在时返回 0
     */
    fun workerLastN(workerId: String): Long =
        readableDatabase.rawQuery("SELECT last_n FROM workers WHERE id=?", arrayOf(workerId)).use { c ->
            if (c.moveToFirst()) c.getLong(0) else 0L
        }

    /**
     * 记录该 Worker 已应用的最大事件序号。
     *
     * @param workerId Worker id
     * @param n 刚应用的事件序号
     */
    fun setWorkerLastN(workerId: String, n: Long) {
        writableDatabase.execSQL("UPDATE workers SET last_n=? WHERE id=? AND last_n<?", arrayOf<Any>(n, workerId, n))
    }

    /**
     * 标记该 Worker 有一条待补发的汇报。
     *
     * @param workerId Worker id
     */
    fun markReportPending(workerId: String) {
        writableDatabase.execSQL("UPDATE workers SET report_pending=1 WHERE id=?", arrayOf(workerId))
    }

    /**
     * 读出全部待补发的汇报（Worker 信息 + 设备名）。
     *
     * 设备名来自密文里的 `device.info`，relay 不知道。
     *
     * @return 按结算时间升序的汇报
     */
    fun pendingReports(): List<WorkerReport> =
        readableDatabase.rawQuery(
            "SELECT w.id, w.title, d.info, w.device_id, w.agent, w.state, w.summary, w.detail " +
                "FROM workers w LEFT JOIN devices d ON d.id = w.device_id " +
                "WHERE w.report_pending=1 ORDER BY w.updated_at ASC",
            null,
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val state = AgentProtocol.parseWorkerState(c.getString(5)) ?: WorkerState.FAILED
                    val deviceName = c.stringOrNull(2)?.let { decodeDeviceInfo(it)?.name }
                        ?: c.getString(3)
                    add(
                        WorkerReport(
                            workerId = c.getString(0),
                            title = c.getString(1),
                            deviceName = deviceName,
                            agent = c.getString(4),
                            state = state,
                            summary = c.stringOrNull(6),
                            detail = c.stringOrNull(7),
                        ),
                    )
                }
            }
        }

    /**
     * 汇报已被伙伴消费，清掉标记。
     *
     * @param workerId Worker id
     */
    fun clearReportPending(workerId: String) {
        writableDatabase.execSQL("UPDATE workers SET report_pending=0 WHERE id=?", arrayOf(workerId))
    }

    /**
     * 删除一个 Worker 及其块、权限、提问（forget / 设备删除时用）。
     *
     * @param workerId Worker id
     */
    fun deleteWorker(workerId: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("blocks", "worker_id=?", arrayOf(workerId))
            db.delete("permissions", "worker_id=?", arrayOf(workerId))
            db.delete("asks", "worker_id=?", arrayOf(workerId))
            db.delete("workers", "id=?", arrayOf(workerId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * 把游标当前行读成 [AgentWorker]。
     *
     * @param c 指向 workers 查询结果的行
     * @return Worker
     */
    private fun readWorker(c: Cursor) = AgentWorker(
        id = c.getString(0),
        deviceId = c.getString(1),
        agent = c.getString(2),
        cwd = c.getString(3),
        title = c.getString(4),
        state = AgentProtocol.parseWorkerState(c.getString(5)) ?: WorkerState.FAILED,
        summary = c.stringOrNull(6),
        detail = c.stringOrNull(7),
        origin = if (c.getString(8) == WorkerOrigin.ROUTER.name) WorkerOrigin.ROUTER else WorkerOrigin.USER,
        requestedBy = c.stringOrNull(11)?.let { device ->
            WorkerRequester(deviceId = device, workerId = c.getString(12))
        },
        createdAt = c.getLong(9),
        updatedAt = c.getLong(10),
        // 定时任务开的 Worker（协议 §7.2）；普通 Worker 为 null
        schedule = c.stringOrNull(13),
        // 层级、排序、归档（协议 §7.10）
        parentId = c.stringOrNull(14),
        parentDeviceId = c.stringOrNull(15),
        depth = c.getInt(16),
        keep = c.getInt(17) != 0,
        sort = c.getLong(18),
        archivedAt = if (c.isNull(19)) null else c.getLong(19),
    )

    /**
     * 写入 daemon 上报的层级字段（协议 §7.10）。daemon 每次都带全，直接覆盖。
     *
     * @param workerId Worker id
     * @param h 层级字段
     */
    fun updateWorkerHierarchy(workerId: String, h: AgentProtocol.WorkerHierarchy) {
        val values = ContentValues().apply {
            put("parent", h.parent)
            put("parent_device", h.parentDevice)
            put("depth", h.depth)
            put("keep", if (h.keep) 1 else 0)
            put("sort", h.sort)
            if (h.archivedAt == null) putNull("archived_at") else put("archived_at", h.archivedAt)
        }
        writableDatabase.update("workers", values, "id=?", arrayOf(workerId))
    }

    /**
     * 本地乐观改状态（归档 / 取消归档时先行，等 daemon 的 worker.state 确认）。
     *
     * @param workerId Worker id
     * @param state 新状态
     * @param archivedAt 归档时间；取消归档传 null
     */
    fun setWorkerArchived(workerId: String, state: WorkerState, archivedAt: Long?) {
        val values = ContentValues().apply {
            put("state", AgentProtocol.workerStateName(state))
            if (archivedAt == null) putNull("archived_at") else put("archived_at", archivedAt)
        }
        writableDatabase.update("workers", values, "id=?", arrayOf(workerId))
    }

    /**
     * 本地先写同父级的新顺序（拖动松手时立即生效，daemon 回 worker.state 时再按它的值覆盖）。
     *
     * @param orderedIds 新顺序
     */
    fun writeWorkerOrder(orderedIds: List<String>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            orderedIds.forEachIndexed { i, id ->
                db.execSQL("UPDATE workers SET sort=? WHERE id=?", arrayOf<Any>(i * 10L, id))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * 标记删除中：用户已删、设备还没回 worker.deleted。期间列表不显示它，迟到的 worker.state 也不让它复活。
     *
     * @param workerId Worker id
     */
    fun markPendingDelete(workerId: String) {
        writableDatabase.execSQL("UPDATE workers SET pending_delete=1 WHERE id=?", arrayOf(workerId))
    }

    /**
     * 这个 Worker 是否在删除中（含已经删干净的：不存在也算，调用方只用它挡复活）。
     *
     * @param workerId Worker id
     * @return true = 删除中
     */
    fun isPendingDelete(workerId: String): Boolean =
        readableDatabase.rawQuery("SELECT pending_delete FROM workers WHERE id=?", arrayOf(workerId)).use { c ->
            c.moveToFirst() && c.getInt(0) != 0
        }

    // ------------------------------------------------------------------- 块

    /**
     * 读出一个 Worker 的全部块。
     *
     * @param workerId Worker id
     * @return 按 order 升序的块
     */
    fun blocks(workerId: String): List<WorkerBlock> =
        readableDatabase.rawQuery(
            "SELECT block, kind, text, title, status, entries, at_ms, ord, images FROM blocks " +
                "WHERE worker_id=? ORDER BY ord ASC",
            arrayOf(workerId),
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(
                        WorkerBlock(
                            workerId = workerId,
                            block = c.getString(0),
                            kind = c.getString(1),
                            text = c.stringOrNull(2),
                            title = c.stringOrNull(3),
                            status = c.stringOrNull(4),
                            entries = decodeEntries(c.stringOrNull(5)),
                            at = c.getLong(6),
                            order = c.getLong(7),
                            images = decodeImages(c.stringOrNull(8)),
                        ),
                    )
                }
            }
        }

    /**
     * 读出一个块的当前内容。
     *
     * @param workerId Worker id
     * @param block 块 id
     * @return 块内容；不存在时返回 null
     */
    fun block(workerId: String, block: String): BlockData? =
        readableDatabase.rawQuery(
            "SELECT kind, text, title, status, entries, images FROM blocks WHERE worker_id=? AND block=?",
            arrayOf(workerId, block),
        ).use { c ->
            if (!c.moveToFirst()) {
                null
            } else {
                BlockData(
                    block = block,
                    kind = c.getString(0),
                    text = c.stringOrNull(1),
                    title = c.stringOrNull(2),
                    status = c.stringOrNull(3),
                    entries = decodeEntries(c.stringOrNull(4)),
                    images = decodeImages(c.stringOrNull(5)),
                )
            }
        }

    /**
     * 写入/更新一个块：新块分配 order，老块保留原 order。
     *
     * @param workerId Worker id
     * @param data 合并后的块内容
     * @param at 最后更新时间
     */
    fun upsertBlock(workerId: String, data: BlockData, at: Long) {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("kind", data.kind)
            put("text", data.text)
            put("title", data.title)
            put("status", data.status)
            put("entries", encodeEntries(data.entries))
            put("images", encodeImages(data.images))
            put("at_ms", at)
        }
        if (db.update("blocks", values, "worker_id=? AND block=?", arrayOf(workerId, data.block)) > 0) return
        values.put("worker_id", workerId)
        values.put("block", data.block)
        values.put("ord", nextBlockOrder(db, workerId))
        db.insertWithOnConflict("blocks", null, values, SQLiteDatabase.CONFLICT_IGNORE)
    }

    /**
     * 插入一条「本地乐观」的 user 块 —— 发出去的话先显示，daemon 回执到达后被替换。
     *
     * @param workerId Worker id
     * @param block 块 id（用发送序号命名，保证唯一）
     * @param text 发出的文本
     * @param images 发出的图片 blob id（气泡按 id 从 [AgentImageCache] 取图）
     * @param at 发送时间
     */
    fun insertPendingUserBlock(workerId: String, block: String, text: String, images: List<String>, at: Long) {
        upsertBlock(workerId, BlockData(block = block, kind = "user", text = text, images = images), at)
    }

    /**
     * 删掉内容相同的本地乐观 user 块 —— daemon 用它自己的 `u<k>` 块回执时调用，避免气泡重复。
     *
     * 文本和图片引用都要一致才删：连着发两条纯图片消息时，先到的回执不会把后一条也带走。
     *
     * @param workerId Worker id
     * @param text daemon 回执里的文本
     * @param images daemon 回执里的图片 blob id
     */
    fun deletePendingUserBlocks(workerId: String, text: String?, images: List<String>) {
        if (text == null) return
        writableDatabase.delete(
            "blocks",
            "worker_id=? AND block LIKE 'u_pending\\_%' ESCAPE '\\' AND text=? AND IFNULL(images, '')=?",
            arrayOf(workerId, text, encodeImages(images) ?: ""),
        )
    }

    /**
     * 计算下一个块顺序号。
     *
     * @param db 可写库
     * @param workerId Worker id
     * @return 该 Worker 内自增的顺序号
     */
    private fun nextBlockOrder(db: SQLiteDatabase, workerId: String): Long =
        db.rawQuery("SELECT IFNULL(MAX(ord), 0) + 1 FROM blocks WHERE worker_id=?", arrayOf(workerId)).use { c ->
            if (c.moveToFirst()) c.getLong(0) else 1L
        }

    // ------------------------------------------------------------------ 权限

    /**
     * 读出全部待拍板的权限请求。
     *
     * @return 按到达时间升序
     */
    fun permissions(): List<PendingPermission> =
        readableDatabase.rawQuery(
            "SELECT worker_id, request_id, title, detail, options, at_ms FROM permissions ORDER BY at_ms ASC",
            null,
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(
                        PendingPermission(
                            workerId = c.getString(0),
                            requestId = c.getString(1),
                            title = c.getString(2),
                            detail = c.stringOrNull(3),
                            options = decodeOptions(c.getString(4)),
                            at = c.getLong(5),
                        ),
                    )
                }
            }
        }

    /**
     * 写入/更新一条权限请求。
     *
     * @param permission 权限请求
     */
    fun upsertPermission(permission: PendingPermission) {
        val values = ContentValues().apply {
            put("worker_id", permission.workerId)
            put("request_id", permission.requestId)
            put("title", permission.title)
            put("detail", permission.detail)
            put("options", encodeOptions(permission.options))
            put("at_ms", permission.at)
        }
        writableDatabase.insertWithOnConflict("permissions", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /**
     * 删除一条权限请求。
     *
     * @param workerId Worker id
     * @param requestId 权限请求 id
     */
    fun deletePermission(workerId: String, requestId: String) {
        writableDatabase.delete("permissions", "worker_id=? AND request_id=?", arrayOf(workerId, requestId))
    }

    /**
     * 删除某个 Worker 的全部权限请求（stop 时本地先行清空）。
     *
     * @param workerId Worker id
     */
    fun deletePermissionsOfWorker(workerId: String) {
        writableDatabase.delete("permissions", "worker_id=?", arrayOf(workerId))
    }

    // ------------------------------------------------------------------ 设备间审批

    /**
     * 读出全部待拍板的设备间请求（DEVICE_OP）。
     *
     * @return 按到达时间升序
     */
    fun meshApprovals(): List<MeshApproval> =
        readableDatabase.rawQuery(
            "SELECT id, from_device, target_device, via_worker, via_agent, via_title, title, detail, at_ms " +
                "FROM mesh_approvals ORDER BY at_ms ASC",
            null,
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(
                        MeshApproval(
                            id = c.getString(0),
                            kind = MeshApprovalKind.DEVICE_OP,
                            fromDeviceId = c.getString(1),
                            targetDeviceId = c.getString(2),
                            via = MeshVia(worker = c.getString(3), agent = c.getString(4), title = c.getString(5)),
                            title = c.getString(6),
                            detail = c.stringOrNull(7),
                            at = c.getLong(8),
                        ),
                    )
                }
            }
        }

    /**
     * 写入一条设备间请求（只应传 DEVICE_OP）。
     *
     * @param approval 审批
     */
    fun upsertMeshApproval(approval: MeshApproval) {
        val values = ContentValues().apply {
            put("id", approval.id)
            put("from_device", approval.fromDeviceId)
            put("target_device", approval.targetDeviceId)
            put("via_worker", approval.via.worker)
            put("via_agent", approval.via.agent)
            put("via_title", approval.via.title)
            put("title", approval.title)
            put("detail", approval.detail)
            put("at_ms", approval.at)
        }
        writableDatabase.insertWithOnConflict("mesh_approvals", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /**
     * 删除一条设备间请求（已回答）。
     *
     * @param id 审批 id
     */
    fun deleteMeshApproval(id: String) {
        writableDatabase.delete("mesh_approvals", "id=?", arrayOf(id))
    }

    /**
     * 删除涉及某台设备的设备间请求（设备删除 / 解绑后）。
     *
     * @param deviceId 设备 id（发起方或目标方）
     */
    fun deleteMeshApprovalsOfDevice(deviceId: String) {
        writableDatabase.delete("mesh_approvals", "from_device=? OR target_device=?", arrayOf(deviceId, deviceId))
    }

    // ------------------------------------------------------------------ 定时任务

    /**
     * 读出每台设备最近一次的定时任务快照（协议 §7.9）。
     *
     * 任务的真身在 daemon 的库里，这里只是让 App 重启、电脑离线时仍能看到上次已知的列表。
     *
     * @return 设备 id → 该设备的任务（按任务 id 升序）；没有任务的设备没有这个 key
     */
    fun schedules(): Map<String, List<DeviceSchedule>> =
        readableDatabase.rawQuery(
            "SELECT device_id, id, title, agent, cwd, prompt, trigger, enabled, worker, " +
                "next_run, last_run, last_worker, last_error, mode, keep " +
                "FROM schedules ORDER BY device_id ASC, id ASC",
            null,
        ).use { c ->
            val grouped = LinkedHashMap<String, MutableList<DeviceSchedule>>()
            while (c.moveToNext()) {
                val deviceId = c.getString(0)
                // 触发方式存坏了（或不认识的 kind）就跳过这一行，界面不该显示改不了的任务
                val schedule = readSchedule(c, 1) ?: continue
                // 同一个 device_id 的行是挨着的（ORDER BY 保证），逐行追加就行
                grouped.getOrPut(deviceId) { mutableListOf() } += schedule
            }
            grouped
        }

    /**
     * 用一份 `schedule.list` 整体替换某台设备的任务 —— 设备推的永远是全量列表（协议 §7.9）。
     *
     * 整体替换而不是逐条 upsert：手机上删掉的任务因此不会残留（设备已经不认它了）。
     *
     * @param deviceId 设备 id
     * @param schedules 该设备的全部任务
     */
    fun replaceSchedules(deviceId: String, schedules: List<DeviceSchedule>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("schedules", "device_id=?", arrayOf(deviceId))
            for (schedule in schedules) {
                db.insertWithOnConflict(
                    "schedules", null,
                    scheduleValues(deviceId, schedule),
                    SQLiteDatabase.CONFLICT_REPLACE,
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * 把一条任务编成一行（不含 device_id 的部分由调用方补）。
     *
     * @param deviceId 设备 id
     * @param schedule 任务
     * @return 行内容
     */
    private fun scheduleValues(deviceId: String, schedule: DeviceSchedule): ContentValues = ContentValues().apply {
        put("device_id", deviceId)
        put("id", schedule.id)
        put("title", schedule.title)
        put("agent", schedule.agent)
        put("cwd", schedule.cwd)
        put("prompt", schedule.prompt)
        // 与协议的 trigger 对象同形，读回时走同一套解析
        put("trigger", AgentJson.stringify(AgentProtocol.encodeScheduleTrigger(schedule.trigger)))
        put("enabled", if (schedule.enabled) 1 else 0)
        put("worker", schedule.worker)
        // 协议取值就是库里存的值；解析时旧行 / 缺列都按 new / 3 兜底
        put("mode", when (schedule.mode) {
            ScheduleMode.NEW -> "new"
            ScheduleMode.SAME -> "same"
        })
        put("keep", schedule.keep)
        put("next_run", schedule.nextRun)
        put("last_run", schedule.lastRun)
        put("last_worker", schedule.lastWorker)
        put("last_error", schedule.lastError)
    }

    /**
     * 把游标当前行读成 [DeviceSchedule]。
     *
     * @param c 指向 schedules 查询结果的行
     * @param from 第一个字段（device_id 之后）的列下标
     * @return 任务；trigger 列损坏或是旧手机不认识的 kind 时返回 null（整条跳过）
     */
    private fun readSchedule(c: Cursor, from: Int): DeviceSchedule? {
        val triggerJson = c.stringOrNull(from + 5) ?: return null
        val trigger = AgentProtocol.parseScheduleTrigger(
            runCatching { AgentJson.parse(triggerJson) }.getOrNull(),
        ) ?: return null
        return DeviceSchedule(
            id = c.getString(from),
            title = c.getString(from + 1),
            agent = c.getString(from + 2),
            cwd = c.getString(from + 3),
            prompt = c.getString(from + 4),
            trigger = trigger,
            enabled = c.getLong(from + 6) != 0L,
            worker = c.stringOrNull(from + 7),
            nextRun = c.longOrNull(from + 8),
            lastRun = c.longOrNull(from + 9),
            lastWorker = c.stringOrNull(from + 10),
            lastError = c.stringOrNull(from + 11),
            // 旧行 / 旧手机没有 mode 列时按 new；不认识的取值同样按 new
            mode = when (c.stringOrNull(from + 12)) {
                "same" -> ScheduleMode.SAME
                else -> ScheduleMode.NEW
            },
            // 旧行升级时已被 ALTER TABLE 补成协议缺省 3
            keep = c.getInt(from + 13),
        )
    }

    // ------------------------------------------------------------------ 提问

    /**
     * 读出全部待回答的提问。
     *
     * @return 按到达时间升序
     */
    fun asks(): List<PendingAsk> =
        readableDatabase.rawQuery(
            "SELECT worker_id, request_id, questions, at_ms FROM asks ORDER BY at_ms ASC",
            null,
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(
                        PendingAsk(
                            workerId = c.getString(0),
                            requestId = c.getString(1),
                            questions = decodeQuestions(c.getString(2)),
                            at = c.getLong(3),
                        ),
                    )
                }
            }
        }

    /**
     * 写入/更新一条提问（重启后仍在，`worker.ask_resolved` 才删）。
     *
     * @param ask 待回答的提问
     */
    fun upsertAsk(ask: PendingAsk) {
        val values = ContentValues().apply {
            put("worker_id", ask.workerId)
            put("request_id", ask.requestId)
            put("questions", encodeQuestions(ask.questions))
            put("at_ms", ask.at)
        }
        writableDatabase.insertWithOnConflict("asks", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /**
     * 删除一条提问（已答或已取消）。
     *
     * @param workerId Worker id
     * @param requestId 提问 id
     */
    fun deleteAsk(workerId: String, requestId: String) {
        writableDatabase.delete("asks", "worker_id=? AND request_id=?", arrayOf(workerId, requestId))
    }

    /**
     * 删除某个 Worker 的全部提问。
     *
     * @param workerId Worker id
     */
    fun deleteAsksOfWorker(workerId: String) {
        writableDatabase.delete("asks", "worker_id=?", arrayOf(workerId))
    }

    // ---------------------------------------------------------------- 发件箱

    /**
     * 把一条待发明文消息写进发件箱（写帧时才加密）。
     *
     * @param id 发送序号
     * @param to 收件身份
     * @param msgJson 业务消息 JSON 明文
     * @param withBox 是否在 send 帧里带发送方 box 公钥
     */
    fun insertOutbox(id: Long, to: String, msgJson: String, withBox: Boolean) {
        val values = ContentValues().apply {
            put("id", id)
            put("to_id", to)
            put("msg", msgJson)
            put("with_box", if (withBox) 1 else 0)
        }
        writableDatabase.insertWithOnConflict("outbox", null, values, SQLiteDatabase.CONFLICT_IGNORE)
    }

    /**
     * 读出全部未确认的发送。
     *
     * @return 按 id 升序（relay 要求按 id 顺序重发）
     */
    fun pendingOutbox(): List<OutboxRow> =
        readableDatabase.rawQuery("SELECT id, to_id, msg, with_box FROM outbox ORDER BY id ASC", null).use { c ->
            buildList {
                while (c.moveToNext()) add(OutboxRow(c.getLong(0), c.getString(1), c.getString(2), c.getLong(3) != 0L))
            }
        }

    /**
     * 删除一条已确认（accepted / rejected）的发送。
     *
     * @param id 发送序号
     */
    fun deleteOutbox(id: Long) {
        writableDatabase.delete("outbox", "id=?", arrayOf(id.toString()))
    }

    /**
     * relay 记着的我方最大发送 id 超过本地计数（本地库被清过）时，把未确认发送按原顺序重新编号到
     * lastId 之后，并持久化新的发送计数（协议 §6.3 第 1 条）。
     *
     * 只改明文与 id，加密在写帧时按新 id 重做（AAD 里带序号）。
     *
     * @param lastId hello 里的 last_id
     * @param allocated 本地分配过的最大发送 id
     * @return 新的发送计数；无需重编号时返回 allocated
     */
    fun rebaseOutbox(lastId: Long, allocated: Long): Long {
        if (lastId <= allocated) return allocated
        val db = writableDatabase
        db.beginTransaction()
        try {
            val rows = pendingOutbox()
            db.delete("outbox", null, null)
            rows.forEachIndexed { i, row -> insertOutbox(lastId + 1 + i, row.to, row.msg, row.withBox) }
            val next = lastId + rows.size
            writeCounter(COUNTER_SEND_ID, next)
            db.setTransactionSuccessful()
            return next
        } finally {
            db.endTransaction()
        }
    }

    // ------------------------------------------------------------ JSON 列编解码

    /**
     * 把 DeviceInfo 编成 JSON（落 devices.info 列；名字与系统只存在于这里，relay 看不到）。
     *
     * @param info 设备详情
     * @return JSON 文本
     */
    private fun encodeDeviceInfo(info: DeviceInfo): String = AgentJson.stringify(
        mapOf(
            "name" to info.name,
            "os" to info.os,
            "arch" to info.arch,
            "hostname" to info.hostname,
            "daemon_version" to info.daemonVersion,
            "home" to info.home,
            "roots" to info.roots,
            "tags" to info.tags,
            "agents" to info.agents.map {
                mapOf(
                    "id" to it.id,
                    "name" to it.name,
                    "version" to it.version,
                    "icon" to it.icon,
                    "ready" to it.ready,
                    "note" to it.note,
                    // 能不能接入已有会话（协议 §7.2）：不存下来重启后「接入会话」入口就没了
                    "sessions" to it.sessions,
                )
            },
            // 与 device.info 同形，旧行读回时按缺省值处理（协议 §7.5）
            "policy" to AgentProtocol.encodeDevicePolicy(info.policy),
            "agent_overrides" to info.agentOverrides.map { AgentProtocol.encodeAgentOverride(it) },
            "image_input" to info.supportsImages,
        ),
    )

    /**
     * 把 devices.info 列解析回 DeviceInfo。
     *
     * @param json 列内容
     * @return 设备详情；内容损坏时返回 null
     */
    private fun decodeDeviceInfo(json: String): DeviceInfo? {
        val m = runCatching { AgentJson.parse(json) }.getOrNull() as? Map<String, Any?> ?: return null
        return DeviceInfo(
            name = m.str("name") ?: "",
            os = m.str("os") ?: "",
            arch = m.str("arch") ?: "",
            hostname = m.str("hostname") ?: "",
            daemonVersion = m.str("daemon_version") ?: "",
            home = m.str("home") ?: "",
            roots = m.arr("roots").orEmpty().mapNotNull { it as? String },
            tags = m.arr("tags").orEmpty().mapNotNull { it as? String },
            agents = m.arr("agents").orEmpty().mapNotNull { AgentProtocol.parseAgentInfo(it) },
            policy = AgentProtocol.parseDevicePolicy(m.obj("policy")),
            agentOverrides = m.arr("agent_overrides").orEmpty().mapNotNull { AgentProtocol.parseAgentOverride(it) },
            supportsImages = m.bool("image_input") ?: false,
        )
    }

    /**
     * 把 plan 分条编成 JSON 数组。
     *
     * @param entries 分条内容
     * @return JSON 文本；null 原样返回 null
     */
    private fun encodeEntries(entries: List<Pair<String, String>>?): String? {
        if (entries == null) return null
        return AgentJson.stringify(entries.map { mapOf("content" to it.first, "status" to it.second) })
    }

    /**
     * 把 plan 分条的 JSON 解析回列表。
     *
     * @param json 列内容
     * @return 分条内容；空/损坏时返回 null
     */
    private fun decodeEntries(json: String?): List<Pair<String, String>>? {
        if (json == null) return null
        return AgentProtocol.parsePlanEntries(runCatching { AgentJson.parse(json) }.getOrNull() as? List<Any?>)
    }

    /**
     * 把块的图片 blob id 列表编成 JSON 数组。
     *
     * @param images blob id
     * @return JSON 文本；空列表返回 null（列里就是 NULL）
     */
    private fun encodeImages(images: List<String>): String? {
        if (images.isEmpty()) return null
        return AgentJson.stringify(images)
    }

    /**
     * 把块的图片列解析回 blob id 列表。
     *
     * @param json 列内容
     * @return blob id；空/损坏时返回空列表
     */
    private fun decodeImages(json: String?): List<String> {
        if (json == null) return emptyList()
        return (runCatching { AgentJson.parse(json) }.getOrNull() as? List<Any?>)
            .orEmpty()
            .mapNotNull { it as? String }
    }

    /**
     * 把权限选项编成 JSON 数组。
     *
     * @param options 选项
     * @return JSON 文本
     */
    private fun encodeOptions(options: List<PermissionOption>): String = AgentJson.stringify(
        options.map { mapOf("option_id" to it.optionId, "name" to it.name, "kind" to it.kind) },
    )

    /**
     * 把权限选项 JSON 解析回列表。
     *
     * @param json 列内容
     * @return 选项列表；损坏时为空列表
     */
    private fun decodeOptions(json: String): List<PermissionOption> =
        (runCatching { AgentJson.parse(json) }.getOrNull() as? List<Any?>).orEmpty()
            .mapNotNull { AgentProtocol.parsePermissionOption(it) }

    /**
     * 把提问的题目编成 JSON 数组。
     *
     * @param questions 题目
     * @return JSON 文本
     */
    private fun encodeQuestions(questions: List<AskQuestion>): String = AgentJson.stringify(
        questions.map {
            mapOf(
                "id" to it.id,
                "question" to it.question,
                "options" to it.options.map { option ->
                    mapOf("label" to option.label, "description" to option.description)
                },
                "multi" to it.multi,
                "recommended" to it.recommended,
            )
        },
    )

    /**
     * 把 questions 列解析回题目列表。
     *
     * @param json 列内容
     * @return 题目列表；损坏时为空列表
     */
    private fun decodeQuestions(json: String): List<AskQuestion> =
        (runCatching { AgentJson.parse(json) }.getOrNull() as? List<Any?>).orEmpty()
            .mapNotNull { AgentProtocol.parseAskQuestion(it) }

    private companion object {
        const val DB_NAME = "nion_agent.db"

        /**
         * 库版本：5 → 6 加了定时任务表与 workers.schedule 列（协议 §7.9 / §7.2）；6 → 7 加 Worker 层级列（§7.10）；
         * 7 → 8 给定时任务加 mode / keep（§7.9）；8 → 9 给设备加手动排序列 sort。
         */
        const val VERSION = 9

        /**
         * workers 表的层级列（协议 §7.10），建表与升级共用一份。
         * pending_delete：用户删了、等设备回 worker.deleted 期间为 1（手机本地状态，不上协议）。
         */
        const val HIERARCHY_COLUMNS =
            "parent TEXT, parent_device TEXT, depth INTEGER NOT NULL DEFAULT 0, keep INTEGER NOT NULL DEFAULT 1, " +
                "sort INTEGER NOT NULL DEFAULT 0, archived_at INTEGER, pending_delete INTEGER NOT NULL DEFAULT 0"
        const val KEY_SERVER_URL = "server_url"
        /** 派生审批全局默认（协议 §7.10） */
        const val KEY_SPAWN_DEFAULT = "spawn_approval_default"
        /** 派生审批的设备覆盖 */
        const val KEY_SPAWN_OVERRIDES = "spawn_approval_overrides"
    }
}

/**
 * 读游标里的可空字符串列。
 *
 * @param index 列下标
 * @return 列值；SQL NULL 时返回 null
 */
private fun Cursor.stringOrNull(index: Int): String? = if (isNull(index)) null else getString(index)

/**
 * 读游标里的可空整型列。
 *
 * @param index 列下标
 * @return 列值；SQL NULL 时返回 null
 */
private fun Cursor.longOrNull(index: Int): Long? = if (isNull(index)) null else getLong(index)

/**
 * 已处理的最大 seq 在 inbox_state 里的 key —— 重连后用它跳过重复投递。
 */
internal const val COUNTER_MAX_SEQ = "max_seq"

/**
 * 已用过的最大发送 id 在 inbox_state 里的 key —— 保证发送序号只增不减。
 */
internal const val COUNTER_SEND_ID = "send_id"

/**
 * 上次签发设备名单的 issued_at 在 inbox_state 里的 key —— 重启后仍严格递增（协议 §7.6）。
 */
internal const val COUNTER_ROSTER_AT = "roster_at"
