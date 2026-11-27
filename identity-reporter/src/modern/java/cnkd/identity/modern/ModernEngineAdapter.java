package cnkd.identity.modern;

import cnkd.identity.BanEngine;
import cnkd.identity.EngineBanBridge;
import cnkd.identity.IdentityReporterPlugin;
import cnkd.identity.LogSink;
import cnkd.identity.platform.EngineAdapter;
import cnkd.identity.platform.PlayerView;
import cnkd.identity.platform.ServerStateReader;

import net.rwhps.server.core.thread.Threads;
import net.rwhps.server.game.event.EventManage;
import net.rwhps.server.game.event.core.EventListenerHost;
import net.rwhps.server.game.event.game.PlayerJoinEvent;
import net.rwhps.server.game.event.game.PlayerLeaveEvent;
import net.rwhps.server.game.event.game.ServerGameOverEvent;
import net.rwhps.server.game.event.game.ServerGameStartEvent;
import net.rwhps.server.game.manage.HeadlessModuleManage;
import net.rwhps.server.game.manage.PlayerManage;
import net.rwhps.server.game.player.PlayerHess;
import net.rwhps.server.game.room.ServerRoom;
import net.rwhps.server.net.core.server.AbstractNetConnect;
import net.rwhps.server.net.core.server.AbstractNetConnectServer;
import net.rwhps.server.plugin.Plugin;
import net.rwhps.server.util.annotations.core.EventListenerHandler;
import net.rwhps.server.util.file.FileUtils;
import net.rwhps.server.util.inline.InlineUtils;
import net.rwhps.server.util.log.Log;

import java.util.concurrent.TimeUnit;

/**
 * ★ **新版** HPS 引擎适配器（默认打包版本）。
 *
 * <h2>职责：只做「引擎 ↔ 核心」的翻译</h2>
 *
 * <ol>
 *   <li>{@code Plugin} 生命周期 → {@link IdentityReporterPlugin#enable()} / {@code disable()}</li>
 *   <li>新版事件模型（{@code EventManage} + {@code @EventListenerHandler}）
 *       → 核心层的 {@code EventSink} 回调</li>
 *   <li>引擎对象 {@code PlayerHess} → 不可变的 {@link PlayerView} 值对象</li>
 *   <li>新版封禁 API（{@code banIp24} 等）→ {@link BanEngine}</li>
 *   <li>新版房间状态（{@code HeadlessModuleManage}）→ {@link ServerStateReader}</li>
 * </ol>
 *
 * <h2>★ 为什么事件接线放在适配器里（而不是核心层）</h2>
 *
 * 两代的注册**方向相反**：
 * <pre>
 *   新版：框架调用 Plugin.registerEvents(EventManage)   ← 「框架推给我」
 *   旧版：框架调用 Plugin.registerEvents() 并接收返回值  ← 「我返回给框架」
 * </pre>
 * 无法用一个统一方法表达。硬统一会得到一个别扭且易错的接口
 * （我第一版就写成了「适配器 → 核心 → 适配器」的循环）。
 * 因此让各适配器**自己**完成接线 —— 它继承的 {@code Plugin} 基类
 * 已经提供了正确的方法签名，核心层完全不需要知道事件是怎么注册的。
 *
 * <h2>★ 为什么读取要「一次性复制成值对象」</h2>
 *
 * 引擎对象在离服后可能失效（连接断开）。在事件回调里**立刻读出**
 * 并构造不可变的 {@link PlayerView}，核心层拿到的是安全快照，
 * 不会因为引擎对象变化而读到脏值或 NPE。
 */
public final class ModernEngineAdapter extends Plugin implements EngineAdapter {

    private static final String TAG = "[IdentityReporter] ";

    /** 核心插件（业务逻辑，零引擎依赖）。 */
    private IdentityReporterPlugin plugin;

    /** 封禁桥：本包内唯一直接依赖引擎封禁类型的类。 */
    private EngineBanBridge banBridge;

