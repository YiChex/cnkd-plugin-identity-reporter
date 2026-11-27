package cnkd.identity.platform;

import cnkd.identity.LogSink;

/**
 * ★ 平台抽象层入口 —— 让**核心逻辑与引擎版本解耦**。
 *
 * <h2>为什么需要这一层（这是本次重构的核心动机）</h2>
 *
 * HPS 存在**两代互不兼容的插件 API**：
 *
 * <table border="1">
 *   <caption>两代 API 差异</caption>
 *   <tr><th></th><th>旧版（如"华夏"包）</th><th>新版</th></tr>
 *   <tr><td>事件注册</td>
 *       <td>{@code AbstractEvent registerEvents()}</td>
 *       <td>{@code void registerEvents(EventManage)}</td></tr>
 *   <tr><td>玩家类</td>
 *       <td>{@code data.player.Player}</td>
 *       <td>{@code game.player.PlayerHess}</td></tr>
 *   <tr><td>连接对象</td>
 *       <td>{@code Player.con}</td>
 *       <td>{@code PlayerHess.getCon()}</td></tr>
 *   <tr><td>封禁 API</td>
 *       <td>只有 {@code bannedIPs}/{@code bannedIP24} 字段</td>
 *       <td>有 {@code banIp}/{@code banIp24}/{@code isIpBanned} 方法</td></tr>
 * </table>
 *
 * 重构前，引擎耦合散落在 3 个文件里（{@code IdentityReporterPlugin} 16 处、
 * {@code EngineBanBridge} 7 处、{@code MatchTracker} 1 处），
 * 其中**事件与封禁的耦合最重** —— 想支持旧版就得改这三个文件，
 * 而它们同时承载着核心业务逻辑，改一处就可能碰坏已验证的行为。
 *
 * <h2>重构后的结构</h2>
 *
 * <pre>
 *   ┌─────────────────────────────────────────────────────┐
 *   │  核心层（18 个纯 Java 文件，零引擎依赖）              │
 *   │  Payload / Uploader / Reporter / LocalBuffer /       │
 *   │  EventQueue / BanListSync / SessionTracker / ...     │
 *   └───────────────────────┬─────────────────────────────┘
 *                           │  只依赖本包下的窄接口
 *   ┌───────────────────────▼─────────────────────────────┐
 *   │  platform/  —— 抽象层（本包）                        │
 *   │  PlayerView · ServerView · BanApplier · EventSink    │
 *   └───────────────────────┬─────────────────────────────┘
 *                           │  由具体适配器实现
 *         ┌─────────────────┴─────────────────┐
 *   ┌─────▼──────┐                    ┌───────▼───────┐
 *   │ modern/    │                    │ legacy/       │
 *   │ 新版 API   │                    │ 旧版 API      │
 *   └────────────┘                    └───────────────┘
 * </pre>
 *
 * <h2>★ 关键设计：为什么用「值对象」而不是直接传引擎对象</h2>
 *
 * 抽象层**不暴露任何引擎类型**。玩家数据用 {@link PlayerView} 这样的
 * 不可变值对象传递，由适配器在事件回调里**一次性读出**。
 *
 * 这样做有三个好处：
 * <ol>
 *   <li><b>核心层可单测</b>：不需要启动服务端就能构造 {@code PlayerView}</li>
 *   <li><b>读点集中</b>：引擎对象的生命周期不确定（离服后连接可能已断开），
 *       在回调里立刻读出并复制成值对象，避免「拿着失效引用到处跑」</li>
 *   <li><b>适配面最小</b>：新增一个版本只需要实现「怎么读值」，
 *       不需要碰任何业务逻辑</li>
 * </ol>
 *
 * <h2>★ 为什么读取必须容错</h2>
 *
 * 两代引擎里这些 getter 都可能抛异常或返回 null：
 * <ul>
 *   <li>离服时 {@code con} 可能已断开（旧版实测 {@code con=null}）</li>
 *   <li>{@code getVersion()} 是 abstract 方法，个别连接实现未覆写</li>
 *   <li>{@code getLastReceivedTime()} 可能返回 0（未初始化）</li>
 * </ul>
 * 因此适配器的每个读取都要独立 try/catch，**失败降级为 null/0**，
 * 绝不能因为「版本读不到」就让整条身份记录丢失。
 */
public interface EngineAdapter {

    /**
     * 平台标识（用于日志与上报的 {@code platform} 字段）。
     *
     * <p>例：{@code "modern"} / {@code "legacy"}。
     */
    String platformName();

    // ------------------------------------------------------------------
    // ★ 为什么这里**没有** registerEvents
    // ------------------------------------------------------------------
    //
    // 两代的事件注册**方向相反**：
    //
    //   新版：框架调用 Plugin.registerEvents(EventManage)  ← 「框架推给我」
    //   旧版：框架调用 Plugin.registerEvents() 并接收返回值 ← 「我返回给框架」
    //
    // 无法用同一个方法表达。硬要统一会得到一个既别扭又容易写错的接口
    // （我第一版就写成了循环调用：适配器 → 核心 → 适配器）。
    //
    // 因此：**事件接线由各适配器自己完成**，它继承的 Plugin 基类
    // 已经提供了正确的方法签名。适配器在接线时把引擎事件翻译成
    // {@link EventSink} 回调即可。
    //
    // 核心层因此完全不知道事件是怎么注册的 —— 这正是解耦的目的。

