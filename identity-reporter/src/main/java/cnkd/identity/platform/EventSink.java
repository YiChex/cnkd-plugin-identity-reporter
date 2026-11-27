package cnkd.identity.platform;

/**
 * ★ 事件接收器 —— 核心层暴露给适配层的**唯一**事件入口。
 *
 * <h2>为什么是这个形状</h2>
 *
 * 两代引擎的事件模型完全不同：
 * <pre>
 *   旧版：实现 AbstractEvent 接口，覆写 registerPlayerJoinEvent(Player)
 *   新版：实现 EventListenerHost，用 @EventListenerHandler 注解标记方法，
 *         方法参数是 PlayerJoinEvent 事件对象
 * </pre>
 *
 * 但**业务上关心的事情是一样的**：玩家来了、玩家走了、开局、结算。
 * 因此核心层只声明这四个回调，由各适配器负责「把引擎事件翻译过来」。
 *
 * <h2>★ 实现者的硬约束：绝不做 I/O</h2>
 *
 * 这些方法**全部运行在引擎的事件线程上**（也就是游戏主循环附近）。
 * 任何阻塞操作都会直接拖慢游戏，因此：
 * <ul>
 *   <li>只做内存操作与入队（{@code Reporter} 内部是非阻塞队列）</li>
 *   <li><b>绝不做</b>网络请求、磁盘写入、锁竞争</li>
 *   <li>任何异常都要自己吞掉并降级 —— 抛出去会打断引擎的事件分发</li>
 * </ul>
 *
 * <p>核心层（{@code IdentityReporterPlugin}）的实现已经遵守这一点：
 * 每个回调体都包在 try/catch 里，且只调用非阻塞方法。
 */
public interface EventSink {

    /**
     * 玩家进服（首次连接）。
     *
     * <p>采集身份与 IP，非阻塞入队。
     */
    void onPlayerJoin(PlayerView player);

    /**
     * 玩家重连。
     *
     * <p>与 {@link #onPlayerJoin} 分开：重连可能意味着会话延续，
     * 需要与上次会话配对（{@code SessionTracker} 负责）。
     * 旧版引擎有此事件，新版没有 —— 适配器可以选择不转发。
     */
    void onPlayerReJoin(PlayerView player);

    /**
     * 玩家离服。
     *
     * <p><b>代打判定依赖这条</b>：只看进服无法发现「局中途离开、
     * 换个 IP 又回来」——那正是代打的典型特征。
     *
     * <p>⚠️ 离服时 {@link PlayerView#ip} 可能为 null（连接已断开），
     * 由 {@code SessionTracker} 用进服时缓存的值补齐。
     */
    void onPlayerLeave(PlayerView player);

    /** 对局开始（重置本局名单）。 */
    void onGameStart();

    /**
     * 对局结束。
     *
     * @param data 引擎的对局数据对象。两代类型不同，因此这里传
     *             {@code Object} —— 由适配器保证它符合核心层期望的结构。
     *             <b>可为 null</b>（引擎在某些路径下不提供结算数据，
     *             此时核心层会用自维护名单兜底）。
     */
    void onGameOver(Object data);
}
