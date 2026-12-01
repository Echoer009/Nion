package com.echonion.nion.agent

import android.os.Build
import android.util.Log
import com.echonion.nion.NionApp
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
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
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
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
 * 身份：首次构造时在后台用 [AgentIdentityStore] 生成/解出身份（Keystore 包裹），
 * 之后的 HTTP 认证头、WS 握手、端到端加密都用它。
 *
 * 连接时机（协议 §6）：App 在前台，或有 Worker 处于 starting/running/waiting（前台服务在跑）。
 *
 * @param app 用于取前后台状态、数据库路径与 Context
 */
class AgentHub(private val app: NionApp) : AgentHubApi {

    /** 本地库（独立 nion_agent.db） */
    private val store = AgentStore(app)

    /** 身份种子（Keystore 包裹的本地存储） */
    private val identityStore = AgentIdentityStore(app)

    /**
     * HTTP + WebSocket 共用的客户端。
     * OkHttp 在 WebSocket 升级后会清掉读超时，静默断掉的 TCP（NAT 重置、切网）永远等不到 onFailure；
     * 每 25 秒发一次 ping，收不到 pong 就判定断开，交给 connectLoop 重连（protocol §6：60 秒无帧视为断开）。
     */
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    /** 中枢内部的所有后台工作 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 本机身份；解出后完成，所有签名与加密都等它 */
    private val identityReady = CompletableDeferred<AgentCrypto.Identity>()

    /** 本地库与服务器地址都就绪后才开始建连接，避免用默认地址抢先连一次 */
    private val initialized = CompletableDeferred<Unit>()

    private val _identity = MutableStateFlow(AgentIdentity(""))
    override val identity: StateFlow<AgentIdentity> = _identity.asStateFlow()

    private val _serverUrl = MutableStateFlow(DEFAULT_SERVER_URL)
    override val serverUrl: StateFlow<String> = _serverUrl.asStateFlow()

    private val _connection = MutableStateFlow(ConnState.CONNECTING)
    override val connection: StateFlow<ConnState> = _connection.asStateFlow()

    private val _devices = MutableStateFlow<List<AgentDevice>>(emptyList())
    override val devices: StateFlow<List<AgentDevice>> = _devices.asStateFlow()

    private val _workers = MutableStateFlow<List<AgentWorker>>(emptyList())
    override val workers: StateFlow<List<AgentWorker>> = _workers.asStateFlow()

    /** 派生审批全局默认与设备覆盖（协议 §7.10），只存手机，合成后随 mesh.policy.set 下发 */
    private val _spawnDefault = MutableStateFlow(SpawnApproval.NEVER)
    override val spawnApprovalDefault: StateFlow<SpawnApproval> = _spawnDefault.asStateFlow()
    private val _spawnOverrides = MutableStateFlow<Map<String, SpawnApproval>>(emptyMap())
    override val spawnApprovalOverrides: StateFlow<Map<String, SpawnApproval>> = _spawnOverrides.asStateFlow()

    /** 每台设备最近一次的定时任务（协议 §7.9），设备推一份就整体替换该设备的列表 */
    private val _schedules = MutableStateFlow<Map<String, List<DeviceSchedule>>>(emptyMap())
    override val schedules: StateFlow<Map<String, List<DeviceSchedule>>> = _schedules.asStateFlow()

    private val _permissions = MutableStateFlow<List<PendingPermission>>(emptyList())
    override val permissions: StateFlow<List<PendingPermission>> = _permissions.asStateFlow()

    private val _asks = MutableStateFlow<List<PendingAsk>>(emptyList())
    override val asks: StateFlow<List<PendingAsk>> = _asks.asStateFlow()

    /** 设备间请求与设置确认；只在内存里（重启即失效，协议 §7.6） */
    private val _meshApprovals = MutableStateFlow<List<MeshApproval>>(emptyList())
    override val meshApprovals: StateFlow<List<MeshApproval>> = _meshApprovals.asStateFlow()

    /** 等用户拍板的设置请求：审批 id → 结果（[confirmForDevice] 挂起在它上面） */
    private val meshApprovalWaiters = ConcurrentHashMap<String, CompletableDeferred<MeshDecision>>()

    /** 点过「本次会话都允许」的 (发起设备, 发起方 Worker)，那个 Worker 结束即移除（协议 §7.6） */
    private val meshSessionAllowed = ConcurrentHashMap.newKeySet<Pair<String, String>>()

    /** 上次签发名单的 issued_at，保证每份新名单都更大（协议 §7.6） */
    private var rosterIssuedAt = 0L

    /** 伙伴派出的 Worker 汇报；没有订阅者时汇报留在库里，订阅开始后补发 */
    private val _reports = MutableSharedFlow<WorkerReport>(extraBufferCapacity = 32)
    override val reports: SharedFlow<WorkerReport> = _reports.asSharedFlow()

    private val _loginAvailable = MutableStateFlow(false)
    override val loginAvailable: StateFlow<Boolean> = _loginAvailable.asStateFlow()

    private val _account = MutableStateFlow<AgentAccount?>(null)
    override val account: StateFlow<AgentAccount?> = _account.asStateFlow()

    private val _teams = MutableStateFlow<List<AgentTeam>>(emptyList())
    override val teams: StateFlow<List<AgentTeam>> = _teams.asStateFlow()

    /** 块表版本号：任何块变化都 +1，[blocks] 据此重读 */
    private val _blocksVersion = MutableStateFlow(0L)

    /** 连接修订号：换服务器等需要强制重连时 +1 */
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

    /**
     * 等设备回应的 fs / shell 请求：req → 结果消息。
     * 投递消费协程负责完成；等待方超时或取消时移除，之后迟到的结果按未知 req 丢弃。
     */
    private val pendingReplies = ConcurrentHashMap<String, CompletableDeferred<Map<String, Any?>>>()

    /** 当前 WebSocket（OkHttp 线程写入、协程读取） */
    @Volatile
    private var socket: WebSocket? = null

    /** 本次连接是否收到过 hello（用来判断要不要把退避计数清零） */
    @Volatile
    private var helloReceived = false

    /** 投递确认器（从库里恢复已处理的最大 seq） */
    private var inbox = InboxTracker()

    /** 已用过的最大发送 id */
    private var sendSeq = 0L

    init {
        // 身份 → 本地库 → 才开始建连接；网络探测（health / me）不挡连接
        scope.launch {
            val key = identityStore.identity()
            identityReady.complete(key)
            _identity.value = AgentIdentity(key.id)
            loadInitialState()
            initialized.complete(Unit)
            refreshHealth()
            refreshAccount()
        }
        // 业务处理串行化：OkHttp 读线程只负责把帧塞进队列
        scope.launch {
            for (text in incoming) handleFrame(text)
        }
        // 连接主管：门控条件变化就重建连接（collectLatest 会先关掉旧连接）
        scope.launch {
            initialized.await()
            combine(app.foreground, serviceRunning, revision) { foreground, service, rev ->
                Gate(running = foreground || service, revision = rev)
            }
                .distinctUntilChanged()
                .collectLatest { gate -> if (gate.running) connectLoop() else shutdownSocket() }
        }
        // 有订阅者了就把库里积压的汇报补发出去（"发出即清"的持久化语义）
        scope.launch {
            _reports.subscriptionCount.collect { count -> if (count > 0) flushReports() }
        }
    }

    /**
     * 从本地库恢复服务器地址、设备、Worker、权限、提问与序号，然后同步前台服务状态。
     */
    private suspend fun loadInitialState() = withContext(Dispatchers.IO) {
        inbox = InboxTracker(store.readCounter(COUNTER_MAX_SEQ))
        sendSeq = store.readCounter(COUNTER_SEND_ID)
        rosterIssuedAt = store.readCounter(COUNTER_ROSTER_AT)
        _serverUrl.value = store.readServerUrl()
        _spawnDefault.value = store.readSpawnApprovalDefault()
        _spawnOverrides.value = store.readSpawnApprovalOverrides()
        _devices.value = store.devices()
        _workers.value = store.workers()
        _schedules.value = store.schedules()
        _permissions.value = store.permissions()
        _asks.value = store.asks()
        // 设备端等审批最多 10 分钟，超时按拒绝（协议 §7.6）：更早的卡片已经没人在等，删掉不再显示
        val (alive, expired) = store.meshApprovals().partition { it.at > System.currentTimeMillis() - MESH_APPROVAL_WAIT_MS }
        expired.forEach { store.deleteMeshApproval(it.id) }
        _meshApprovals.value = alive
        _blocksVersion.update { it + 1 }
        syncService()
    }

    // -------------------------------------------------------------- 连接管理

    /**
     * 连接门控条件。
     *
     * @property running 是否应保持连接
     * @property revision 修订号，参与相等判断以触发重连
     */
    private data class Gate(val running: Boolean, val revision: Long)