    // ------------------------------------------------------------------
    // EngineAdapter：平台信息
    // ------------------------------------------------------------------

    @Override
    public String platformName() {
        return "modern";
    }

    // ------------------------------------------------------------------
    // Plugin 生命周期 → 核心插件
    // ------------------------------------------------------------------

    @Override
    public void onEnable() {
        plugin = new IdentityReporterPlugin(this);
        plugin.enable();
    }

    @Override
    public void onDisable() {
        IdentityReporterPlugin p = this.plugin;
        if (p != null) {
            p.disable();
            this.plugin = null;
        }
    }

    /**
     * ★ 新版事件注册入口 —— 由框架调用，参数是框架给的事件管理器。
     *
     * <p>这是与旧版**差异最大**的一处。旧版的同名方法是
     * {@code AbstractEvent registerEvents()}（无参、有返回值）。
     */
    @Override
    public void registerEvents(EventManage eventManage) {
        final IdentityReporterPlugin core = this.plugin;
        if (core == null) {
            Log.warn(TAG + "registerEvents 时核心插件尚未初始化，事件未注册");
            return;
        }
        eventManage.registerListener(new EventListenerHost() {

            @Override
            public void handleException(Throwable exception) {
                // 框架兜底异常处理：同样在**事件线程**上。
                // 不在这里直接写日志 —— 服务端 error(msg, throwable) 会持锁
                // 写磁盘，直接调用会把「回调异常」变成「回调阻塞」。
                core.onFrameworkException(exception);
            }

            /** 玩家进服：采集身份 + IP。 */
            @EventListenerHandler
            public void onPlayerJoin(PlayerJoinEvent event) {
                core.onPlayerJoin(toView(event.getPlayer(), logSink()));
            }

            /** 开局：重置本局名单。 */
            @EventListenerHandler
            public void onGameStart(ServerGameStartEvent event) {
                core.onGameStart();
            }

            /** 玩家离服：记录会话结束（代打判定依赖这条）。 */
            @EventListenerHandler
            public void onPlayerLeave(PlayerLeaveEvent event) {
                core.onPlayerLeave(toView(event.getPlayer(), logSink()));
            }

            /** 结算：有数据用数据，没数据用自维护名单兜底。 */
            @EventListenerHandler
            public void onGameOver(ServerGameOverEvent event) {
                core.onGameOver(event.getGameOverData());
            }
        });
    }

    // ------------------------------------------------------------------
    // EngineAdapter：调度
    // ------------------------------------------------------------------

    @Override
    public ScheduledHandle schedule(Runnable task, long initialDelaySeconds,
                                    long periodSeconds, String name, String group) {
        try {
            Threads.newTimedTask(name, group, "cnkd identity reporter task",
                (int) initialDelaySeconds, (int) periodSeconds, TimeUnit.SECONDS, task);
            return () -> Threads.closeTimeTask(name, group);
        } catch (Throwable t) {
            // 注册失败返回 null，调用方（核心层）会记录并继续
            return null;
        }
    }

    @Override
    public String dataDirectory() {
        try {
            FileUtils dataDir = getPluginDataFileUtils();
            java.io.File dir = dataDir.getFile();   // FileUtils.getFile()（javap 实证）
            return dir == null ? null : dir.getAbsolutePath();
        } catch (Throwable t) {
            return null;
        }
    }

