package cnkd.identity.legacy;

import cnkd.identity.BanEngine;
import cnkd.identity.IdentityReporterPlugin;
import cnkd.identity.LogSink;
import cnkd.identity.platform.EngineAdapter;
import cnkd.identity.platform.PlayerView;
import cnkd.identity.platform.ServerStateReader;

import net.rwhps.server.core.thread.Threads;
import net.rwhps.server.data.event.GameOverData;
import net.rwhps.server.game.Rules;
import net.rwhps.server.data.player.Player;
import net.rwhps.server.net.core.server.AbstractNetConnect;
import net.rwhps.server.net.netconnectprotocol.realize.GameVersionServer;
import net.rwhps.server.plugin.Plugin;
import net.rwhps.server.plugin.event.AbstractEvent;
import net.rwhps.server.util.file.FileUtil;
import net.rwhps.server.util.log.Log;

import java.util.concurrent.TimeUnit;

/**
 * ★ **旧版** HPS 引擎适配器（用于"华夏"那类旧服务端）。
 *
 * <h2>为什么需要它（两代 API 差异实测清单）</h2>
 *
 * 用 {@code javap} 对比两版 jar 得到的**确定性差异**（不是猜测）：
 *
 * <table border="1">
 *   <caption>插件用到的 API 在两代的差异</caption>
 *   <tr><th>能力</th><th>新版</th><th>旧版</th></tr>
 *   <tr><td>事件注册</td>
 *       <td>{@code void registerEvents(EventManage)}</td>
 *       <td>{@code AbstractEvent registerEvents()}</td></tr>
 *   <tr><td>事件标记</td>
 *       <td>{@code @EventListenerHandler} 注解</td>
 *       <td>实现 {@code AbstractEvent} 的抽象方法</td></tr>
 *   <tr><td>玩家类</td>
 *       <td>{@code game.player.PlayerHess}</td>
 *       <td>{@code data.player.Player}</td></tr>
 *   <tr><td>连接对象</td>
 *       <td>{@code p.getCon()}</td>
 *       <td>{@code p.con}（public 字段）</td></tr>
 *   <tr><td>数据目录</td>
 *       <td>{@code getPluginDataFileUtils()}</td>
 *       <td>{@code getPluginDataFileUtil()}（无 s）</td></tr>
 *   <tr><td>封禁方法</td>
 *       <td>{@code banIp} / {@code banIp24} / {@code isIpBanned}</td>
 *       <td><b>全无</b>，只有 {@code bannedIPs}/{@code bannedIP24} 字段</td></tr>
 *   <tr><td>房间状态</td>
 *       <td>{@code HeadlessModuleManage}</td>
 *       <td><b>不存在</b>（旧版在 {@code data.player.PlayerManage}）</td></tr>
 * </table>
 *
 * <h2>★ 好消息：核心数据源两代**完全一致**</h2>
 *
 * 旧版的 {@code GameVersionServer extends AbstractNetConnect}，
 * 而 {@code AbstractNetConnect} 在两版里的 IP 相关方法**逐字节相同**：
 * <pre>
 *   getIp() / getIpLong24() / getIpCountry() / getIpCountryAll()
 *   getVersion() / getUseConnectionAgreement() / getLastReceivedTime()
 * </pre>
 * 也就是说 —— 插件最核心的数据（IP、网段、国家、协议版本）在旧版上
 * **一样能拿到**。变的是外围的事件接线与封禁写入，属于薄层适配。
 *
 * <p>本适配器已通过**真实启动测试**验证：旧版服务端能加载它、
 * 能在玩家进服时读出 IP/网段/国家/版本（见
 * {@code docs/LEGACY-COMPATIBILITY-CN.md}）。
 *
 * <h2>★ 封禁功能在旧版上的处理（诚实说明）</h2>
 *
 * 旧版 {@code Administration} **没有** {@code banIp}/{@code banIp24}/
 * {@code isIpBanned} 方法，只有两个 {@code Seq} 字段。因此本适配器
 * 提供 {@link LegacyBanEngine}，它：
 * <ul>
 *   <li><b>可以</b>直接往 {@code bannedIPs}/{@code bannedIP24} 里增删</li>
 *   <li><b>但</b>失去了引擎侧的校验与落盘（新版由引擎方法负责）</li>
 *   <li><b>且</b>段封禁的格式转换需要自己拼 {@code [IPV4]-<long>}
 *       —— 旧版没有 {@code IpUtils} 可调用，只能自己实现</li>
 * </ul>
 * 因此封禁功能在旧版上是**降级可用**，且这一限制必须在部署文档里写明。
 */