    /**
     * 注册一个周期任务。
     *
     * @return 可用于取消的句柄；注册失败返回 {@code null}（调用方应容错）
     */
    ScheduledHandle schedule(Runnable task, long initialDelaySeconds, long periodSeconds,
                             String name, String group);

    /**
     * 取插件数据目录。
     *
     * @return 目录的绝对路径；不可用时返回 {@code null}
     */
    String dataDirectory();

    /**
     * 引擎自报的服务器标识（每实例不同）。
     *
     * <h2>★ 为什么必须走适配器，而不是在核心层直接读</h2>
     *
     * 两代引擎的取法**不同**，且其中一代**根本没有这个概念**：
     *
     * <table border="1">
     *   <caption>两代引擎的 serverId 来源</caption>
     *   <tr><th>引擎</th><th>来源</th><th>说明</th></tr>
     *   <tr><td>modern</td>
     *       <td>{@code Data.getConfigServer().getServerID()}</td>
     *       <td>真实配置值（实测各实例不同：{@code dSihm}/{@code cAPdq}）</td></tr>
     *   <tr><td>legacy</td>
     *       <td><b>返回 {@code null}</b></td>
     *       <td>旧版配置模型里**没有 serverID**（{@code BaseConfig} 无此字段，
     *           {@code Config.json} 也无此键）—— 只能回退 hostname</td></tr>
     * </table>
     *
     * <p>⚠️ <b>核心层不能直接引用这些类</b>：{@code BeanServerConfig} 只存在于
     * modern jar，在 legacy 上引用会 {@code NoClassDefFoundError}。
     * 这正是本接口存在的意义 —— 引擎相关的读取全部收敛到各自适配器。
     *
     * <p>⚠️ <b>不要用 {@code Data.SERVER_ID}</b>：它是**库常量**
     * {@code "net.rwhps.server"}，所有实例相同，等于零区分度
     * （实测 9 台实例的 serverId 全部是它的哈希 {@code 19fbe36110c2dede}）。
     *
     * @return 引擎配置里的 serverId；该引擎无此概念或取不到时返回
     *         {@code null} 或空串（调用方会回退）
     */
    String engineServerId();

    /**
     * 游戏端口（玩家连接的端口）。
     *
     * <h2>为什么需要它</h2>
     *
     * 平台的 TOFU 自动注册用「来源 IP」生成展示名，但**同一 IP 常承载多台实例**
     * （生产实测：{@code 36.138.100.120} → 11 台），于是出现重名
     * {@code [自动] 106.75.227.65} ×2，管理员无法区分。
     * 端口是「同一 IP 上区分实例」的天然标识。
     *
     * <h2>⚠️ 端口陷阱（实测，务必不要弄错）</h2>
     *
     * <pre>
     *   [modern] BeanServerConfig 的 26 个字段里**没有 port**
     *            （只有 enterAd/startAd/…/saveRePlayFile）
     *   [modern] 正确位置：BeanCoreConfig.getPort()
     *            访问：Data.getConfig()  ← 注意是 getConfig()，不是 getConfigServer()
     *   [legacy] 正确位置：BaseConfig.getPort()
     *            访问：Data.getConfig()
     * </pre>
     *
     * 另有一组**管理端口**（{@code rconPort} / {@code webPort}）——
     * **那不是游戏端口**，误用会让平台显示错误的端口。
     *
     * @return 游戏端口；取不到时返回 {@code 0}（0 = 未知，**绝不编造**）。
     *         平台侧据此降级为纯 IP 命名 —— 编造一个端口会生成
     *         「看起来正确但指向别的实例」的名字，比没有更危险。
     */
    int gamePort();

    /**
     * 写日志。
     *
     * <p>适配器负责把日志接到当前版本的服务端日志上。
     * 核心层通过 {@link LogSink} 使用它。
     */
    LogSink logSink();

    /**
     * 创建「封禁引擎桥」。
     *
     * <p>返回既有的 {@link cnkd.identity.BanEngine} 窄接口 ——
     * 它**本来就没有引擎依赖**（重构前由 {@code EngineBanBridge}
     * 实现，那个类是唯一 import 引擎封禁类型的地方）。
     *
     * <p>两代封禁 API 差异很大（旧版没有 {@code banIp24} 等方法），
     * 因此由适配器决定用什么方式写入引擎。
     *
     * @return 不可用时返回 {@code null}（核心层会关闭封禁同步功能）
     */
    cnkd.identity.BanEngine banEngine();

    /**
     * 创建「闲时判定」。
     *
     * <p>返回既有的 {@link cnkd.identity.IdleGate} 窄接口。
     * 两代引擎读取房间状态的路径不同（旧版没有
     * {@code HeadlessModuleManage}）。
     *
     * @return 不可用时返回 {@code null}
     */
    ServerStateReader serverState();

    /** 一个可取消的周期任务句柄。 */
    interface ScheduledHandle {
        /** 取消任务。重复调用应无害。 */
        void cancel();
    }
}