    @Override
    public LogSink logSink() {
        /*
         * ★★★ R17：用 CappedLogSink 包一层（限制主动报错日志 20 条/进程）
         *
         * ## 为什么在这里包，而不是逐个改调用点
         * ```
         * 全插件有 **27 处**直接调 `log.error(...)`（绕过 CallbackErrorLog）：
         *   HttpBanSource / Uploader / LocalBuffer / Reporter / PluginConfig ...
         * ⇒ 若只限 CallbackErrorLog ⇒ 上限**形同虚设**
         * ⇒ ★ 而 `logSink()` 是**唯一的出口** ⇒ 在这里包一层覆盖全部
         * ```
         *
         * ## 为什么每次调用都 new 一个 CappedLogSink
         * ```
         * · CappedLogSink 的计数器是 **static**（进程级）⇒ 多实例共享同一份额度
         * · delegate（ServerLogSink）本身无状态 ⇒ 每次 new 无开销
         * ⇒ 不必缓存单例（缓存反而要处理并发初始化）
         * ```
         */
        return new cnkd.identity.CappedLogSink(new ServerLogSink());
    }

    /**
     * 引擎自报的 serverID（modern 有这个概念）。
     *
     * <p>取 {@code Data.getConfigServer().getServerID()} ——
     * 实测各实例不同（{@code dSihm} / {@code cAPdq}）。
     *
     * <p>⚠️ <b>不要用 {@code Data.SERVER_ID}</b>：它是库常量
     * {@code "net.rwhps.server"}，所有实例相同（本轮缺陷的根因）。
     *
     * <p>⚠️ 整体包 {@code Throwable}：{@code configServer} 在引擎完全
     * 启动前可能为 {@code null}，且不同版本字段可能有差异。
     * 取不到就返回 null，由 {@code ServerIdentity} 回退。
     */
    @Override
    public String engineServerId() {
        try {
            // ⚠️ 用**静态字段** `Data.configServer`，不是 `Data.getConfigServer()`：
            //    后者是**实例方法**（javap 实证：`public final BeanServerConfig
            //    getConfigServer()`），从静态上下文调用会编译失败
            //    （实测报 "non-static method cannot be referenced from a static context"）。
            //    静态字段 `public static BeanServerConfig configServer` 才是可直接访问的。
            net.rwhps.server.data.bean.BeanServerConfig cfg =
                net.rwhps.server.data.global.Data.configServer;
            if (cfg == null) {
                return null;
            }
            String id = cfg.getServerID();
            return (id == null || id.trim().isEmpty()) ? null : id.trim();
        } catch (Throwable t) {
            // 引擎未就绪 / 版本差异 —— 取不到就回退
            return null;
        }
    }

    /**
     * 游戏端口。
     *
     * <p>⚠️ <b>端口陷阱</b>：{@code BeanServerConfig} 的 26 个字段里
     * **没有 port**（实测 javap）—— 若写成 {@code getConfigServer().getPort()}
     * 会**编译失败**。正确位置是 {@code BeanCoreConfig.getPort()}，
     * 访问路径为 {@code Data.getConfig()}。
     *
     * <p>另有一组管理端口（{@code rconPort} / {@code webPort}），
     * **那不是游戏端口**，误用会让平台显示错误端口。
     *
     * @return 端口；取不到返回 {@code 0}（0 = 未知，绝不编造）
     */
    @Override
    public int gamePort() {
        try {
            // ⚠️ 同样用**静态字段** `Data.config`（不是实例方法 `getConfig()`）
            net.rwhps.server.data.bean.BeanCoreConfig cfg =
                net.rwhps.server.data.global.Data.config;
            return cfg == null ? 0 : cfg.getPort();
        } catch (Throwable t) {
            return 0;
        }
    }

    // ------------------------------------------------------------------
    // EngineAdapter：封禁与房间状态
    // ------------------------------------------------------------------

    @Override
    public BanEngine banEngine() {
        try {
            if (banBridge == null) {
                banBridge = new EngineBanBridge(logSink());
            }
            return banBridge;
        } catch (Throwable t) {
            return null;
        }
    }

    @Override
    public ServerStateReader serverState() {
        return new ModernServerState();
    }

    // ------------------------------------------------------------------
    // 玩家对象 → 值对象
    // ------------------------------------------------------------------