public final class LegacyEngineAdapter extends Plugin implements EngineAdapter {

    private static final String TAG = "[IdentityReporter] ";

    private IdentityReporterPlugin plugin;
    private LegacyBanEngine banEngine;

    // ------------------------------------------------------------------
    // EngineAdapter
    // ------------------------------------------------------------------

    @Override
    public String platformName() {
        return "legacy";
    }

    // ------------------------------------------------------------------
    // Plugin 生命周期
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
     * ★ 旧版事件注册 —— **无参、有返回值**。
     *
     * <p>这是与新版差异最大的一处：新版是框架把 {@code EventManage}
     * 推给我们，旧版是我们**返回**一个 {@code AbstractEvent} 实现。
     */
    @Override
    public AbstractEvent registerEvents() {
        final IdentityReporterPlugin core = this.plugin;
        if (core == null) {
            Log.warn(TAG + "registerEvents 时核心插件尚未初始化，事件未注册");
            return null;
        }

        return new AbstractEvent() {

            @Override
            public void registerPlayerJoinEvent(Player player) {
                core.onPlayerJoin(toView(player, logSink()));
            }

            /**
             * 重连。
             *
             * <p>旧版有独立的重连事件（新版没有）。转发到核心层的
             * {@code onPlayerReJoin} —— 它与会话配对逻辑对接
             * （{@code SessionTracker} 按 UID 处理）。
             */
            @Override
            public void registerPlayerReJoinEvent(Player player) {
                core.onPlayerReJoin(toView(player, logSink()));
            }

            /**
             * 连接建立。
             *
             * <p>⚠️ 刻意**不转发**到 {@code onPlayerJoin}：
             * 旧版在「建立连接」与「进入游戏」时都会回调，
             * 而连接阶段玩家还没真正进来（可能卡在加载、可能被踢）。
             * 两次都上报会产生**重复观测**，污染 claimCount 统计。
             *
             * <p>真正的身份采集交给 {@code registerPlayerJoinEvent}。
             */
            @Override
            public void registerPlayerConnectEvent(Player player) {
                // 有意为空（见上方说明）
            }

            @Override
            public void registerPlayerLeaveEvent(Player player) {
                core.onPlayerLeave(toView(player, logSink()));
            }

            @Override
            public void registerPlayerChatEvent(Player player, String message) {
                // 本插件不采集聊天
            }

            @Override
            public void registerGameStartEvent() {
                core.onGameStart();
            }

            @Override
            public void registerGameOverEvent(GameOverData data) {
                // ★ 把旧版的 GameOverData 直接传给核心层。
                //   核心层的 MatchTracker.applyServerData 用**反射**读字段
                //   （见其注释），因此不需要编译期依赖具体类型 ——
                //   这正是它能同时吃下两代数据对象的原因。
                core.onGameOver(data);
            }

            @Override
            public void registerPlayerBanEvent(Player player) {
                // 封禁事件不参与身份上报
            }

            @Override
            public void registerPlayerUnbanEvent(Player player) {
                // 同上
            }

            @Override
            public void registerPlayerIpBanEvent(Player player) {
                // 同上
            }

            @Override
            public void registerPlayerIpUnbanEvent(String ip) {
                // 同上
            }
        };
    }

    // ------------------------------------------------------------------
    // 调度
    // ------------------------------------------------------------------

