package cnkd.identity;

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 上报协调器。
 *
 * <p>持有：有界队列、名字映射、本地缓冲、上报器、单线程上报循环。
 *
 * <p><b>线程模型</b>：游戏事件回调只调 {@link #observeIdentity} / {@link #observeMatch}
 * （非阻塞入队，立即返回）；真正的网络 I/O 全部发生在
 * {@code cnkd-identity-uploader} 这一个 daemon 线程上。
 *
 * <p>这是本插件唯一的线程。它不碰游戏状态，只消费队列。
 */
public final class Reporter implements AutoCloseable {

    // ------------------------------------------------------------------
    // 回调耗时自检阈值
    // ------------------------------------------------------------------

    /**
     * 回调预算：1ms。
     *
     * <p>「回调绝不阻塞」这条核心安全属性此前只能靠代码审查保证。
     * 这里给它一个可观测的量化口径：入口记 {@code nanoTime}，
     * 超预算就计数。正常路径（若干次 ConcurrentHashMap 操作 + 一次
     * 非阻塞 offer）应在微秒量级，一旦持续超 1ms，说明回调里
     * 混进了慢操作（如未降频的日志磁盘写），必须排查。
     *
     * <p><b>为什么只计数不告警</b>：在回调里打日志本身就是阻塞操作，
     * 「为了报告回调变慢而拖慢回调」是自相矛盾的。计数暴露在
     * {@link #statusLine()}，由运维侧查看。
     */
    private static final long CALLBACK_BUDGET_NANOS = 1_000_000L;

    /** 短会话阈值：30 秒。 */
    private static final long SHORT_SESSION_MS = 30_000L;

    // ---- 自适应空闲等待（见 nextIdleTimeoutMs 的说明）----
    /** 无人在线：5 分钟。 */
    private static final long IDLE_EMPTY_MS = 300_000L;
    /** 小服（≤20 人在线）：1 分钟。 */
    private static final long IDLE_SMALL_MS = 60_000L;
    /** 活跃服（>20 人在线）：10 秒。 */
    private static final long IDLE_BUSY_MS = 10_000L;
    /** 超过此在线人数视为「活跃服」。 */
    private static final int BUSY_ONLINE_THRESHOLD = 20;

    /** TTL 清理节流间隔：5 分钟。 */
    private static final long MAINTENANCE_INTERVAL_MS = 5 * 60 * 1000L;

    private final PluginConfig config;
    private final LogSink log;
    private final EventQueue queue;
    private final NameIndex nameIndex = new NameIndex();
    private final IdentityQualityTracker quality = new IdentityQualityTracker();
    private final SessionTracker sessions;
    private final LocalBuffer buffer;
    private final Uploader uploader;

    /**
     * 插件数据目录。
     *
     * <p>保留引用是为了让 TOFU 身份（密钥文件）与 LocalBuffer 落在**同一目录**，
     * 便于运维整体备份/迁移 —— 密钥与缓冲一起走，不会出现
     * 「数据在但身份丢了」的半残状态。
     */
    private final Path dataDir;

    /**
     * ★ 认证策略（HMAC 或 TOFU-Ed25519）。
     *
     * <p>构造时决定，之后不变。见 {@code buildAuthStrategy} 的说明。
     */
    private final cnkd.identity.tofu.AuthStrategy auth;

    /**
     * 回调路径上的错误日志。持有一个降频器，避免 catch 分支里的
     * {@code log.error(msg, throwable)} 在回调线程上做同步磁盘 I/O。
     */
    private final CallbackErrorLog callbackErrors;

    /**
     * ★ 引擎适配器（构造后注入，可为 null）。
     *
     * <h2>为什么是 volatile + setter，而不是构造函数参数</h2>
     *
     * 改构造函数会连带改 {@code IdentityReporterPlugin} 与 {@code SelfTest}
     * 的调用点，而 **{@code SelfTest} 不在本任务范围**。
     *
     * <p>更重要的是：**「无 adapter」是一个有意义的兜底状态** ——
     * {@code SelfTest} 与既有单测**无需构造 adapter 就能跑**，
     * 此时 {@code serverId} 走「文件探测 → hostname → IP」路径。
     * 这与 {@link #auth} 用 setter 注入是同一个模式。
     *
     * <p>为 null 时：{@code resolvePayloadServerId()} 仍能工作
     * （退化为文件探测/hostname），**不会 NPE**。
     */
    private volatile cnkd.identity.platform.EngineAdapter engine;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private Thread uploadThread;
    /** 封禁同步器（可选挂载）。见 {@link #attachBanSync}。 */
    private volatile BanListSync banSync;
    private volatile boolean pendingReplay;
    private volatile long nextReplayMs;
    /** 上次 TTL 清理时间。仅上传线程读写，无需同步。 */
    private long lastMaintenanceAt = System.currentTimeMillis();

    /** 回调超过 {@link #CALLBACK_BUDGET_NANOS} 的次数。 */
    private final AtomicLong slowCallbacks = new AtomicLong();
    /** 回调耗时峰值（纳秒），用于判断「偶发慢」还是「持续慢」。 */
    private final AtomicLong callbackMaxNanos = new AtomicLong();

    public Reporter(PluginConfig config, Path dataDir, LogSink log) {
        this(config, dataDir, log, new CallbackErrorLog(log, "回调"));
    }

    public Reporter(PluginConfig config, Path dataDir, LogSink log, CallbackErrorLog callbackErrors) {
        this.config = config;
        this.log = log;
        this.callbackErrors = callbackErrors;
        this.dataDir = dataDir;
        this.queue = new EventQueue(config.queueCapacity);
        this.buffer = new LocalBuffer(dataDir, config.bufferMaxMb, log);
        this.uploader = new Uploader(config, buffer, log);
        this.sessions = new SessionTracker(log);

        // ★ 认证策略：在构造时就决定，避免每次上报重复判断。
        //
        //   为什么放在这里而不是 uploadLoop 里：
        //     策略一旦决定就该稳定 —— 中途切换会让「已发出的批次」与
        //     「后续批次」用不同身份，服务端看到的是两台服务器。
        //
        //   ⚠️ TOFU 身份需要写文件（密钥），而 Reporter 的构造**在插件
        //      onEnable 线程上**（不是游戏事件线程），因此这里做 I/O 是安全的。
        this.auth = buildAuthStrategy(config, dataDir, log);
        this.uploader.setAuthStrategy(this.auth);
    }

    /**
     * ★ 注入引擎适配器（构造后注入，照 {@link #setAuthStrategy} 的既有模式）。
     *
     * <h2>为什么用 setter 而不是构造函数参数</h2>
     *
     * <ol>
     *   <li>改构造函数会连带改 {@code IdentityReporterPlugin} 与 {@code SelfTest}
     *       的调用点，而 {@code SelfTest} 不在本任务范围</li>
     *   <li><b>「无 adapter」是有价值的兜底状态</b>：既有单测与 {@code SelfTest}
     *       不必构造 adapter 就能跑（serverId 退化为文件探测/hostname）</li>
     * </ol>
     *
     * <h2>★ 一次注入，接线两个消费者</h2>
     *
     * <ul>
     *   <li>{@code serverId} —— 由 {@link #resolvePayloadServerId()} 读 {@link #engine}</li>
     *   <li>{@code gamePort} —— 交给 {@code uploader} 的 supplier
     *       （必须在 {@code newPayload()} 内部取值：有 4 个调用点，
     *       其中 2 个在 Uploader 内部的切分路径，外部逐个填会漏）</li>
     * </ul>
     *
     * <p>两者**同源注入**，不会出现「一个接了、一个没接」的漂移。
     *
     * @param engine 适配器；{@code null} 时两个消费者都降级为「无引擎值」
     */
    public void setEngineAdapter(cnkd.identity.platform.EngineAdapter engine) {
        this.engine = engine;
        // 同一次注入顺带接线 gamePort —— 见方法注释
        this.uploader.setGamePortSupplier(engine == null ? null : engine::gamePort);
    }

    /**
     * 取引擎自报的 serverId（供 TOFU 身份推导使用）。
     *
     * <p>返回 {@code null} 表示「本引擎没有这个信息」——
     * modern 有（{@code BeanServerConfig.getServerID()}），
     * legacy 恒为 {@code null}（旧版配置模型里没有 serverID）。
     *
     * <p>⚠️ <b>刻意不读 {@code Data.SERVER_ID}</b>：它是库常量
     * {@code "net.rwhps.server"}，所有实例相同（本轮缺陷根因）。
     * 见 {@code ServerIdentity} 类注释与
     * {@code EngineAdapter#engineServerId()} 的说明。
     */
    private String engineServerIdOrNull() {
        cnkd.identity.platform.EngineAdapter a = this.engine;
        if (a == null) {
            return null;                 // 未注入（如 SelfTest）→ 走文件探测/hostname
        }
        try {
            return a.engineServerId();
        } catch (Throwable t) {
            // 适配器自身已容错；这里再兜一层，保证上报链路不受影响
            return null;
        }
    }

    /**
     * ★ 暴露本 Reporter 使用的认证策略（R7-3）。
     *
     * <h2>为什么需要它</h2>
     *
     * <p>{@code HttpBanSource}（封禁名单拉取）与 {@link Uploader}（上报）
     * 必须用**同一个** {@code AuthStrategy} —— 否则会出现
     * 「地址用 TOFU 的 serverId、鉴权用 HMAC 的空 token」这类**半接入**状态
     * （那正是 R7-3 缺陷的形态）。
     *
     * <p>而策略由本类在构造时决定（见 L139 的 {@code buildAuthStrategy}），
     * 封禁同步在 {@code IdentityReporterPlugin} 里装配 ——
     * 那里拿不到本类的私有字段，因此需要这个访问器。
     *
     * <p><b>为什么不让 {@code IdentityReporterPlugin} 自己再 build 一次</b>：
     * 那会**生成/加载两次身份**（TOFU 身份涉及密钥文件 I/O），
     * 且两次结果可能不一致 ⇒ 必须**同源**。
     *
     * @return 认证策略；永不为 {@code null}（不可用时返回 unavailable 策略）
     */
    public cnkd.identity.tofu.AuthStrategy authStrategy() {
        return this.auth;
    }

    /**
     * 构造认证策略。
     *
     * <p>三种情形：
     * <ol>
     *   <li><b>有 token</b> → HMAC。已注册服务器行为**完全不变**</li>
     *   <li><b>无 token + autoRegister</b> → 生成/加载 Ed25519 身份，走 TOFU</li>
     *   <li><b>无 token + 关闭 autoRegister</b> → 返回不可用策略，调用方降级</li>
     * </ol>
     *
     * <p><b>为什么「有 token 优先」</b>：已注册服务器升级插件后若改用 TOFU，
     * 会在平台上产生**重复身份**（原 serverId 与新公钥身份）。
     * 这个优先级顺序防止了这种静默重复 —— 见 {@code AuthStrategy.decide()}。
     *
     * <p><b>任何异常都不抛出</b>：认证不可用时降级为「仅本地落盘」，
     * 绝不因密钥问题拖垮服务端。
     */
    private cnkd.identity.tofu.AuthStrategy buildAuthStrategy(
            PluginConfig config, Path dataDir, LogSink log) {
        boolean hasToken = config.token != null && !config.token.trim().isEmpty();

        if (hasToken) {
            // 情形 1：不生成密钥。省一次文件 I/O，也避免留下无用私钥。
            log.info("认证方式：共享密钥（HMAC）—— 使用已注册的 token");
            return cnkd.identity.tofu.AuthStrategy.decide(config, null);
        }

        if (!config.autoRegister) {
            // 情形 3：服主明确关闭了自动注册
            log.warn("认证方式：无 —— 未配置 token 且 autoRegister=false，"
                + "本次仅本地落盘、不上报");
            return cnkd.identity.tofu.AuthStrategy.decide(config, null);
        }

        // 情形 2：TOFU。生成或复用 Ed25519 身份。
        try {
            // ★★ 引擎标识 —— 必须走适配器，**不能**直接读 Data.SERVER_ID
            //
            //   Data.SERVER_ID 是库常量 "net.rwhps.server"：所有实例相同，
            //   线上 9 台的 serverId 全是它的哈希 19fbe36110c2dede（零区分度）。
            //
            //   适配器分层：modern → BeanServerConfig.getServerID()（每实例不同）
            //               legacy → null（该引擎无此概念）
            //
            //   ⚠️ 这里不能 import net.rwhps.*：BeanServerConfig 只在 modern jar，
            //      legacy 上引用会 NoClassDefFoundError。
            String engineId = engineServerIdOrNull();

            // 同时把 dataDir 传给推导器：引擎值取不到时它还能读配置文件兜底。
            String derived = cnkd.identity.tofu.ServerIdentity.derive(engineId, dataDir);

            if (engineId != null && !engineId.trim().isEmpty()) {
                log.info("引擎 serverID=" + engineId.trim()
                    + "（来自引擎配置 API）");
            } else {
                log.info("引擎未提供 serverID（legacy 无此概念，或引擎未就绪）"
                    + "→ 使用推导值 " + derived
                    + "；来源=" + cnkd.identity.tofu.ServerIdentity.lastConfigSource());
            }

            cnkd.identity.tofu.TofuIdentity identity =
                cnkd.identity.tofu.TofuIdentity.loadOrCreate(dataDir, derived);

            if (identity == null) {
                log.error("Ed25519 不可用，无法启用自动注册；本次仅本地落盘、不上报");
                return cnkd.identity.tofu.AuthStrategy.decide(config, null);
            }

            log.info("认证方式：自动注册（TOFU / Ed25519）—— "
                + (identity.isNewlyCreated() ? "已生成新身份" : "复用已有身份")
                + "，serverId=" + identity.serverId()
                + "，公钥指纹=" + identity.fingerprint()
                + "。首次上报时平台将自动注册本服务器。");

            return cnkd.identity.tofu.AuthStrategy.decide(config, identity);
        } catch (Throwable t) {
            log.error("自动注册初始化失败（降级为仅本地落盘）", t);
            return cnkd.identity.tofu.AuthStrategy.decide(config, null);
        }
    }

    /**
     * 挂载封禁同步器。
     *
     * <p><b>为什么用 setter 而不是构造参数</b>：封禁同步依赖引擎
     * （{@code Data.core.getAdmin()} 等），而 {@link Reporter} 在
     * 单元测试里要被反复构造。若做成必填构造参数，所有既有测试
     * 都得造一个引擎替身。做成可选挂载后，未挂载即「无封禁同步」，
     * 既有测试与自测程序完全不受影响。
     */
    private final java.util.concurrent.CountDownLatch shutdown = new java.util.concurrent.CountDownLatch(1);

    public void attachBanSync(BanListSync banSync) {
        if (banSync != null) banSync.notice = uploader.notice;
        this.banSync = banSync;
    }

    /** 封禁同步器；未挂载时为 null。 */
    public BanListSync banSync() {
        return banSync;
    }

    // ------------------------------------------------------------------
    // 游戏线程侧：只做非阻塞入队
    // ------------------------------------------------------------------

    /**
     * 记录一次进服观测。由 PlayerJoinEvent 调用，必须立即返回。
     *
     * @param clientVersion 客户端协议版本（{@code AbstractNetConnect.getVersion()}）。
     *                      可为 null —— 老调用方 / 引擎不提供时。
     *                      <b>不是设备标识</b>，仅用于网站侧构造弱指纹。
     * @param clientVersionSource ★ 第 9 轮：{@code clientVersion} 的**来源标注**。
     *                      适配器传 {@code "engine-server-build"}（引擎返回的是
     *                      服务端构建标识，详见 {@code PlayerView#clientVersionSource}
     *                      的 javap 根因说明）。为 null 时回落到默认值。
     */
    public void observeIdentity(String connectHexId, String name, String ip, String ipLong24,
                                String ipCountry, String ipCountryAll,
                                int position, int team, boolean ai, boolean admin,
                                String connection, String clientVersion,
                                String clientVersionSource) {
        // 自检入口：这条路径的耗时直接等于游戏事件的额外延迟
        long t0 = System.nanoTime();
        try {
            boolean validId = !IdentityQualityTracker.isInvalidId(connectHexId);

            // 无效 ID 不进入名字映射（否则所有这类玩家会被合并）
            if (validId) {
                nameIndex.remember(name, connectHexId);
            }

            long now = System.currentTimeMillis();

            Payload.Observation o = new Payload.Observation();
            o.connectHexId = connectHexId;
            o.name = name;
            o.ip = ip;
            o.ipLong24 = ipLong24;
            o.ipCountry = ipCountry;
            o.ipCountryAll = ipCountryAll;
            o.position = position;
            o.team = team;
            o.ai = ai || NameIndex.isAiId(connectHexId) || NameIndex.isAiName(name);
            o.admin = admin;
            o.connection = connection;
            // ★ 同值的第二个键名 —— 见 Payload.Observation#connectionAgreement
            //   的说明：平台侧弱指纹读的是这个名字，只发 `connection`
            //   会让指纹**静默少一维**（连接协议完全丢失）。
            o.connectionAgreement = connection;
            // ★ 客户端协议版本 —— 仅用于网站侧构造**弱指纹**（不是设备标识）。
            //   见 Payload.Observation#clientVersion 的说明。
            o.clientVersion = clientVersion;
            /*
             * ★ 第 9 轮：来源标注。
             *
             * 为什么必须显式传（而不是靠 Payload 的字段默认值）：
             *   字段默认值是 `"engine-server-build"`，**恰好**就是当前唯一正确值，
             *   所以「不传」看起来也能工作 —— 但那是**巧合**：
             *   一旦将来引擎真的能提供客户端版本，默认值会**静默地把
             *   真实客户端版本也标成服务端版本**，而网站侧会据此
             *   把有效分量当成无效 ⇒ **静默丢弃真实信息**。
             * ⇒ 显式传递，让「来源」由**适配器**决定（它才知道自己取的是什么）。
             */
            o.clientVersionSource = clientVersionSource == null
                ? "engine-server-build" : clientVersionSource;
            o.at = now;
            o.eventType = "join";
            // join 事件的静默时长恒为 0：刚建连，谈不上「静默」。
            // 平台只对 leave 采信该字段（见 observations.processor 的语义规则）。
            o.silenceMs = 0;

            // ★ 封禁命中标记：只查本地 HashSet（O(1)）。
            // 刻意【不】调 engine.isBanned —— 那是 O(n) 线性扫描
            //（两次 Seq.contains），放在进服回调上正是本任务要消除的问题。
            BanListSync sync = this.banSync;
            if (sync != null) {
                o.banned = sync.isBanned(ip, ipLong24);
            }

            // 会话配对：分配 sessionId（无效 ID 返回 null，不追踪）
            if (config.recordSessions && validId) {
                o.sessionId = sessions.onJoin(connectHexId, name, ip, ipLong24,
                    ipCountry, position, team, now);
            }

            // 可信度判定
            Payload.Observation out = quality.process(o);

            // ★ 原始观测模式：不去重，全部上报（赛事/代打判定必需）
            if (out == null && !config.rawObservationMode) {
                return;   // 去重命中且非原始模式 → 丢弃
            }
            if (out == null) {
                // 原始模式：去重被跳过，但仍要走可信度标注
                out = o;
                out.identityQuality = "strong";
                out.ipStability = "unknown";
                out.seenCount = 1;
                out.lastSeenAt = now;
            }

            offerObservation(out);
        } catch (Throwable t) {
            // 采集绝不能让游戏线程抛异常。
            // 注意：这里用降频器——服务端 error(msg, throwable) 会持锁写磁盘，
            // 直接调用会让「回调异常」变成「回调阻塞」。
            callbackErrors.error("采集进服观测失败", t);
        } finally {
            recordCallbackCost(t0);
        }
    }

    /**
     * 记录一次离服观测。由 PlayerLeaveEvent 调用，必须立即返回。
     *
     * <p><b>为什么必须记录离服</b>：代打判定的核心证据是
     * 「某 ID 在局中途离开、又换了 IP/名字回来」。
     * 只记进服会丢掉这条最关键的时间线。
     */
    public void observeLeave(String connectHexId, String name, long silenceMs) {
        long t0 = System.nanoTime();
        try {
            long now = System.currentTimeMillis();

            Payload.Observation o = null;
            if (config.recordSessions) {
                o = sessions.onLeave(connectHexId, name, now);
            }

            if (o == null) {
                // 没有配对会话（插件中途加载 / 异常路径）——
                // 仍然上报，保留事实，但标记出来
                o = new Payload.Observation();
                o.connectHexId = connectHexId;
                o.name = name;
                o.at = now;
                o.eventType = "leave";
                o.identitySource = "client-declared";
                o.identityQuality = IdentityQualityTracker.isInvalidId(connectHexId)
                    ? "invalid" : "weak";
                o.ipStability = "unknown";
                o.seenCount = 1;
                o.lastSeenAt = now;
                o.sessionId = null;   // 明确标记无配对
            }

            // ★ 离服静默时长。**必须在两条路径上都赋值**（配对成功 / 无配对）——
            //   平台的 `.default(0)` 语义是「刚刚还在活动」（最低可疑度），
            //   漏赋值会让「掉线很久」看起来比「主动离开」还正常。
            o.silenceMs = Math.max(0, silenceMs);

            offerObservation(o);

            // ★ 事件打断：短会话离服是代打判定的强信号
            //（「刚进来就换人」），不能让它在 linger 窗口里多等 2 秒。
            // durationMs 只在配对成功时有意义；无配对（0）不触发打断，
            // 否则「插件中途加载」这类批量离服会把攒批全部冲散。
            if (o.durationMs > 0 && o.durationMs < SHORT_SESSION_MS) {
                queue.requestFlush();
            }
        } catch (Throwable t) {
            callbackErrors.error("采集离服观测失败", t);
        } finally {
            recordCallbackCost(t0);
        }
    }

    /** 非阻塞入队（队列满则丢弃并计数）。 */
    private void offerObservation(Payload.Observation o) {
        if (!queue.offer(o)) {
            // 队列满说明上报跟不上，立即打断攒批把已有数据送出去。
            // 这里只置一个 volatile 标志，仍然不阻塞。
            queue.requestFlush();
            if (queue.droppedObservations() == 1 || queue.droppedObservations() % 100 == 0) {
                log.warn("身份队列已满，已丢弃 " + queue.droppedObservations() + " 条（不影响游戏）");
            }
        }
    }

    /** 记录一局对局。由 ServerGameOverEvent 或兜底检测调用。 */
    public void observeMatch(Payload.Match match) {
        long t0 = System.nanoTime();
        try {
            if (match == null) {
                return;
            }
            if (!queue.offer(match)) {
                log.warn("对局队列已满，已丢弃 " + queue.droppedMatches() + " 局（不影响游戏）");
            }
            // ★ 事件打断：结算数据是整局最重要的产出（赛事判定直接依赖它），
            // 绝不能因为「刚好赶上 linger 窗口」而晚到 2 秒。
            queue.requestFlush();
        } catch (Throwable t) {
            callbackErrors.error("采集对局失败", t);
        } finally {
            recordCallbackCost(t0);
        }
    }

    /**
     * 回调耗时自检：超预算则计数并记录峰值。
     *
     * <p><b>刻意不在这里打日志</b>：本方法运行在回调线程上，
     * 打日志就是又一次阻塞——「为了报告回调变慢而拖慢回调」。
     * 只更新两个原子计数，由 {@link #statusLine()} 暴露。
     */
    private void recordCallbackCost(long startNanos) {
        long cost = System.nanoTime() - startNanos;
        if (cost > CALLBACK_BUDGET_NANOS) {
            slowCallbacks.incrementAndGet();
        }
        // 无锁更新峰值：失败就重试，不阻塞
        long prev = callbackMaxNanos.get();
        while (cost > prev && !callbackMaxNanos.compareAndSet(prev, cost)) {
            prev = callbackMaxNanos.get();
        }
    }

    /** 超过 1ms 预算的回调次数（「回调绝不阻塞」红线的量化监控）。 */
    public long slowCallbackCount() {
        return slowCallbacks.get();
    }

    /** 回调耗时峰值（毫秒，保留一位小数便于观察）。 */
    public double callbackMaxMillis() {
        return callbackMaxNanos.get() / 1_000_000.0;
    }

    /** 回调错误累计次数（降频记录，但计数精确）。 */
    public long callbackErrorCount() {
        return callbackErrors.count();
    }

    public NameIndex nameIndex() {
        return nameIndex;
    }

    // ------------------------------------------------------------------
    // 生命周期
    // ------------------------------------------------------------------

    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        uploadThread = new Thread(this::uploadLoop, "cnkd-identity-uploader");
        uploadThread.setDaemon(true);
        uploadThread.start();
        log.info("上报线程已启动（endpoint=" + (config.endpoint.isEmpty() ? "未配置" : config.endpoint)
            + ", serverId=" + (config.serverId.isEmpty() ? "未配置" : config.serverId) + "）");
    }

    @Override
    public void close() {
        // Avoid interrupting a file commit. The active batch is staged before network I/O.
        if (!running.compareAndSet(true, false)) {
            return;
        }
        if (uploadThread != null) {
            queue.stopWaiting();
            shutdown.countDown();
            try {
                uploadThread.join(3000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        // 尽力把队列剩余数据落盘（不阻塞太久）
        try {
            EventQueue.Batch rest = queue.drain();
            if (!rest.isEmpty()) {
                Payload p = uploader.newPayload();
                p.observations.addAll(rest.observations);
                p.matches.addAll(rest.matches);

                // ★★ S-3 修复：落盘前**必须先切分**
                //
                //   修复前是 `buffer.append(p)` —— 直接落盘一个**可能超限**的批次。
                //   `queue.drain()` 无上限，队列容量 4096 ⇒ 最多 2867 条观测，
                //   远超平台单批上限 1000。
                //
                //   后果链（全部静默）：
                //     超限批次落盘 → 补传时平台整批拒收（HTTP 200 + rejected）
                //     → 重试 21 次 → quarantine() 进 failed/
                //     → 而 pending() 的 glob 是 `buffer-*.jsonl`（**不含子目录**）
                //     → **无重试路径，数据永久遗弃**
                //     且隔离时 handled++ → 日志报「已补传 1 个…剩余 0 个」
                //
                //   ⇒ 复用 uploader 的同一个切分方法（**不写第二份**，
                //     否则两条路径会漂移 —— 这正是本缺陷的成因）。
                java.util.List<Payload> parts = uploader.splitByPlatformLimits(p);
                for (Payload part : parts) {
                    uploader.saveNew(part);
                }
                log.info("停服：已将剩余 " + rest.size() + " 条数据落盘"
                    + (parts.size() > 1
                        ? "（超出单批上限，已切分为 " + parts.size() + " 批，避免整批被平台拒收）"
                        : ""));
            }
        } catch (Throwable t) {
            log.error("停服落盘失败", t);
        }
        log.info("上报器已停止。累计接受：观测 " + queue.acceptedObservations()
            + " / 对局 " + queue.acceptedMatches()
            + "；丢弃：观测 " + queue.droppedObservations()
            + " / 对局 " + queue.droppedMatches());
    }

    // ------------------------------------------------------------------
    // 上报线程
    // ------------------------------------------------------------------

    /**
     * 自适应空闲等待策略（纯函数，便于直接测试）。
     *
     * <p><b>为什么需要它</b>：原实现固定等 {@code flushIntervalSeconds}（默认 30 秒）。
     * 这在「无人在线」时是浪费——队列恒空，唯一的产出只是周期性补传；
     * 而在「赛事满员」时又太慢——数据要等最多 30 秒才出队。
     *
     * <p>用插件<b>已经维护</b>的 {@link SessionTracker#activeCount()} 做调频依据，
     * 零新增服务端 API 调用、零新增内存：
     * <ul>
     *   <li>0 人 → 300s：没人就没有新数据，只保留低频补传</li>
     *   <li>≤20 人 → 60s：小服，常规节奏</li>
     *   <li>&gt;20 人 → 10s：活跃服，保证到站时效</li>
     * </ul>
     *
     * <p>注意这只是「空闲等待上限」，不影响攒批：真正的攒批窗口是
     * {@code lingerMs}（2 秒），所以缩短这个值不会让 POST 变多。
     */
    static long idleTimeoutForOnline(int online) {
        if (online <= 0) {
            return IDLE_EMPTY_MS;
        }
        return online <= BUSY_ONLINE_THRESHOLD ? IDLE_SMALL_MS : IDLE_BUSY_MS;
    }

    private static long steadyMs() {
        return java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
    }

    static long idleWaitMs(int online, boolean pending, long untilReplayMs) {
        long idle = idleTimeoutForOnline(online);
        return pending ? Math.min(idle, Math.max(1L, untilReplayMs)) : idle;
    }

    private long nextIdleTimeoutMs() {
        return idleWaitMs(sessions.activeCount(), pendingReplay, nextReplayMs - steadyMs());
    }

    private void scheduleReplay(long intervalMs) {
        nextReplayMs = steadyMs() + Math.max(intervalMs, uploader.backoffMillis());
    }

    /**
     * 周期性维护（名字映射 / 可信度状态 / 已结束会话的 TTL 清理）。
     *
     * <p><b>为什么独立于「有没有数据」</b>：原实现把这三行放在
     * {@code if (batch.isEmpty()) continue;} <b>之后</b>，于是
     * 「空闲期完全不清理、繁忙期每批都跑」——恰好是反的：
     * 空闲期正是这些表最该被回收的时候（没人来，表里全是历史残留），
     * 而繁忙期每批都跑 {@code removeIf} 是纯浪费。
     *
     * <p>改为按时间节流（每 5 分钟），与是否有数据解耦。
     */
    private void runMaintenanceIfDue(long now) {
        if (now - lastMaintenanceAt < MAINTENANCE_INTERVAL_MS) {
            return;
        }
        lastMaintenanceAt = now;
        try {
            nameIndex.evictOlderThan(24L * 3600 * 1000);
            quality.evictExpired(now);
            sessions.evictClosed(config.sessionTrackLimit);
        } catch (Throwable t) {
            // 清理失败不影响上报主流程
            log.error("周期清理异常（将继续运行）", t);
        }
        /*
         * ═══════════════════════════════════════════════════════════════════
         * ★★★ R23（审计 A-P1-3）：状态行必须**周期性输出到生产日志**
         * ═══════════════════════════════════════════════════════════════════
         *
         * ## 缺陷（审计实测）
         * ```
         * R23 把 getterFailureCount 接进了 statusLine()，接线本身正确
         *   （0 时不出现、>0 时出现、数字跟随）
         *
         * 但审计 grep 全仓库：
         *   statusLine() 的生产调用点 = **0**
         *   唯一调用者：src/test/java/.../SelfTest.java:127
         *   而 `jar tf` 证实 SelfTest **不在发布 jar 内**
         *
         * ⇒ 「运维可见」这个目标**完全没有达成**
         * ⇒ ★ 这是本项目第三次「组件对，但没接线」：
         *    1. R22 的 getterFailures 计数器（无引用）
         *    2. R22 的 datacenter-ip（装配 bug 导致静默）
         *    3. R23 的 statusLine（有调用但只在测试里）
         * ```
         *
         * ## 为什么挂在这里
         * ```
         * `runMaintenanceIfDue` 每 MAINTENANCE_INTERVAL_MS（5 分钟）跑一次：
         *   · 在**上报线程**上（不是游戏事件线程）⇒ 打日志不阻塞玩家
         *   · 已有节流 ⇒ 不需要再写一套计时逻辑
         *   · 5 分钟是合理的运维粒度：
         *       太频繁（每秒）会淹没有用信息（R18 的教训：17,280 条/天）
         *       太稀疏（每小时）故障发现太晚
         * ```
         *
         * ## ⚠️ 为什么用 log.info 而不是 debug
         * ```
         * 运维看的是**生产日志**（默认 INFO 级别）
         * ⇒ 用 debug 等于没输出
         * ⇒ 与 statusLine 的原始设计意图一致（文件头注释写「由运维侧查看」）
         * ```
         *
         * ## ⚠️ 输出失败绝不能影响维护
         * ```
         * statusLine() 会读多个原子计数器 + 队列状态，
         * 万一将来某个 getter 抛错 ⇒ 不能让 5 分钟一次的维护整体失败
         * ⇒ 单独 try/catch
         * ```
         */
        try {
            log.info(statusLine());
        } catch (Throwable t) {
            /*
             * ⚠️ `log.warn(String)` 只有一个参数版本（无 Throwable 重载）
             *   ⇒ 把异常信息拼进消息，而不是传第二个参数
             */
            log.warn("输出状态行失败（不影响上报与维护）：" + t);
        }
    }

    /**
     * 闲时预加载封禁名单。
     *
     * <p><b>为什么放在上报线程</b>：本方法会做网络拉取与引擎写入，
     * 都是阻塞操作。放在上报线程上，既不新增线程，也天然与
     * 「回调绝不阻塞」隔离 —— 回调侧只查一次 O(1) 的 HashSet。
     *
     * <p>节流与闲时判定都在 {@link BanListSync#syncIfDue} 内部完成。
     */
    private void runBanSyncIfDue(long now) {
        BanListSync sync = this.banSync;
        if (sync == null) {
            return;
        }
        try {
            sync.syncIfDue(now);
        } catch (Throwable t) {
            // 封禁同步的任何问题都不能影响上报与游戏
            callbackErrors.error("封禁名单同步异常（不影响上报）", t);
        }
    }

    private void uploadLoop() {
        long intervalMs = Math.max(1000L, config.flushIntervalSeconds * 1000L);
        long lingerMs = config.lingerMs;
        boolean uploads = config.uploadEnabled && !config.endpoint.isEmpty();
        scheduleReplay(intervalMs);
        pendingReplay = uploads && buffer.hasPending();
        while (running.get()) {
            try {
                // 等一批数据：空闲时最多等 idleTimeoutMs（自适应），
                // 首条到达后再等 lingerMs 攒批。
                long idleTimeoutMs = nextIdleTimeoutMs();
                EventQueue.Batch batch = queue.poll(config.batchSize, idleTimeoutMs, lingerMs);
                if (!batch.isEmpty()) {
                    Payload payload = uploader.newPayload();
                    payload.observations.addAll(batch.observations);
                    payload.matches.addAll(batch.matches);
                    if (!running.get() || Thread.currentThread().isInterrupted()) {
                        // Clear interrupt before NIO, then hand off already-dequeued items locally.
                        Thread.interrupted();
                        for (Payload part : uploader.splitByPlatformLimits(payload)) uploader.saveNew(part);
                        break;
                    }
                    if (!uploader.send(payload) && uploads && !pendingReplay) {
                        // Do not immediately resubmit the same failed live request.
                        scheduleReplay(intervalMs);
                        pendingReplay = buffer.hasPending();
                    }
                }
                if (!running.get()) break;

                long now = System.currentTimeMillis();

                // A pending batch gets its own deadline, including when nobody is
                // online. Successful live sends never postpone an existing deadline.
                if (uploads && steadyMs() >= nextReplayMs) {
                    try {
                        uploader.replayPending(5);
                    } finally {
                        scheduleReplay(intervalMs);
                        pendingReplay = buffer.hasPending();
                    }
                }

                // TTL 清理：独立于 batch 是否为空，按 5 分钟节流
                runMaintenanceIfDue(now);

                // ★ 封禁名单闲时预加载：复用本线程，不新增线程。
                // 内部自带「非对局中且无真人」闸门 —— 非闲时直接返回，
                // 因此这里的网络 I/O 绝不会落在玩家在场时段。
                runBanSyncIfDue(now);

                if (batch.isEmpty()) {
                    continue;
                }

                // 失败退避
                long backoff = uploader.backoffMillis();
                if (backoff > 0) {
                    shutdown.await(Math.min(backoff, intervalMs), java.util.concurrent.TimeUnit.MILLISECONDS);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Throwable t) {
                // 上报循环任何异常都不能退出
                log.error("上报循环异常（将继续运行）", t);
                try {
                    shutdown.await(5000, java.util.concurrent.TimeUnit.MILLISECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // 诊断
    // ------------------------------------------------------------------

    public String statusLine() {
        return "队列：观测 " + queue.observationDepth() + " / 对局 " + queue.matchDepth()
            + "；累计接受 观测 " + queue.acceptedObservations() + " / 对局 " + queue.acceptedMatches()
            + "；丢弃 观测 " + queue.droppedObservations() + " / 对局 " + queue.droppedMatches()
            + "；缓存丢弃批次 " + buffer.discardedBatches()
            + "；缓存异常行 " + uploader.malformedLines()
            + "；本次启动转复核条目 " + uploader.reviewItems()
            + "；名字映射 " + nameIndex.size()
            + "；身份状态 " + quality.trackedCount()
            + "（去重 " + quality.foldedCount() + "）"
            + "；活跃会话 " + sessions.activeCount()
            + "（进 " + sessions.joinCount() + " / 离 " + sessions.leaveCount()
            + " / 未配对 " + sessions.unmatchedLeaveCount() + "）"
            // 自适应调频的当前档位：把「下次会等多久」直接暴露出来，
            // 便于运维判断「无人时是否真的降频了」
            + "；空闲等待 " + (nextIdleTimeoutMs() / 1000) + "s"
            // ★ 核心安全属性的量化监控：超 1ms 的回调次数与峰值
            + "；回调超1ms " + slowCallbacks.get() + " 次（峰值 " + callbackMaxMillis() + "ms）"
            + callbackErrors.statusFragment()
            + "；模式 " + (config.rawObservationMode ? "原始(不去重)" : "去重")
            + "；攒批 " + config.lingerMs + "ms"
            + (banSync == null ? "" : banSync.statusFragment())
            // ★★★ R13 P1-3：上报状态（成功/失败/最近成功/连续失败）
            //
            // ## 为什么必须出现在**状态行**里（而不是只存在 Uploader 内部）
            // ```
            // 第 12 轮审计无法回答「数据是否真的进了平台」：
            //   生产 buffer 落盘仅 12.5 KB · failed 仅 17 行
            //   ⇒ 无法判断是「上报成功」还是「被丢弃/清理」
            // ⇒ 只加计数器不够 —— 必须**出现在运维能看到的地方**
            //   ★ 否则就是「组件对，但没接线」（本项目反复出现的形态）
            // ```
            + uploader.statusFragment()
            + "；待补传文件 " + buffer.pending().size()
            + "；缓冲 " + (buffer.totalBytes() / 1024) + " KB"
            /*
             * ═══════════════════════════════════════════════════════════
             * ★★★ R23（审计 P2-1）：把 MatchTracker 的 getter 失败计数接进来
             * ═══════════════════════════════════════════════════════════
             *
             * ## 缺陷（R22 审计实测）
             * ```
             * R22 给 MatchTracker 加了 getterFailures 计数器，
             * 注释写着「只有计数才能在 statusLine 里暴露」——
             * 但全仓库 grep：Reporter.java 里 getterFailureCount **0 处引用**
             * ⇒ 计数器是**死代码** ⇒ 那句注释描述的运维可见性**不存在**
             * ```
             *
             * ## 为什么必须接线（本项目反复出现的形态）
             * ```
             * 「组件对，但没接线」—— 与上方 L796-797 那段是**同一类**问题：
             * 计数器存在、逻辑正确，但没出现在任何运维能看到的地方
             * ⇒ 等于没做
             *
             * ★ 具体后果：MatchTracker 逐 getter 容错的**收益不可观测**
             *   · 若某个 getter 在某代引擎上永远失败
             *   · 对局主体的 mapName/replayName 仍然正常（容错生效）
             *   · 但每玩家统计会静默全空
             *   ⇒ 没有计数 ⇒ 永远不知道「有一代引擎的 getPlayerData 拿不到」
             * ```
             *
             * ## ⚠️ 只在 > 0 时才输出
             * ```
             * 正常路径恒为 0 ⇒ 每天都打「getter失败 0 次」是纯噪音
             * （R18 的教训：空转日志降频，17,280 条/天 → 52 条/天）
             * ⇒ 0 时整段不出现；> 0 时说明「引擎有 getter 拿不到，
             *   对局主体正常但每玩家统计可能不全」——这是需要行动的信息
             * ```
             */
            + (MatchTracker.getterFailureCount() > 0
                ? "；⚠️ MatchTracker getter 失败 " + MatchTracker.getterFailureCount()
                    + " 次（对局主体正常，但每玩家统计可能不全）"
                : "");
    }
}
