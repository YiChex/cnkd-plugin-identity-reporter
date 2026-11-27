package cnkd.identity;

import cnkd.identity.platform.EngineAdapter;
import cnkd.identity.platform.EventSink;
import cnkd.identity.platform.PlayerView;

import java.util.concurrent.TimeUnit;

/**
 * ★ 插件核心 —— 与**引擎版本无关**的业务逻辑。
 *
 * <h2>重构说明（本次深度优化的核心）</h2>
 *
 * 重构前本类叫 {@code IdentityReporterPlugin}，直接 {@code extends Plugin}
 * 并 import 了 16 个引擎类。它同时承担三件事：
 * <ol>
 *   <li>插件的生命周期（onEnable / onDisable）</li>
 *   <li>事件回调的注册与「引擎事件 → 业务动作」的翻译</li>
 *   <li>业务编排（装配 Reporter / MatchTracker / BanListSync）</li>
 * </ol>
 * 其中第 2 项是**两代 API 差异最大**的地方，而第 3 项与引擎无关。
 * 混在一起导致：想支持旧版就必须改这个文件，而它同时是业务装配的中枢
 * —— 改一处就可能碰坏已验证的行为。
 *
 * <p>现在按职责拆开：
 * <pre>
 *   IdentityReporterPlugin（本类）
 *     · 只做业务编排 + 实现 EventSink（引擎无关的回调接口）
 *     · **零引擎 import**
 *
 *   modern/ModernEngineAdapter
 *     · extends Plugin，把新版引擎事件接到 EventSink
 *
 *   legacy/LegacyEngineAdapter
 *     · extends Plugin，把旧版引擎事件接到 EventSink
 * </pre>
 *
 * <h2>线程模型（最重要的安全属性，重构未改变）</h2>
 * <pre>
 *   游戏线程                          上报线程（daemon，仅 1 个）
 *   ─────────                         ────────────────────────
 *   进服/离服/开局/结算 ─┐
 *                        ├─► 非阻塞入队 ──► 批量 + 签名 + POST
 *                        ┘   （满了就丢）    失败则落盘，恢复后补传
 * </pre>
 * 游戏事件回调<b>绝不做任何 I/O</b>，立即返回。这是不拖慢游戏的前提。
 */
public class IdentityReporterPlugin implements EventSink {

    public static final String VERSION = "1.1.0";

    /**
     * 插件标识。与 {@code plugin.json} 的 {@code internalName} 一致，
     * 上报时随批次发送，供网站区分多插件来源。
     */
    public static final String PLUGIN_ID = "identity.reporter";

    private static final long FALLBACK_CHECK_SECONDS = 30L;
    private static final String FALLBACK_TASK = "IdentityReporterFallback";
    private static final String FALLBACK_GROUP = "IdentityReporter";
    private static final String TAG = "[IdentityReporter] ";

    private final EngineAdapter engine;

    private PluginConfig config;
    private Reporter reporter;
    private MatchTracker tracker;
    private LogSink log;

    /**
     * 事件回调专用的错误日志降频器。
     *
     * <p><b>为什么单独持有</b>：服务端 {@code Log.error(msg, throwable)}
     * 会持 {@code errorLogLock} 做同步磁盘 write + flush。
     * 所有回调的 catch 分支都必须走这里，否则「回调异常」会直接
     * 退化成「回调阻塞」——那正是本插件最不能出现的情况。
     */
    private CallbackErrorLog callbackErrors;

    /** 兜底检测任务的句柄（用于 onDisable 时取消）。 */
    private volatile EngineAdapter.ScheduledHandle fallbackHandle;

    public IdentityReporterPlugin(EngineAdapter engine) {
        this.engine = engine;
    }

    // ------------------------------------------------------------------
    // 生命周期
    // ------------------------------------------------------------------

