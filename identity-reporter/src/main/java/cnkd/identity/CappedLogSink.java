package cnkd.identity;

import java.util.concurrent.atomic.AtomicLong;

/**
 * 日志装饰器：限制**主动报错**日志的进程级总量（默认 20 条）。
 *
 * <h2>★★★ 为什么需要它（R17 用户需求）</h2>
 *
 * ```
 * 用户原话：「限制插件侧主动报错日志上限为每次进程20次 避免长时间刷屏」
 * ```
 *
 * <h2>问题：R13 的「时间窗降频」只解决了短时间刷屏</h2>
 *
 * ```
 * R13 把 `CallbackErrorLog` 改成「1 条/60 秒」⇒ 解决了**短时间**密集刷屏。
 * 但对**长时间运行**的进程没有总量约束：
 *   · 60 秒窗口 ⇒ 1 小时最多 60 条 · 1 天最多 1440 条
 *   · 生产实测：封禁同步每 5 分钟失败一次
 *     ⇒ 即使降频，一天仍会累积 **288 条**「封禁名单拉取失败」
 * ⇒ ★★ 而这类失败**不会自愈**（旧版插件的 401、地址推导失败）
 *   ⇒ 它会**持续刷屏到进程重启为止**（MC 服务器常连续运行数十天）
 * ```
 *
 * <h2>★★★ 为什么做在 LogSink 层，而不是逐个改调用点</h2>
 *
 * ```
 * 全插件有 **27 处**直接调 `log.error(...)`（绕过 CallbackErrorLog）：
 *   · HttpBanSource:291          地址推导失败（源码里明确写「不降频」）
 *   · Uploader:550/578/584/610/756/1024   上报被拒（★ 会每次上报都打）
 *   · LocalBuffer:39/56/68/107/148/160    缓冲 IO 失败
 *   · Reporter:287/299/619/683/755        循环异常
 *   · PluginConfig:213/376                配置解析
 *   · IdentityReporterPlugin:202          兜底
 *
 * ⇒ 若只限 CallbackErrorLog ⇒ **上限形同虚设**（这 27 处仍会刷屏）
 * ⇒ ★ 且将来新增的 log.error 又会绕过
 * ⇒ ★★ 正确做法：在**唯一的出口**（LogSink 实现）统一计数
 * ```
 *
 * <h2>为什么只限 error，不限 warn/info</h2>
 *
 * ```
 * 用户明确说的是「**报错**日志」。
 * · warn 是「值得注意但已处理」（如「部分写入引擎」）—— 频率本就很低
 * · info 是正常状态（启动、配置摘要）—— 每条都有价值
 * · error 才是「持续失败」时刷屏的主力
 * ⇒ ★ 只限 error 是**精确满足需求**，不是省事
 * ```
 *
 * <h2>★ 达到上限后的行为</h2>
 *
 * ```
 * · **静默丢弃**（不写盘、不刷屏）
 * · 但**精确计数**（`droppedCount()`）⇒ 状态行可显示「已丢弃 N 条」
 * · 且**首次封顶时**打印一条「额度已用尽」的提示（见下）
 * ⇒ ★ 「不刷屏」≠「不可见」
 * ```
 *
 * <h2>⚠️ 为什么封顶时要打一条提示</h2>
 *
 * ```
 * 若完全静默，运维会疑惑「为什么日志突然没了」
 *   ⇒ 会以为「插件挂了」或「日志采集断了」
 * ⇒ ★ 打**一条**「已达上限，后续仅计数」的 error
 *   ⇒ 明确告知「是主动限流，不是故障」
 * ⚠️ 这条提示本身**不占额度**（否则它自己会被丢弃）
 * ```
 *
 * <h2>线程安全</h2>
 *
 * ```
 * 用 `AtomicLong.getAndIncrement()` 的**返回值**判定：
 *   · 0..19 通过（恰好 20 条），第 21 次返回 20 ⇒ 拒绝
 *   · 无锁 ⇒ 不会在回调路径上阻塞（这是本插件所有日志设计的底线）
 * ```
 */
public final class CappedLogSink implements LogSink {

