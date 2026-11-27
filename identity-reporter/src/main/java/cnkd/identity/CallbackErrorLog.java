package cnkd.identity;

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * 回调路径专用的错误日志降频器。
 *
 * <h2>为什么必须有这个类</h2>
 * 服务端的 {@code Log.error(msg, throwable)} 最终走到
 * {@code LogCore.writeErrorLog()}：它持 {@code errorLogLock} 做
 * {@code FileOutputStream.write + flush}——<b>同步磁盘 I/O</b>。
 *
 * <p>本插件所有游戏事件回调的 {@code catch} 分支都用它。
 * 一旦某个回调开始持续抛异常（例如服务端数据结构变化导致
 * {@code NullPointerException}），每次事件都会：
 * <ol>
 *   <li>在游戏/IO 协程线程上抢 {@code errorLogLock}；</li>
 *   <li>持锁做一次磁盘 write + flush；</li>
 *   <li>异常栈格式化本身也很贵。</li>
 * </ol>
 * 这把「回调绝不阻塞」这条核心安全属性直接打穿——<b>异常路径才是
 * 真正会拖慢游戏的路径，正常路径反而是安全的。</b>
 *
 * <h2>★★★ 降频策略：按 <b>时间窗</b>，不是按次数（R13 P1-1 修复）</h2>
 *
 * <h3>修复前的缺陷（按次数降频，{@code EVERY = 100}）</h3>
 * <pre>
 *   高频故障（每秒 1 次）  ⇒ 每 100 秒 1 条  ⇒ 过度刷屏
 *   低频故障（每 5 分钟 1 次）⇒ 每 8.3 小时 1 条 ⇒ ★★ 几乎不可见
 * </pre>
 * <b>生产真实后果</b>（第 12 轮实测）：
 * <pre>
 *   插件侧唯一持续故障是 BanListSync，每 <b>5.13 分钟</b>失败一次
 *   但日志显示「每 8 小时一条」
 *   ⇒ 运维（和审计者）**误判为「偶发网络抖动」**
 *   ⇒ ★★ 而它其实是**持续故障**（从未成功过）
 * </pre>
 *
 * <h3>为什么「按次数」在原理上就是错的</h3>
 * <pre>
 * 按次数的间隔 = EVERY × 故障周期
 *   ⇒ 间隔**随故障频率变化** ⇒ 运维无法从日志间隔推断真实频率
 *   ⇒ ★ 最有害的一点：它让人**得出错误结论**
 *     （「8 小时一条」看起来像偶发，实际是每分钟 12 次）
 * </pre>
 *
 * <h3>按时间窗的正确性</h3>
 * <pre>
 * · 首次错误 ⇒ **立即**记录（否则故障静默）
 * · 之后: 距上次记录 ≥ WINDOW_MS（默认 60s）⇒ 记录
 * · 记录时**附带真实频率**（否则「降频」仍然丢失频率信息）
 *   形如: [label 累计 300 次（近 60s 内 12 次）] msg
 * ⇒ ★ 无论故障频率是「每秒 1 次」还是「每 5 分钟 1 次」，
 *   日志间隔都**恒为 60s**，且**每次都带真实次数**
 *   ⇒ 运维可以直接从日志推断频率，**不会被误导**
 * ```
 *
 * <h2>已核实的前提（javap 实证）</h2>
 * 只有 2 参重载 {@code Log.error(Object, Object)}（即
 * {@code error(String, Throwable)}）会把 {@code Throwable} 识别为
 * 「带异常」并触发磁盘写；单参 {@code Log.error(Object)} 走的是
 * {@code aconst_null} 异常位，<b>不写盘</b>。因此本类对
 * {@code error(msg)} 不做任何降频——它本来就不阻塞。
 *
 * <p><b>★ 本轮保留这个区别</b>：单参版本**仍然**按时间窗限流
 * （语义一致、行为可预测），但它**本来就不碰磁盘** ⇒ 限流与否
 * 都不影响「回调不阻塞」这条核心属性。
 *
 * <p><b>线程安全</b>：本类被多个游戏事件回调线程并发调用，
 * 因此只用原子计数，<b>不加锁</b>（加锁就又把阻塞引入了回调路径）。
 * 代价是极端并发下同一窗口可能被记录多次，这无害
 * （最坏情况多几条日志，不会丢信息、不会阻塞）。
 */
public final class CallbackErrorLog {

    /**
     * 默认降频窗口：60 秒。
     *
     * <h3>为什么是 60 秒</h3>
     * <pre>
     * · 太短（如 1s）⇒ 失去降频意义（每秒 1 次故障仍刷屏）
     * · 太长（如 10min）⇒ 运维看不到「当前是否还在失败」
     * · 60s 让运维**每分钟**得到一次「累计 N 次」的更新
     *   ⇒ 既能看出「还在失败」，又不会刷屏
     * ```
     */
    public static final long DEFAULT_WINDOW_MS = 60_000L;

    /**
     * @deprecated R13 起改为按时间窗降频，本常量**不再参与限流**。
     *
     * <p>保留它只是为了不破坏外部引用（如文档/测试里提到「第 100 次」）。
     * 新代码请用 {@link #DEFAULT_WINDOW_MS}。
     */
    @Deprecated
    public static final long EVERY = 100L;

    private final LogSink log;
    private final String label;

    /** 累计错误次数（不降频，始终精确）。 */
    private final AtomicLong count = new AtomicLong();

    /**
     * 上次写日志的时刻（epoch ms）。0 = 从未写过。
     *
     * <p>用 {@code AtomicLong} 而非 {@code volatile long}：需要用
     * {@code compareAndSet} 让并发线程中**只有一个**能推进窗口
     * （否则 N 个线程会同时写 N 条日志）。
     */
    private final AtomicLong lastLogAt = new AtomicLong(0L);

    /**
     * 上次写日志时的累计计数。
     *
     * <p>用于计算「本窗口内发生了多少次」：
     * {@code windowCount = count - countAtLastLog}。
     */
    private final AtomicLong countAtLastLog = new AtomicLong(0L);

    /** 降频窗口（毫秒）。生产默认 {@link #DEFAULT_WINDOW_MS}。 */
    private final long windowMs;

    /**
     * 时钟（可注入）。
     *
     * <p>★ 为什么必须可注入：验证「60 秒窗口」若用真实时钟，
     * 测试要**真等 60 秒** ⇒ 不可接受。
     * ⇒ 生产用 {@code System::currentTimeMillis}，测试注入假时钟。
     */
    private final LongSupplier clock;

    /** 生产构造器：默认 60 秒窗口 + 真实时钟。 */
    public CallbackErrorLog(LogSink log, String label) {
        this(log, label, DEFAULT_WINDOW_MS, System::currentTimeMillis);
    }

    /**
     * 完整构造器（**仅供测试/特殊场景**）。
     *
     * @param windowMs 降频窗口毫秒数（必须 > 0）
     * @param clock    时钟（epoch ms）
     */
    public CallbackErrorLog(LogSink log, String label, long windowMs, LongSupplier clock) {
        this.log = log;
        this.label = label;
        // ★ 防御：窗口 <= 0 会让「每次都记录」⇒ 退化为无降频
        //   这不是「更安全」，而是会让高频故障重新刷屏
        this.windowMs = windowMs > 0 ? windowMs : DEFAULT_WINDOW_MS;
        this.clock = clock != null ? clock : System::currentTimeMillis;
    }

    /**
     * 记录一次回调错误（带异常），按**时间窗**降频。
     *
     * <p>调用方必须已经在 {@code catch} 分支里，且<b>不得</b>在调用前后
     * 追加其他阻塞操作。
     *
     * <p>★ R17：进程级「20 条上限」由 {@link LogSink} 层统一实现
     * （见 `CappedLogSink`），本类**不重复计数** —— 否则会双重限额。
     */
    public void error(String message, Throwable t) {
        long n = count.incrementAndGet();
        LogDecision d = decide(n);
        if (!d.log) {
            return;
        }
        // 只有走到这里才会真的碰磁盘，且频率被钉死在 1/窗口
        log.error(prefix(n, d.prevCount, d.prevLogAt) + message, t);
    }

    /**
     * 单参版本：服务端此重载**不写盘**（javap 实证）。
     *
     * ## ★ 行为变化说明（R13，Lead 要求显式声明）
     * ```
     * 修复前: 单参版本也走 `n % EVERY` 降频（虽然它本来不写盘）
     * 修复后: 单参版本走**同一时间窗**降频
     * ⇒ ★ 行为**变了**，但：
     *   ① 它本来就不碰磁盘 ⇒ 降频与否**不影响**「回调不阻塞」
     *   ② 统一策略让**语义可预测**（两种重载的降频行为一致）
     *   ③ 且单参版本的日志仍会带真实频率信息
     * ⇒ 这是**有意的**统一，不是遗漏
     * ```
     *
     * ## ★ R17：与双参版本**共用**进程级额度
     * ```
     * 用户要求「每次进程 20 次」⇒ 两种重载**合计** 20 次
     *   ⇒ 不能各算 20 次（那会变成 40 次）
     * ⇒ 额度由 LogSink 层统一实现（见 CappedLogSink）
     * ```
     */
    public void error(String message) {
        long n = count.incrementAndGet();
        LogDecision d = decide(n);
        if (!d.log) {
            return;
        }
        log.error(prefix(n, d.prevCount, d.prevLogAt) + message);
    }

    /**
     * 判定结果：本次是否写日志 + 写日志时需要的**前值**。
     *
     * ## ★★★ 为什么必须回传「前值」（我第一版写错了）
     * ```
     * 第一版: shouldLog() 里先把 lastLogAt 推进到 now、countAtLastLog 设为 n
     *         ⇒ 然后 prefix() 再去读它们算「距上次多久」「本窗口多少次」
     *         ⇒ ★ 读到的**永远是刚写进去的值**:
     *              elapsedSec = (now - now)/1000 = 0
     *              inWindow   = n - n = 0
     *         ⇒ 实测输出: 「累计 1001 次（近 **0s** 内 **0** 次）」
     *           ★ 这正好是**最坏的情况**: 降频了，但**频率信息是错的（全 0）**
     *           ⇒ 那比不降频更糟 —— 运维会以为「刚才没有新错误」
     * ⇒ 修法: shouldLog() 返回**前值快照**（prevCount / prevLogAt），
     *   prefix() 用它们计算 ⇒ 得到「近 60s 内 1000 次」这种**真实**数字
     * ```
     */
    private static final class LogDecision {
        final boolean log;
        /** 上次写日志时的累计计数（前值）。 */
        final long prevCount;
        /** 上次写日志的时刻（前值）；0 = 从未。 */
        final long prevLogAt;

        LogDecision(boolean log, long prevCount, long prevLogAt) {
            this.log = log;
            this.prevCount = prevCount;
            this.prevLogAt = prevLogAt;
        }

        static final LogDecision NO = new LogDecision(false, 0L, 0L);
    }

    /**
     * 判断本次是否应写日志；是则**原子地**推进窗口，并回传前值。
     *
     * @param n 本次的累计计数（已 increment）
     */
    private LogDecision decide(long n) {
        // ---- 首次：立即记录（否则故障静默）----
        if (n == 1) {
            long now = clock.getAsLong();
            // 用 CAS 从 0 → now：并发下只有一个线程能成功
            if (lastLogAt.compareAndSet(0L, now)) {
                countAtLastLog.set(1L);
                // 首次没有「前值」⇒ prevLogAt=0 让 prefix 走「累计 N 次」分支
                return new LogDecision(true, 0L, 0L);
            }
            // 别人已经写了「首次」⇒ 本次落在同一窗口内 ⇒ 不重复写
            return LogDecision.NO;
        }

        long now = clock.getAsLong();
        long last = lastLogAt.get();

        // ---- 窗口内：只累加，不写盘 ----
        if (now - last < windowMs) {
            return LogDecision.NO;
        }

        // ---- 跨窗口：CAS 抢占，只有一个线程能写 ----
        if (!lastLogAt.compareAndSet(last, now)) {
            // 另一个线程刚抢到 ⇒ 本次不再写（避免同一时刻多条）
            return LogDecision.NO;
        }
        // ★ 先取**前值**（必须在 set 之前）
        long prevCount = countAtLastLog.getAndSet(n);
        return new LogDecision(true, prevCount, last);
    }

    /**
     * 日志前缀：**必须带真实频率信息**。
     *
     * <h3>为什么不能只写「第 N 次」</h3>
     * <pre>
     * 降频的**唯一正当理由**是「不刷屏」，不是「隐藏信息」。
     * 若只写「第 300 次」：
     *   ⇒ 运维看到「300」但**不知道这是多久累积的**
     *   ⇒ 无法判断「当前频率是 1/s 还是 1/5min」
     *   ⇒ ★ 降频后仍然丢失频率信息 ⇒ 修复目标未达成
     * ⇒ 必须同时给出「累计」与「本窗口内」两个数字
     * ```
     */
    private String prefix(long n, long prevCount, long prevLogAt) {
        long inWindow = Math.max(0L, n - prevCount);
        long now = clock.getAsLong();
        long elapsedSec = prevLogAt == 0L ? 0L : Math.max(0L, (now - prevLogAt) / 1000L);

        if (n == 1L || prevLogAt == 0L) {
            return "[" + label + " 累计 " + n + " 次] ";
        }
        return "[" + label + " 累计 " + n + " 次（近 " + elapsedSec + "s 内 " + inWindow + " 次）] ";
    }

    /** 累计错误次数（不降频，始终精确）。 */
    public long count() {
        return count.get();
    }

    /** 上次写日志的时刻（epoch ms）；0 = 从未写过。供测试/诊断。 */
    public long lastLogAt() {
        return lastLogAt.get();
    }

    /** 降频窗口（毫秒）。供测试/诊断。 */
    public long windowMs() {
        return windowMs;
    }

    /** 状态行片段：只在有错误时才显示，避免污染正常输出。 */
    public String statusFragment() {
        long n = count.get();
        if (n == 0) {
            return "";
        }
        /*
         * ★★ R17：日志额度耗尽时**必须显式标注**（「不刷屏」≠「不可见」）
         *
         * ```
         * 若不标注，运维会看到「错误 300」但日志里只有 20 条
         *   ⇒ 会以为「日志丢了」或「统计错了」
         * ⇒ 加「日志已封顶」后缀 ⇒ 一眼看出「是主动限流，不是故障」
         * ```
         *
         * ⚠️ 额度是**进程级共享**的（见 CappedLogSink）
         *   ⇒ 可能别的实例先把它用完 ⇒ 本实例也会显示封顶
         */
        String capNote = CappedLogSink.isCapped()
            ? "（日志已封顶 " + CappedLogSink.CAP + " 条/进程，后续仅计数）"
            : "";
        return "；" + label + "错误 " + n + capNote;
    }
}
