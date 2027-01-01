package cnkd.identity;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 有界事件队列。
 *
 * <p><b>设计要点</b>：游戏事件回调只做 {@link #offer} 入队，<b>立即返回</b>。
 * 队列满时丢弃并计数，<b>绝不阻塞游戏线程</b>。
 *
 * <p>这是本插件最重要的安全属性：上报系统的任何问题都不能影响游戏延迟。
 */
public final class EventQueue {

    /**
     * linger 期间回看「事件打断」标志的周期。
     *
     * <p>打断标志是 {@code volatile} 标志位而非条件变量——刻意如此：
     * 用条件变量就需要回调侧 {@code synchronized}+{@code notify}，
     * 那就把「可能等待」重新引入了回调路径。用标志位 + 上传线程周期性回看，
     * 代价是打断延迟 ≤25ms（相对 2s 的 linger 窗口完全够用），
     * 换来的是回调路径上只有一次 volatile 写。
     */
    private static final long FLUSH_POLL_SLICE_MS = 25L;

    private final ArrayBlockingQueue<Payload.Observation> observations;
    private final ArrayBlockingQueue<Payload.Match> matches;
    /** 两队列总容量，用于「积压过半」判定。 */
    private final int capacity;

    /**
     * 唤醒信号：任何数据入队、或收到打断请求时放行一个许可。
     *
     * <p><b>为什么需要它</b>：{@code poll()} 必须能同时等<b>两个</b>队列。
     * 若只阻塞在观测队列上，则「只有对局数据到达」时（例如兜底收尾
     * 产出的 {@code Match}）上传线程不会被唤醒——它会一直睡到空闲超时。
     * 而空闲超时在本轮改动后最长可达 300 秒（无人在线档），
     * 结算数据可能被压 5 分钟才出队。这是不能接受的。
     *
     * <p><b>为什么在回调路径上仍然安全</b>：{@code release()} 是
     * 非阻塞的（一次 CAS，必要时 unpark 一个等待者），
     * 与 {@code ArrayBlockingQueue.offer} 内部本来就会做的
     * {@code signal()} 是同一量级的开销。<b>真正会阻塞的
     * {@code acquire()} 只在上报线程调用</b>，回调侧永远不等待。
     *
     * <p><b>许可丢失不影响正确性</b>：{@code poll()} 每次等待前都先检查
     * 队列，所以即使许可被多消费一次，最坏也只是多等一轮，
     * 绝不会丢数据。
     */
    private final java.util.concurrent.Semaphore wakeup = new java.util.concurrent.Semaphore(0);

    private final AtomicLong droppedObservations = new AtomicLong();
    private final AtomicLong droppedMatches = new AtomicLong();
    private final AtomicLong acceptedObservations = new AtomicLong();
    private final AtomicLong acceptedMatches = new AtomicLong();

    /**
     * 事件打断标志：结算、短会话离服等「不能被攒批拖慢」的事件置位，
     * 上传线程看到即立即交付当前批次。
     *
     * <p>由游戏线程写入、上传线程消费。用 {@code volatile} 而非
     * {@code AtomicBoolean} 是因为这里只需要可见性，不需要 CAS 语义。
     */
    private volatile boolean flushNow = false;

    public EventQueue(int capacity) {
        // 观测远多于对局，按 7:3 分配
        int obsCap = Math.max(1, capacity * 7 / 10);
        int matchCap = Math.max(1, capacity - obsCap);
        this.capacity = obsCap + matchCap;
        this.observations = new ArrayBlockingQueue<>(obsCap);
        this.matches = new ArrayBlockingQueue<>(matchCap);
    }

    /**
     * 请求立即上报当前批次（事件打断）。
     *
     * <p><b>必须是非阻塞的</b>：本方法由游戏事件回调调用，
     * 因此只做一次 volatile 写 + 一次非阻塞许可放行——不加锁、不做 I/O。
     */
    private volatile boolean stopping;
    void stopWaiting() { stopping = true; requestFlush(); }

    public void requestFlush() {
        flushNow = true;
        // 同时唤醒可能正睡在空闲等待里的上传线程
        wakeup.release();
    }

    /**
     * 队列是否积压过半（说明上报节奏跟不上，不该再攒批）。
     *
     * <p><b>必须把「本批次已收的量」也算进来</b>：本方法在
     * {@code drainInto()} 之后调用，此刻积压已经从队列搬进了批次，
     * 只看 {@code observations.size()} 会恒为 0，判定永远不成立
     * ——积压打断就会静默失效（实测会退化成等满整个 linger）。
     */
    private boolean isBacklogged(Batch b) {
        return (b.size() + observations.size() + matches.size()) * 2 > capacity;
    }

    /** 把两个队列里现有的数据捞进批次（谁有捞谁，互不影响）。 */
    private void drainInto(Batch b, int max) {
        if (b.observations.size() < max) {
            observations.drainTo(b.observations, max - b.observations.size());
        }
        if (b.matches.size() < max) {
            matches.drainTo(b.matches, max - b.matches.size());
        }
    }

    /** 非阻塞入队。返回 false 表示已丢弃。 */
    public boolean offer(Payload.Observation o) {
        if (observations.offer(o)) {
            acceptedObservations.incrementAndGet();
            wakeup.release();   // 唤醒上报线程（非阻塞）
            return true;
        }
        droppedObservations.incrementAndGet();
        return false;
    }

    /**
     * 非阻塞入队。返回 false 表示已丢弃。
     *
     * <p><b>调用约定</b>：入队本身不决定「急不急」。对局结算属于
     * 关键证据，调用方（{@code Reporter.observeMatch}）在入队后
     * 必须调 {@link #requestFlush()} 才会立即交付，否则要等满
     * 一个 linger 窗口。把「紧急度」留给调用方判断，是为了让
     * 本类保持纯粹的队列语义、不夹带业务策略。
     */
    public boolean offer(Payload.Match m) {
        if (matches.offer(m)) {
            acceptedMatches.incrementAndGet();
            wakeup.release();   // 唤醒上报线程（非阻塞）
            return true;
        }
        droppedMatches.incrementAndGet();
        return false;
    }

    /**
     * 取一批数据（最多 max 条观测 + max 条对局），阻塞至多 timeoutMs。
     * 仅在采集线程调用。
     *
     * <p><b>为什么需要 linger</b>：原实现「首条到达即返回」看似实时，
     * 实际让 {@code batchSize=100} 永远用不上——每名玩家进服发一次
     * HTTP POST（含 TLS + HMAC + JSON）。100 人一局约 200 次 POST，
     * 会逼近服务端 120 次/分钟的限流上限。
     *
     * <p>因此改为两段式：
     * <ol>
     *   <li><b>首条</b>最多等 {@code timeoutMs}（空闲时仍完整阻塞，不空转）；</li>
     *   <li>首条到达后再等 {@code lingerMs} 收满或超时，把「几乎同时」的事件攒成一批。</li>
     * </ol>
     *
     * <p><b>空闲语义保持不变</b>：始终没有数据时，仍然只阻塞 {@code timeoutMs} 后
     * 返回空批次——调用方据此判断「周期到了该补传」，所以这里绝不能提前返回。
     * 注意等待的是 {@link #wakeup} 信号而不是某个具体队列，这样
     * <b>观测和对局谁先到都能唤醒</b>。
     *
     * <p>linger 期间会被三类信号提前结束，保证关键证据不被攒批拖慢：
     * 收满 {@code max}、{@link #requestFlush()} 事件打断、队列积压过半。
     */
    public Batch poll(int max, long timeoutMs, long lingerMs) throws InterruptedException {
        Batch b = new Batch();

        // 清掉历史积压的许可。许可只是「可能已有数据」的提示，
        // 「到底有没有数据」一律以队列本身为准。不清的话，
        // 积压许可会让后续每次 tryAcquire 都立即返回，
        // 空闲等待就退化成忙等（每次 offer 留一个许可）。
        wakeup.drainPermits();

        // 第 1 段：先看有没有现成数据，没有才等。
        // 顺序很重要：必须先查队列再等待，否则会「数据已在队列里却还睡满超时」。
        drainInto(b, max);
        if (stopping) return b;
        if (b.isEmpty()) {
            if (!wakeup.tryAcquire(timeoutMs, TimeUnit.MILLISECONDS)) {
                return b;   // 超时且无数据（调用方据此做周期性补传）
            }
            drainInto(b, max);
            if (b.isEmpty()) {
                // 许可与数据不同步（例如 shutdown drain() 抢先取走了数据）：
                // 本轮按「无数据」处理，不补偿已消耗的时间，
                // 否则空闲语义会被拖长。下一轮立刻重新检查。
                return b;
            }
        }

        // 第 2 段：linger 攒批。
        if (lingerMs > 0) {
            long deadline = System.nanoTime() + lingerMs * 1_000_000L;
            while (true) {
                long remainNs = deadline - System.nanoTime();
                if (remainNs <= 0) {
                    break;
                }
                // 分片等待：即使没有任何新数据也要周期性回看打断标志。
                // 这个分片只作用于 linger 期间（最多 2 秒），
                // 不影响空闲期「一次睡满」的低唤醒特性。
                long sliceMs = Math.min(FLUSH_POLL_SLICE_MS, remainNs / 1_000_000L + 1);
                try {
                    wakeup.tryAcquire(sliceMs, TimeUnit.MILLISECONDS);
                } catch (InterruptedException shutdown) {
                    // The queue no longer owns b. Return it to the consumer before exiting.
                    Thread.currentThread().interrupt();
                    break;
                }
                drainInto(b, max);

                if (b.size() >= max
                    || flushNow
                    || isBacklogged(b)) {
                    break;
                }
            }
        }

        // 收尾：把此刻队列里剩余的（以及 lingerMs=0 时的全部）一次捞干。
        //
        // 注意顺序：先消费掉打断标志，再捞干队列。反过来的话，
        // 「捞干之后、清标志之前」到达的事件打断会被本次误消费掉，
        // 那条数据就要多等一个 linger 窗口。先清后捞则最坏也只是
        // 标志多留一轮，下一轮立刻交付——两种偏差都无害，但后者更快。
        flushNow = false;
        drainInto(b, max);
        return b;
    }

    /** 兼容入口：不攒批（{@code lingerMs=0}）。保留给「必须立刻拿到」的场景。 */
    public Batch poll(int max, long timeoutMs) throws InterruptedException {
        return poll(max, timeoutMs, 0L);
    }

    /** 立即取出剩余全部（停服 flush 用）。 */
    public Batch drain() {
        Batch b = new Batch();
        observations.drainTo(b.observations);
        matches.drainTo(b.matches);
        return b;
    }

    public int observationDepth() {
        return observations.size();
    }

    public int matchDepth() {
        return matches.size();
    }

    public long droppedObservations() {
        return droppedObservations.get();
    }

    public long droppedMatches() {
        return droppedMatches.get();
    }

    public long acceptedObservations() {
        return acceptedObservations.get();
    }

    public long acceptedMatches() {
        return acceptedMatches.get();
    }

    /** 一批数据。 */
    public static final class Batch {
        public final List<Payload.Observation> observations = new ArrayList<>();
        public final List<Payload.Match> matches = new ArrayList<>();

        public boolean isEmpty() {
            return observations.isEmpty() && matches.isEmpty();
        }

        public int size() {
            return observations.size() + matches.size();
        }
    }
}
