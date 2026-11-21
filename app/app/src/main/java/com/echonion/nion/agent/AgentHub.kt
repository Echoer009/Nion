package com.echonion.nion.agent

import android.util.Log
import com.echonion.nion.NionApp
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/**
 * Super Agent 中枢 —— 连接 relay、收 Worker 消息、落本地库，是 [AgentHubApi] 的唯一实现。
 *
 * 线程模型：
 * - 所有落库/网络 IO 都在 [Dispatchers.IO] 上（公开的 suspend 方法统一 `withContext(IO)`）；
 * - WebSocket 回调线程只把文本帧丢进 [incoming] 队列，业务处理由单条协程按序消费，
 *   保证 deliver 的处理顺序与 seq 顺序一致。
 *
 * 连接时机（协议 §6）：配置存在 且（App 在前台 或 有活动 Worker 使前台服务在跑）。
 *
 * @param app 用于取前后台状态、数据库路径与 Context
 */
class AgentHub(private val app: NionApp) : AgentHubApi {

    /** 本地库（独立 nion_agent.db） */
    private val store = AgentStore(app)

    /** HTTP + WebSocket 共用的客户端 */
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        // pair/wait 是 ≤50 秒的长轮询，读超时留足余量
        .readTimeout(70, TimeUnit.SECONDS)
        .build()

    /** 中枢内部的所有后台工作 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _config = MutableStateFlow<HubConfig?>(null)
    override val config: StateFlow<HubConfig?> = _config.asStateFlow()

    private val _connection = MutableStateFlow(ConnState.UNCONFIGURED)
    override val connection: StateFlow<ConnState> = _connection.asStateFlow()

    private val _devices = MutableStateFlow<List<AgentDevice>>(emptyList())
    override val devices: StateFlow<List<AgentDevice>> = _devices.asStateFlow()

    private val _workers = MutableStateFlow<List<AgentWorker>>(emptyList())
    override val workers: StateFlow<List<AgentWorker>> = _workers.asStateFlow()

    private val _permissions = MutableStateFlow<List<PendingPermission>>(emptyList())
    override val permissions: StateFlow<List<PendingPermission>> = _permissions.asStateFlow()

    /** 伙伴派出的 Worker 汇报；没有订阅者时汇报留在库里，订阅开始后补发 */
    private val _reports = MutableSharedFlow<WorkerReport>(extraBufferCapacity = 32)
    override val reports: SharedFlow<WorkerReport> = _reports.asSharedFlow()

    /** 块表版本号：任何块变化都 +1，[blocks] 据此重读 */
    private val _blocksVersion = MutableStateFlow(0L)

    /** 配置修订号：同样内容重新 configure 也要重连（比如修好密钥后重试） */
    private val revision = MutableStateFlow(0L)

    /** 是否需要保持连接的另一半条件 —— 有活动 Worker（前台服务在跑） */
    private val serviceRunning = MutableStateFlow(false)

    /** WebSocket 文本帧队列，由单条协程按序消费 */
    private val incoming = Channel<String>(Channel.UNLIMITED)

    /** 发件箱的发送/确认互斥（发送、accepted、重连清理都动 awaitingAck 与 socket） */
    private val sendMutex = Mutex()

    /** 汇报补发的互斥，避免两个订阅同时补发同一批 */
    private val reportMutex = Mutex()

    /** 已发出但还没 accepted/rejected 的发送 id */
    private val awaitingAck = mutableSetOf<Long>()

    /** 当前 WebSocket（OkHttp 线程写入、协程读取） */
    @Volatile
    private var socket: WebSocket? = null

    /** 本次连接是否收到过 hello（用来判断要不要把退避计数清零） */
    @Volatile
    private var helloReceived = false

    /** 凭据被拒/被顶掉后停止重连，直到用户重新配置 */
    @Volatile
    private var blocked = false

    /** 投递确认器（从库里恢复已处理的最大 seq） */
    private var inbox = InboxTracker()

    /** 已用过的最大发送 id */
    private var sendSeq = 0L

