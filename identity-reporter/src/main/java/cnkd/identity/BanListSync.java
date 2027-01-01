package cnkd.identity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 云端封禁名单同步：闲时预加载 + O(1) 查询 + 解封同步。
 *
 * <h2>★ 必须先读：本模块<b>不能</b>解决引擎的建连延迟</h2>
 * 引擎在<b>每次建连</b>时都会调 {@code Administration.isIpBanned}，
 * 它内部是两次 {@code Seq.contains}，而 {@code Seq} 背后是无哈希索引的
 * {@code ObjectArrayList} → <b>O(n) 线性扫描</b>。
 *
 * <p>该调用位于引擎自己的全局 {@code NetConnectNewEvent} 监听器里
 * （{@code EventGlobal.registerNetConnectNewEvent}），<b>插件无法短路</b>：
 * <ul>
 *   <li>事件注册无优先级机制（{@code Events.addEvent*} 全族无 priority 参数）；</li>
 *   <li>派发走 {@code Seq.eachAll}，遍历执行<b>全部</b>监听器，无 break / 提前返回；</li>
 *   <li>更根本的是：{@code Main} 先 {@code addGlobalEventManage(engineEventGlobal)}
 *       再 {@code runRegisterGlobalEvents()}，所以插件监听器<b>必然排在引擎之后</b>。</li>
 * </ul>
 *
 * <p>因此<b>进服延迟直接由封禁名单规模决定</b>（实测 1 万条 ≈ 30 µs、
 * 10 万条 ≈ 758 µs）。<b>容量上限（{@code banMaxEntries}）是控制它的唯一手段。</b>
 *
 * <p>本模块的三个机制各自解决<b>不同</b>问题，不可混为一谈：
 * <table border="1">
 *   <tr><th>机制</th><th>解决</th><th>解决不了</th></tr>
 *   <tr><td>闲时预加载</td><td><b>延迟尖峰</b>：把网络往返移出建连路径</td>
 *       <td>引擎那遍 O(n) 扫描</td></tr>
 *   <tr><td>本地 HashSet 镜像</td><td>插件<b>自己</b>的检查 O(1)</td>
 *       <td>引擎那一遍</td></tr>
 *   <tr><td>容量上限</td><td>✅ <b>唯一</b>能限制引擎扫描规模的手段</td><td>—</td></tr>
 * </table>
 *
 * <h2>线程模型</h2>
 * <ul>
 *   <li>{@link #syncIfDue} 只在<b>同步线程</b>（上报线程）调用，
 *       网络 I/O 与引擎写入都发生在这里。</li>
 *   <li>{@link #isBanned} 是<b>热路径</b>（进服回调），只做一次
 *       {@code volatile} 读 + {@code HashSet.contains}，<b>绝不阻塞</b>。</li>
 * </ul>
 * <p>名单更新用「构造新 Set → 整体替换 volatile 引用」，读侧无锁、无撕裂。
 */
public final class BanListSync {

    private final PluginConfig config;
    private final LogSink log;
    private final CallbackErrorLog errors;
    private final BanSource source;
    private final BanEngine engine;
    private final IdleGate idleGate;

    /**
     * 当前生效的名单（不可变快照）。
     *
     * <p>{@code volatile} 换引用：读侧（进服回调）无锁、无撕裂，
     * 且天然获得「要么看到旧全量、要么看到新全量」的一致性
     * —— 绝不会看到「更新到一半」的名单。
     */
    private volatile Set<String> banned = Collections.emptySet();

    /**
     * 本插件<b>推给引擎</b>的集合 —— 语义是「<b>本插件推过的</b>」，
     * <b>不是</b>「当前云端名单」。
     *
     * <p><b>这个区分是安全关键，请勿「优化」成直接用云端名单。</b>
     * 解封同步靠 {@code managed - cloud}（只撤「我们推过、且云端已移除」的），
     * 因此<b>运维手工加的封禁不在 {@code managed} 里 → 天然不会被误删</b>。
     * 若改成用云端名单去 {@code retainAll} 引擎列表，就会把运维的手工封禁
     * 一并清掉 —— 那是越权且危险的行为。
     *
     * <p>另见 {@link #apply}：{@code version} 短路时<b>不更新</b>本字段，
     * 否则 diff 基准会漂移。
     */
    private Set<String> managed = new HashSet<>();

    /** 上次成功应用的云端版本号（用于短路）。null = 尚未同步过。 */
    private volatile String appliedVersion = null;

    /**
     * 上次成功应用的内容指纹（与 {@link #appliedVersion} 配对校验）。
     *
     * <p>见 {@link #apply} 的说明：只信 version 会在「版本号复用但内容变了」
     * 时静默漏掉封禁，因此额外比一次内容指纹。
     */
    private volatile long appliedFingerprint = 0L;

    private volatile long lastAttemptAt = 0L;
    private volatile long lastSuccessAt = 0L;
    private volatile boolean lastAttemptWasIdle = false;

    /**
     * 紧急封禁的「待下发」标志。
     *
     * <p><b>为什么需要它</b>：平台可以对某个 IP 下「紧急封禁」，
     * 希望<b>不必等满 5 分钟间隔</b>。但用户的硬性要求是
     * 「不得在对局中或有真人时加载」—— 这两条会冲突。
     *
     * <p>解法：紧急请求<b>只缩短间隔、不绕过闲时闸门</b>。
     * 若当前非闲时，就置位本标志并返回，等下一个闲时窗口到来时
     * 由 {@link #syncIfDue} 优先兑现。
     *
     * <p><b>为什么不直接在对局中执行</b>：那正是用户明确禁止的行为。
     * 「紧急」意味着「尽快」，而不是「不惜影响正在进行的对局」——
     * 一个已经被拦住的 IP 早 3 分钟生效，收益远小于打断一局比赛的风险。
     */
    private volatile boolean pendingUrgent = false;

    private long successCount = 0L;
    private long rejectedLoads = 0L;
    private long skippedNotIdle = 0L;
    private long skippedSameVersion = 0L;
    private long failureCount = 0L;
    private long urgentRequests = 0L;
    private volatile int lastAppliedCount = 0;

    ServiceNotice notice;
    public BanListSync(PluginConfig config, LogSink log, CallbackErrorLog errors,
                       BanSource source, BanEngine engine, IdleGate idleGate) {
        this.config = config;
        this.notice = new ServiceNotice(config,log);
        this.log = log;
        this.errors = errors;
        this.source = source;
        this.engine = engine;
        this.idleGate = idleGate;
    }

    // ------------------------------------------------------------------
    // 热路径：进服回调只走这里
    // ------------------------------------------------------------------

    /**
     * 该 IP 是否在封禁名单里。
     *
     * <p><b>热路径，必须 O(1) 且绝不阻塞</b>：只做一次 volatile 读 +
     * HashSet 查询。这里<b>刻意不调</b> {@code engine.isBanned}
     * —— 那是 O(n)，放在进服路径上正是本任务要消除的问题。
     */
    public boolean isBanned(String ip, String ip24) {
        Set<String> snapshot = this.banned;   // 一次 volatile 读，后续全在本地引用上
        if (snapshot.isEmpty()) {
            return false;
        }
        if (ip != null && snapshot.contains(norm(ip))) {
            return true;
        }
        if (ip24 == null || ip24.isEmpty()) {
            return false;
        }
        // ★ 必须把**引擎原生格式**转回平台格式再比较。
        //
        //   进服回调传进来的 `ip24` 来自 `AbstractNetConnect.getIpLong24()`，
        //   实际取值是 `[IPV4]-3325256704`（**不是** `198.51.100.0`）——
        //   已用引擎字节码反汇编 + 运行时探针双重实测确认。
        //
        //   而本类的 `banned` 快照存的是**平台格式**（`198.51.100.0/24`，
        //   见 `combined.add(seg + "/24")`）。直接拼接会得到
        //   `[ipv4]-3325256704/24`，与集合里的 `198.51.100.0/24` **永不相等**
        //   → 这个热路径判定**恒为 false**，段封禁在插件侧同样完全失效。
        //
        //   ⚠️ 这是**热路径**（进服回调），所以转换必须廉价：
        //     `toSegmentText` 先做一次 `startsWith("[")` 前缀判断，
        //     平台格式的输入在那里就返回了，不做任何解析。
        return snapshot.contains(norm(toSegmentText(ip24)) + "/24");
    }

    /**
     * 把**引擎原生格式**的 `/24` 文本转成平台格式（{@code x.y.z.0}）。
     *
     * <h2>★ 必须同时支持两代引擎的两种格式</h2>
     *
     * 两代引擎给出的 {@code ipLong24} 格式**不同**（实测，同一 IP
     * {@code 203.0.113.55}）：
     * <pre>
     *   新版 IpUtils.ipToLong24  →  "[IPV4]-3405803776"   （带前缀）
     *   旧版 IpUtil.ipToLong24   →  "3405803776"          （裸十进制）
     * </pre>
     *
     * <p>本方法最初**只认带前缀的格式**，于是旧版上：
     * 裸十进制直接穿透 → 拼成 {@code "3405803776/24"} →
     * 与快照里的平台格式 {@code "198.51.100.0/24"} **永不相等** →
     * 段封禁在**插件侧**同样静默失效（引擎侧则是另一个格式问题）。
     * 两侧都失效且都不报错，是最危险的情形。
     *
     * <p>因此这里对两种格式都做转换，并保持对平台格式幂等。
     *
     * <p><b>热路径约束</b>（本方法会被进服回调调用）：
     * <ul>
     *   <li>先做一次 {@code charAt(0)} 判断，绝大多数输入在此分流</li>
     *   <li>平台格式（含 {@code .}）立即返回，不做解析</li>
     *   <li>无 I/O、无对象分配（纯位运算 + 字符串拼接）</li>
     * </ul>
     */
    static String toSegmentText(String ip24) {
        if (ip24 == null || ip24.isEmpty()) {
            return ip24;
        }
        char first = ip24.charAt(0);

        // ---- 新版格式：[IPV4]-<long> ----
        if (first == '[') {
            int dash = ip24.indexOf("]-");
            if (dash < 0) {
                return ip24;
            }
            if (!"[IPV4]".equalsIgnoreCase(ip24.substring(0, dash + 1))) {
                // IPv6 段封禁不在此处理（引擎的段封禁语义以 IPv4 为主）
                return ip24;
            }
            return longToDotted(ip24.substring(dash + 2).trim(), ip24);
        }

        // ---- 旧版格式：裸十进制 <long> ----
        //
        // 判别：首字符是数字**且不含点**。
        //   · 平台格式（198.51.100.0）含点 → 落到最后原样返回（幂等）
        //   · 裸十进制不含点 → 转换
        if (first >= '0' && first <= '9' && ip24.indexOf('.') < 0) {
            return longToDotted(ip24.trim(), ip24);
        }

        // 已经是平台格式 / 其他 → 原样返回（幂等）
        return ip24;
    }

    /**
     * {@code <long>} → 点分十进制。
     *
     * @param raw      待解析的数字文本
     * @param fallback 解析失败时原样返回的值
     */
    private static String longToDotted(String raw, String fallback) {
        try {
            long v = Long.parseLong(raw);
            if (v < 0 || v > 0xFFFFFFFFL) {
                return fallback;
            }
            return ((v >>> 24) & 0xFF) + "." + ((v >>> 16) & 0xFF) + "."
                + ((v >>> 8) & 0xFF) + "." + (v & 0xFF);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /** 当前名单条数。 */
    public int size() {
        return banned.size();
    }

    /** 是否已成功同步过至少一次。 */
    public boolean hasSynced() {
        return appliedVersion != null;
    }

    // ------------------------------------------------------------------
    // 同步线程：闲时预加载
    // ------------------------------------------------------------------

    /**
     * 到点且处于闲时才同步。由上报线程周期性调用。
     *
     * <p><b>闲时判定是本方法的唯一闸门</b>：非闲时直接返回，
     * 什么都不做（不拉取、不加载、不写引擎）。
     *
     * @return true 表示本轮真的执行了同步（含失败）
     */
    public boolean syncIfDue(long now) {
        if (!config.banSyncEnabled) {
            return false;
        }
        long intervalMs = config.banSyncIntervalSeconds * 1000L;
        // 紧急请求：缩短到「立即到点」，但仍然要过下面的闲时闸门
        boolean urgent = pendingUrgent;
        if (!urgent && now - lastAttemptAt < intervalMs) {
            return false;
        }
        lastAttemptAt = now;

        // ★ 用户的硬性要求：不在对局中、且无真人位于战役室时才加载。
        // 判定本身也是 try/catch 的——引擎 API 在启动早期可能不可用，
        // 那时必须当作「非闲时」保守处理，绝不能因为判定失败就放行加载。
        boolean idle;
        try {
            idle = idleGate.isIdle();
        } catch (Throwable t) {
            errors.error("闲时判定失败（本轮跳过同步）", t);
            lastAttemptWasIdle = false;
            return false;
        }
        lastAttemptWasIdle = idle;
        if (!idle) {
            // ★ 关键：非闲时【不清除】pendingUrgent。
            // 紧急封禁宁可延后到下一个闲时窗口，也绝不在对局中执行。
            skippedNotIdle++;
            return false;
        }

        // 闲时窗口到了：兑现紧急请求
        pendingUrgent = false;
        return syncNow();
    }

    /**
     * 请求一次「紧急」同步：跳过间隔节流，但<b>不跳过闲时闸门</b>。
     *
     * <p>由平台 {@code sync-policy} 的 {@code allowImmediate} 信号触发。
     * 若当前非闲时，请求会被记为「待下发」，在下一个闲时窗口自动兑现。
     *
     * @return true 表示当前就是闲时、已立即执行；false 表示已排队等待闲时
     */
    public boolean requestUrgentSync() {
        urgentRequests++;
        boolean idle;
        try {
            idle = idleGate.isIdle();
        } catch (Throwable t) {
            pendingUrgent = true;
            errors.error("紧急封禁：闲时判定失败，已排队待闲时下发", t);
            return false;
        }
        if (!idle) {
            pendingUrgent = true;
            return false;   // 排队，等闲时
        }
        lastAttemptAt = System.currentTimeMillis();
        syncNow();
        return true;
    }

    /** 是否有紧急封禁在排队等待闲时窗口。 */
    public boolean hasPendingUrgent() {
        return pendingUrgent;
    }

    /**
     * 立即执行一次同步（调用方已确保处于闲时）。
     *
     * <p>异常一律吞掉：<b>封禁同步失败绝不能影响游戏</b>。
     *
     * <p>若来源实现了 {@link BanListSource}（能给出 exact/segment 与
     * {@code unchanged} 信号），优先走那条路径 —— 它避免了「靠 /24 后缀
     * 反推粒度」这一猜测，也支持平台的版本短路。
     *
     * @return true 表示本轮真的执行了拉取
     */
    public boolean syncNow() {
        // ---- 优先：完整契约路径（exact/segment + unchanged）----
        if (source instanceof BanListSource) {
            return syncNowFull((BanListSource) source);
        }

        List<String> raw;
        try {
            raw = source.fetch();
        } catch (Throwable t) {
            failureCount++;
            // 走降频器：这条路径虽在同步线程上，但失败可能高频重试
            notice.failed("rules");
            return false;
        }
        if (raw == null) {
            failureCount++;
            notice.failed("rules");
            return false;
        }

        // version 由来源携带；null 表示不参与短路
        String version;
        try {
            version = source.lastVersion();
        } catch (Throwable t) {
            version = null;   // 取不到版本只是失去短路优化，不影响正确性
        }
        apply(raw, version);
        return true;
    }

    /**
     * 完整契约路径：直接消费 exact/segment 与 unchanged 信号。
     *
     * <p><b>为什么不能把 exact/segment 先拍平再复用 {@link #apply}</b>：
     * 拍平会丢掉「哪条是段」这个平台已经给出的信息，之后只能靠
     * {@code /24} 后缀反推 —— 而平台的 {@code segment} 值是归一化后的
     * {@code x.y.z.0}（<b>不带</b>后缀）。反推必然失败，结果是精确 IP 与
     * /24 段被塞进引擎的同一个列表，<b>误封范围差 256 倍</b>。
     */
    private boolean syncNowFull(BanListSource full) {
        BanList list;
        try {
            list = full.fetchList();
        } catch (Throwable t) {
            failureCount++;
            notice.failed("rules");
            return false;
        }
        if (list == null) {
            failureCount++;
            notice.failed("rules");
            return false;
        }

        // ★ unchanged=true：平台明确告知「版本未变」，且**没回数组**。
        //   此时必须整次跳过 —— 不能把「没回数组」当成「名单为空」
        //   （那会误删全部封禁），也不能更新 managed（会让 diff 基准漂移）。
        boolean accepted = applyList(list) && managed.equals(banned);
        if (accepted) notice.success("rules");
        else {
            publishKnownVersion(null);
            notice.failed("rules");
        }
        return accepted;
    }

    /**
     * 把「当前已应用的版本」回填给来源，让下次请求带上 {@code ?version=}。
     *
     * <p>不回填的话，平台的短路分支永远命中不了 —— 插件每次都拉全量
     * （1 万条约 150KB），「闲时预加载」省下的传输量就白省了。
     */
    private void publishKnownVersion(String version) {
        if (source instanceof HttpBanSource) {
            ((HttpBanSource) source).setKnownVersion(version);
        }
    }

    /**
     * 应用一份 {@link BanList}（exact 与 segment 分开处理）。
     *
     * @return true 表示名单已生效
     */
    public boolean applyList(BanList list) {
        long now = System.currentTimeMillis();
        String version = list.version();
        if (list.isUnchanged()) {
            // A version-only response never means an empty list. The engine may
            // have reloaded its local configuration since the last full response.
            if (appliedVersion == null || !appliedVersion.equals(version)) {
                publishKnownVersion(null);
                failureCount++;
                return false;
            }
            if (!refreshManaged()) return false;
            if (managed.equals(banned)) {
                skippedSameVersion++;
                lastSuccessAt = now;
                return true;
            }
            Set<String> exact = new HashSet<>(), segments = new HashSet<>();
            split(banned, exact, segments);
            list = BanList.of(exact, segments, appliedVersion);
        } else if (!refreshManaged()) return false;

        // ---- version 短路：未变则连 bulk 都不做 ----
        //
        // ★ 必须同时比对内容指纹：若平台侧复用了版本号却换了内容
        //   （版本生成 bug、或人工回滚 version 字段），只看 version 就会
        //   **静默漏掉封禁** —— 该拦的没拦住，且没有任何报错。
        //   指纹是 O(n) 纯 CPU，不产生引擎写入，短路省下的写入仍然省下了。
        Set<String> combined = new HashSet<>(list.exact());
        for (String seg : list.segment()) {
            combined.add(seg + "/24");
        }
        if (version != null && version.equals(appliedVersion)
            && fingerprint(combined) == appliedFingerprint) {
            // ★★ S-1 修复的关键一环：短路必须让「未写入引擎」的条目有机会重试
            //
            //   内容没变时短路是对的（省一次 diff + 写入）。但若上一轮
            //   **有条目没写进引擎**（引擎当时不可用），直接 return 会让它们
            //   **永远等不到重试** —— 因为内容不变，每轮都走这条短路。
            //   那等于把 S-1 的「永不重试」从另一条路又实现了一遍。
            //
            //   ⇒ 只有「云端内容已全部在引擎里」时才允许短路。
            if (managed.equals(combined)) {
                skippedSameVersion++;
                lastSuccessAt = now;
                return true;
            }
            // Missing engine records are repaired below without a per-sync warning.
        }

        // ---- ★ 容量红线：exact 与 segment 分别校验 ----
        //
        // 为什么分开校验：两者是引擎里**两个独立列表**，配额也各自独立。
        // 段封禁的爆炸半径是 256 倍（平台注释写明），所以它的配额故意更低
        // （默认 200 vs 10000）。混在一起校验会让 segment 挤占 exact 的额度，
        // 反过来则会让 exact 突破自己的红线。
        if (list.size() > config.banMaxEntries) {
            rejectedLoads++;
            log.warn("云端名单合计 " + list.size() + " 条 > 上限 "
                + config.banMaxEntries + " 条，已拒绝整批加载（现有名单保持 "
                + banned.size() + " 条不变）。引擎每次建连都会线性扫描该名单，"
                + "规模直接决定进服延迟，请收紧云端名单或调高 banMaxEntries。");
            return false;
        }
        if (list.segment().size() > config.banMaxSegmentEntries) {
            rejectedLoads++;
            log.warn("云端 /24 段封禁 " + list.segment().size() + " 条 > 上限 "
                + config.banMaxSegmentEntries + " 条，已拒绝整批加载（现有名单保持 "
                + banned.size() + " 条不变）。段封禁一条最多覆盖 256 个地址，"
                + "误封半径是精确 IP 的 256 倍，因此配额故意更低。");
            return false;
        }

        // ---- 推给引擎（diff + bulk，避免 O(n²) 与逐条落盘）----
        //
        // ★★★ S-1 修复：**只把引擎确认写入的条目记入 managed**。
        //     修复前是无条件 `managed = new HashSet<>(combined)` ——
        //     引擎未就绪时一条都没写进去，却全部记为「已推送」，
        //     于是 diff 基准把后续每轮都判成「无需推送」⇒ **永不重试**。
        Set<String> managedAfterEngine = new HashSet<>(combined);
        if (config.banApplyToEngine) {
            try {
                EngineApplyResult r = applyToEngine(list.exact(), list.segment());
                managedAfterEngine = r.managed;
                if (!r.complete) {
                    // 有条目没写进引擎 → 必须告警（修复前这里完全没有信号）
                    log.warn("封禁名单**部分写入引擎**：本轮尝试新增 "
                        + r.attemptedAdds + " 条，解封失败 " + r.unbanFailedCount
                        + " 条。未写入的条目**不计入 managed**，下一轮将重试"
                        + "（引擎侧当前 " + engine.exactCount() + " 精确 + "
                        + engine.segmentCount() + " 段）。");
                }
            } catch (Throwable t) {
                failureCount++;
                errors.error("写入引擎封禁名单失败（本地名单保持不变）", t);
                return false;
            }
        }

        // ---- 整体替换引用（读侧无锁）----
        Set<String> snapshot = new HashSet<>(combined);
        this.banned = Collections.unmodifiableSet(snapshot);
        // ★ 用「引擎确认写入的」而非 combined —— 这是 S-1 的核心修复
        this.managed = managedAfterEngine;
        this.appliedVersion = version;
        this.appliedFingerprint = fingerprint(combined);
        this.lastAppliedCount = snapshot.size();
        this.lastSuccessAt = now;
        this.successCount++;
        // 回填版本，让下次拉取能命中平台短路（省 ~150KB 传输）
        publishKnownVersion(managedAfterEngine.equals(combined) ? version : null);
        // ★ 日志必须如实反映**引擎实际写入量**，而不是「云端有多少条」。
        //   修复前无条件打印「已同步 N 条」—— 那正是「假装成功」的一部分。
        boolean allInEngine = managedAfterEngine.containsAll(combined);
        log.info("封禁名单已同步：" + snapshot.size() + " 条（精确 "
            + list.exact().size() + " + 段 " + list.segment().size() + "）"
            + (version != null ? "（version=" + version + "）" : "")
            + "；引擎侧 " + engine.exactCount() + " 精确 + "
            + engine.segmentCount() + " 段"
            + (allInEngine ? ""
                : "；★ 其中 " + (combined.size() - managedAfterEngine.size())
                  + " 条**尚未写入引擎**（下轮重试）"));
        return true;
    }

    /**
     * 应用一份名单。
     *
     * @param raw     云端全量名单（可含 {@code x.x.x.x/24} 形式的段）
     * @param version 云端版本号；与上次相同则整次跳过。null 表示不参与短路
     * @return true 表示名单已生效（或被 version 短路）
     */
    public boolean apply(List<String> raw, String version) {
        long now = System.currentTimeMillis();

        // ---- 规范化 + 去重（先算出来，version 短路也要用它）----
        if (!refreshManaged()) return false;
        Set<String> incoming = new HashSet<>(Math.max(16, raw.size() * 2));
        for (String item : raw) {
            String norm = normalizeEntry(item);
            if (norm != null) {
                incoming.add(norm);
            }
        }

        // ---- version 短路：未变则连 bulk 都不做 ----
        // 价值：省掉不必要的引擎写入（引擎写入有落盘风险，见类注释）。
        //
        // ★ 短路时必须【原样保留】managed / banned —— 它们代表「引擎当前状态」，
        // 云端没变就意味着引擎状态也不该变。若在这里顺手更新 managed，
        // 会让 diff 基准漂移，下次真变更时算出的增量就是错的。
        //
        // ★ 但不能只信 version：若平台侧复用了版本号却换了内容
        // （版本生成有 bug、或人工回滚了 version 字段），只看 version 就会
        // **静默漏掉封禁** —— 那是本插件最不能接受的失败模式（该拦的没拦住，
        // 且没有任何报错）。因此再加一道内容指纹：version 与内容都一致才跳过。
        // 指纹是 O(n) 纯 CPU，不产生引擎写入，所以短路省下的引擎写入仍然省下了。
        if (version != null && version.equals(appliedVersion)
            && fingerprint(incoming) == appliedFingerprint && managed.equals(incoming)) {
            skippedSameVersion++;
            lastSuccessAt = now;
            return true;
        }

        // ---- ★ 容量红线：exact 与 segment 分别校验 ----
        //
        // 为什么是「拒绝」而不是「截断」：
        //   截断会造成「部分封禁生效、部分不生效」的**静默不一致**——
        //   运维看到「已同步 N 条」会以为全部生效，而实际被截掉的那部分
        //   玩家能正常进服，且他们可能正是最该被拦的。
        //   更糟的是本地名单与云端真值不符，**下次解封判定也会跟着错**。
        //   这比「完全不封」更危险，因为它是静默的。
        Set<String> exactIn = new HashSet<>();
        Set<String> segmentIn = new HashSet<>();
        split(incoming, exactIn, segmentIn);

        if (incoming.size() > config.banMaxEntries) {
            rejectedLoads++;
            log.warn("云端名单合计 " + incoming.size() + " 条 > 上限 "
                + config.banMaxEntries + " 条，已拒绝整批加载（现有名单保持 "
                + banned.size() + " 条不变）。"
                + "注意：引擎每次建连都会线性扫描该名单，规模直接决定进服延迟，"
                + "请收紧云端名单或调高 banMaxEntries。");
            return false;
        }
        if (segmentIn.size() > config.banMaxSegmentEntries) {
            rejectedLoads++;
            log.warn("云端 /24 段封禁 " + segmentIn.size() + " 条 > 上限 "
                + config.banMaxSegmentEntries + " 条，已拒绝整批加载（现有名单保持 "
                + banned.size() + " 条不变）。段封禁一条最多覆盖 256 个地址，"
                + "误封半径是精确 IP 的 256 倍，因此配额故意更低。");
            return false;
        }

        // ---- 推给引擎（diff + bulk，避免 O(n²) 与逐条落盘）----
        //
        // ★★★ S-1 修复：同 applyList —— 只把引擎确认写入的记入 managed。
        Set<String> managedAfterEngine = new HashSet<>(incoming);
        if (config.banApplyToEngine) {
            try {
                EngineApplyResult r = applyToEngine(exactIn, segmentIn);
                managedAfterEngine = r.managed;
                if (!r.complete) {
                    log.warn("封禁名单**部分写入引擎**：本轮尝试新增 "
                        + r.attemptedAdds + " 条，解封失败 " + r.unbanFailedCount
                        + " 条。未写入的条目**不计入 managed**，下一轮将重试。");
                }
            } catch (Throwable t) {
                // 引擎写入失败：不改本地名单，保持两者一致
                failureCount++;
                errors.error("写入引擎封禁名单失败（本地名单保持不变）", t);
                return false;
            }
        }

        // ---- 整体替换引用（读侧无锁）----
        this.banned = Collections.unmodifiableSet(incoming);
        // ★ 用「引擎确认写入的」而非 incoming —— 这是 S-1 的核心修复
        this.managed = managedAfterEngine;
        this.appliedVersion = version;
        this.appliedFingerprint = fingerprint(incoming);
        this.lastAppliedCount = incoming.size();
        this.lastSuccessAt = now;
        this.successCount++;
        boolean allInEngine = managedAfterEngine.containsAll(incoming);
        log.info("封禁名单已同步：" + incoming.size() + " 条"
            + (version != null ? "（version=" + version + "）" : "")
            + "；引擎侧 " + engine.exactCount() + " 精确 + "
            + engine.segmentCount() + " 段"
            + (allInEngine ? ""
                : "；★ 其中 " + (incoming.size() - managedAfterEngine.size())
                  + " 条**尚未写入引擎**（下轮重试）"));
        return true;
    }

    private boolean refreshManaged() {
        if (!config.banApplyToEngine || managed.isEmpty()) return true;
        try {
            Set<String> missing = engine.missingManaged(Collections.unmodifiableSet(managed));
            if (!missing.isEmpty()) {
                Set<String> remaining = new HashSet<>(managed);
                remaining.removeAll(missing);
                managed = remaining;
                publishKnownVersion(null);
            }
            return true;
        } catch (RuntimeException | LinkageError unavailable) {
            // An unavailable engine is not evidence that it discarded our entries.
            publishKnownVersion(null);
            failureCount++;
            return false;
        }
    }

    /**
     * 内容指纹：与顺序无关的 64 位摘要。
     *
     * <p>用途见 {@link #apply} —— 配合 version 一起判定「真的没变」，
     * 防止「版本号复用但内容变了」导致静默漏封。
     *
     * <p>用 {@code String.hashCode} 的异或和：顺序无关（集合本身无序）、
     * O(n)、无分配。它不是密码学摘要，也不需要是 —— 这里防的是
     * 「平台侧版本号与内容不同步」，不是恶意构造碰撞。
     */
    static long fingerprint(Set<String> items) {
        long h = 0L;
        for (String s : items) {
            h ^= ((long) s.hashCode() << 32) ^ (s.length() & 0xFFFFFFFFL);
        }
        // 混入规模：否则「集合为空」与「异或恰好抵消」无法区分
        return h * 31L + items.size();
    }

    /**
     * 把名单差异同步到引擎。
     *
     * <p><b>为什么必须用 bulk 而不是逐条 {@code banIp}</b>：
     * <ol>
     *   <li>{@code banIp} 内部<b>先做一次 {@code Seq.contains} 去重</b>
     *       → 单次就是 O(n)。逐条灌 N 条 = <b>O(n²)</b>
     *       （实测 1 万条：bulk 6.1ms vs 逐条 94ms，16 倍）。</li>
     *   <li>更严重的是 {@code banIp} 尾部会调
     *       {@code StartModePersistentAccessSupport.recordBanIp}，
     *       在 {@code persistRuntimeChanges=true} 时<b>把整份名单重新序列化写盘</b>
     *       → 逐条灌 N 条 = <b>最多 N 次全文件重写</b>。
     *       bulk {@code addAll} 不经过该方法，天然规避。</li>
     * </ol>
     *
     * <p><b>为什么用 diff 而不是 {@code clear()+addAll}</b>：
     * <ul>
     *   <li>{@code clear()} 会制造一个「引擎名单为空」的窗口，
     *       窗口内被 ban 玩家<b>可以进服</b> —— 这是安全漏洞，不是性能问题。</li>
     *   <li>不能清掉<b>运维手工加的</b>封禁（它们不在云端名单里）。</li>
     * </ul>
     * 因此只动「本插件推过的」{@code managed} 集合。
     *
     * @param exactIn   精确 IP（对应引擎 {@code bannedIPs}）
     * @param segmentIn /24 段网络地址（对应引擎 {@code bannedIP24}）
     * @return 应用结果（含**新的 managed** 与「是否全部写入成功」）
     */
    private EngineApplyResult applyToEngine(Set<String> exactIn, Set<String> segmentIn) {
        Set<String> exactManaged = new HashSet<>();
        Set<String> segmentManaged = new HashSet<>();
        split(managed, exactManaged, segmentManaged);

        // 解封：我们推过、但云端已移除的
        Set<String> exactRemove = new HashSet<>(exactManaged);
        exactRemove.removeAll(exactIn);
        Set<String> segmentRemove = new HashSet<>(segmentManaged);
        segmentRemove.removeAll(segmentIn);

        // 新增：云端有、我们没推过的
        Set<String> exactAdd = new HashSet<>(exactIn);
        exactAdd.removeAll(exactManaged);
        Set<String> segmentAdd = new HashSet<>(segmentIn);
        segmentAdd.removeAll(segmentManaged);

        // ★ 解封必须先于封禁：若同一 IP 在两边（理论上不该发生），
        // 让「封禁」最终生效——宁可多封不可漏封。
        //
        // ★★ S-1 修复：解封的返回值也必须检查 —— 解封失败若被当成成功，
        //    云端已删的 IP 会**永久留在引擎里**（那是误封：玩家进不来且无人知晓），
        //    比漏封更糟。失败的条目必须留在 managed，下轮重试。
        Set<String> unbanFailed = new HashSet<>();
        for (String s : exactRemove) {
            if (!engine.unbanIp(s)) {
                unbanFailed.add(s);
            }
        }
        for (String s : segmentRemove) {
            if (!engine.unbanIp24(s)) {
                unbanFailed.add(s + "/24");
            }
        }

        // ★★★ 核心修复：只收集**引擎确认写入**的封禁条目
        Set<String> newlyWritten = new HashSet<>();
        if (!exactAdd.isEmpty()) {
            Set<String> ok = engine.banIpBulk(exactAdd);
            if (ok != null) {
                newlyWritten.addAll(ok);
            }
        }
        if (!segmentAdd.isEmpty()) {
            Set<String> ok = engine.banIp24Bulk(segmentAdd);
            if (ok != null) {
                // 引擎返回**平台格式**段（无 /24 后缀）→ 补回后缀，
                // 与 managed 的存储格式保持一致（split() 依赖该后缀）
                for (String s : ok) {
                    newlyWritten.add(s + "/24");
                }
            }
        }

        // ★★ 新的 managed = 「已在引擎里的」∪「解封失败需重试的」
        //
        //   已在引擎里的 = 上一轮 managed 中**本轮仍然需要**的（未解封）
        //                ∪ 本轮**确认写入**的新增
        //
        //   ⚠️ 关键：**不能**直接把 combined 全塞进去 ——
        //      那正是修复前的缺陷（未写入的条目也被记为已推送 → 永不重试）。
        Set<String> stillManaged = new HashSet<>();
        for (String s : exactManaged) {
            if (exactIn.contains(s)) {
                stillManaged.add(s);           // 仍然需要，且此前已推送成功
            }
        }
        for (String s : segmentManaged) {
            String seg = s.endsWith("/24") ? s.substring(0, s.length() - 3) : s;
            if (segmentIn.contains(seg)) {
                stillManaged.add(seg + "/24");
            }
        }
        stillManaged.addAll(newlyWritten);
        stillManaged.addAll(unbanFailed);      // 解封失败 → 保留，下轮重试

        // 「是否全部写入成功」= 本轮想封的都封上了，且想解的都解掉了
        boolean complete = newlyWritten.containsAll(exactAdd)
            && newlyWritten.containsAll(toSlash24(segmentAdd))
            && unbanFailed.isEmpty();

        return new EngineApplyResult(stillManaged, complete,
            exactAdd.size() + segmentAdd.size(), unbanFailed.size());
    }

    /** 给段集合补上 {@code /24} 后缀（用于与 newlyWritten 的格式对齐比较）。 */
    private static Set<String> toSlash24(Set<String> segments) {
        Set<String> out = new HashSet<>(segments.size());
        for (String s : segments) {
            out.add(s + "/24");
        }
        return out;
    }

    /**
     * {@link #applyToEngine} 的结果。
     *
     * <p>为什么用值对象而不是「返回 Set + 额外字段」：
     * 需要传出**两个**独立信息（新的 managed、是否全部成功），
     * 用一个 Set 表达不了；而用「返回值 + 实例字段」会让并发/重入下的
     * 语义变脆。显式的结果对象最清晰，也便于单测直接断言。
     */
    static final class EngineApplyResult {
        /** 新的 managed（只含「确认已在引擎」与「解封失败待重试」的条目）。 */
        final Set<String> managed;
        /** true = 本轮想封的条目全部写入成功，且想解的全部解掉。 */
        final boolean complete;
        /** 本轮尝试新增的封禁条目数（精确 + 段）。 */
        final int attemptedAdds;
        /** 解封失败的条目数。 */
        final int unbanFailedCount;

        EngineApplyResult(Set<String> managed, boolean complete,
                          int attemptedAdds, int unbanFailedCount) {
            this.managed = managed;
            this.complete = complete;
            this.attemptedAdds = attemptedAdds;
            this.unbanFailedCount = unbanFailedCount;
        }
    }

    /** 把规范化后的集合拆成「精确 IP」与「/24 段」两部分。 */
    private static void split(Set<String> all, Set<String> exact, Set<String> segment) {
        for (String s : all) {
            if (s.endsWith("/24")) {
                segment.add(s.substring(0, s.length() - 3));
            } else {
                exact.add(s);
            }
        }
    }

    // ------------------------------------------------------------------
    // 规范化
    // ------------------------------------------------------------------

    /**
     * 规范化一条名单项。
     *
     * <p>统一成小写并去掉空白；{@code /24} 段保留 {@code /24} 后缀作为标记，
     * 这样 {@link #isBanned} 能用同一个 Set 同时承载两种粒度。
     *
     * @return 规范化结果；无效项返回 null（跳过）
     */
    static String normalizeEntry(String item) {
        if (item == null) {
            return null;
        }
        String s = item.trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty()) {
            return null;
        }
        // 去掉可能的分支标记（如 "203.0.113.7 # 备注"）
        int hash = s.indexOf('#');
        if (hash >= 0) {
            s = s.substring(0, hash).trim();
            if (s.isEmpty()) {
                return null;
            }
        }
        if (s.endsWith("/24")) {
            String base = s.substring(0, s.length() - 3).trim();
            return base.isEmpty() ? null : base + "/24";
        }
        return s;
    }

    /** 与 {@link #isBanned} 的查询口径保持一致。 */
    private static String norm(String ip) {
        return ip.trim().toLowerCase(Locale.ROOT);
    }

    // ------------------------------------------------------------------
    // 诊断
    // ------------------------------------------------------------------

    /** 状态行片段。 */
    public String statusFragment() {
        if (!config.banSyncEnabled) {
            return "；封禁同步 已关闭";
        }
        StringBuilder sb = new StringBuilder("；封禁名单 ").append(banned.size());
        if (appliedVersion != null) {
            sb.append("（v").append(appliedVersion).append("）");
        }
        if (rejectedLoads > 0) {
            sb.append("；超限拒绝 ").append(rejectedLoads);
        }
        if (failureCount > 0) {
            sb.append("；拉取失败 ").append(failureCount);
        }
        if (skippedNotIdle > 0) {
            sb.append("；非闲时跳过 ").append(skippedNotIdle);
        }
        if (skippedSameVersion > 0) {
            sb.append("；版本未变跳过 ").append(skippedSameVersion);
        }
        if (urgentRequests > 0) {
            sb.append("；紧急请求 ").append(urgentRequests);
        }
        if (pendingUrgent) {
            sb.append("（待闲时下发）");
        }
        sb.append("；引擎 ").append(engine.exactCount()).append("+")
            .append(engine.segmentCount());
        return sb.toString();
    }

    public long successCount() {
        return successCount;
    }

    /** 因超过容量上限被整批拒绝的次数。 */
    public long rejectedLoads() {
        return rejectedLoads;
    }

    public long skippedNotIdle() {
        return skippedNotIdle;
    }

    public long skippedSameVersion() {
        return skippedSameVersion;
    }

    public long failureCount() {
        return failureCount;
    }

    public long lastSuccessAt() {
        return lastSuccessAt;
    }

    public boolean lastAttemptWasIdle() {
        return lastAttemptWasIdle;
    }

    public int lastAppliedCount() {
        return lastAppliedCount;
    }

    /** 当前生效名单的只读快照（测试/诊断用）。 */
    public Set<String> snapshot() {
        return banned;
    }

    /** 本插件已推给引擎的集合快照（测试/诊断用）。 */
    public Set<String> managedSnapshot() {
        return Collections.unmodifiableSet(new HashSet<>(managed));
    }

    /** 供测试：不经过 IdleGate 直接看当前是否会同步。 */
    static List<String> sortedCopy(Set<String> s) {
        List<String> out = new ArrayList<>(s);
        Collections.sort(out);
        return out;
    }
}