    /** 启用。由具体平台的适配器在 {@code Plugin.onEnable()} 里调用。 */
    public void enable() {
        // ★ 幂等保护：若本插件被 reload（禁用→启用）而 onDisable 未成功执行，
        //   旧的 Reporter 实例仍在运行（它的 `running` 标志仍为 true，
        //   上报线程仍活着）。无条件重建会让**旧线程泄漏**并造成
        //   **双份上报**（同一事件被两个 Reporter 各上报一次）。
        //
        //   `Reporter.start()` 自身有 CAS 保护（挡住重复 start），
        //   但那保护的是**同一个实例**；这里换的是新实例，所以必须在
        //   这一层先关掉旧的。
        if (reporter != null) {
            try {
                reporter.close();
            } catch (Throwable t) {
                // 关闭失败也要继续 —— 但必须留痕，不能静默
                if (log != null) {
                    log.warn("重建 Reporter 前关闭旧实例失败：" + t);
                }
            }
            reporter = null;
        }

        String dirPath = engine.dataDirectory();
        if (dirPath == null) {
            // 拿不到数据目录就没法落盘 —— 但**不能崩**，只能明确报错并降级
            LogSink fallback = engine.logSink();
            if (fallback != null) {
                fallback.error("无法获取插件数据目录，插件无法启用");
            }
            return;
        }
        java.io.File dir = new java.io.File(dirPath);

        log = engine.logSink();
        config = PluginConfig.load(dir.toPath(), log);
        // 回调降频器与 Reporter 共用同一个实例：这样状态行里的
        // 「回调错误 N」把两个来源（Reporter 内部 + 插件回调）合并计数
        callbackErrors = new CallbackErrorLog(log, "事件回调");

        reporter = new Reporter(config, dir.toPath(), log, callbackErrors);
        // ★ 注入引擎适配器（一次接线两个消费者：serverId 走 engineServerId()、
        //   gamePort 走 uploader 的 supplier）。见 Reporter.setEngineAdapter 的说明。
        reporter.setEngineAdapter(engine);

        // ★ 房间状态读取器由适配器提供（两代引擎读法不同）。
        //   可能为 null —— MatchTracker 会降级为「不在对局」。
        tracker = new MatchTracker(log, callbackErrors, engine.serverState());

        // ★ 封禁名单闲时预加载。
        //
        // 依赖都是引擎能力，通过窄接口注入 —— 这样「闲时判定 /
        // 容量红线 / 解封同步」的核心逻辑可以脱离服务端运行时单测。
        //
        // 关键：拉取与应用全部发生在【上报线程】上（见 Reporter.runBanSyncIfDue），
        // 且内部自带「非对局中且无真人」闸门。因此网络往返与引擎写入
        // 绝不会落在建连路径或玩家在场时段 —— 这是「不影响进服速度」的实现方式。
        try {
            BanEngine applier = engine.banEngine();
            if (applier == null) {
                // 该平台不支持封禁写入（或引擎未就绪）→ 明确降级，不静默
                log.warn("该服务端版本不提供封禁写入能力，封禁同步已禁用"
                    + "（身份与对局上报不受影响）");
            } else {
                HttpBanSource banSource = new HttpBanSource(config, log);
                /*
                 * ★★★ R7-3：把**同一个**认证策略注入封禁拉取。
                 *
                 * ## 为什么必须注入（用户报的缺陷的根因）
                 * ```
                 * 修复前：HttpBanSource 硬编码 `Bearer config.token` +
                 *         `config.serverId` + HMAC 签名
                 *   ⇒ TOFU 模式下这两者**都是空串** ⇒ 三个凭据全部无效
                 *   ⇒ 且地址推导（resolvedBanEndpoint）也只看 config.serverId
                 *     ⇒ 返回空串 ⇒ 抛「封禁名单地址无法推导」
                 * ⇒ ★ 封禁同步对 71 台 TOFU 服务器**从上线起就没工作过**
                 * ```
                 *
                 * ## 为什么用 reporter.authStrategy() 而不是自己 build 一次
                 * ```
                 * · 必须**同源**：上报与封禁拉取用同一个身份
                 * · 且 TOFU 身份涉及**密钥文件 I/O** ⇒ 重复 build 会
                 *   生成/加载两次，两次结果可能不一致
                 * ```
                 */
                banSource.setAuthStrategy(reporter.authStrategy());
                // IdleGate 与 ServerStateReader 都是「是否闲时」的窄接口，
                // 这里用 lambda 适配（ServerStateReader 可能为 null）
                IdleGate gate = () -> {
                    cnkd.identity.platform.ServerStateReader s = engine.serverState();
                    return s != null && s.isIdle();
                };
                BanListSync banSync = new BanListSync(
                    config, log, callbackErrors, banSource, applier, gate);
                reporter.attachBanSync(banSync);
            }
        } catch (Throwable t) {
            // 封禁同步装配失败不能阻止插件其余功能启用
            callbackErrors.error("封禁同步初始化失败（插件其余功能不受影响）", t);
        }

        reporter.start();

        // 兜底检测：定时检查「局已结束但没收到结算事件」
        try {
            fallbackHandle = engine.schedule(() -> {
                try {
                    Payload.Match fallback = tracker.sampleAndDetectFallback(reporter.nameIndex());
                    if (fallback != null) {
                        reporter.observeMatch(fallback);
                    }
                } catch (Throwable t) {
                    log.error("兜底检测异常", t);
                }
            }, FALLBACK_CHECK_SECONDS, FALLBACK_CHECK_SECONDS, FALLBACK_TASK, FALLBACK_GROUP);
        } catch (Throwable t) {
            // 定时任务注册失败不影响上报主流程
            callbackErrors.error("注册兜底检测任务失败（上报不受影响）", t);
        }

        log.info("身份上报插件已启用 v" + VERSION
            + "；平台=" + engine.platformName()
            + "；数据目录=" + dir.getAbsolutePath()
            + "；上报=" + (config.uploadEnabled && !config.endpoint.isEmpty() ? "已启用" : "未配置（仅本地落盘）")
            + "；封禁同步=" + (config.banSyncEnabled
                ? ("已启用（闲时每 " + config.banSyncIntervalSeconds + "s，上限 "
                    + config.banMaxEntries + " 条）")
                : "已关闭"));
    }