    init {
        // 业务处理串行化：OkHttp 读线程只负责把帧塞进队列
        scope.launch {
            for (text in incoming) handleFrame(text)
        }
        // 连接主管：门控条件变化就重建连接（collectLatest 会先关掉旧连接）
        scope.launch {
            combine(_config, revision, app.foreground, serviceRunning) { cfg, rev, foreground, service ->
                Gate(config = cfg, running = cfg != null && (foreground || service), revision = rev)
            }
                .distinctUntilChanged()
                .collectLatest { gate ->
                    val cfg = gate.config
                    if (gate.running && cfg != null) connectLoop(cfg) else shutdownSocket()
                }
        }
        // 有订阅者了就把库里积压的汇报补发出去（"发出即清"的持久化语义）
        scope.launch {
            _reports.subscriptionCount.collect { count -> if (count > 0) flushReports() }
        }
        scope.launch { loadInitialState() }
    }

    /**
     * 从本地库恢复配置、设备、Worker、权限与序号，然后同步前台服务状态。
     */
    private suspend fun loadInitialState() = withContext(Dispatchers.IO) {
        inbox = InboxTracker(store.readCounter(COUNTER_MAX_SEQ))
        sendSeq = store.readCounter(COUNTER_SEND_ID)
        _devices.value = store.devices()
        _workers.value = store.workers()
        _permissions.value = store.permissions()
        _blocksVersion.update { it + 1 }
        syncService()
        // 配置最后写入：一旦写入门控就可能立刻建连接，之前必须让所有本地状态就位
        val cfg = store.readConfig()
        _config.value = cfg
        _connection.value = if (cfg == null) ConnState.UNCONFIGURED else ConnState.OFFLINE
    }

    // -------------------------------------------------------------- 连接管理

    /**
     * 连接门控条件。
     *
     * @property config 当前配置，null 表示没配过
     * @property running 是否应保持连接
     * @property revision 配置修订号，参与相等判断以触发重连
     */
    private data class Gate(val config: HubConfig?, val running: Boolean, val revision: Long)

    /**
     * 维持一条连接：断线按指数退避重连，遇到"不该重连"的关闭码就退出。
     * 只有被 collectLatest 取消（门控条件变化）时才会半途结束。
     *
     * @param cfg 本次使用的配置
     */
    private suspend fun connectLoop(cfg: HubConfig) {
        if (blocked) {
            _connection.value = ConnState.UNAUTHORIZED
            return
        }
        var attempt = 0
        while (currentCoroutineContext().isActive) {
            _connection.value = ConnState.CONNECTING
            helloReceived = false
            val closeCode = runSession(cfg)
            socket = null
            sendMutex.withLock { awaitingAck.clear() }
            // 连上过就说明不是"连不上"的问题，退避从头算
            if (helloReceived) attempt = 0
            when (closeCode) {
                AgentProtocol.CLOSE_UNAUTHORIZED -> {
                    blocked = true
                    _connection.value = ConnState.UNAUTHORIZED
                    Log.w(TAG, "relay 拒绝凭据（4401），停止重连")
                    return
                }
                AgentProtocol.CLOSE_DEVICE_REMOVED -> {
                    clearCredentials()
                    return
                }
                AgentProtocol.CLOSE_REPLACED -> {
                    blocked = true
                    _connection.value = ConnState.OFFLINE
                    Log.w(TAG, "同一身份有另一个连接（4409），不自动重连")
                    return
                }
                else -> {
                    _connection.value = ConnState.OFFLINE
                    delay(backoffMillis(attempt))
                    attempt++
                }
            }
        }
    }