    /**
     * ★★★ 进程级 error 日志上限（用户需求：每次进程 20 次）。
     *
     * <p>为什么是 {@code public static final} 而不是可配置：
     * ```
     * 用户给的是**硬性数字**（20 次）。
     * 若做成配置项，运维可能随手调大 ⇒ 失去「防刷屏」的意义。
     * ⇒ ★ 保持硬编码，需要调整时改代码（有意的摩擦）
     * ```
     */
    public static final int CAP = 20;

    /** 进程内已写出的 error 条数（跨所有实例共享）。 */
    private static final AtomicLong WRITTEN = new AtomicLong(0L);

    /** 进程内被丢弃的 error 条数（跨所有实例共享）。 */
    private static final AtomicLong DROPPED = new AtomicLong(0L);

    /** 封顶提示是否已打印（用 CAS 保证只打一次）。 */
    private static final AtomicLong CAP_NOTICE_PRINTED = new AtomicLong(0L);

    /** 被装饰的真实 sink。 */
    private final LogSink delegate;

    /**
     * 构造装饰器。
     *
     * @param delegate 真实 sink（生产是 ServerLogSink / LegacyLogSink）
     */
    public CappedLogSink(LogSink delegate) {
        if (delegate == null) {
            throw new IllegalArgumentException("delegate 不能为 null");
        }
        this.delegate = delegate;
    }

    // ------------------------------------------------------------------
    // 诊断接口（供状态行 / 测试）
    // ------------------------------------------------------------------

    /** 进程级额度是否已用尽。 */
    public static boolean isCapped() {
        return WRITTEN.get() >= CAP;
    }

    /** 进程内已写出的 error 条数。 */
    public static long writtenCount() {
        return WRITTEN.get();
    }

    /** 进程内被丢弃的 error 条数。 */
    public static long droppedCount() {
        return DROPPED.get();
    }

    /**
     * ★ 仅供测试：重置进程级计数器。
     *
     * <p>⚠️ **生产代码绝不能调用** —— 那会让上限失效。
     */
    static void resetForTest() {
        WRITTEN.set(0L);
        DROPPED.set(0L);
        CAP_NOTICE_PRINTED.set(0L);
    }

    // ------------------------------------------------------------------
    // LogSink 实现
    // ------------------------------------------------------------------

    /** info 不限（正常状态，每条都有价值）。 */
    @Override
    public void info(String message) {
        delegate.info(message);
    }

    /** warn 不限（「值得注意但已处理」，频率本就很低）。 */
    @Override
    public void warn(String message) {
        delegate.warn(message);
    }

    /** error（单参）：走统一额度。 */
    @Override
    public void error(String message) {
        if (!acquire()) {
            return;
        }
        delegate.error(message);
    }

    /** error（带异常）：走统一额度。 */
    @Override
    public void error(String message, Throwable error) {
        if (!acquire()) {
            return;
        }
        delegate.error(message, error);
    }

    // ------------------------------------------------------------------
    // 额度获取
    // ------------------------------------------------------------------

    /**
     * 尝试获取一次 error 额度。
     *
     * @return true = 可以写；false = 已超限（已计数丢弃）
     */
    private boolean acquire() {
        long n = WRITTEN.getAndIncrement();
        if (n < CAP) {
            return true;
        }
        // ---- 超限：丢弃并计数 ----
        long dropped = DROPPED.incrementAndGet();

        /*
         * ★ 首次封顶时打**一条**提示（用 CAS 保证只打一次）
         *
         * 为什么这条提示直接走 delegate 而不是 acquire()：
         *   ⇒ 它本身**不占额度**，否则会因额度已满而打不出来
         *   ⇒ 那就等于「静默封顶」⇒ 运维以为日志采集坏了
         */
        if (CAP_NOTICE_PRINTED.compareAndSet(0L, 1L)) {
            delegate.error(
                "★ 插件主动报错日志已达上限（" + CAP + " 条/进程）—— 后续 error 仅计数、不再打印。\n"
                    + "  · 这是**主动限流**（防止长时间刷屏），不是故障\n"
                    + "  · 累计次数仍精确，可在状态行看到\n"
                    + "  · 重启服务端后额度重置");
        }
        // dropped 只用于统计，这里显式读一下避免编译器警告
        if (dropped < 0) {
            // 不可能分支，仅为说明 dropped 已被使用
            return false;
        }
        return false;
    }
}