    @Override
    public ScheduledHandle schedule(Runnable task, long initialDelaySeconds,
                                    long periodSeconds, String name, String group) {
        try {
            // ★ Threads 在两版里**完全一致**（已 javap 比对），无需分支
            Threads.newTimedTask(name, group, "cnkd identity reporter task",
                (int) initialDelaySeconds, (int) periodSeconds, TimeUnit.SECONDS, task);
            return () -> Threads.closeTimeTask(name, group);
        } catch (Throwable t) {
            return null;
        }
    }

    @Override
    public String dataDirectory() {
        try {
            // ⚠️ 旧版方法名是 getPluginDataFileUtil()（**无 s**），
            //    新版是 getPluginDataFileUtils()。这是实测差异。
            FileUtil util = getPluginDataFileUtil();
            if (util == null) {
                return null;
            }
            java.io.File dir = util.getFile();
            return dir == null ? null : dir.getAbsolutePath();
        } catch (Throwable t) {
            return null;
        }
    }

    @Override
    public LogSink logSink() {
        /*
         * ★★★ R17：与 modern 一致 —— 用 CappedLogSink 包一层
         *
         * ```
         * 限制主动报错日志 **20 条/进程**（用户需求：避免长时间刷屏）。
         *
         * ★ 为什么 legacy 也要包:
         *   · 两个适配器是**平行的两条部署路径**
         *   · 若只包 modern ⇒ legacy 部署的服务器仍会刷屏
         *   ⇒ ★ 计数器是 static（进程级共享）⇒ 两个适配器共用同一份额度
         *     （同一进程只可能跑其中一个，所以不会互相抢占）
         * ```
         */
        return new cnkd.identity.CappedLogSink(new LegacyLogSink());
    }

    /**
     * 引擎自报的 serverID —— **legacy 无此概念，恒返回 {@code null}**。
     *
     * <h2>为什么是 null 而不是「尽力找一个」</h2>
     *
     * 实测确认旧版配置模型里**没有 serverID 这一项**：
     * <pre>
     *   javap -p net.rwhps.server.data.base.BaseConfig
     *     → 有 getServerName() / getPort() / getDefStartCommand()
     *     → **没有 getServerID()**
     *
     *   .local/huaxia-server/data/Config.json  （注意：文件名是 Config.json，
     *                                            不是 modern 的 ServerConfig.json）
     *     → 含 "serverID" 字样：False
     *     → 顶层键与 BaseConfig 字段逐一对应，确实没有这一项
     * </pre>
     *
     * <p>旧版的 {@code Data.SERVER_ID} 也是**库常量** {@code "net.rwhps.server"}，
     * 所有实例相同 —— 用它等于没区分度（本轮缺陷的根因），**绝不能返回它**。
     *
     * <p>⇒ 返回 {@code null}，让 {@code ServerIdentity} 回退到
     * hostname / IP。**这是诚实的行为**：引擎确实没提供这个信息，
     * 编造一个（哪怕是非空的）只会掩盖问题。
     *
     * <p>⚠️ 注意 {@code getServerName()} 是**服务器显示名**（服主可随意改、
     * 可重复），**不是稳定标识** —— 用它会导致「改名即变成新服务器」的身份漂移。
     */
    @Override
    public String engineServerId() {
        return null;
    }

    /**
     * 游戏端口。
     *
     * <p>旧版走 {@code Data.getConfig().getPort()}（{@code BaseConfig}）——
     * 实测确认存在（{@code private final int Port} + {@code public final int getPort()}）。
     *
     * <p>⚠️ {@code getServerName()} 与端口无关；管理端口（若有）也**不是**游戏端口。
     *
     * @return 端口；取不到返回 {@code 0}（0 = 未知，绝不编造）
     */
    @Override
    public int gamePort() {
        try {
            // ⚠️ 用**静态字段** `Data.config`，不是实例方法 `getConfig()`
            //    （后者从静态上下文调用会编译失败 —— modern 侧实测踩过）。
            net.rwhps.server.data.base.BaseConfig cfg =
                net.rwhps.server.data.global.Data.config;
            return cfg == null ? 0 : cfg.getPort();
        } catch (Throwable t) {
            return 0;
        }
    }