    /**
     * 维持一条连接：断线按指数退避重连，遇到"不该重连"的关闭码就退出。
     * 只有被 collectLatest 取消（门控条件变化）时才会半途结束。
     */
    private suspend fun connectLoop() {
        var attempt = 0
        while (currentCoroutineContext().isActive) {
            _connection.value = ConnState.CONNECTING
            helloReceived = false
            // 地址填错/底层异常都不能让重连循环整个死掉
            val closeCode = runCatching { runSession() }.getOrElse { e ->
                Log.w(TAG, "本次连接异常：${e.javaClass.simpleName}: ${e.message}")
                NETWORK_ERROR
            }
            socket = null
            sendMutex.withLock { awaitingAck.clear() }
            // 连上过就说明不是"连不上"的问题，退避从头算
            if (helloReceived) attempt = 0
            when (closeCode) {
                AgentProtocol.CLOSE_REPLACED -> {
                    _connection.value = ConnState.OFFLINE
                    Log.w(TAG, "同一身份有另一个连接（4409），不自动重连")
                    return
                }
                UNAUTHORIZED -> {
                    _connection.value = ConnState.UNAUTHORIZED
                    delay(backoffMillis(attempt))
                }
                else -> {
                    _connection.value = ConnState.OFFLINE
                    delay(backoffMillis(attempt))
                }
            }
            attempt++
        }
    }