    /**
     * 把引擎的 {@code PlayerHess} 复制成不可变的 {@link PlayerView}。
     *
     * <p>★ <b>每个读取都独立容错</b>：
     * <ul>
     *   <li>{@code getCon()} 在离服时可能为 null</li>
     *   <li>{@code getVersion()} 是 abstract，个别实现未覆写会抛异常</li>
     *   <li>{@code getLastReceivedTime()} 可能返回 0（未初始化）</li>
     * </ul>
     * 任何一项失败都只让**那个字段**为 null/0，绝不让整条身份记录丢失 ——
     * UID 与名字才是主数据。
     */
    static PlayerView toView(PlayerHess p, LogSink log) {
        PlayerView.Builder b = new PlayerView.Builder();
        if (p == null) {
            return b.connectHexId(null).name("").build();
        }

        // ---- 基础字段 ----
        try {
            b.connectHexId(p.getConnectHexID());
        } catch (Throwable ignored) {
            b.connectHexId(null);
        }
        try {
            b.name(p.getName());
        } catch (Throwable ignored) {
            b.name("");
        }
        try {
            b.position(p.getPosition());
        } catch (Throwable ignored) {
            // 位置读不到按 0
        }
        try {
            b.team(p.getTeam());
        } catch (Throwable ignored) {
            // 队伍读不到按 0
        }
        try {
            b.ai(p.isAi());
        } catch (Throwable ignored) {
            // AI 标记读不到按 false（保守：当作真人，宁可多采集）
        }
        try {
            b.admin(p.isAdmin());
        } catch (Throwable ignored) {
            // 管理员标记读不到按 false
        }

        // ---- 连接相关字段（最可能失败的一组）----
        try {
            Object con = p.getCon();
            if (con != null) {
                // ★ 只有 V1 能拿到连接对象（V2 类加载器硬拒绝 net.rwhps.*）。
                //
                // ⚠️ `coverConnect` 的参数类型是 **`AbstractNetConnectServer`**
                //    （一个接口），不是 Object —— 必须先收窄再传。
                //    直接传 Object 会编译失败（我第一版就踩了这个）。
                if (con instanceof AbstractNetConnectServer) {
                    AbstractNetConnect anc =
                        InlineUtils.coverConnect((AbstractNetConnectServer) con);
                    b.ip(anc.getIp());
                    b.ipLong24(anc.getIpLong24());
                    b.ipCountry(anc.getIpCountry());
                    b.ipCountryAll(anc.getIpCountryAll());
                    b.connectionAgreement(anc.getUseConnectionAgreement());
                    b.lastReceivedTime(anc.getLastReceivedTime());

                    // ★ 单独 try/catch：getVersion() 是 abstract 方法，
                    //   若某个连接实现未覆写或抛异常，**不能让整个采集失败** ——
                    //   版本只是附加分析字段，IP 与 UID 才是主数据。
                    try {
                        // ★★★ 如实标注：这是**服务端**引擎构建标识，不是客户端版本。
                        //
                        // 根因（javap 反编译生产 Server-All.jar）：
                        //   GameVersionServer.getVersion() 的字节码是
                        //     ldc "1.15 RW-HPS" ; areturn        ← 硬编码常量
                        //   ⇒ 它**不随连接的客户端变化**。
                        //
                        // 引擎里只有两个类继承 AbstractNetConnect（即只有两处实现
                        // getVersion），两处都是硬编码：
                        //   GameVersionServer → "1.15 RW-HPS"
                        //   GameVersionRelay  → "1.15 RELAY"
                        // 且 getClientVersion() / getSupportedversionGame() 同样是
                        // 硬编码（176 / "1.15"），ConnectionAgreement 无版本字段。
                        // ⇒ 真正的客户端版本**在本引擎中不可得**（能力边界）。
                        // ⚠️ 请勿再尝试「换个方法取」—— 已穷举证明。
                        b.clientVersion(anc.getVersion());
                        b.clientVersionSource("engine-server-build");
                    } catch (Throwable verErr) {
                        if (log != null) {
                            log.warn("读取协议版本失败（已忽略，不影响身份上报）");
                        }
                    }
                }
            }
        } catch (Throwable t) {
            // 连接对象不可用：IP 系列保持 null。
            // SessionTracker 会用进服时缓存的值补齐（离服场景的正常路径）。
            if (log != null) {
                log.warn("读取连接信息失败（IP 将不可用）：" + t);
            }
        }

        return b.build();
    }