    /** 停用。由具体平台的适配器在 {@code Plugin.onDisable()} 里调用。 */
    public void disable() {
        EngineAdapter.ScheduledHandle h = this.fallbackHandle;
        if (h != null) {
            try {
                h.cancel();
            } catch (Throwable t) {
                // 任务可能未注册（正常情况）—— 但**不能完全静默**：
                // 若取消失败，兜底检测任务会**继续运行**，在插件已停用后
                // 仍调用 reporter.observeMatch —— 那会访问已关闭的队列。
                //
                // 这里只 warn 不抛：停用流程必须走完（否则上报线程与缓冲不落盘）。
                if (log != null) {
                    log.warn("取消兜底检测任务失败（若为「任务未注册」可忽略）：" + t);
                }
            }
            this.fallbackHandle = null;
        }
        if (reporter != null) {
            reporter.close();
        }
        if (log != null) {
            log.info("身份上报插件已停止");
        }
    }

    /**
     * 框架兜底异常处理（由适配器的 {@code EventListenerHost.handleException} 转发）。
     *
     * <p>★ 必须走**降频器**：这个回调也在事件线程上，而服务端的
     * {@code Log.error(msg, throwable)} 会持 {@code errorLogLock}
     * 做同步磁盘 write + flush。直接调用会把「回调异常」变成
     * 「回调阻塞」——那正是本插件最不能出现的情况。
     */
    public void onFrameworkException(Throwable exception) {
        if (callbackErrors != null) {
            callbackErrors.error("事件监听异常", exception);
        }
    }

    // ------------------------------------------------------------------
    // EventSink 实现（引擎无关）
    // ------------------------------------------------------------------

