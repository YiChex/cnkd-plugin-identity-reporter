package cnkd.identity;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 身份可信度评估与观测去重。
 *
 * <p>应对 {@code docs/IDENTITY-TRUST-RISK-ANALYSIS-CN.md} 中的 R1/R3/R4：
 * <ul>
 *   <li><b>R1 身份可伪造</b> —— 本类无法验证真伪（协议层没有签名），
 *       只能<b>诚实标注</b> {@code identitySource=client-declared}，
 *       并把"本服是否见过"作为弱信号。</li>
 *   <li><b>R3 ID 可能缺失</b> —— 空 / {@code N/A} 一律标 {@code invalid}，
 *       提示网站<b>排除聚合</b>。否则所有这类玩家会被合并成一条。</li>
 *   <li><b>R4 重连重复</b> —— 同一 {@code (id, ip)} 在时间窗内折叠，
 *       只累加 {@code seenCount}，避免重复计数。</li>
 * </ul>
 *
 * <p><b>线程安全</b>：全部方法在游戏线程调用，内部用 ConcurrentHashMap 兜底。
 */
public final class IdentityQualityTracker {

    /** 观测去重窗口：5 分钟（大于服务端 reconnectGraceMillis 默认 5 秒，留足余量）。 */
    public static final long DEDUP_WINDOW_MS = 5 * 60 * 1000L;

    /** 历史条目过期时间：24 小时。用于判定 weak/strong。 */
    public static final long HISTORY_TTL_MS = 24 * 60 * 60 * 1000L;

    /** 每个 connectHexId 的最近观测状态。 */
    private static final class State {
        String lastIp;
        String lastIpLong24;
        /** 最近一次「实际收到事件」的时间（用于 TTL 清理）。 */
        long lastSeenAt;
        /**
         * 最近一次「真正上报」的时间。
         *
         * <p>去重窗口以它为准，<b>不是</b> {@code lastSeenAt}。
         * 否则持续重连会不断刷新窗口，导致玩家永远不再产生新观测
         * ——网站会以为他「最后一次出现」停留在几小时前。
         */
        long lastEmittedAt;
        int observations;
    }

    private final Map<String, State> states = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong foldedCount =
        new java.util.concurrent.atomic.AtomicLong();

    // ------------------------------------------------------------------

    /**
     * 处理一次身份观测：判定质量、检测 IP 变化、去重。
     *
     * <p><b>去重语义</b>：同一 {@code (connectHexId, ip)} 在 {@link #DEDUP_WINDOW_MS}
     * 内只上报一次，重复的直接丢弃。
     *
     * <p><b>为什么不累加 seenCount 到已入队的对象上</b>：观测一旦入队，
     * 上报线程随时可能序列化它。从游戏线程去改一个可能已被消费的对象，
     * 既有数据竞争，也可能在"已发送"后静默丢失计数。
     * 因此这里选择<b>直接丢弃重复项</b>——语义更简单，且天然无竞争。
     *
     * <p>重连频率仍可从数据推断：每次跨过窗口边界就会产生一条新观测，
     * 网站按时间序列即可看出「该玩家在短时间内反复出现」。
     *
     * @return 应当上报的观测；若被去重则返回 {@code null}
     */
    public Payload.Observation process(Payload.Observation obs) {
        if (obs == null) {
            return null;
        }
        obs.identitySource = "client-declared";
        obs.seenCount = 1;
        obs.lastSeenAt = obs.at;

        // ---- R3：ID 无效 → 不参与聚合，但仍上报（保留事实）----
        if (isInvalidId(obs.connectHexId)) {
            obs.identityQuality = "invalid";
            obs.ipStability = "unknown";
            return obs;   // 不进状态表，避免污染
        }

        String key = obs.connectHexId.trim().toUpperCase(Locale.ROOT);
        long now = obs.at;

        State st = states.get(key);
        if (st == null) {
            st = new State();
            st.lastSeenAt = now;
            st.lastEmittedAt = now;
            st.observations = 1;
            st.lastIp = obs.ip;
            st.lastIpLong24 = obs.ipLong24;
            states.put(key, st);

            // ---- 首次见到该 ID → weak ----
            obs.identityQuality = "weak";
            obs.ipStability = "unknown";
            return obs;
        }

        // ---- R4：去重（同 ID + 同 IP，且距上次【上报】在窗口内）----
        //
        // 窗口以 lastEmittedAt 为准，不是 lastSeenAt：
        // 若用 lastSeenAt，一个每 4 分钟重连一次的玩家会被无限折叠，
        // 网站将永远看不到他的新观测（表现为「最后一次出现」永久停滞）。
        // 用 lastEmittedAt 则最多每 5 分钟产出 1 条观测，
        // 既能压掉重连噪声，又能保证「最近出现时间」持续更新。
        st.lastSeenAt = now;
        boolean sameIp = equalsIgnoreCase(st.lastIp, obs.ip);
        boolean withinWindow = (now - st.lastEmittedAt) <= DEDUP_WINDOW_MS;
        if (sameIp && withinWindow) {
            foldedCount.incrementAndGet();
            return null;
        }

        // ---- 已见过且是真实变化 → strong ----
        obs.ipStability = classifyIpChange(st, obs);
        st.observations += 1;
        st.lastIp = obs.ip;
        st.lastIpLong24 = obs.ipLong24;
        st.lastEmittedAt = now;
        obs.identityQuality = "strong";
        return obs;
    }

    /**
     * IP 变化分类。
     *
     * <p>用途：{@code changed}（完全换 IP）与 {@code changed-segment}（换 /24 段）
     * 是不同强度的信号——换段通常意味着换了网络环境（比换单个 IP 更显著）。
     */
    private static String classifyIpChange(State st, Payload.Observation obs) {
        if (obs.ip == null || obs.ip.isEmpty()) {
            return "unknown";
        }
        if (st.lastIp == null || st.lastIp.isEmpty()) {
            return "unknown";
        }
        if (equalsIgnoreCase(st.lastIp, obs.ip)) {
            return "stable";
        }
        // /24 段是否也变了
        if (st.lastIpLong24 != null && obs.ipLong24 != null
            && !equalsIgnoreCase(st.lastIpLong24, obs.ipLong24)) {
            return "changed-segment";
        }
        return "changed";
    }

    /** 周期性清理过期状态，防止无界增长。 */
    public void evictExpired(long now) {
        long cutoff = now - HISTORY_TTL_MS;
        states.entrySet().removeIf(e -> e.getValue().lastSeenAt < cutoff);
    }

    public int trackedCount() {
        return states.size();
    }

    /** 被去重折叠掉的观测数（重连噪声量）。 */
    public long foldedCount() {
        return foldedCount.get();
    }

    public void clear() {
        states.clear();
    }

    // ------------------------------------------------------------------

    /**
     * 判定 connectHexId 是否无效。
     *
     * <p>与服务端判定保持一致（{@code PlayerManage.isPlaceholderText}）：
     * 空、纯空白、{@code N/A}（忽略大小写）都算无效。
     */
    public static boolean isInvalidId(String id) {
        if (id == null) {
            return true;
        }
        String v = id.trim();
        return v.isEmpty() || v.equalsIgnoreCase("N/A");
    }

    private static boolean equalsIgnoreCase(String a, String b) {
        if (a == null || b == null) {
            return a == b;
        }
        return a.equalsIgnoreCase(b);
    }
}