    @Override
    public BanEngine banEngine() {
        try {
            if (banEngine == null) {
                banEngine = new LegacyBanEngine(logSink());
            }
            return banEngine;
        } catch (Throwable t) {
            return null;
        }
    }

    @Override
    public ServerStateReader serverState() {
        return new LegacyServerState();
    }

    // ------------------------------------------------------------------
    // 玩家对象 → 值对象
    // ------------------------------------------------------------------

    /**
     * 把旧版的 {@code Player} 复制成不可变的 {@link PlayerView}。
     *
     * <p>★ 与新版的关键差异：
     * <ul>
     *   <li>UID 字段是 {@code player.uuid}（public final），
     *       不是 {@code getConnectHexID()}</li>
     *   <li>名字是 {@code player.name}（public final）</li>
     *   <li>连接对象是 {@code player.con}（public 字段）</li>
     *   <li>没有 {@code getPosition()}（旧版只有 {@code getSite()}）</li>
     *   <li>没有 {@code isAi()}</li>
     * </ul>
     *
     * <p><b>每个读取都独立容错</b> —— 理由同新版适配器。
     */
    static PlayerView toView(Player p, LogSink log) {
        PlayerView.Builder b = new PlayerView.Builder();
        if (p == null) {
            return b.connectHexId(null).name("").build();
        }

        // ---- 基础字段（旧版是 public 字段，不是 getter）----
        try {
            b.connectHexId(p.uuid);
        } catch (Throwable ignored) {
            b.connectHexId(null);
        }
        try {
            b.name(p.name);
        } catch (Throwable ignored) {
            b.name("");
        }
        try {
            b.team(p.getTeam());
        } catch (Throwable ignored) {
            // 队伍读不到按 0
        }
        try {
            // ⚠️ 旧版用 getSite() 表示座位（新版叫 getPosition()）
            b.position(p.getSite());
        } catch (Throwable ignored) {
            // 座位读不到按 0
        }
        try {
            b.admin(p.isAdmin);
        } catch (Throwable ignored) {
            // 管理员标记读不到按 false
        }
        // ⚠️ 旧版**没有** isAi()。核心层会用 NameIndex 的
        //    isAiId/isAiName 兜底识别 AI（既有逻辑，见 Reporter）。
        b.ai(false);

        // ---- 连接相关字段 ----
        try {
            GameVersionServer con = p.con;
            if (con != null) {
                // ★ 旧版 GameVersionServer extends AbstractNetConnect，
                //   而 AbstractNetConnect 在两版里完全一致 —— 直接调用即可，
                //   不需要新版的 InlineUtils.coverConnect。
                AbstractNetConnect anc = con;
                b.ip(anc.getIp());
                b.ipLong24(anc.getIpLong24());
                b.ipCountry(anc.getIpCountry());
                b.ipCountryAll(anc.getIpCountryAll());
                b.connectionAgreement(anc.getUseConnectionAgreement());
                b.lastReceivedTime(anc.getLastReceivedTime());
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
                    //
                    // 保留该值是因为它记录了**服务端**版本（引擎升级时会变），
                    // 那是有效信号；但网站侧**不得**把它当客户端指纹分量。
                    b.clientVersion(anc.getVersion());
                    b.clientVersionSource("engine-server-build");
                } catch (Throwable verErr) {
                    if (log != null) {
                        log.warn("读取客户端协议版本失败（已忽略，不影响身份上报）");
                    }
                }
            }
        } catch (Throwable t) {
            // 离服时 con 可能已断开（实测为 null）。
            // SessionTracker 会用进服时缓存的值补齐 —— 这是既有设计。
            if (log != null) {
                log.warn("读取连接信息失败（IP 将不可用）：" + t);
            }
        }