    /**
     * 打开一次会话：先登记 box 公钥（`PUT /v2/me`），再用签名握手升级 WebSocket，挂起到断开。
     *
     * @return 关闭码；网络错误返回 [NETWORK_ERROR]，认证被拒返回 [UNAUTHORIZED]
     */
    private suspend fun runSession(): Int {
        val key = identityReady.await()
        val registered = try {
            call("PUT", "/v2/me", AgentJson.stringify(mapOf("box_pub" to key.boxPub, "box_sig" to key.boxSig)))
        } catch (e: IOException) {
            Log.w(TAG, "登记 box 公钥失败：${e.javaClass.simpleName}")
            return NETWORK_ERROR
        }
        when {
            registered.code == 401 -> {
                Log.w(TAG, "relay 拒绝签名（${errorCode(registered.body)}）")
                return UNAUTHORIZED
            }
            registered.code !in 200..299 -> {
                Log.w(TAG, "登记 box 公钥失败：HTTP ${registered.code}")
                return NETWORK_ERROR
            }
        }
        restoreAccount(registered.body)
        return suspendCancellableCoroutine { cont ->
            val ts = System.currentTimeMillis()
            val builder = Request.Builder().url(wsUrl())
            key.headers("GET", "/v2/ws", ts, ByteArray(0)).forEach { (name, value) -> builder.header(name, value) }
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
                 * relay 发起关闭 —— 回应 1000，随后 onClosed 会收到结果。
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
                 * 网络层失败（含握手失败）；握手 401 视为签名被拒。
                 *
                 * @param webSocket 连接
                 * @param t 异常
                 * @param response 握手阶段可能有响应
                 */
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    Log.w(TAG, "连接 relay 失败：${response?.code} ${t.javaClass.simpleName}: ${t.message}")
                    if (cont.isActive) cont.resume(if (response?.code == 401) UNAUTHORIZED else NETWORK_ERROR)
                }
            }
            val ws = http.newWebSocket(builder.build(), listener)
            cont.invokeOnCancellation { ws.cancel() }
        }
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
        _connection.value = ConnState.OFFLINE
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
     * 把服务器基址转成 `/v2/ws` 的 WebSocket 地址。
     *
     * @return WebSocket URL
     */
    private fun wsUrl(): String {
        val base = _serverUrl.value.trimEnd('/')
        val wsBase = when {
            base.startsWith("https://") -> "wss://" + base.removePrefix("https://")
            base.startsWith("http://") -> "ws://" + base.removePrefix("http://")
            else -> base
        }
        return "$wsBase/v2/ws"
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
                // user 的 hello 带设备列表，是 relay 侧的权威绑定关系
                frame.devices?.let { reconcileDevices(it) }
                // 连上 relay 后对每台设备补发一次当前名单（协议 §7.6）
                issueRoster()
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
            is ServerFrame.Gap -> {
                Log.w(TAG, "relay 队列溢出，丢了 ${frame.dropped} 条（seq=${frame.seq}）")
                advanceInbox(frame.seq)
            }
            is ServerFrame.Presence -> {
                store.setDeviceOnline(frame.device, frame.online, frame.at)
                reloadDevices()
            }
            null -> Log.d(TAG, "忽略无法解析的帧")
        }
    }

    /**
     * 用本地信任的公钥重新核对 relay 给的设备列表：
     * - relay 里没有的设备已解绑，连同 Worker 一起删掉；
     * - sign 公钥与配对时不同、或 box 换了且背书验不过 → 当作没有这台设备（relay 掉包）。
     *
     * @param list `hello.devices`
     */
    private suspend fun reconcileDevices(list: List<DeviceSummary>) {
        val remote = list.associateBy { it.id }
        for (local in store.devices()) {
            val summary = remote[local.id]
            if (summary == null) {
                store.deleteDevice(local.id)
                forgetMeshDevice(local.id)
                continue
            }
            if (summary.signPub != local.signPub) {
                Log.w(TAG, "relay 给的 sign 公钥与配对时不符，忽略设备 ${local.id}")
                continue
            }
            when {
                summary.boxPub == local.boxPub -> store.setDeviceOnline(local.id, summary.online, summary.lastSeen)
                AgentCrypto.verifyBoxSig(local.signPub, summary.boxPub, summary.boxSig) -> store.upsertDevice(summary)
                else -> Log.w(TAG, "box 背书验不过，忽略设备 ${local.id}")
            }
        }
        reloadDevices()
        reloadWorkers()
    }

    /**
     * 处理一条投递：按 seq 去重 → 解密 → 分发 → 累计 ack。
     *
     * 解密失败（改投、换钥、不认识发送方）直接 ack 丢弃，不重试。
     *
     * @param frame deliver 帧
     */
    private suspend fun onDeliver(frame: ServerFrame.Deliver) {
        if (!inbox.isNew(frame.seq)) {
            // 重复投递：不再处理，但要再 ack 一次，否则 relay 会一直重发
            sendAck(inbox.maxProcessed)
            return
        }
        val device = store.device(frame.from)
        val plain = device?.let {
            identityReady.await().session(it.id, it.boxPub).open(frame.id, frame.ciphertext)
        }
        if (plain == null) {
            Log.w(TAG, "投递解密失败，丢弃 seq=${frame.seq} from=${frame.from}")
            advanceInbox(frame.seq)
            return
        }
        val msg = runCatching {
            AgentJson.parse(plain.decodeToString()) as? Map<String, Any?>
        }.getOrNull()
        if (msg == null) {
            Log.w(TAG, "业务消息不是 JSON 对象，丢弃 seq=${frame.seq}")
            advanceInbox(frame.seq)
            return
        }
        handleMessage(frame.from, msg)
        advanceInbox(frame.seq)
    }

    /**
     * 登记已处理的 seq 并回一条累计 ack。
     *
     * @param seq 刚处理完的投递序号
     */
    private fun advanceInbox(seq: Long) {
        inbox.markProcessed(seq)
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
     * 按业务消息类型分发（协议 §7）；未知 type 直接忽略。
     *
     * @param from 消息来源（device id）
     * @param msg 业务消息
     */
    private suspend fun handleMessage(from: String, msg: Map<String, Any?>) {
        when (msg.str("type")) {
            "device.info" -> {
                val previous = store.device(from)?.info
                val message = AgentProtocol.parseDeviceInfoMsg(msg)
                store.setDeviceInfo(from, message)
                reloadDevices()
                // 改名 / 换系统要重签名单，设备才知道该用哪个名字（协议 §7.6）
                if (previous?.name != message.name || previous?.os != message.os) issueRoster()
                // 设备上的派生审批与手机合成的生效值不一致（新配对默认 never、手机改过全局等）→ 补发一次
                val spawn = _spawnOverrides.value[from] ?: _spawnDefault.value
                if (message.info.policy.spawn != spawn) pushSpawnApproval(from)
            }
            "worker.state" -> handleWorkerState(from, msg)
            "worker.deleted" -> handleWorkerDeleted(msg)
            "worker.event" -> handleWorkerEvent(from, msg)
            "worker.permission" -> handleWorkerPermission(from, msg)
            "worker.permission_resolved" -> handlePermissionResolved(msg)
            "worker.ask" -> handleAsk(from, msg)
            "worker.ask_resolved" -> handleAskResolved(msg)
            "mesh.approval" -> handleMeshApproval(from, msg)
            // 确认卡片可能要等用户很久，不能占住投递消费协程（它还要 ack 后续投递）
            "settings.request" -> scope.launch { handleSettingsRequest(from, msg) }
            // 定时任务列表：带 req 时是某个请求的回应，不带时是设备触发后的整体推送（协议 §7.9）
            "schedule.list" -> handleScheduleList(from, msg)
            "fs.list_result", "fs.read_result", "fs.write_result", "shell.exec_result",
            "session.list_result", "op.error" -> completePendingReply(msg)
            else -> Log.d(TAG, "忽略未知消息类型：${msg.str("type")}")
        }
    }

    /**
     * 把一条 fs / shell / session 结果交给正在等待的调用方；未知 req（已超时丢弃）直接忽略。
     *
     * @param msg 结果业务消息
     */
    private fun completePendingReply(msg: Map<String, Any?>) {
        val req = msg.str("req") ?: return
        pendingReplies.remove(req)?.complete(msg)
    }

    /**
     * 处理 `schedule.list`（协议 §7.9）：先整体替换这台设备的任务快照，再交给等 `req` 的调用方。
     *
     * 设备每次触发后都会推一份不带 `req` 的列表，所以这里不能只处理"有等待者"的情况 ——
     * 那份推送是手机唯一的更新来源（电脑那边改了 `last_run` / `last_error` 也靠它同步）。
     *
     * @param from 消息来源设备
     * @param msg 业务消息
     */
    private suspend fun handleScheduleList(from: String, msg: Map<String, Any?>) {
        store.replaceSchedules(from, AgentProtocol.parseScheduleList(msg))
        reloadSchedules()
        // 带 req 说明是 set / delete / run 的回应，唤醒等它的协程
        completePendingReply(msg)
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
        // 用户已删、等设备回执期间，迟到的 worker.state 不能让它复活
        if (store.isPendingDelete(workerId)) return
        val at = msg.long("at") ?: System.currentTimeMillis()
        val prev = store.worker(workerId)
        // 经 agent.ask 开的 Worker 会带 origin，手机据此标注来源（协议 §7.2）
        val requestedBy = AgentProtocol.parseWorkerRequester(msg.obj("origin"))
        // 定时任务每次触发新开的 Worker 会带 schedule，手机据此标注「定时」
        val schedule = msg.str("schedule")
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
                requestedBy = requestedBy,
                schedule = schedule,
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
                requestedBy = requestedBy,
                schedule = schedule,
            )
        }
        // 层级、排序、归档字段 daemon 每次都带全，直接覆盖（协议 §7.10）
        store.updateWorkerHierarchy(workerId, AgentProtocol.parseWorkerHierarchy(msg))
        // 发起方 Worker 归档了，它的「本次会话都允许」随即失效（协议 §7.6）
        if (state == WorkerState.ARCHIVED) dropMeshSessionAllowance(prev?.deviceId ?: from, workerId)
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
            store.deletePendingUserBlocks(event.worker, event.text, event.images)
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
     * 处理 worker.ask：落库（重启后还在）+ 弹「等你回答」通知。
     *
     * @param from 消息来源设备
     * @param msg 业务消息
     */
    private suspend fun handleAsk(from: String, msg: Map<String, Any?>) {
        val workerId = msg.str("worker") ?: return
        val requestId = msg.str("request_id") ?: return
        if (ensureWorker(from, workerId)) reloadWorkers()
        val ask = PendingAsk(
            workerId = workerId,
            requestId = requestId,
            questions = msg.arr("questions").orEmpty().mapNotNull { AgentProtocol.parseAskQuestion(it) },
            at = msg.long("at") ?: System.currentTimeMillis(),
        )
        store.upsertAsk(ask)
        reloadAsks()
        AgentNotifications.showAsk(app, ask)
    }

    /**
     * 处理 worker.ask_resolved：收起提问并撤掉通知。
     *
     * @param msg 业务消息
     */
    private suspend fun handleAskResolved(msg: Map<String, Any?>) {
        val workerId = msg.str("worker") ?: return
        val requestId = msg.str("request_id") ?: return
        store.deleteAsk(workerId, requestId)
        reloadAsks()
        AgentNotifications.cancelAsk(app, workerId, requestId)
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
        store.insertWorker(
            workerId = workerId,
            deviceId = deviceId,
            agent = "",
            cwd = "",
            title = workerId,
            state = WorkerState.STARTING,
            origin = WorkerOrigin.USER,
            at = System.currentTimeMillis(),
        )
        return true
    }

    // -------------------------------------------------------- 设备之间（§7.6）

    /**
     * 设备名：优先 `device.info` 里的名字，还没上报时用 id。
     *
     * @param deviceId 设备 id
     * @return 展示用名字
     */
    private fun deviceName(deviceId: String): String = store.device(deviceId)?.info?.name ?: deviceId

    /**
     * 处理 `mesh.approval`：那个发起方 Worker 有会话级放行就直接回 allow，否则落一张审批卡并发通知。
     *
     * @param target 要执行操作的设备（deliver 的 from）
     * @param msg 业务消息
     */
    private suspend fun handleMeshApproval(target: String, msg: Map<String, Any?>) {
        val parsed = AgentProtocol.parseMeshApproval(msg) ?: return
        // 发起设备已被删除：这张审批没有任何人能执行，丢掉（协议 §7.6）
        if (store.device(parsed.from) == null) return
        if (parsed.from to parsed.via.worker in meshSessionAllowed) {
            enqueue(target, AgentProtocol.encodeMeshApprovalDecide(parsed.approval, allow = true))
            return
        }
        val approval = MeshApproval(
            id = parsed.approval,
            kind = MeshApprovalKind.DEVICE_OP,
            fromDeviceId = parsed.from,
            targetDeviceId = target,
            via = parsed.via,
            title = AgentProtocol.meshApprovalTitle(
                deviceName(parsed.from),
                parsed.via,
                deviceName(target),
                parsed.op,
            ),
            detail = AgentProtocol.meshApprovalDetail(parsed.op),
            at = if (parsed.at > 0) parsed.at else System.currentTimeMillis(),
        )
        store.upsertMeshApproval(approval)
        _meshApprovals.update { it + approval }
        AgentNotifications.showMeshApproval(app, approval)
    }

    /**
     * 执行设备上的 agent 发来的设置请求（协议 §7.6），把结果原样回 `settings.result`。
     *
     * @param from 发起请求的设备
     * @param msg 业务消息
     */
    private suspend fun handleSettingsRequest(from: String, msg: Map<String, Any?>) {
        val request = AgentProtocol.parseSettingsRequest(from, msg) ?: return
        val result = AgentHubRegistry.settingsHandler(
            DeviceSettingsRequest(
                deviceId = from,
                via = request.via,
                action = request.action,
                id = request.id,
                value = request.value,
                reason = request.reason,
            ),
        )
        enqueue(from, AgentProtocol.encodeSettingsResult(request.req, AgentJson.parse(result.toString())))
    }

    /**
     * 清掉涉及某台设备的审批与它的 Worker 的会话级放行（设备删除 / 解绑后，协议 §7.6）。
     *
     * @param deviceId 被删除的设备
     */
    private fun forgetMeshDevice(deviceId: String) {
        meshSessionAllowed.removeIf { it.first == deviceId }
        store.deleteMeshApprovalsOfDevice(deviceId)
        val dropped = _meshApprovals.value.filter {
            it.fromDeviceId == deviceId || it.targetDeviceId == deviceId
        }
        if (dropped.isEmpty()) return
        _meshApprovals.update { list ->
            list.filterNot { it.fromDeviceId == deviceId || it.targetDeviceId == deviceId }
        }
        for (approval in dropped) {
            AgentNotifications.cancelMeshApproval(app, approval.id)
            // 设置请求还挂着的，按拒绝结算，别让它永远等着
            meshApprovalWaiters.remove(approval.id)?.complete(MeshDecision.DENY)
        }
    }

    /**
     * 丢掉某个发起方 Worker 的会话级放行（它停止了或被忘了，协议 §7.6）。
     *
     * @param deviceId 发起方所在设备
     * @param workerId 发起方 Worker id
     */
    private fun dropMeshSessionAllowance(deviceId: String, workerId: String) {
        meshSessionAllowed.remove(deviceId to workerId)
    }

    /**
     * 按当前已配对设备重签一份名单并发给每台设备（协议 §7.6）：配对成功、删除设备、改名后与每次连上 relay 后调用。
     *
     * 设备名 / 系统取自 `device.info`，还没上报时名字回退成 id、系统为空串。
     */
    private suspend fun issueRoster() {
        val paired = store.devices()
        if (paired.isEmpty()) return
        val key = identityReady.await()
        val boxSigs = store.deviceBoxSigs()
        val issuedAt = maxOf(System.currentTimeMillis(), rosterIssuedAt + 1)
        rosterIssuedAt = issuedAt
        store.writeCounter(COUNTER_ROSTER_AT, issuedAt)
        val roster = AgentCrypto.signRoster(
            key,
            RosterPayload(
                v = 1,
                user = key.id,
                userSignPub = key.signPub,
                issuedAt = issuedAt,
                devices = paired.map { device ->
                    RosterDevice(
                        id = device.id,
                        name = device.info?.name?.takeIf { it.isNotBlank() } ?: device.id,
                        os = device.info?.os.orEmpty(),
                        signPub = device.signPub,
                        boxPub = device.boxPub,
                        boxSig = boxSigs.getValue(device.id),
                    )
                },
            ),
        )
        for (device in paired) enqueue(device.id, AgentProtocol.encodeMeshRoster(roster))
    }

    // ------------------------------------------------------------ 发件箱

    /**
     * 把一条业务消息（明文）写进发件箱并立刻尝试发送。
     *
     * @param to 收件身份
     * @param msg 业务消息
     * @param withBox 是否在 send 帧里带发送方 box 公钥（只有 pair.confirm 带）
     * @return 分配到的发送 id
     */
    private suspend fun enqueue(to: String, msg: Map<String, Any?>, withBox: Boolean = false): Long {
        // 与 hello 时的重编号互斥，保证分配的 id 不会落在 relay 已接受的范围内
        val id = sendMutex.withLock {
            val next = sendSeq + 1
            sendSeq = next
            store.writeCounter(COUNTER_SEND_ID, next)
            store.insertOutbox(next, to, AgentJson.stringify(msg), withBox)
            next
        }
        flushOutbox()
        return id
    }

    /**
     * 按 id 顺序把未确认的发送推给 relay（写帧时才加密，重编号后 AAD 自动跟着变）。
     */
    private suspend fun flushOutbox() = sendMutex.withLock {
        val ws = socket ?: return@withLock
        val key = identityReady.await()
        for (row in store.pendingOutbox()) {
            if (row.id in awaitingAck) continue
            val device = store.device(row.to)
            if (device == null) {
                // 设备已被删除/解绑，这条永远送不到
                store.deleteOutbox(row.id)
                continue
            }
            val ciphertext = key.session(device.id, device.boxPub).seal(row.id, row.msg.toByteArray())
            val frame = AgentProtocol.encodeSend(
                id = row.id,
                to = row.to,
                ciphertext = ciphertext,
                box = if (row.withBox) key.boxPub else null,
            )
            // send 返回 false 说明 OkHttp 的发送队列满了：剩下的等 accepted 腾出空间再发
            if (!ws.send(frame)) return@withLock
            awaitingAck.add(row.id)
        }
    }

    // -------------------------------------------------------- 设备文件与命令

    /**
     * 生成手机侧的 Worker id（`w_<uuid 去横线>`，协议 §7.1）：spawn 与 worker.attach 共用。
     *
     * @return 新 Worker id
     */
    private fun newWorkerId(): String = "w_" + UUID.randomUUID().toString().replace("-", "")

    /**
     * 生成手机侧的请求 id（`r_<uuid 去横线>`，协议 §7.4）。
     *
     * @return 请求 id
     */
    private fun newRequestId(): String = "r_" + UUID.randomUUID().toString().replace("-", "")

    /**
     * 发一条 fs / shell 请求并等设备回同一个 req 的结果：先登记再发送，超时或取消后移除登记。
     *
     * 结果与 `op.error` 由投递消费协程经 [completePendingReply] 交回来；晚于超时的结果
     * 因为表里已经没有这个 req 而被丢弃。
     *
     * @param deviceId 目标设备
     * @param msg 业务消息（已带 req）
     * @param req 请求 id
     * @param timeoutMs 等结果的时限
     * @param parse 把结果消息转成调用方要的值（可能抛 [DeviceOpException]）
     * @return 解析后的值，或 [DeviceOpException]
     */
    private suspend fun <T> deviceRequest(
        deviceId: String,
        msg: Map<String, Any?>,
        req: String,
        timeoutMs: Long,
        parse: (Map<String, Any?>) -> T,
    ): Result<T> {
        if (store.device(deviceId) == null) {
            return Result.failure(DeviceOpException("unknown_device", "没有这台设备"))
        }
        val reply = CompletableDeferred<Map<String, Any?>>()
        // 先登记再发送：设备回得比 enqueue 返回还快时也不能漏掉结果
        pendingReplies[req] = reply
        try {
            enqueue(deviceId, msg)
            val result = withTimeout(timeoutMs) { reply.await() }
            return if (result.str("type") == "op.error") {
                Result.failure(AgentProtocol.parseOpError(result))
            } else {
                runCatching { parse(result) }
            }
        } catch (e: TimeoutCancellationException) {
            Log.w(TAG, "设备请求超时：req=$req")
            return Result.failure(DeviceOpException("timeout", "设备没有在时限内回应"))
        } finally {
            pendingReplies.remove(req)
        }
    }

    /**
     * 写一块数据并等 `fs.write_result`。
     *
     * @param deviceId 目标设备
     * @param path 目标路径
     * @param chunk 这一块的字节
     * @param append false 创建或截断后写，true 追加
     * @return 写后的规范化绝对路径与文件长度，或 [DeviceOpException]
     */
    private suspend fun writeChunk(
        deviceId: String,
        path: String,
        chunk: ByteArray,
        append: Boolean,
    ): Result<Pair<String, Long>> {
        val req = newRequestId()
        return deviceRequest(
            deviceId = deviceId,
            msg = AgentProtocol.encodeFsWrite(req, path, chunk, append),
            req = req,
            timeoutMs = FS_REQUEST_TIMEOUT_MS,
            parse = AgentProtocol::parseFsWriteResult,
        )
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

    /** 重读提问表并广播。 */
    private fun reloadAsks() {
        _asks.value = store.asks()
    }

    /** 重读定时任务快照并广播（每次设备推全量列表后调用）。 */
    private fun reloadSchedules() {
        _schedules.value = store.schedules()
    }

    // ------------------------------------------------------------- HTTP 封装

    /** 一次 HTTP 调用的状态码与响应体 */
    private data class HttpResponse(val code: Int, val body: String)

    /**
     * 发一次带签名的 relay 请求（协议 §2：path 从 `/v2` 起，body 的 sha256 进签名对象）。
     *
     * @param method HTTP 方法
     * @param path 从 `/v2` 起的路径
     * @param json JSON 请求体；null 表示无 body（GET/DELETE 或空 POST）
     * @return 状态码与响应体
     */
    private suspend fun call(method: String, path: String, json: String? = null): HttpResponse {
        val key = identityReady.await()
        val body = (json ?: "").toByteArray()
        val ts = System.currentTimeMillis()
        val builder = Request.Builder().url(_serverUrl.value + path)
        key.headers(method, path, ts, body).forEach { (name, value) -> builder.header(name, value) }
        val payload: RequestBody? = if (method == "GET" || method == "DELETE") null else body.toRequestBody(JSON)
        val request = builder.method(method, payload).build()
        return withContext(Dispatchers.IO) {
            http.newCall(request).execute().use { response ->
                HttpResponse(response.code, response.body?.string().orEmpty())
            }
        }
    }

    /**
     * 发一次请求并解析成 JSON 对象；非 2xx 直接抛出带用户可读原因的异常。
     *
     * @param method HTTP 方法
     * @param path 从 `/v2` 起的路径
     * @param json JSON 请求体
     * @return 响应根对象（无 body 时为空对象）
     */
    private suspend fun apiCall(method: String, path: String, json: String? = null): Map<String, Any?> {
        val response = call(method, path, json)
        if (response.code !in 200..299) error(errorText(response))
        return (runCatching { AgentJson.parse(response.body) }.getOrNull() as? Map<String, Any?>).orEmpty()
    }

    /**
     * 取错误响应里的 `error` 码（协议 §3：`{"error":"<code>"}`）。
     *
     * @param body 响应体
     * @return 错误码；不是该形状时返回 null
     */
    private fun errorCode(body: String): String? =
        (runCatching { AgentJson.parse(body) }.getOrNull() as? Map<String, Any?>)?.str("error")

    /**
     * 把错误响应翻译成给用户看的中文提示。
     *
     * @param response 失败响应
     * @return 提示文案
     */
    private fun errorText(response: HttpResponse): String = when (errorCode(response.body)) {
        "login_disabled" -> "服务器没开放登录"
        "bad_assertion" -> "登录凭证无效"
        "assertion_expired" -> "登录已过期，请重新登录"
        "principal_mismatch" -> "这份凭证不是发给这台手机的"
        "assertion_used" -> "这份凭证已经用过了"
        "login_required" -> "请先登录"
        "forbidden" -> "没有权限"
        "owner_cannot_leave" -> "Owner 不能退出，请直接解散 Team"
        "already_member" -> "已经是这个 Team 的成员了"
        "expired" -> "邀请链接已过期"
        "not_found" -> "找不到对应的对象"
        "bad_request" -> "服务器不接受这个请求"
        "clock_skew" -> "手机时间和服务器的差太多了，请校准时间"
        "bad_signature" -> "签名被服务器拒绝，请校准手机时间后重试"
        null -> "服务器返回 HTTP ${response.code}"
        else -> "服务器返回 HTTP ${response.code}"
    }

    /**
     * 读 `/v2/health` 的 `login` 字段，决定是否显示 Team 入口。
     */
    private suspend fun refreshHealth() {
        val response = try {
            call("GET", "/v2/health")
        } catch (e: IOException) {
            Log.w(TAG, "读取 health 失败：${e.javaClass.simpleName}")
            return
        }
        if (response.code !in 200..299) return
        val root = runCatching { AgentJson.parse(response.body) }.getOrNull() as? Map<String, Any?> ?: return
        _loginAvailable.value = root.bool("login") ?: false
    }

    /**
     * 用 `GET /v2/me` 恢复登录账号（App 启动时同步已登录状态）；离线时静默跳过，连上后重试。
     */
    private suspend fun refreshAccount() {
        val response = try {
            call("GET", "/v2/me")
        } catch (e: IOException) {
            Log.w(TAG, "读取 me 失败：${e.javaClass.simpleName}")
            return
        }
        if (response.code !in 200..299) return
        restoreAccount(response.body)
    }

    /**
     * 从 `Me` 响应恢复登录账号，并顺手同步 Team 列表。
     *
     * @param body `GET/PUT /v2/me` 的响应体
     */
    private suspend fun restoreAccount(body: String) {
        val root = runCatching { AgentJson.parse(body) }.getOrNull() as? Map<String, Any?> ?: return
        val account = AgentProtocol.parseAccount(root.obj("account"))
        _account.value = account
        if (account != null) refreshTeams() else _teams.value = emptyList()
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
     * 换服务器（高级设置）：旧服务器的设备/Worker/发件箱全部作废，然后重连新服务器。
     *
     * @param url relay 基址
     */
    override suspend fun setServerUrl(url: String) = withContext(Dispatchers.IO) {
        val normalized = url.trim().trimEnd('/').ifEmpty { DEFAULT_SERVER_URL }
        if (normalized == _serverUrl.value) return@withContext
        _asks.value.forEach { AgentNotifications.cancelAsk(app, it.workerId, it.requestId) }
        _permissions.value.forEach { AgentNotifications.cancelPermission(app, it.workerId, it.requestId) }
        store.writeServerUrl(normalized)
        store.clearServerData()
        _serverUrl.value = normalized
        _devices.value = emptyList()
        _workers.value = emptyList()
        _schedules.value = emptyMap()
        _permissions.value = emptyList()
        _asks.value = emptyList()
        _meshApprovals.value.forEach { AgentNotifications.cancelMeshApproval(app, it.id) }
        meshApprovalWaiters.values.forEach { it.complete(MeshDecision.DENY) }
        meshApprovalWaiters.clear()
        meshSessionAllowed.clear()
        _meshApprovals.value = emptyList()
        rosterIssuedAt = 0
        _account.value = null
        _teams.value = emptyList()
        inbox.reset()
        sendSeq = 0
        _blocksVersion.update { it + 1 }
        syncService()
        revision.update { it + 1 }
        refreshHealth()
    }

    /**
     * 用二维码内容或 `nion://pair` 深链配对一台电脑（协议 §5）。
     *
     * @param uri 二维码文本或深链
     * @return 成功时返回新设备，失败时带上给用户看的原因
     */
    override suspend fun pair(uri: String): Result<AgentDevice> = withContext(Dispatchers.IO) {
        val link = AgentPairing.parse(uri)
            ?: return@withContext Result.failure(PairException(PairError.INVALID_LINK))
        if (AgentPairing.otherServer(link, _serverUrl.value)) {
            return@withContext Result.failure(PairException(PairError.OTHER_SERVER))
        }
        val response = try {
            call("POST", "/v2/pair/claim", AgentJson.stringify(mapOf("pair_id" to link.pairId)))
        } catch (e: IOException) {
            Log.w(TAG, "配对请求失败：${e.javaClass.simpleName}")
            return@withContext Result.failure(PairException(PairError.NETWORK))
        }
        if (response.code !in 200..299) {
            return@withContext Result.failure(PairException(pairError(response)))
        }
        val root = runCatching { AgentJson.parse(response.body) }.getOrNull() as? Map<String, Any?>
        val summary = AgentProtocol.parseDeviceSummary(root?.obj("device"))
            ?: return@withContext Result.failure(PairException(PairError.NETWORK))
        AgentPairing.claimMismatch(link, summary)?.let { mismatch ->
            return@withContext Result.failure(PairException(mismatch))
        }
        store.upsertDevice(summary)
        reloadDevices()
        // 带 box 的 pair.confirm：设备用它自己的 box 私钥试解，只认 pair_secret 对得上的那条
        enqueue(summary.id, AgentPairing.confirmMessage(link, Build.MODEL), withBox = true)
        // 新设备入网：名单里要加上它，并用它刚给的 sign 公钥让其他设备认识它（协议 §7.6）
        issueRoster()
        Result.success(
            store.device(summary.id)
                ?: AgentDevice(
                    id = summary.id,
                    signPub = summary.signPub,
                    boxPub = summary.boxPub,
                    online = summary.online,
                    lastSeen = summary.lastSeen,
                    pairedAt = summary.pairedAt,
                    info = null,
                ),
        )
    }

    /**
     * 配对失败原因：先看业务错误码，再看 HTTP 状态码。
     *
     * @param response 失败响应
     * @return 对应的 [PairError]
     */
    private fun pairError(response: HttpResponse): PairError = when (errorCode(response.body)) {
        "not_found" -> PairError.NOT_FOUND
        "expired" -> PairError.EXPIRED
        "claimed" -> PairError.CLAIMED
        "device_limit" -> PairError.DEVICE_LIMIT
        else -> when (response.code) {
            404 -> PairError.NOT_FOUND
            410 -> PairError.EXPIRED
            409 -> PairError.CLAIMED
            else -> PairError.NETWORK
        }
    }

    /**
     * 设备排序：写本地顺序后重读设备表广播，抽屉立刻按新顺序显示。
     *
     * @param orderedIds 全部设备 id 的新顺序
     */
    override suspend fun reorderDevices(orderedIds: List<String>) = withContext(Dispatchers.IO) {
        store.writeDeviceOrder(orderedIds)
        reloadDevices()
    }

    /**
     * 删除设备（relay 侧解绑），本地连同其 Worker 一起删。
     *
     * @param deviceId 设备 id
     * @return 成功或失败原因
     */
    override suspend fun removeDevice(deviceId: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val response = call("DELETE", "/v2/devices/$deviceId")
            // 404 说明 relay 上已经没有了，本地照样删
            if (response.code !in 200..299 && response.code != 404) error(errorText(response))
            store.deleteDevice(deviceId)
            reloadDevices()
            reloadWorkers()
            reloadPermissions()
            reloadAsks()
            reloadSchedules()
            _blocksVersion.update { it + 1 }
            forgetMeshDevice(deviceId)
            // 名单少了一台设备，剩下的都要重签一份（协议 §7.6）
            issueRoster()
        }
    }

    /**
     * 让设备重新识别本机 agent（device.detect）。
     *
     * @param deviceId 设备 id
     */
    override suspend fun detectAgents(deviceId: String): Unit = withContext(Dispatchers.IO) {
        enqueue(deviceId, mapOf("type" to "device.detect"))
    }

    /**
     * 改设备权限（mesh.policy.set）：加密进发件箱，设备生效后重发 device.info，本地不先改。
     *
     * @param deviceId 设备 id
     * @param policy 新的设备权限
     */
    override suspend fun setPolicy(deviceId: String, policy: DevicePolicy): Unit = withContext(Dispatchers.IO) {
        // spawn 一律用手机合成的生效值（覆盖 ?: 全局），调用方只改 scope / approve
        val spawn = _spawnOverrides.value[deviceId] ?: _spawnDefault.value
        enqueue(deviceId, AgentProtocol.encodeMeshPolicySet(policy.copy(spawn = spawn)))
    }

    /**
     * 整体替换设备配置（device.config.set）：加密进发件箱，设备生效后重发 device.info。
     *
     * @param deviceId 设备 id
     * @param config 新的设备配置
     */
    override suspend fun setConfig(deviceId: String, config: DeviceConfig): Unit = withContext(Dispatchers.IO) {
        enqueue(deviceId, AgentProtocol.encodeDeviceConfigSet(config))
    }

    /**
     * 列设备上的目录（fs.list）。
     *
     * @param deviceId 设备 id
     * @param path 绝对路径，或相对 home 的路径
     * @return 目录列表，或 [DeviceOpException]
     */
    override suspend fun listDir(deviceId: String, path: String): Result<DirListing> =
        withContext(Dispatchers.IO) {
            val req = newRequestId()
            deviceRequest(
                deviceId = deviceId,
                msg = AgentProtocol.encodeFsList(req, path),
                req = req,
                timeoutMs = FS_REQUEST_TIMEOUT_MS,
                parse = AgentProtocol::parseFsListResult,
            )
        }

    /**
     * 读设备上文件的一段（fs.read），limit 超过 512 KiB 时按上限读。
     *
     * @param deviceId 设备 id
     * @param path 绝对路径，或相对 home 的路径
     * @param offset 起始偏移
     * @param limit 最多读多少字节
     * @return 读到的一段，或 [DeviceOpException]
     */
    override suspend fun readFile(deviceId: String, path: String, offset: Long, limit: Int): Result<FileChunk> =
        withContext(Dispatchers.IO) {
            val req = newRequestId()
            deviceRequest(
                deviceId = deviceId,
                msg = AgentProtocol.encodeFsRead(req, path, offset, limit.coerceAtMost(FS_CHUNK_MAX)),
                req = req,
                timeoutMs = FS_REQUEST_TIMEOUT_MS,
                parse = AgentProtocol::parseFsReadResult,
            )
        }

    /**
     * 写整个文件：按 512 KiB 分块顺序发，首块覆盖、其余追加，遇错即停。
     *
     * @param deviceId 设备 id
     * @param path 绝对路径，或相对 home 的路径
     * @param bytes 完整内容
     * @return 写后的规范化绝对路径与文件长度，或 [DeviceOpException]
     */
    override suspend fun writeFile(deviceId: String, path: String, bytes: ByteArray): Result<Pair<String, Long>> =
        withContext(Dispatchers.IO) {
            var offset = 0
            // 留最后一块（含空文件那一块）由函数末尾直接返回，省掉"最后一次结果"的暂存
            while (bytes.size - offset > FS_CHUNK_MAX) {
                val result = writeChunk(deviceId, path, bytes.copyOfRange(offset, offset + FS_CHUNK_MAX), offset > 0)
                if (result.isFailure) return@withContext result
                offset += FS_CHUNK_MAX
            }
            writeChunk(deviceId, path, bytes.copyOfRange(offset, bytes.size), append = offset > 0)
        }

    /**
     * 在设备上执行一条命令（shell.exec），timeoutMs 超过 600000 时按上限。
     *
     * @param deviceId 设备 id
     * @param cwd 执行目录
     * @param command 命令原文
     * @param timeoutMs 超时毫秒
     * @return 执行结果，或 [DeviceOpException]
     */
    override suspend fun exec(
        deviceId: String,
        cwd: String,
        command: String,
        timeoutMs: Long,
    ): Result<ExecResult> = withContext(Dispatchers.IO) {
        val req = newRequestId()
        val timeout = timeoutMs.coerceAtMost(EXEC_TIMEOUT_MAX_MS)
        deviceRequest(
            deviceId = deviceId,
            msg = AgentProtocol.encodeShellExec(req, cwd, command, timeout),
            req = req,
            timeoutMs = timeout + EXEC_TIMEOUT_MARGIN_MS,
            parse = AgentProtocol::parseShellExecResult,
        )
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
        val workerId = newWorkerId()
        val now = System.currentTimeMillis()
        store.insertWorker(workerId, deviceId, agent, cwd, title, WorkerState.STARTING, origin, now)
        enqueue(deviceId, AgentProtocol.encodeWorkerSpawn(workerId, agent, cwd, title, prompt))
        reloadWorkers()
        workerId
    }

    /**
     * 在主 Worker 下手动加子 Worker（协议 §7.10）：同设备，本地先插一张带 parent 的 STARTING 卡。
     *
     * @param parentId 父 Worker id
     * @return 新 Worker id
     */
    override suspend fun spawnChild(
        parentId: String,
        agent: String,
        cwd: String,
        title: String,
        prompt: String,
    ): String = withContext(Dispatchers.IO) {
        val parent = store.worker(parentId) ?: error("找不到主 Worker")
        val workerId = newWorkerId()
        store.insertWorker(workerId, parent.deviceId, agent, cwd, title, WorkerState.STARTING, WorkerOrigin.USER, System.currentTimeMillis())
        // 先本地挂到父下面、排在最后，daemon 回 worker.state 时用它算的 sort 覆盖
        store.updateWorkerHierarchy(
            workerId,
            AgentProtocol.WorkerHierarchy(
                parent = parentId,
                parentDevice = parent.deviceId,
                depth = parent.depth + 1,
                keep = true,
                sort = Long.MAX_VALUE / 2,
                archivedAt = null,
            ),
        )
        enqueue(parent.deviceId, AgentProtocol.encodeWorkerSpawn(workerId, agent, cwd, title, prompt, parent = parentId))
        reloadWorkers()
        workerId
    }

    /**
     * 列出电脑上 agent 已有的会话（协议 §7.8 `session.list`）。
     *
     * 设备收到后要临时拉起一次 agent 做 `session/list`（协议给的内部上限是 30 秒），
     * 所以这里按 [SESSION_LIST_TIMEOUT_MS]（60 秒）等结果，比 fs.* 宽松一档。
     *
     * @param deviceId 目标设备
     * @param agent agent id
     * @param cwd 只看这个目录下的会话；null 表示不过滤
     * @return 会话列表，或 [DeviceOpException]（如 agent 不支持会话、cwd 越界）
     */
    override suspend fun listSessions(
        deviceId: String,
        agent: String,
        cwd: String?,
    ): Result<List<AgentSession>> = withContext(Dispatchers.IO) {
        val req = newRequestId()
        deviceRequest(
            deviceId = deviceId,
            msg = AgentProtocol.encodeSessionList(req, agent, cwd),
            req = req,
            timeoutMs = SESSION_LIST_TIMEOUT_MS,
            parse = AgentProtocol::parseSessionListResult,
        )
    }

    /**
     * 把电脑上已有会话挂成 Worker（协议 §7.8 `worker.attach`）。
     *
     * 写法与 [spawn] 一致：先插一张 STARTING 卡再发帧，daemon 回放历史时用普通 `worker.event`
     * 把整段会话推上来。失败（cwd 越界、会话被别的活 Worker 占着）由 daemon 直接回
     * `worker.state failed`，卡片上的 detail 会写明原因。
     *
     * @param deviceId 目标设备
     * @param agent agent id
     * @param sessionId 已有会话的 id
     * @param cwd 会话的工作目录
     * @param title 手机侧卡片标题
     * @return 新 Worker id
     */
    override suspend fun attachSession(
        deviceId: String,
        agent: String,
        sessionId: String,
        cwd: String,
        title: String,
    ): String = withContext(Dispatchers.IO) {
        val workerId = newWorkerId()
        store.insertWorker(
            workerId = workerId,
            deviceId = deviceId,
            agent = agent,
            cwd = cwd,
            title = title,
            state = WorkerState.STARTING,
            origin = WorkerOrigin.USER,
            at = System.currentTimeMillis(),
        )
        enqueue(deviceId, AgentProtocol.encodeWorkerAttach(workerId, agent, sessionId, cwd, title))
        reloadWorkers()
        workerId
    }

    /**
     * 给 Worker 发一句话（可带图片）：先压进缓存、按帧上限切分片，再发 `worker.send`。
     *
     * 分片与 `worker.send` 走同一条发件箱，按 id 顺序发出；relay 对同一发送方按接受顺序
     * 投给接收方，所以 daemon 收到 `worker.send` 时分片通常已经齐了（它还会等最多 2 秒兜底）。
     *
     * @param workerId Worker id
     * @param text 文本
     * @param images 已压缩的图片（长边 ≤ 2560 的 JPEG）
     */
    override suspend fun send(workerId: String, text: String, images: List<OutgoingImage>) = withContext(Dispatchers.IO) {
        val worker = store.worker(workerId) ?: return@withContext
        if (images.size > MAX_IMAGES_PER_MESSAGE) {
            throw IllegalArgumentException("一次最多发 $MAX_IMAGES_PER_MESSAGE 张图片")
        }
        if (images.isNotEmpty() && store.device(worker.deviceId)?.info?.supportsImages != true) {
            // 旧 daemon 会忽略 images 字段：图发过去也是白费流量，直接说清楚
            throw IllegalStateException("这台电脑的 daemon 还不支持收图片，请先升级")
        }
        val blobs = mutableListOf<String>()
        val refs = mutableListOf<Map<String, Any?>>()
        for (image in images) {
            if (image.bytes.isEmpty()) continue
            val blob = "b_" + UUID.randomUUID().toString().replace("-", "")
            // 先落本地缓存：气泡立刻能显示，daemon 回执里的 blob id 也按它取图
            AgentImageCache.save(app, blob, image.bytes)
            val total = (image.bytes.size + IMAGE_CHUNK_BYTES - 1) / IMAGE_CHUNK_BYTES
            for (seq in 0 until total) {
                val start = seq * IMAGE_CHUNK_BYTES
                val end = minOf(start + IMAGE_CHUNK_BYTES, image.bytes.size)
                enqueue(
                    worker.deviceId,
                    AgentProtocol.encodeWorkerBlob(
                        worker = workerId,
                        blob = blob,
                        seq = seq,
                        total = total,
                        mime = IMAGE_MIME,
                        data = image.bytes.copyOfRange(start, end),
                    ),
                )
            }
            blobs += blob
            refs += mapOf("blob" to blob, "mime" to IMAGE_MIME)
        }
        val message = buildMap<String, Any?> {
            put("type", "worker.send")
            put("worker", workerId)
            put("text", text)
            // 没有图片时不带这个键，旧 daemon 看到的帧与以前一字不差
            if (refs.isNotEmpty()) put("images", refs)
        }
        val sendId = enqueue(worker.deviceId, message)
        // 块 id 用发送序号命名，daemon 回执 u<k> 到达时按文本 + 图片删掉这条乐观块
        store.insertPendingUserBlock(workerId, "u_pending_$sendId", text, blobs, System.currentTimeMillis())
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
     * 回答一次提问；answers 为 null 表示拒绝回答。
     *
     * @param workerId Worker id
     * @param requestId 提问 id
     * @param answers 每道题的回答
     */
    override suspend fun answer(workerId: String, requestId: String, answers: List<AskAnswer>?) =
        withContext(Dispatchers.IO) {
            val worker = store.worker(workerId) ?: return@withContext
            enqueue(
                worker.deviceId,
                mapOf(
                    "type" to "worker.answer",
                    "worker" to workerId,
                    "request_id" to requestId,
                    "answers" to AgentProtocol.encodeAnswers(answers),
                ),
            )
            store.deleteAsk(workerId, requestId)
            reloadAsks()
            AgentNotifications.cancelAsk(app, workerId, requestId)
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
     * 给一批 Worker 发同一种级联指令：每台设备只发「它那里最上层」的那些，设备自己负责它本机的子孙。
     *
     * 选了父又选了子时，子不再单独发（父会带上它）；跨设备的子孙父不在那台设备上，所以单独给那台设备发。
     *
     * @param workers 已展开子孙的 Worker
     * @param type worker.archive / worker.delete
     */
    private suspend fun enqueueCascade(workers: List<AgentWorker>, type: String) {
        val ids = workers.associateBy { it.id }
        for (w in workers) {
            val parent = w.parentId?.let { ids[it] }
            if (parent != null && parent.deviceId == w.deviceId) continue
            enqueue(w.deviceId, AgentProtocol.encodeWorkerCommand(type, w.id))
        }
    }

    /**
     * 清掉一个 Worker 挂着的权限卡、提问与通知、会话级放行（归档和删除共用）。
     *
     * @param w Worker
     */
    private fun dropPendingOf(w: AgentWorker) {
        store.deletePermissionsOfWorker(w.id)
        store.asks().filter { it.workerId == w.id }.forEach {
            AgentNotifications.cancelAsk(app, it.workerId, it.requestId)
        }
        store.deleteAsksOfWorker(w.id)
        dropMeshSessionAllowance(w.deviceId, w.id)
    }

    /**
     * 归档（协议 §7.10）：本地先把它们和子孙标 ARCHIVED，再按设备发 `worker.archive`。
     *
     * @param workerIds 选中的 Worker
     */
    override suspend fun archive(workerIds: Collection<String>) = withContext(Dispatchers.IO) {
        val targets = workersWithDescendants(workerIds, store.workers()).filter { it.state != WorkerState.ARCHIVED }
        val now = System.currentTimeMillis()
        enqueueCascade(targets, "worker.archive")
        targets.forEach {
            store.setWorkerArchived(it.id, WorkerState.ARCHIVED, now)
            dropPendingOf(it)
        }
        reloadWorkers()
        reloadPermissions()
        reloadAsks()
    }

    /**
     * 取消归档（协议 §7.10）：只处理给出的这些，本地先回 IDLE。
     *
     * @param workerIds 选中的 Worker
     */
    override suspend fun unarchive(workerIds: Collection<String>) = withContext(Dispatchers.IO) {
        for (id in workerIds) {
            val w = store.worker(id) ?: continue
            if (w.state != WorkerState.ARCHIVED) continue
            enqueue(w.deviceId, AgentProtocol.encodeWorkerCommand("worker.unarchive", id))
            store.setWorkerArchived(id, WorkerState.IDLE, null)
        }
        reloadWorkers()
    }

    /**
     * 删除（协议 §7.10）：本地先标删除中（列表立刻不显示），再按设备发 `worker.delete`；
     * 收到 `worker.deleted` 才真正删掉记录与块。
     *
     * @param workerIds 选中的 Worker
     */
    override suspend fun delete(workerIds: Collection<String>) = withContext(Dispatchers.IO) {
        val targets = workersWithDescendants(workerIds, store.workers())
        enqueueCascade(targets, "worker.delete")
        targets.forEach {
            store.markPendingDelete(it.id)
            dropPendingOf(it)
        }
        reloadWorkers()
        reloadPermissions()
        reloadAsks()
    }

    /**
     * 设备回执 `worker.deleted`：真正删掉记录、块、权限与提问。
     *
     * @param msg 业务消息
     */
    private fun handleWorkerDeleted(msg: Map<String, Any?>) {
        val workerId = msg.str("worker") ?: return
        store.worker(workerId)?.let { dropPendingOf(it) }
        store.deleteWorker(workerId)
        reloadWorkers()
        reloadPermissions()
        reloadAsks()
        _blocksVersion.update { it + 1 }
    }

    /**
     * 同父级重排（协议 §7.10）：本地先写顺序让列表立刻定住，再发 `worker.reorder`。
     *
     * @param deviceId Worker 所在设备
     * @param parentId 父 Worker；顶层为 null
     * @param orderedIds 新顺序
     */
    override suspend fun reorder(deviceId: String, parentId: String?, orderedIds: List<String>) =
        withContext(Dispatchers.IO) {
            store.writeWorkerOrder(orderedIds)
            enqueue(deviceId, AgentProtocol.encodeWorkerReorder(parentId, orderedIds))
            reloadWorkers()
        }

    /**
     * 改派生审批全局默认，并给每台跟随全局的设备重发策略。
     *
     * @param value 新档位
     */
    override suspend fun setSpawnApprovalDefault(value: SpawnApproval) = withContext(Dispatchers.IO) {
        store.writeSpawnApprovalDefault(value)
        _spawnDefault.value = value
        store.devices().filter { it.id !in _spawnOverrides.value }.forEach { pushSpawnApproval(it.id) }
    }

    /**
     * 改某台设备的派生审批覆盖（null = 跟随全局），并给它重发策略。
     *
     * @param deviceId 设备 id
     * @param value 覆盖档位
     */
    override suspend fun setSpawnApprovalOverride(deviceId: String, value: SpawnApproval?) = withContext(Dispatchers.IO) {
        val next = _spawnOverrides.value.toMutableMap().apply { if (value == null) remove(deviceId) else put(deviceId, value) }
        store.writeSpawnApprovalOverrides(next)
        _spawnOverrides.value = next
        pushSpawnApproval(deviceId)
    }

    /**
     * 按「覆盖 ?: 全局」算出这台设备的生效档位，和它现有的 scope / approve 一起下发 mesh.policy.set。
     *
     * @param deviceId 设备 id
     */
    private suspend fun pushSpawnApproval(deviceId: String) {
        val current = store.device(deviceId)?.info?.policy ?: DevicePolicy(MeshScope.ROOTS, MeshApprove.ASK)
        val spawn = _spawnOverrides.value[deviceId] ?: _spawnDefault.value
        enqueue(deviceId, AgentProtocol.encodeMeshPolicySet(current.copy(spawn = spawn)))
    }

    /**
     * 生成定时任务 id（`s_<uuid 去横线>`，协议 §7.9）；新建任务时用，编辑时沿用原 id。
     *
     * @return 新的任务 id
     */
    override fun newScheduleId(): String = "s_" + UUID.randomUUID().toString().replace("-", "")

    /**
     * 新建或整体替换一条定时任务（协议 §7.9 `schedule.set`）。
     *
     * 成功判定与 fs.* 一样：收到带同一个 `req` 的结果。这里的结果就是 `schedule.list`，
     * 所以成功时返回的列表也已经是设备的最新全量列表（[schedules] 同步更新）。
     *
     * @param deviceId 目标设备
     * @param schedule 任务
     * @return 该设备的全部任务，或 [DeviceOpException]（message 即 op.error 的原话）
     */
    override suspend fun setSchedule(
        deviceId: String,
        schedule: DeviceSchedule,
    ): Result<List<DeviceSchedule>> = withContext(Dispatchers.IO) {
        val req = newRequestId()
        deviceRequest(
            deviceId = deviceId,
            msg = AgentProtocol.encodeScheduleSet(req, schedule),
            req = req,
            timeoutMs = SCHEDULE_REQUEST_TIMEOUT_MS,
            parse = AgentProtocol::parseScheduleList,
        )
    }

    /**
     * 删一条定时任务（协议 §7.9 `schedule.delete`）。
     *
     * @param deviceId 目标设备
     * @param id 任务 id
     * @return 删除后该设备的全部任务，或 [DeviceOpException]
     */
    override suspend fun deleteSchedule(deviceId: String, id: String): Result<List<DeviceSchedule>> =
        withContext(Dispatchers.IO) {
            val req = newRequestId()
            deviceRequest(
                deviceId = deviceId,
                msg = AgentProtocol.encodeScheduleDelete(req, id),
                req = req,
                timeoutMs = SCHEDULE_REQUEST_TIMEOUT_MS,
                parse = AgentProtocol::parseScheduleList,
            )
        }

    /**
     * 立刻跑一次，不改下次触发时间（协议 §7.9 `schedule.run`）。
     *
     * @param deviceId 目标设备
     * @param id 任务 id
     * @return 该设备的全部任务（`last_run` 要等触发后设备再推一次才变），或 [DeviceOpException]
     */
    override suspend fun runSchedule(deviceId: String, id: String): Result<List<DeviceSchedule>> =
        withContext(Dispatchers.IO) {
            val req = newRequestId()
            deviceRequest(
                deviceId = deviceId,
                msg = AgentProtocol.encodeScheduleRun(req, id),
                req = req,
                timeoutMs = SCHEDULE_REQUEST_TIMEOUT_MS,
                parse = AgentProtocol::parseScheduleList,
            )
        }

    /**
     * 回答一条设备间审批（协议 §7.6）。
     *
     * DEVICE_OP 把 allow 回给目标设备；SETTING 唤醒等它的 [confirmForDevice]。
     * 「本次会话都允许」按 (发起设备, 发起方 Worker) 记在内存里，那个 Worker 结束即失效。
     *
     * @param approvalId 审批 id
     * @param decision 允许 / 本次会话都允许 / 拒绝
     */
    override suspend fun decideMesh(approvalId: String, decision: MeshDecision) = withContext(Dispatchers.IO) {
        val approval = _meshApprovals.value.firstOrNull { it.id == approvalId } ?: return@withContext
        _meshApprovals.update { list -> list.filterNot { it.id == approvalId } }
        AgentNotifications.cancelMeshApproval(app, approvalId)
        if (decision == MeshDecision.ALLOW_SESSION) {
            meshSessionAllowed += approval.fromDeviceId to approval.via.worker
        }
        when (approval.kind) {
            MeshApprovalKind.DEVICE_OP -> {
                store.deleteMeshApproval(approvalId)
                enqueue(
                    approval.targetDeviceId,
                    AgentProtocol.encodeMeshApprovalDecide(approvalId, allow = decision != MeshDecision.DENY),
                )
            }
            MeshApprovalKind.SETTING -> meshApprovalWaiters[approvalId]?.complete(decision)
        }
    }

    /**
     * 设备上的 agent 要改一项确认级设置：生成一张 SETTING 审批卡挂起，等用户 [decideMesh]（协议 §7.6）。
     *
     * 同一 (deviceId, via.worker) 点过「本次会话都允许」时直接返回 ALLOW；卡片与通知的撤除由 [decideMesh] 负责。
     *
     * @param deviceId 发起请求的设备
     * @param via 发起方 Worker
     * @param targetDeviceId 设置项所属设备
     * @param title 一句话说明
     * @param detail 理由等
     * @return 用户的决定
     */
    override suspend fun confirmForDevice(
        deviceId: String,
        via: MeshVia,
        targetDeviceId: String,
        title: String,
        detail: String?,
    ): MeshDecision = withContext(Dispatchers.IO) {
        if (deviceId to via.worker in meshSessionAllowed) return@withContext MeshDecision.ALLOW
        val approval = MeshApproval(
            id = "a_" + UUID.randomUUID().toString().replace("-", ""),
            kind = MeshApprovalKind.SETTING,
            fromDeviceId = deviceId,
            targetDeviceId = targetDeviceId,
            via = via,
            title = title,
            detail = detail,
            at = System.currentTimeMillis(),
        )
        val waiter = CompletableDeferred<MeshDecision>()
        meshApprovalWaiters[approval.id] = waiter
        _meshApprovals.update { it + approval }
        AgentNotifications.showMeshApproval(app, approval)
        try {
            waiter.await()
        } finally {
            meshApprovalWaiters.remove(approval.id)
        }
    }

    /**
     * 登录页地址：nion-auth 只部署在 echonion，自部署只是 relay，所以这里恒指向 echonion。
     *
     * @param provider 邮箱或 Discord
     * @return 浏览器打开的地址
     */
    override fun loginUrl(provider: LoginProvider): String =
        "https://echonion.org/auth/start?purpose=agent&provider=${provider.wire()}&principal=${_identity.value.userId}"

    /**
     * 兑换 `nion://agentauth` 带回来的断言（协议 §3.3）。
     *
     * @param assertion nion-auth 签发的断言
     * @return 登录后的账号，或给用户看的原因
     */
    override suspend fun redeemLogin(assertion: String): Result<AgentAccount> = withContext(Dispatchers.IO) {
        runCatching {
            val root = apiCall("POST", "/v2/login/redeem", AgentJson.stringify(mapOf("assertion" to assertion)))
            val account = AgentProtocol.parseAccount(root.obj("account")) ?: error("服务器响应缺少账号")
            _account.value = account
            refreshTeams()
            account
        }
    }

    /**
     * 退出登录：principal 与账号脱钩，Team 立即不可见。
     */
    override suspend fun logout() = withContext(Dispatchers.IO) {
        runCatching { apiCall("POST", "/v2/logout") }
        _account.value = null
        _teams.value = emptyList()
    }

    /**
     * 重新拉取我所在的 Team。
     *
     * @return 成功或失败原因
     */
    override suspend fun refreshTeams(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val root = apiCall("GET", "/v2/teams")
            _teams.value = root.arr("teams").orEmpty().mapNotNull { AgentProtocol.parseTeam(it) }
        }
    }

    /**
     * 建 Team，我是 owner。
     *
     * @param name Team 名字
     * @return 新建的 Team
     */
    override suspend fun createTeam(name: String): Result<AgentTeam> = withContext(Dispatchers.IO) {
        runCatching {
            val root = apiCall("POST", "/v2/teams", AgentJson.stringify(mapOf("name" to name)))
            val team = AgentProtocol.parseTeam(root) ?: error("服务器响应缺少 Team")
            refreshTeams()
            team
        }
    }

    /**
     * 生成邀请链接（仅 owner，7 天内可多次使用）。
     *
     * @param teamId Team id
     * @return 邀请 token 与链接
     */
    override suspend fun createInvite(teamId: String): Result<TeamInvite> = withContext(Dispatchers.IO) {
        runCatching {
            val root = apiCall("POST", "/v2/teams/$teamId/invites", "{}")
            AgentProtocol.parseTeamInvite(root) ?: error("服务器响应缺少邀请信息")
        }
    }

    /**
     * 用邀请 token 加入 Team。
     *
     * @param token 邀请 token（来自 https://echonion.org/t/<token> 或 nion://team?token=）
     * @return 加入的 Team
     */
    override suspend fun joinTeam(token: String): Result<AgentTeam> = withContext(Dispatchers.IO) {
        runCatching {
            val root = apiCall("POST", "/v2/teams/join", AgentJson.stringify(mapOf("token" to token)))
            val team = AgentProtocol.parseTeam(root) ?: error("服务器响应缺少 Team")
            refreshTeams()
            team
        }
    }

    /**
     * Team 成员列表。
     *
     * @param teamId Team id
     * @return 成员列表
     */
    override suspend fun members(teamId: String): Result<List<TeamMember>> = withContext(Dispatchers.IO) {
        runCatching {
            apiCall("GET", "/v2/teams/$teamId/members").arr("members").orEmpty()
                .mapNotNull { AgentProtocol.parseTeamMember(it) }
        }
    }

    /**
     * 移除成员；移除自己即退出。
     *
     * @param teamId Team id
     * @param accountId 目标账号 id
     * @return 成功或失败原因
     */
    override suspend fun removeMember(teamId: String, accountId: String): Result<Unit> = withContext(Dispatchers.IO) {
        val result = runCatching { apiCall("DELETE", "/v2/teams/$teamId/members/$accountId") }
        if (result.isSuccess) refreshTeams()
        result.map { }
    }

    /**
     * 解散 Team（仅 owner）。
     *
     * @param teamId Team id
     * @return 成功或失败原因
     */
    override suspend fun deleteTeam(teamId: String): Result<Unit> = withContext(Dispatchers.IO) {
        val result = runCatching { apiCall("DELETE", "/v2/teams/$teamId") }
        if (result.isSuccess) refreshTeams()
        result.map { }
    }

    private companion object {
        const val TAG = "AgentHub"

        /** 设备端等一次设备间审批的上限（协议 §7.6），超时后设备按拒绝处理 */
        const val MESH_APPROVAL_WAIT_MS = 10 * 60_000L

        /** runSession 的返回值：网络错误/连不上（非 WebSocket 关闭码） */
        const val NETWORK_ERROR = -1

        /** runSession 的返回值：签名被 relay 拒绝（握手 401 或 PUT /v2/me 401） */
        const val UNAUTHORIZED = -2

        /** JSON 请求体的 Content-Type */
        val JSON = "application/json; charset=utf-8".toMediaType()

        /** fs.* 请求等结果的时限（协议 §7.4） */
        const val FS_REQUEST_TIMEOUT_MS = 60_000L

        /** session.list 等结果的时限（协议 §7.8：设备内部最多 30 秒，手机给 60 秒） */
        const val SESSION_LIST_TIMEOUT_MS = 60_000L

        /** schedule.set / delete / run 等结果的时限（协议 §7.9 未规定，与 fs.* 保持一致） */
        const val SCHEDULE_REQUEST_TIMEOUT_MS = 60_000L

        /** shell.exec 在 timeout_ms 之外额外等待的余量（协议 §7.4） */
        const val EXEC_TIMEOUT_MARGIN_MS = 30_000L

        /** 单块读写的字节上限（协议 §7.4） */
        const val FS_CHUNK_MAX = 524288

        /**
         * 图片分片的原始字节上限（协议 §7.7）。
         *
         * base64 后 512 KiB → 密文 ~700 KiB，加 JSON 信封仍在 relay 1 MiB 单帧上限内，留足余量。
         */
        const val IMAGE_CHUNK_BYTES = 384 * 1024

        /** 图片统一转成 JPEG（手机侧压缩，daemon 与 agent 都按这个类型处理） */
        const val IMAGE_MIME = "image/jpeg"

        /** shell.exec 的 timeout_ms 上限（协议 §7.4） */
        const val EXEC_TIMEOUT_MAX_MS = 600_000L
    }
}

/**
 * 登录方式对应的 `provider` 查询参数（协议 §10）。
 *
 * @return `email` / `discord`
 */
private fun LoginProvider.wire(): String = when (this) {
    LoginProvider.EMAIL -> "email"
    LoginProvider.DISCORD -> "discord"
}

/**
 * Worker 是否处于需要保持连接的"活动"态 —— 前台服务的启停条件（协议 §6）。
 */
internal val WorkerState.keepsConnectionAlive: Boolean
    get() = this == WorkerState.STARTING || this == WorkerState.RUNNING || this == WorkerState.WAITING