    /** 玩家进服：采集身份 + IP。 */
    @Override
    public void onPlayerJoin(PlayerView p) {
        if (p == null || reporter == null) {
            return;
        }
        try {
            boolean ai = p.ai;

            // 记入名字映射（对局结算只有名字，靠这个翻译成 ID）
            reporter.nameIndex().remember(p.name, p.connectHexId);
            // 记入本局名单
            tracker.onPlayerPresent(p.name, p.connectHexId, ai, p.team);

            // 非阻塞入队
            //
            // ★ 第 9 轮：多传一个 `clientVersionSource`（来源标注）。
            //   适配器知道它取的是「引擎服务端构建标识」而不是客户端版本，
            //   由它显式声明，网站侧据此判断该分量是否有效。
            reporter.observeIdentity(
                p.connectHexId, p.name,
                p.ip, p.ipLong24, p.ipCountry, p.ipCountryAll,
                p.position, p.team,
                ai, p.admin, p.connectionAgreement, p.clientVersion,
                p.clientVersionSource);

            if (verbose()) {
                log.info("采集身份：id=" + p.connectHexId
                    + " name=" + p.name
                    + " ip=" + p.ip
                    + " ipLong24=" + p.ipLong24
                    + " country=" + p.ipCountry
                    + " countryAll=" + p.ipCountryAll
                    + " conn=" + p.connectionAgreement
                    + " ver=" + p.clientVersion
                    + " ai=" + ai);
            }
        } catch (Throwable t) {
            // ★ 用降频器：服务端 error(msg, throwable) 持锁写磁盘，
            // 直接调用会把「回调异常」变成「回调阻塞」
            callbackErrors.error("采集玩家身份失败", t);
        }
    }

    /**
     * 玩家重连。
     *
     * <p>与 {@link #onPlayerJoin} 同样处理 —— 重连意味着一次新的进服观测，
     * 会话配对由 {@code SessionTracker} 内部按 UID 处理。
     */
    @Override
    public void onPlayerReJoin(PlayerView p) {
        onPlayerJoin(p);
    }

    /**
     * 玩家离服：记录会话结束。
     *
     * <p><b>代打判定依赖这条</b>：只看进服无法发现
     * 「局中途离开、换个 IP 又回来」——那正是代打的典型特征。
     */
    @Override
    public void onPlayerLeave(PlayerView p) {
        if (p == null || reporter == null) {
            return;
        }
        try {
            // ★ 离服静默时长 = now - 引擎最后一次收到该连接数据的时间。
            //
            //   平台用它区分「掉线」（长时间无数据）与「主动离开」，
            //   是代打判定的重要维度。
            //
            //   ⚠️ 适配器已做容错：读不到时为 0。这里再钳一次区间，
            //      因为「时钟回拨」或「未初始化」都可能产生离谱的值。
            long silenceMs = 0;
            long last = p.lastReceivedTime;
            if (last > 0) {
                long delta = System.currentTimeMillis() - last;
                // 只接受合理区间：负数（时钟回拨）与
                // 超过 24h 的值一律视为「未知」
                if (delta >= 0 && delta <= 24L * 3600 * 1000) {
                    silenceMs = delta;
                }
            }

            // 注意：离服时连接可能已断开，IP 由 SessionTracker
            // 用进服时缓存的值补齐（这是正确做法）
            reporter.observeLeave(p.connectHexId, p.name, silenceMs);

            if (verbose()) {
                log.info("采集离服：id=" + p.connectHexId + " name=" + p.name
                    + " silenceMs=" + silenceMs);
            }
        } catch (Throwable t) {
            callbackErrors.error("处理离服事件失败", t);
        }
    }

    /** 开局：重置本局名单。 */
    @Override
    public void onGameStart() {
        if (tracker == null) {
            return;
        }
        try {
            tracker.onGameStart();
        } catch (Throwable t) {
            callbackErrors.error("处理开局事件失败", t);
        }
    }

    /** 结算：有数据用数据，没数据用自维护名单兜底。 */
    @Override
    public void onGameOver(Object data) {
        if (tracker == null || reporter == null) {
            return;
        }
        try {
            Payload.Match match = tracker.finish(data, reporter.nameIndex());
            if (match != null) {
                reporter.observeMatch(match);
                if (verbose()) {
                    log.info("采集对局：" + match.matchId
                        + " 来源=" + match.verdictSource
                        + " 地图=" + match.mapName
                        + " 人数=" + match.players.size()
                        + " 时长=" + match.durationSeconds + "s");
                }
            }
        } catch (Throwable t) {
            callbackErrors.error("处理结算事件失败", t);
        }
    }

    private boolean verbose() {
        return config != null && "verbose".equalsIgnoreCase(config.logLevel);
    }

}