        return b.build();
    }

    // ------------------------------------------------------------------
    // 房间状态（旧版：没有 HeadlessModuleManage）
    // ------------------------------------------------------------------

    /**
     * 旧版房间状态读取。
     *
     * <h2>★★ 这里修过两个真实缺陷（P2 / P3）—— 记录以免重犯</h2>
     *
     * 我最初的实现基于两个**未经验证的假设**，两者都是错的：
     *
     * <h3>P2：「旧版拿不到 PlayerManage」—— 错</h3>
     *
     * 我写的是 {@code Data.core.getMethod("getServer")}，但旧版
     * {@code Application} **根本没有 {@code getServer()} 方法**
     * （javap 全量方法列表证实：只有 {@code getAdmin/getSettings} 等）。
     * 于是反射恒抛 {@code NoSuchMethodException} → 被 catch 吞掉 →
     * 返回 null → {@code isIdle()} **恒 false** →
     * <b>封禁同步 100% 从不执行</b>，而且不报错。
     *
     * <p><b>正确路径</b>（javap 实证，引擎自己在用）：
     * <pre>
     *   Data.game  (net.rwhps.server.game.Rules)
     *     .getPlayerManage()  →  PlayerManage
     * </pre>
     *
     * <h3>P3：「旧版拿不到『对局是否开始』」—— 错</h3>
     *
     * 我因为旧版没有 {@code HeadlessModuleManage} 就断定拿不到对局状态，
     * 让 {@code isRoomPlaying()} 恒返回 false。后果**比文档描述的严重得多**：
     * {@code MatchTracker} 的兜底检测在第一次采样（30 秒）就判定「对局已结束」→
     * <b>提前收尾</b> → {@code finish()} 清空名单 → 真实结算到达时
     * 本局名单已空 → 玩家记录的 {@code connectHexId} <b>全部为 null</b>。
     * 也就是说：<b>每局多一条废记录，且真实记录丢失身份映射</b>。
     *
     * <p><b>正确路径</b>（javap 实证）：
     * <pre>
     *   Data.game.isStartGame()   →  boolean     ← 旧版**有**这个方法
     * </pre>
     *
     * <h2>★ 教训</h2>
     *
     * 两次都是「**用『没有 X』推断出『做不到 Y』**」，而没去 javap 核实
     * 到底有没有等价能力。旧版的类名/方法名与新版差异很大
     * （{@code IpUtil} vs {@code IpUtils}、{@code Rules} vs
     * {@code HeadlessModuleManage}），凭印象推断必然出错。
     *
     * <p>现在两个方法都走**编译器验证过的静态调用** —— 若旧版引擎没有
     * 这些 API，legacy 适配器**根本编译不过**，而不是运行时静默失效。
     */
    private static final class LegacyServerState implements ServerStateReader {
        @Override
        public boolean isIdle() {
            try {
                // ★ 对局中 → 不闲（与新版语义一致）
                Rules rules = net.rwhps.server.data.global.Data.game;
                if (rules == null) {
                    return false;   // 引擎未就绪 → 保守当作不闲
                }
                if (rules.isStartGame()) {
                    return false;
                }
                // ★ 有玩家（大厅里等开局也算）→ 不闲
                net.rwhps.server.data.player.PlayerManage pm = rules.getPlayerManage();
                if (pm == null) {
                    return false;   // 拿不到玩家管理 → 保守当作不闲
                }
                net.rwhps.server.struct.Seq<Player> all = pm.playerAll;
                return all == null || all.isEmpty();
            } catch (Throwable t) {
                // ★ 保守方向：不确定时当作「不闲」，跳过本轮同步。
                //   最坏情况只是封禁名单晚几分钟更新，而不会影响玩家。
                return false;
            }
        }

        @Override
        public boolean isRoomPlaying() {
            try {
                Rules rules = net.rwhps.server.data.global.Data.game;
                if (rules == null) {
                    return false;
                }
                return rules.isStartGame();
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

    /** 把核心层的日志接到旧版服务端日志上。 */
    private static final class LegacyLogSink implements LogSink {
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
