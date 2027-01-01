package cnkd.identity;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 会话追踪：把「进服」与「离服」配对。
 *
 * <p><b>为什么代打判定必须有这个</b>：代打的核心证据是
 * 「某 ID 在某个时间点换了人」。只看进服记录只能知道「他来过」，
 * 看不到「他在局中途离开过、又换了个 IP 回来」。
 * 离开事件缺失时，这条最关键的时间线就断了。
 *
 * <p>本类记录每个 {@code connectHexId} 的当前会话：
 * <ul>
 *   <li>进服 → 分配 {@code sessionId}，缓存当次的 IP / 名字 / 槽位</li>
 *   <li>离服 → 取出缓存，产出带 {@code durationMs} 的离服记录，并保留
 *       {@code previousSessionId} 供网站串联重连</li>
 * </ul>
 *
 * <p><b>线程安全</b>：全部在游戏线程调用；用 ConcurrentHashMap 兜底。
 */
public final class SessionTracker {

    /** 当前会话状态。 */
    private static final class Session {
        final String sessionId;
        final String connectHexId;
        final String name;
        final String ip;
        final String ipLong24;
        final String ipCountry;
        final int position;
        final int team;
        final long joinedAt;
        /** 上一个会话 ID（用于串联重连）。 */
        final String previousSessionId;

        Session(String sessionId, String connectHexId, String name, String ip, String ipLong24,
                String ipCountry, int position, int team, long joinedAt, String previousSessionId) {
            this.sessionId = sessionId;
            this.connectHexId = connectHexId;
            this.name = name;
            this.ip = ip;
            this.ipLong24 = ipLong24;
            this.ipCountry = ipCountry;
            this.position = position;
            this.team = team;
            this.joinedAt = joinedAt;
            this.previousSessionId = previousSessionId;
        }
    }

    /** 当前活跃会话：connectHexId → Session */
    private final Map<String, Session> active = new ConcurrentHashMap<>();
    /** 已结束会话的最近一条：connectHexId → sessionId（用于串联重连） */
    private final Map<String, String> lastClosed = new ConcurrentHashMap<>();

    private final AtomicLong seq = new AtomicLong();
    private final AtomicLong joinCount = new AtomicLong();
    private final AtomicLong leaveCount = new AtomicLong();
    private final AtomicLong unmatchedLeaveCount = new AtomicLong();

    private final LogSink log;

    public SessionTracker(LogSink log) {
        this.log = log;
    }

    // ------------------------------------------------------------------

    /**
     * 玩家进服：开启一个会话。
     *
     * @return 分配到的 sessionId；若 ID 无效则返回 null（不追踪）
     */
    public String onJoin(String connectHexId, String name, String ip, String ipLong24,
                         String ipCountry, int position, int team, long at) {
        if (IdentityQualityTracker.isInvalidId(connectHexId)) {
            return null;   // 无有效身份，无法配对，不追踪
        }
        String key = norm(connectHexId);

        Session existing = active.get(key);
        if (existing != null) {
            // 同一 ID 在未离服的情况下再次进服（重连或异常路径）
            // 不覆盖，保留原会话；但要记一条 warn 便于诊断
            log.warn("ID " + connectHexId + " 在会话 " + existing.sessionId
                + " 未结束的情况下再次进服（重连或异常路径），保留原会话");
            return existing.sessionId;
        }

        String sid = "s" + Long.toString(at, 36) + "-" + seq.incrementAndGet();
        String prev = lastClosed.get(key);

        active.put(key, new Session(sid, connectHexId, name, ip, ipLong24, ipCountry,
            position, team, at, prev));
        joinCount.incrementAndGet();
        return sid;
    }

    /**
     * 玩家离服：结束会话。
     *
     * @return 离服观测；若该 ID 没有对应会话（插件中途加载等）则返回 null，
     *         但调用方仍应上报一条「无会话的离服」以保留事实
     */
    public Payload.Observation onLeave(String connectHexId, String name, long at) {
        if (IdentityQualityTracker.isInvalidId(connectHexId)) {
            return null;
        }
        String key = norm(connectHexId);
        Session s = active.remove(key);
        if (s == null) {
            unmatchedLeaveCount.incrementAndGet();
            return null;   // 调用方自行产出「无会话离服」记录
        }
        lastClosed.put(key, s.sessionId);
        leaveCount.incrementAndGet();

        Payload.Observation o = new Payload.Observation();
        o.connectHexId = s.connectHexId;
        o.name = s.name != null ? s.name : name;
        // 离服时连接对象可能已断开，用进服时缓存的 IP（这是正确做法）
        o.ip = s.ip;
        o.ipLong24 = s.ipLong24;
        o.ipCountry = s.ipCountry;
        o.position = s.position;
        o.team = s.team;
        o.at = at;
        o.eventType = "leave";
        o.sessionId = s.sessionId;
        o.previousSessionId = s.previousSessionId;
        // ★ 必须钳到 ≥ 0。
        //
        // 时钟回拨（NTP 校正、虚拟机挂起/恢复、跨夏令时）会让
        // `at < s.joinedAt`，产生**负数** durationMs。
        // 平台的 zod 校验是 `z.number().int().nonnegative()` ——
        // **拒绝而非钳制**，于是**整条观测被跳过**（批次返回 partial）。
        // 叠加插件不解析响应体的旧行为 → 该条记录**静默消失**。
        //
        // 钳到 0 是诚实的降级：时长未知时按「最短」记，
        // 而不是让整条记录丢失。
        o.durationMs = Math.max(0, at - s.joinedAt);
        o.identitySource = "client-declared";
        o.identityQuality = "strong";   // 同批弱入服的离服声明在首次序列化时沿用 weak
        o.ipStability = "unknown";      // 离服不产生新的 IP 变化判断
        o.seenCount = 1;
        o.lastSeenAt = at;
        return o;
    }

    /** 会话是否活跃。 */
    public boolean isActive(String connectHexId) {
        return connectHexId != null && active.containsKey(norm(connectHexId));
    }

    /** 当前活跃会话数。 */
    public int activeCount() {
        return active.size();
    }

    public long joinCount() {
        return joinCount.get();
    }

    public long leaveCount() {
        return leaveCount.get();
    }

    /** 收到离服但找不到对应进服的次数（插件中途加载/异常路径）。 */
    public long unmatchedLeaveCount() {
        return unmatchedLeaveCount.get();
    }

    /** 清理过期的 lastClosed 记录，防止无界增长。 */
    public void evictClosed(int limit) {
        if (lastClosed.size() <= limit) {
            return;
        }
        // 简单策略：超限时整体清空（只影响「重连串联」这一辅助信息）
        int before = lastClosed.size();
        lastClosed.clear();
        log.warn("已结束会话记录超过上限（" + before + " > " + limit + "），已清空。"
            + "重连串联信息将暂时缺失，不影响进/离服原始记录。");
    }

    public void clear() {
        active.clear();
        lastClosed.clear();
    }

    private static String norm(String id) {
        return id.trim().toUpperCase(Locale.ROOT);
    }
}