    // ------------------------------------------------------------------
    // 房间状态（新版：HeadlessModuleManage）
    // ------------------------------------------------------------------

    /**
     * 新版引擎的房间状态读取。
     *
     * <h2>★ 必须与重构前的 {@code EngineBanBridge.isIdle()} **逐分支等价**</h2>
     *
     * 重构把这段逻辑从 {@code EngineBanBridge} 搬到这里。搬家时极易
     * 把「保守方向」搬反 —— 我在第一版就真的搬反了：
     *
     * <pre>
     *   原版：room == null  → return false（不闲）
     *   我的第一版：room == null → pm = null → humans = 0 → return true（闲）❌
     * </pre>
     *
     * 这个差别很危险：{@code room == null} 意味着**引擎未就绪**，
     * 此时说「闲」会让封禁同步在网络/引擎状态不明时执行 I/O，
     * 正好违反本类的容错约定（不确定 → 当作不闲）。
     *
     * <p>因此下面每个「拿不到」的分支都**显式 return false**，
     * 与 {@code EngineBanBridge} 的原始实现一一对应。
     */
    private static final class ModernServerState implements ServerStateReader {
        @Override
        public boolean isIdle() {
            try {
                if (!HeadlessModuleManage.INSTANCE.initHPS()) {
                    return false;   // 引擎未就绪 → 保守当作不闲
                }
                ServerRoom room = HeadlessModuleManage.INSTANCE.getHps().getRoom();
                if (room == null) {
                    return false;   // ★ 拿不到房间 → 保守当作不闲（不可省略）
                }
                if (room.isStartGame()) {
                    return false;   // 对局中 → 不闲
                }
                // ⚠️ `getPlayerManage()` 在 **room** 上，不是 `getHps()` 上
                //    —— 后者属于 AbstractGameModule，没有这个方法。
                PlayerManage pm = room.getPlayerManage();
                if (pm == null) {
                    return false;   // ★ 拿不到玩家管理 → 保守当作不闲
                }
                // 不在对局中，且没有真人（大厅里可能有人在等开局）
                return pm.countConnectedHumanPlayers() == 0;
            } catch (Throwable t) {
                // ★ 保守方向：不确定时当作「不闲」，跳过本轮同步。
                //   最坏情况只是封禁名单晚几分钟更新，而**不会**影响玩家。
                return false;
            }
        }

        @Override
        public boolean isRoomPlaying() {
            try {
                if (!HeadlessModuleManage.INSTANCE.initHPS()) {
                    return false;
                }
                ServerRoom room = HeadlessModuleManage.INSTANCE.getHps().getRoom();
                return room != null && room.isStartGame();
            } catch (Throwable t) {
                // 保守方向：不确定时当作「不在对局」→ 兜底检测会触发收尾。
                // 宁可多收尾一次，也不要永远卡在「认为还在对局」。
                return false;
            }
        }
    }

    // ------------------------------------------------------------------
    // 日志
    // ------------------------------------------------------------------

    /** 把核心层的日志接到新版服务端日志上。 */
    private static final class ServerLogSink implements LogSink {
        @Override
        public void info(String message) {
            Log.info(TAG + message);
        }

        @Override
        public void warn(String message) {
            Log.warn(TAG + message);
        }

        @Override
        public void error(String message) {
            Log.error(TAG + message);
        }

        @Override
        public void error(String message, Throwable error) {
            Log.error(TAG + message, error);
        }
    }
}