    /**
     * 打开一次 WebSocket 会话，挂起到连接断开。
     *
     * @param cfg relay 配置
     * @return 关闭码；网络错误/连不上返回 [NETWORK_ERROR]
     */
    private suspend fun runSession(cfg: HubConfig): Int = suspendCancellableCoroutine { cont ->
        val request = Request.Builder()
            .url(wsUrl(cfg.relayUrl))
            .header("Authorization", "Bearer ${cfg.ownerSecret}")
            .build()
        val listener = object : WebSocketListener() {
            /**
             * 连接建立 —— 此时还没收到 hello，[ConnState] 仍是 CONNECTING。
             *
             * @param webSocket 新建的连接
             * @param response 握手响应
             */
            override fun onOpen(webSocket: WebSocket, response: Response) {
                socket = webSocket
            }

            /**
             * 收到文本帧：只入队，交给业务处理协程。
             *
             * @param webSocket 连接
             * @param text 帧文本
             */
            override fun onMessage(webSocket: WebSocket, text: String) {
                incoming.trySend(text)
            }

            /**
             * relay 发起关闭 —— 回应当前关闭码，随后 onClosed 会收到结果。
             *
             * @param webSocket 连接
             * @param code 关闭码
             * @param reason 关闭原因
             */
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            /**
             * 连接已关闭，唤醒 [runSession]。
             *
             * @param webSocket 连接
             * @param code 关闭码
             * @param reason 关闭原因
             */
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (cont.isActive) cont.resume(code)
            }

            /**
             * 网络层失败（含握手失败），按可重试处理。
             *
             * @param webSocket 连接
             * @param t 异常
             * @param response 握手阶段可能有响应（如 401）
             */
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "连接 relay 失败：${response?.code} ${t.javaClass.simpleName}: ${t.message}")
                if (cont.isActive) cont.resume(NETWORK_ERROR)
            }
        }
        val ws = http.newWebSocket(request, listener)
        cont.invokeOnCancellation { ws.cancel() }
    }

    /**
     * 主动断开当前连接（门控条件关闭时）。
     */
    private suspend fun shutdownSocket() {
        val ws = socket
        socket = null
        helloReceived = false
        sendMutex.withLock { awaitingAck.clear() }
        ws?.close(1000, "client closed")
        _connection.value = if (_config.value == null) ConnState.UNCONFIGURED else ConnState.OFFLINE
    }

    /**
     * 计算带抖动的指数退避（1s 起，上限 60s）。
     *
     * @param attempt 连续失败次数
     * @return 本次等待毫秒数
     */
    private fun backoffMillis(attempt: Int): Long {
        val base = (1_000L shl attempt.coerceAtMost(6)).coerceAtMost(60_000L)
        // ±20% 抖动：避免多端同时重连撞在一起
        return (base * (0.8 + Random.nextDouble() * 0.4)).toLong().coerceIn(500L, 60_000L)
    }

    /**
     * 把 http(s) 基址转成 ws(s) 地址。
     *
     * @param relayUrl 用户填的 relay 基址
     * @return `/v1/ws` 的 WebSocket URL
     */
    private fun wsUrl(relayUrl: String): String {
        val base = relayUrl.trimEnd('/')
        val wsBase = when {
            base.startsWith("https://") -> "wss://" + base.removePrefix("https://")
            base.startsWith("http://") -> "ws://" + base.removePrefix("http://")
            else -> base
        }
        return "$wsBase/v1/ws"
    }

    /**
     * 设备被 relay 吊销：清掉本地凭据并停止重连。
     */
    private suspend fun clearCredentials() {
        store.clearConfig()
        _config.value = null
        _connection.value = ConnState.UNCONFIGURED
        Log.w(TAG, "设备已被删除（4403），本地凭据已清除")
    }

    // -------------------------------------------------------------- 帧处理

    /**
     * 处理一条 relay 帧（单协程按序调用）。
     *
     * @param text 帧原文
     */
    private suspend fun handleFrame(text: String) {
        when (val frame = AgentProtocol.decodeServerFrame(text)) {
            is ServerFrame.Hello -> {
                helloReceived = true
                sendMutex.withLock {
                    awaitingAck.clear()
                    sendSeq = store.rebaseOutbox(frame.lastId, sendSeq)
                }
                _connection.value = ConnState.ONLINE
                // owner 的 hello 带设备列表，是 relay 侧的权威数据
                frame.devices?.let {
                    store.replaceDevices(it)
                    reloadDevices()
                }
                flushOutbox()
            }
            is ServerFrame.Accepted -> {
                sendMutex.withLock { awaitingAck.remove(frame.id) }
                store.deleteOutbox(frame.id)
                // 队列腾出空间，继续发剩下的
                flushOutbox()
            }
            is ServerFrame.Rejected -> {
                sendMutex.withLock { awaitingAck.remove(frame.id) }
                store.deleteOutbox(frame.id)
                Log.w(TAG, "发送被 relay 拒绝：id=${frame.id} ${frame.error}")
            }
            is ServerFrame.Deliver -> onDeliver(frame)
            is ServerFrame.Presence -> {
                store.setDeviceOnline(frame.device, frame.online, frame.at)
                reloadDevices()
            }
            null -> Log.d(TAG, "忽略无法解析的帧")
        }
    }

    /**
     * 处理一条投递：按 seq 去重，处理完再累计 ack。
     *
     * @param frame deliver 帧
     */
    private suspend fun onDeliver(frame: ServerFrame.Deliver) {
        if (!inbox.isNew(frame.seq)) {
            // 重复投递：不再处理，但要再 ack 一次，否则 relay 会一直重发
            sendAck(inbox.maxProcessed)
            return
        }
        handleMessage(frame.from, frame.msg)
        inbox.markProcessed(frame.seq)
        store.writeCounter(COUNTER_MAX_SEQ, inbox.maxProcessed)
        sendAck(inbox.maxProcessed)
    }

    /**
     * 回一条累计 ack。
     *
     * @param seq 已处理的最大 seq
     */
    private fun sendAck(seq: Long) {
        if (seq <= 0) return
        socket?.send(AgentProtocol.encodeAck(seq))
    }

    /**
     * 按业务消息类型分发（协议 §4.2）；未知 type 直接忽略。
     *
     * @param from 消息来源（device id）
     * @param msg 业务消息
     */
    private suspend fun handleMessage(from: String, msg: Map<String, Any?>) {
        when (msg.str("type")) {
            "device.info" -> {
                store.setDeviceInfo(from, AgentProtocol.parseDeviceInfoMsg(msg))
                reloadDevices()
            }
            "worker.state" -> handleWorkerState(from, msg)
            "worker.event" -> handleWorkerEvent(from, msg)
            "worker.permission" -> handleWorkerPermission(from, msg)
            "worker.permission_resolved" -> handlePermissionResolved(msg)
            else -> Log.d(TAG, "忽略未知消息类型：${msg.str("type")}")
        }
    }

    /**
     * 处理 worker.state：更新卡片；Router 派的 Worker 结算时留下一条待补发的汇报。
     *
     * @param from 消息来源设备
     * @param msg 业务消息
     */
    private suspend fun handleWorkerState(from: String, msg: Map<String, Any?>) {
        val workerId = msg.str("worker") ?: return
        val state = AgentProtocol.parseWorkerState(msg.str("state")) ?: return
        val at = msg.long("at") ?: System.currentTimeMillis()
        val prev = store.worker(workerId)
        if (prev == null) {
            // 手机重装后 daemon 仍在汇报：用 deliver 的 from 兜底建卡
            store.insertWorker(
                workerId = workerId,
                deviceId = from,
                agent = msg.str("agent") ?: "",
                cwd = msg.str("cwd") ?: "",
                title = msg.str("title") ?: workerId,
                state = state,
                origin = WorkerOrigin.USER,
                at = at,
            )
        } else {
            store.updateWorkerState(
                workerId = workerId,
                agent = msg.str("agent") ?: prev.agent,
                cwd = msg.str("cwd") ?: prev.cwd,
                title = msg.str("title") ?: prev.title,
                state = state,
                summary = msg.str("summary"),
                detail = msg.str("detail"),
                at = at,
            )
        }
        // 伙伴派的 Worker 结算（进入 idle/failed）→ 持久化一条汇报，等伙伴界面订阅时补发
        val origin = prev?.origin ?: WorkerOrigin.USER
        val settled = state == WorkerState.IDLE || state == WorkerState.FAILED
        if (origin == WorkerOrigin.ROUTER && settled && prev?.state != state) {
            store.markReportPending(workerId)
            if (_reports.subscriptionCount.value > 0) flushReports()
        }
        reloadWorkers()
    }

    /**
     * 处理 worker.event：按 (worker, n) 去重后对块做 set/append。
     *
     * @param from 消息来源设备
     * @param msg 业务消息
     */
    private suspend fun handleWorkerEvent(from: String, msg: Map<String, Any?>) {
        val event = AgentProtocol.parseBlockEvent(msg) ?: return
        if (!AgentProtocol.shouldApplyEvent(store.workerLastN(event.worker), event.n)) return
        // 未知 Worker（手机重装后 daemon 仍在汇报）也要立刻出现在列表里
        if (ensureWorker(from, event.worker)) reloadWorkers()
        val at = if (event.at > 0) event.at else System.currentTimeMillis()
        if (event.kind == "user") {
            // daemon 用它自己的 u<k> 回执这句话，删掉 send 时插入的本地乐观块，避免两条重复气泡
            store.deletePendingUserBlocks(event.worker, event.text)
        }
        val merged = AgentProtocol.applyBlockEvent(store.block(event.worker, event.block), event)
        store.upsertBlock(event.worker, merged, at)
        store.setWorkerLastN(event.worker, event.n)
        _blocksVersion.update { it + 1 }
    }

    /**
     * 处理 worker.permission：落库 + 弹系统通知。
     *
     * @param from 消息来源设备
     * @param msg 业务消息
     */
    private suspend fun handleWorkerPermission(from: String, msg: Map<String, Any?>) {
        val workerId = msg.str("worker") ?: return
        val requestId = msg.str("request_id") ?: return
        if (ensureWorker(from, workerId)) reloadWorkers()
        val permission = PendingPermission(
            workerId = workerId,
            requestId = requestId,
            title = msg.str("title") ?: "Agent 需要你拍板",
            detail = msg.str("detail"),
            options = msg.arr("options").orEmpty().mapNotNull { AgentProtocol.parsePermissionOption(it) },
            at = msg.long("at") ?: System.currentTimeMillis(),
        )
        store.upsertPermission(permission)
        reloadPermissions()
        AgentNotifications.showPermission(app, permission)
    }

    /**
     * 处理 worker.permission_resolved：删掉权限卡与通知。
     *
     * @param msg 业务消息
     */
    private suspend fun handlePermissionResolved(msg: Map<String, Any?>) {
        val workerId = msg.str("worker") ?: return
        val requestId = msg.str("request_id") ?: return
        store.deletePermission(workerId, requestId)
        reloadPermissions()
        AgentNotifications.cancelPermission(app, workerId, requestId)
    }

    /**
     * 保证本地有这张 Worker 卡（未知 Worker 的消息也要能落库）。
     *
     * @param deviceId 消息来源设备
     * @param workerId Worker id
     * @return true 表示刚补建了卡片，调用方需要刷新列表
     */
    private fun ensureWorker(deviceId: String, workerId: String): Boolean {
        if (store.worker(workerId) != null) return false
        val now = System.currentTimeMillis()
        store.insertWorker(
            workerId = workerId,
            deviceId = deviceId,
            agent = "",
            cwd = "",
            title = workerId,
            state = WorkerState.STARTING,
            origin = WorkerOrigin.USER,
            at = now,
        )
        return true
    }

    // ------------------------------------------------------------ 发件箱

    /**
     * 把一条业务消息写进发件箱并立刻尝试发送。
     *
     * @param to 收件身份
     * @param msg 业务消息
     * @return 分配到的发送 id
     */
    private suspend fun enqueue(to: String, msg: Map<String, Any?>): Long {
        // 与 hello 时的重编号互斥，保证分配的 id 不会落在 relay 已接受的范围内
        val id = sendMutex.withLock {
            val next = sendSeq + 1
            sendSeq = next
            store.writeCounter(COUNTER_SEND_ID, next)
            store.insertOutbox(next, to, AgentJson.stringify(msg))
            next
        }
        flushOutbox()
        return id
    }

    /**
     * 按 id 顺序把未确认的发送推给 relay（断线重连后同样走这里）。
     */
    private suspend fun flushOutbox() = sendMutex.withLock {
        val ws = socket ?: return@withLock
        for (row in store.pendingOutbox()) {
            if (row.id in awaitingAck) continue
            // send 返回 false 说明 OkHttp 的发送队列满了：剩下的等 accepted 腾出空间再发
            if (!ws.send(AgentProtocol.encodeSend(row.id, row.to, row.msg))) return@withLock
            awaitingAck.add(row.id)
        }
    }

    // ------------------------------------------------------------ 汇报补发

    /**
     * 把库里所有待补发的汇报推给订阅者，推一条清一条。
     */
    private suspend fun flushReports() = reportMutex.withLock {
        for (report in store.pendingReports()) {
            _reports.emit(report)
            store.clearReportPending(report.workerId)
        }
    }

    // ------------------------------------------------------------ 前台服务

    /**
     * 当前处于活动态的 Worker 数（前台服务据此常驻或退出）。
     *
     * @return STARTING/RUNNING/WAITING 的 Worker 数量
     */
    fun activeWorkerCount(): Int = _workers.value.count { it.state.keepsConnectionAlive }

    /**
     * 按活动 Worker 数启动/停止前台服务；服务在跑意味着"即使 App 退到后台也保持连接"。
     */
    private fun syncService() {
        val count = activeWorkerCount()
        serviceRunning.value = count > 0
        AgentConnectionService.sync(app, count)
    }

    // ------------------------------------------------------------ 状态刷新

    /** 重读设备表并广播。 */
    private fun reloadDevices() {
        _devices.value = store.devices()
    }

    /** 重读 Worker 表、广播，并同步前台服务。 */
    private fun reloadWorkers() {
        _workers.value = store.workers()
        syncService()
    }

    /** 重读权限表并广播。 */
    private fun reloadPermissions() {
        _permissions.value = store.permissions()
    }

    // ------------------------------------------------------------ 公开 API

    /**
     * 某个 Worker 的全部块，按 order 升序；块表一变就重新读。
     *
     * @param workerId Worker id
     * @return 块的只读数据流
     */
    override fun blocks(workerId: String): Flow<List<WorkerBlock>> =
        _blocksVersion.map { store.blocks(workerId) }.flowOn(Dispatchers.IO)

    /**
     * 保存配置并（重新）连接。
     *
     * @param relayUrl relay 基址，例如 https://echonion.org/agent
     * @param ownerSecret owner 密钥
     */
    override suspend fun configure(relayUrl: String, ownerSecret: String) = withContext(Dispatchers.IO) {
        val cfg = HubConfig(relayUrl.trim().trimEnd('/'), ownerSecret.trim())
        store.writeConfig(cfg)
        blocked = false
        _config.value = cfg
        revision.update { it + 1 }
    }

    /**
     * 用配对码批准一台新设备。
     *
     * @param code relay 显示的 8 位配对码
     * @return 成功时返回新设备，失败时带上给用户看的原因
     */
    override suspend fun claimPairCode(code: String): Result<AgentDevice> = withContext(Dispatchers.IO) {
        val cfg = _config.value ?: return@withContext Result.failure(IllegalStateException("还没配置 relay"))
        runCatching {
            val body = AgentJson.stringify(mapOf("code" to code))
            http.newCall(
                relayRequest(cfg, "/v1/pair/claim")
                    .post(body.toRequestBody(JSON))
                    .build(),
            ).execute().use { response ->
                if (!response.isSuccessful) error(pairErrorMessage(response.code))
                val root = runCatching {
                    AgentJson.parse(response.body?.string().orEmpty())
                }.getOrNull() as? Map<String, Any?> ?: error("relay 响应无法解析")
                val summary = AgentProtocol.parseDeviceSummary(root["device"]) ?: error("relay 响应缺少设备信息")
                store.upsertDevice(summary)
                reloadDevices()
                store.device(summary.id)
                    ?: AgentDevice(summary.id, summary.name, summary.os, summary.online, summary.lastSeen, summary.pairedAt, null)
            }
        }
    }

    /**
     * 删除设备（relay 侧吊销），本地连同其 Worker 一起删。
     *
     * @param deviceId 设备 id
     * @return 成功或失败原因
     */
    override suspend fun removeDevice(deviceId: String): Result<Unit> = withContext(Dispatchers.IO) {
        val cfg = _config.value ?: return@withContext Result.failure(IllegalStateException("还没配置 relay"))
        runCatching {
            http.newCall(relayRequest(cfg, "/v1/devices/$deviceId").delete().build()).execute().use { response ->
                // 404 说明 relay 上已经没有了，本地照样删
                if (!response.isSuccessful && response.code != 404) error("删除设备失败（HTTP ${response.code}）")
            }
            store.deleteDevice(deviceId)
            reloadDevices()
            reloadWorkers()
            reloadPermissions()
            _blocksVersion.update { it + 1 }
        }
    }

    /**
     * 在设备上开一个 Worker：本地先插一张 STARTING 卡，消息进发件箱（离线也能排队）。
     *
     * @param deviceId 目标设备
     * @param agent agent id
     * @param cwd 工作目录
     * @param title 卡片标题
     * @param prompt 首条 prompt
     * @param origin 用户手开还是伙伴派
     * @return 新 Worker id（`w_<uuid 去横线>`）
     */
    override suspend fun spawn(
        deviceId: String,
        agent: String,
        cwd: String,
        title: String,
        prompt: String,
        origin: WorkerOrigin,
    ): String = withContext(Dispatchers.IO) {
        val workerId = "w_" + UUID.randomUUID().toString().replace("-", "")
        val now = System.currentTimeMillis()
        store.insertWorker(workerId, deviceId, agent, cwd, title, WorkerState.STARTING, origin, now)
        enqueue(
            deviceId,
            mapOf(
                "type" to "worker.spawn",
                "worker" to workerId,
                "agent" to agent,
                "cwd" to cwd,
                "title" to title,
                "prompt" to prompt,
            ),
        )
        reloadWorkers()
        workerId
    }

    /**
     * 给 Worker 发一句话：先插一条本地乐观 user 块，再进发件箱。
     *
     * @param workerId Worker id
     * @param text 文本
     */
    override suspend fun send(workerId: String, text: String) = withContext(Dispatchers.IO) {
        val worker = store.worker(workerId) ?: return@withContext
        val sendId = enqueue(worker.deviceId, mapOf("type" to "worker.send", "worker" to workerId, "text" to text))
        // 块 id 用发送序号命名，daemon 回执 u<k> 到达时按文本删掉这条乐观块
        store.insertPendingUserBlock(workerId, "u_pending_$sendId", text, System.currentTimeMillis())
        _blocksVersion.update { it + 1 }
    }

    /**
     * 回答一次权限请求：删掉本地权限卡与通知，消息进发件箱。
     *
     * @param workerId Worker id
     * @param requestId 权限请求 id
     * @param optionId 选中的选项
     */
    override suspend fun decide(workerId: String, requestId: String, optionId: String) = withContext(Dispatchers.IO) {
        val worker = store.worker(workerId) ?: return@withContext
        enqueue(
            worker.deviceId,
            mapOf(
                "type" to "worker.decide",
                "worker" to workerId,
                "request_id" to requestId,
                "option_id" to optionId,
            ),
        )
        store.deletePermission(workerId, requestId)
        reloadPermissions()
        AgentNotifications.cancelPermission(app, workerId, requestId)
    }

    /**
     * 取消当前这一轮（Worker 保留）。
     *
     * @param workerId Worker id
     */
    override suspend fun cancel(workerId: String) {
        withContext(Dispatchers.IO) {
            val worker = store.worker(workerId) ?: return@withContext
            enqueue(worker.deviceId, mapOf("type" to "worker.cancel", "worker" to workerId))
        }
    }

    /**
     * 结束 Worker：本地先标 STOPPED 并清掉它的权限卡，消息进发件箱。
     *
     * @param workerId Worker id
     */
    override suspend fun stop(workerId: String) = withContext(Dispatchers.IO) {
        val worker = store.worker(workerId) ?: return@withContext
        enqueue(worker.deviceId, mapOf("type" to "worker.stop", "worker" to workerId))
        store.updateWorkerState(
            workerId = workerId,
            agent = worker.agent,
            cwd = worker.cwd,
            title = worker.title,
            state = WorkerState.STOPPED,
            summary = worker.summary,
            detail = worker.detail,
            at = System.currentTimeMillis(),
        )
        store.deletePermissionsOfWorker(workerId)
        reloadWorkers()
        reloadPermissions()
    }

    /**
     * 从列表里删掉一个已结束的 Worker 及其块（只删本地，不打扰 daemon）。
     *
     * @param workerId Worker id
     */
    override suspend fun forget(workerId: String) = withContext(Dispatchers.IO) {
        store.deleteWorker(workerId)
        reloadWorkers()
        reloadPermissions()
        _blocksVersion.update { it + 1 }
    }

    /**
     * 构造带 owner 凭据的 relay HTTP 请求。
     *
     * @param cfg 当前配置
     * @param path 以 `/v1` 开头的路径
     * @return 请求构造器
     */
    private fun relayRequest(cfg: HubConfig, path: String): Request.Builder =
        Request.Builder().url(cfg.relayUrl + path).header("Authorization", "Bearer ${cfg.ownerSecret}")

    /**
     * 配对失败时给用户看的原因。
     *
     * @param status HTTP 状态码
     * @return 中文提示
     */
    private fun pairErrorMessage(status: Int): String = when (status) {
        401 -> "owner 密钥不对"
        404 -> "配对码不存在"
        410 -> "配对码已过期"
        else -> "配对失败（HTTP $status）"
    }

    private companion object {
        const val TAG = "AgentHub"

        /** runSession 的返回值：网络错误/连不上（非 WebSocket 关闭码） */
        const val NETWORK_ERROR = -1

        /** JSON 请求体的 Content-Type */
        val JSON = "application/json; charset=utf-8".toMediaType()
    }
}

/**
 * Worker 是否处于需要保持连接的"活动"态 —— 前台服务的启停条件（协议 §6）。
 */
internal val WorkerState.keepsConnectionAlive: Boolean
    get() = this == WorkerState.STARTING || this == WorkerState.RUNNING || this == WorkerState.WAITING
