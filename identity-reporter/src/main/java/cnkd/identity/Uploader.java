package cnkd.identity;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * 上报器：批量 POST + HMAC 签名 + 失败退避 + 离线补传。
 *
 * <p>运行在<b>独立的单线程</b>上（由 {@link Reporter} 启动），
 * 与游戏线程完全隔离。所有网络 I/O 只发生在这里。
 *
 * <p>签名方案：{@code HMAC-SHA256(timestamp + "." + body, token)}，
 * 放在 {@code X-CNKD-Signature}。服务端用同一算法校验并防重放（时间窗）。
 */
public final class Uploader {

    private static final Gson GSON = new Gson();
    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final int READ_TIMEOUT_MS = 10000;
    private static final int MAX_BACKOFF_MS = 5 * 60 * 1000;

    /**
     * ★ 平台单批上限 —— **必须与 `ingest.schema.ts` 保持一致**。
     *
     * <pre>
     *   MAX_OBSERVATIONS_PER_BATCH = 1000
     *   MAX_MATCHES_PER_BATCH      = 100
     * </pre>
     *
     * <p>平台用 zod `.max()` 校验数组长度，超限时 `safeParse` **整体失败**
     * （不截断），返回 `status: "rejected"` 且 HTTP 200。
     *
     * <p>触发路径是**关停落盘**：`Reporter.close()` 用无上限的 `queue.drain()`
     * 把残余全部打成一批，队列容量 4096 → 最多 2867 观测，远超 1000。
     * 修复前这一批会被**整批拒收**，而插件视为成功并在补传时删掉文件
     * → **数据永久消失**。因此 `send()` 入口按此上限切分。
     */
    private static final int MAX_OBS_PER_BATCH = 1000;
    private static final int MAX_MATCHES_PER_BATCH = 100;

    private final PluginConfig config;
    private final LocalBuffer buffer;
    private final LogSink log;

    /**
     * ★ 认证策略（HMAC 或 TOFU-Ed25519）。
     *
     * <p>由 {@code Reporter} 在装配时决定并注入，本类只负责「按策略发请求」。
     * 把「选哪种认证」与「怎么发」分开，是为了让认证选择逻辑可独立单测
     * （见 {@code cnkd.identity.tofu.AuthStrategy}）。
     *
     * <p>为 null 时退化为「只用 config.token 的 HMAC」——
     * 保持既有测试与既有调用方的兼容性。
     */
    private volatile cnkd.identity.tofu.AuthStrategy auth;

    /**
     * ★ 游戏端口供给器。
     *
     * <h2>为什么是 supplier 而不是「外部逐个 payload 填」</h2>
     *
     * {@code newPayload()} 有 **4 个调用点**，其中两个在**本类内部**：
     * <pre>
     *   Reporter.java:459 / 587        ← 外部
     *   Uploader.java:236 / 242        ← 内部（splitByPlatformLimits 切分路径）
     * </pre>
     *
     * 若由 {@code Reporter} 在每个 payload 上填 gamePort，**切分路径拿不到** →
     * gamePort=0 → 同一台服「正常批次叫 {@code [自动] IP:端口}、
     * 切分批次叫 {@code [自动] IP}」—— **同一机器两个名字，且不报错**。
     * 而切分路径**真实会走**（关停落盘时最多 2867 条观测，远超单批上限 1000）。
     *
     * <p>⇒ 在 {@code newPayload()} 内部统一取值，一次覆盖全部 4 条路径。
     *
     * <p>默认返回 0（未知）—— 未注入时不编造端口。
     */
    private volatile java.util.function.IntSupplier gamePortSupplier = () -> 0;

    private int consecutiveFailures = 0;

    // =====================================================================
    // ★★★ R13 P1-3：上报状态统计（让「数据是否真的进了平台」可观测）
    // =====================================================================
    //
    // ## 缺陷（第 12 轮审计无法回答的问题）
    // ```
    // 生产实测: buffer 落盘仅 12.5 KB · failed 仅 17 行
    // ⇒ ★★ 无法判断数据是「上报成功」还是「被丢弃/清理」
    //   ⇒ 这是「数据是否真的进了平台」的**核心问题**
    //   ⇒ 第 12 轮审计**无法回答**，只能标注「不确定」
    // ```
    //
    // ## 修法：加 6 个统计量（全部无锁）
    // ```
    // · 累计成功批次数 / 累计失败批次数
    // · 最近成功时间 / 最近失败时间（epoch ms）
    // · 最近失败原因（长度受限）
    // · 连续失败次数（成功时归零）
    // ⇒ 状态行输出: 上报: 成功 N · 失败 M · 最近成功 12s 前 · 连续失败 K
    // ```
    //
    // ## ★ 为什么全部用 AtomicLong / volatile（不加锁）
    // ```
    // 这些计数在**上传线程**写、在**状态行**（任意线程）读。
    // 加锁会把阻塞引入上报路径（虽然不在回调路径上，但仍无必要）。
    // ⇒ AtomicLong 的 incrementAndGet 是 CAS（无锁）
    // ⇒ volatile 保证可见性
    // ```
    //
    // ## ⚠️ 与既有 `consecutiveFailures` 的关系
    // ```
    // `consecutiveFailures` 是**既有的** int 字段（用于指数退避）。
    // ★ 它是**非 volatile 的 int** —— 只在上传线程读写，状态行不读它。
    // ⇒ 我不改它的语义（退避逻辑依赖它），但**新增**一个
    //   `consecutiveFailuresStat`（AtomicLong）供状态行安全读取。
    // ⇒ ⚠️ 两个字段可能短暂不一致（相差 1~2）—— 那是可接受的：
    //     退避用精确值，状态行只要「大致健康度」。
    // ```

    /** 累计**成功**上报的批次数（HTTP 2xx 且 accepted/partial）。 */
    private final java.util.concurrent.atomic.AtomicLong successBatches =
        new java.util.concurrent.atomic.AtomicLong();

    /** 累计**失败**上报的批次数（含拒收/网络错/异常）。 */
    private final java.util.concurrent.atomic.AtomicLong failedBatches =
        new java.util.concurrent.atomic.AtomicLong();

    /** 最近一次**成功**上报的时刻（epoch ms）；0 = 从未成功。 */
    private final java.util.concurrent.atomic.AtomicLong lastSuccessAt =
        new java.util.concurrent.atomic.AtomicLong();

    /** 最近一次**失败**上报的时刻（epoch ms）；0 = 从未失败。 */
    private final java.util.concurrent.atomic.AtomicLong lastFailureAt =
        new java.util.concurrent.atomic.AtomicLong();

    /**
     * 最近一次失败原因（**长度受限**，避免状态行/日志被超长响应体撑爆）。
     *
     * <p>用 volatile String 而非 AtomicReference：只需可见性，
     * 不需要 CAS（后写覆盖先写是可接受的）。
     */
    private volatile String lastFailureReason = "";

    /**
     * 连续失败次数（成功时归零）—— **供状态行安全读取**。
     *
     * <p>⚠️ 与既有 `consecutiveFailures`（int，退避用）**并行存在**：
     * 那个只在上传线程读写，状态行读它会读到脏值（非 volatile）。
     */
    private final java.util.concurrent.atomic.AtomicLong consecutiveFailuresStat =
        new java.util.concurrent.atomic.AtomicLong();

    /** 失败原因最大长度（防止超长响应体污染状态行）。 */
    private static final int FAILURE_REASON_MAX = 120;

    final ServiceNotice notice;
    public Uploader(PluginConfig config, LocalBuffer buffer, LogSink log) {
        this.notice = new ServiceNotice(config,log);
        this.config = config;
        this.buffer = buffer;
        this.log = log;
    }

    // ---------------------------------------------------------------------
    // ★ R13 P1-3：上报统计的写入点（内部调用）
    // ---------------------------------------------------------------------

    /**
     * 记一次**成功**上报。
     *
     * <p>★ 无参数：成功不需要「备注」—— 调用方若要区分 accepted/partial，
     * 那是**日志**的职责（日志里已经写了）。状态行只需要「成功了多少次」。
     */
    private void recordSuccess() {
        successBatches.incrementAndGet();
        lastSuccessAt.set(System.currentTimeMillis());
        // ★ 成功 ⇒ 连续失败归零（这是「当前是否健康」的判据）
        consecutiveFailuresStat.set(0L);
    }

    /**
     * 记一次**失败**上报。
     *
     * @param reason 失败原因（会被截断到 {@link #FAILURE_REASON_MAX}）
     */
    private void recordFailure(String reason) {
        failedBatches.incrementAndGet();
        lastFailureAt.set(System.currentTimeMillis());
        consecutiveFailuresStat.incrementAndGet();
        String r = reason == null ? "" : reason;
        lastFailureReason = r.length() <= FAILURE_REASON_MAX
            ? r
            : r.substring(0, FAILURE_REASON_MAX) + "…";
    }

    /** 累计成功批次数（供状态行/测试）。 */
    public long successBatches() {
        return successBatches.get();
    }

    /** 累计失败批次数（供状态行/测试）。 */
    public long failedBatches() {
        return failedBatches.get();
    }

    /** 最近成功时刻（epoch ms）；0 = 从未成功。 */
    public long lastSuccessAt() {
        return lastSuccessAt.get();
    }

    /** 最近失败时刻（epoch ms）；0 = 从未失败。 */
    public long lastFailureAt() {
        return lastFailureAt.get();
    }

    /** 最近失败原因（可能为空串）。 */
    public String lastFailureReason() {
        return lastFailureReason;
    }

    /** 连续失败次数（成功时归零）。 */
    public long consecutiveFailuresStat() {
        return consecutiveFailuresStat.get();
    }

    /**
     * ★★★ 上报状态行片段（P1-3 的核心产出）。
     *
     * <h2>为什么用**相对时间**而不是绝对时间戳</h2>
     * ```
     * 绝对时间: "最近成功 1761234567890"  ⇒ 运维要自己算「多久前」
     * 相对时间: "最近成功 12s 前"          ⇒ **一眼**看出是否还在工作
     * ⇒ 本字段的用途就是「快速判断健康度」，相对时间更直接
     * ```
     *
     * <h2>为什么四项都要有</h2>
     * ```
     * · 只有成功计数 ⇒ 无法区分「没失败」与「根本没上报」
     * · 只有失败计数 ⇒ 无法区分「上报成功」与「没数据可报」
     * · 没有「最近成功时间」⇒ 无法判断「是否**还在**工作」
     * · 没有「连续失败」⇒ 无法判断「当前是否**已经坏了**」
     * ⇒ 四项缺一不可
     * ```
     */
    public String statusFragment() {
        long ok = successBatches.get();
        long bad = failedBatches.get();
        long lastOk = lastSuccessAt.get();
        long consec = consecutiveFailuresStat.get();

        StringBuilder sb = new StringBuilder();
        sb.append("；上报 成功 ").append(ok).append(" · 失败 ").append(bad);
        sb.append(" · 最近成功 ").append(relativeTime(lastOk));
        if (consec > 0) {
            sb.append(" · 连续失败 ").append(consec);
        }
        return sb.toString();
    }

    /**
     * epoch ms → 相对时间（如 "12s 前" / "3m 前" / "从未"）。
     *
     * <p>0 = 从未成功 ⇒ 返回 "从未"（**不是** "很久以前" ——
     * 那会掩盖「一次都没成功过」这个关键信息）。
     */
    private static String relativeTime(long epochMs) {
        if (epochMs <= 0L) {
            return "从未";
        }
        long deltaMs = System.currentTimeMillis() - epochMs;
        if (deltaMs < 0L) {
            // 时钟回拨（NTP 校正）⇒ 不要输出「-5s 前」这种荒谬值
            return "刚刚";
        }
        long sec = deltaMs / 1000L;
        if (sec < 60L) {
            return sec + "s 前";
        }
        long min = sec / 60L;
        if (min < 60L) {
            return min + "m 前";
        }
        long hour = min / 60L;
        if (hour < 24L) {
            return hour + "h 前";
        }
        return (hour / 24L) + "d 前";
    }

    /**
     * 注入认证策略。
     *
     * <p>允许后续替换（volatile），因为 TOFU 身份可能在首次上报后
     * 被网站确认并下发正式状态。
     */
    public void setAuthStrategy(cnkd.identity.tofu.AuthStrategy strategy) {
        this.auth = strategy;
    }

    /**
     * 注入游戏端口供给器。
     *
     * <p>照 {@link #setAuthStrategy} 的既有模式：**setter 注入，不改构造函数**
     * （改构造函数会连带改 {@code IdentityReporterPlugin} 与 {@code SelfTest}
     * 的调用点，而后者不在本任务范围）。
     *
     * <p>传 {@code null} 等价于「无端口」—— 恢复为返回 0 的默认实现。
     *
     * @param supplier 端口供给器；{@code null} 时降级为「恒 0」
     */
    public void setGamePortSupplier(java.util.function.IntSupplier supplier) {
        this.gamePortSupplier = (supplier == null) ? () -> 0 : supplier;
    }

    /**
     * 取游戏端口；**任何异常返回 0**（不编造端口）。
     *
     * <p>为什么不向上抛：端口只是「让平台区分同 IP 多实例」的**增强信息**，
     * 取不到应降级为纯 IP 命名，而不是让整批上报失败。
     * 这与 {@code serverId} 不同 —— 后者是 schema 必填，空值会让整批被拒。
     */
    private int safeGamePort() {
        try {
            return gamePortSupplier.getAsInt();
        } catch (Throwable t) {
            return 0;
        }
    }

    /**
     * 组装带元数据的上报体。
     *
     * <h2>★★★ serverId 为什么不能直接用 {@code config.serverId}（一个已上线的 P0 缺陷）</h2>
     *
     * 原实现是 {@code p.serverId = config.serverId}，而 {@code config.serverId}
     * 在 **TOFU 模式下恒为空串**（它的默认值是 {@code ""}，且 TOFU 的接入方式
     * 就是「零配置」—— 服主不需要填任何 serverId）。
     *
     * 于是产生了一个**静默且必然失败**的组合：
     * <pre>
     *   Authorization 头  = "CNKD-Ed25519 " + identity.serverId()   ← 有值（srv-xxxx）
     *   body.serverId     = config.serverId                          ← 空串
     * </pre>
     *
     * 平台的 schema 要求 {@code serverId: z.string().min(1)} —— 空串**必然**校验失败，
     * 批次被拒绝，但**签名校验是通过的**（所以不是 401，而是 200 + rejected）。
     *
     * <h2>生产实测证据（这不是推测）</h2>
     * <pre>
     *   servers 表中 9 台 TOFU 服务器：
     *     total_batches    = 0      ← 一条都没成功
     *     rejected_batches = 8~29   ← 全部被拒
     *   API 日志：
     *     "批次结构非法：serverId: String must contain at least 1 character(s)"
     * </pre>
     *
     * 这个缺陷**只有在真实服主用零配置 TOFU 接入时才会暴露** ——
     * 本地 E2E 之所以没发现，是因为验证脚本写的 config 里带了 serverId。
     *
     * <h2>修法</h2>
     *
     * 取「认证策略实际使用的那个 serverId」，而不是配置里的：
     * <ul>
     *   <li>TOFU 模式 → {@code identity.serverId()}（与 Authorization 头**同源**）</li>
     *   <li>HMAC 模式 → {@code config.serverId}（保持原行为，token 与 serverKey 由网站下发）</li>
     * </ul>
     *
     * <p><b>为什么必须与 Authorization 头同源</b>：平台用公钥识别服务器，
     * 而 {@code serverId} 只是「这台服务器自称是谁」。两者不一致会让日志与
     * 排障完全对不上（头里是一个 ID，body 里是另一个），且平台的
     * `recordAccepted` 会用 body 里的 serverId 兜底命名 —— 空值就丢掉了可读名称。
     */
    public Payload newPayload() {
        Payload p = new Payload();
        p.serverId = resolvePayloadServerId();
        p.serverName = config.serverName;
        // ★ 游戏端口：在这里统一取值，覆盖全部 4 个调用点
        //   （含本类内部的切分路径 —— 见 gamePortSupplier 的说明）。
        //   取不到为 0，平台据此降级为纯 IP 命名。
        p.gamePort = safeGamePort();
        p.pluginId = IdentityReporterPlugin.PLUGIN_ID;
        p.pluginVersion = IdentityReporterPlugin.VERSION;
        p.batchId = UUID.randomUUID().toString();
        p.sentAt = System.currentTimeMillis();
        return p;
    }

    /**
     * 决定上报体里的 {@code serverId}。
     *
     * <p>见 {@link #newPayload()} 的长注释：TOFU 模式下必须用
     * 认证身份里的 serverId，否则 body 校验必然失败。
     *
     * <p>回退顺序（保证任何情况下都尽量给出非空值）：
     * <ol>
     *   <li>TOFU 身份的 serverId（与 Authorization 头同源）</li>
     *   <li>config.serverId（HMAC 模式，或 TOFU 身份缺失时的兜底）</li>
     *   <li>config.serverName（最后兜底 —— 非空总比空串好，至少平台能记录来源）</li>
     * </ol>
     */
    private String resolvePayloadServerId() {
        cnkd.identity.tofu.AuthStrategy a = this.auth;
        if (a != null && a.mode() == cnkd.identity.tofu.AuthStrategy.Mode.TOFU) {
            String fromIdentity = a.tofuServerIdHeader();
            if (fromIdentity != null && !fromIdentity.trim().isEmpty()) {
                return fromIdentity.trim();
            }
        }
        if (config.serverId != null && !config.serverId.trim().isEmpty()) {
            return config.serverId.trim();
        }
        // 最后兜底：用 serverName（平台 schema 要求 min(1)，空串必然被拒）
        return config.serverName == null ? "" : config.serverName.trim();
    }

    /**
     * 上报一批。失败时落盘缓冲。
     *
     * @return 开启上传时只有所有条目均获确认才返回 true。关闭上传时返回本地落盘结果。
     */
    public boolean send(Payload payload) {
        if (payload == null || payload.isEmpty()) {
            return true;
        }
        if (!config.uploadEnabled || config.endpoint.isEmpty()) {
            // 未配置上报：仅落盘，保留数据
            return saveNew(payload) != null;
        }

        // ★ 按平台上限切分（见 splitByPlatformLimits 的说明）。
        //
        //   ⚠️ S-3 修正：原注释写「把关卡放在这里，三条路径（正常/关停/补传）
        //      全都受保护」—— **那是错的**，会误导后来者以为关停与补传已安全。
        //      实际只有**本方法（正常路径）**走到这里；关停路径在
        //      Reporter.close() 落盘、补传路径在 replayPending() 逐行发，
        //      两者都曾绕过切分。现已分别在两处补上切分。
        List<Payload> parts = splitByPlatformLimits(payload);
        boolean allOk = true;
        for (Payload part : parts) {
            if (!allOk) saveNew(part);
            else allOk = sendOne(part);
        }
        return allOk;
    }

    /**
     * 按平台批次上限切分载荷。
     *
     * <h2>★ 为什么必须切（这是一个真实的静默数据丢失）</h2>
     *
     * 平台的 `ingestBatchSchema` 用 zod `.max()` 限制单批条数：
     * <pre>
     *   MAX_OBSERVATIONS_PER_BATCH = 1000
     *   MAX_MATCHES_PER_BATCH      = 100
     * </pre>
     *
     * zod 的 `.max()` 作用于**数组本身** → `safeParse` **整体失败**（不截断），
     * 平台返回 `status: "rejected"` 且 **HTTP 200**。
     * 而本类只看状态码 → 当成功；补传路径随后**删掉缓冲文件** → 数据永久消失。
     *
     * <h2>★★ S-3 修复：切分必须覆盖**全部**三条路径</h2>
     *
     * 修复前的注释写「把关卡放在这里，三条路径（正常/关停/补传）全都受保护」——
     * **那是错的**。实际只有 {@code send()} 走到本方法：
     * <pre>
     *   正常路径：send() → splitByPlatformLimits()  ✅ 受保护
     *   关停路径：Reporter.close() → buffer.append(p) ❌ 绕过（不切分就落盘）
     *   补传路径：replayPending() → post(line)        ❌ 绕过（逐行原样发）
     * </pre>
     *
     * <p>后果：关停时 {@code queue.drain()} 最多产出 2867 条观测（队列容量 4096），
     * 落盘成一个**超限批次**；补传时整批被平台拒收 → 重试 21 次 → 进 {@code failed/}，
     * 而 {@code pending()} 的 glob 不含子目录 ⇒ **无重试路径，数据永久遗弃**，
     * 且日志把它报成「已补传」。
     *
     * <p>⇒ 修复方式：把关停路径改为**先切分再逐批落盘**（见
     * {@code Reporter.close()}），并在补传路径上也切分（见 {@code replayPending}）。
     * 本方法因此改为**包内可见**，供 {@code Reporter} 复用 ——
     * 避免在两处各写一份切分逻辑（那正是「两条路径漂移」的成因）。
     *
     * <p>切分后每批独立上报：某一批失败不影响其它批，
     * 比「整批被拒」好得多。
     */
    List<Payload> splitByPlatformLimits(Payload payload) {
        boolean obsOk = payload.observations.size() <= MAX_OBS_PER_BATCH;
        boolean matchOk = payload.matches.size() <= MAX_MATCHES_PER_BATCH;
        if (obsOk && matchOk) {
            return java.util.Collections.singletonList(payload);
        }

        List<Payload> out = new ArrayList<>();
        // 观测与对局分别切分，各自成批。
        // 为什么不合并在同一批里：观测与对局的上限不同（1000 vs 100），
        // 混在一起时「哪个上限先到」会让逻辑难以推理。
        for (int i = 0; i < payload.observations.size(); i += MAX_OBS_PER_BATCH) {
            Payload p = newPayload();
            p.observations.addAll(payload.observations.subList(
                i, Math.min(i + MAX_OBS_PER_BATCH, payload.observations.size())));
            out.add(p);
        }
        for (int i = 0; i < payload.matches.size(); i += MAX_MATCHES_PER_BATCH) {
            Payload p = newPayload();
            p.matches.addAll(payload.matches.subList(
                i, Math.min(i + MAX_MATCHES_PER_BATCH, payload.matches.size())));
            out.add(p);
        }
        log.warn("单批超出平台上限（观测 " + payload.observations.size() + "/"
            + MAX_OBS_PER_BATCH + "，对局 " + payload.matches.size() + "/"
            + MAX_MATCHES_PER_BATCH + "），已切分为 " + out.size() + " 批上报");
        return out;
    }

    /** Fresh, already split payloads only. Historical wire bodies go directly to replay. */
    Path saveNew(Payload part) {
        return buffer.stage(part.encodeNewBatch(GSON));
    }

    /** Stage before the first request, including the active network call at shutdown. */
    private boolean sendOne(Payload payload) {
        String body = payload.encodeNewBatch(GSON);
        Path staged = buffer.stage(body);
        if (staged == null) {
            recordFailure("local buffer");
            return false;
        }
        Confirmation result = confirm(body);
        if (result != Confirmation.RETRY) buffer.remove(staged);
        return result == Confirmation.ACCEPTED;
    }

    private enum Verdict { ACCEPTED, PARTIAL, REJECTED, UNKNOWN }

    private Verdict verdictOf(String body) {
        if (body == null || body.isBlank()) return Verdict.UNKNOWN;
        try {
            JsonObject root = JsonParser.parseString(body).getAsJsonObject();
            if (root.has("ok") && (!root.getAsJsonPrimitive("ok").isBoolean() || !root.get("ok").getAsBoolean()))
                return Verdict.UNKNOWN;
            JsonObject data = root.has("data") ? root.getAsJsonObject("data") : root;
            return Verdict.valueOf(data.get("status").getAsString().toUpperCase(java.util.Locale.ROOT));
        } catch (RuntimeException invalid) { return Verdict.UNKNOWN; }
    }

    private enum Confirmation { ACCEPTED, REVIEWED, RETRY }
    private final java.util.concurrent.atomic.AtomicLong reviewItems = new java.util.concurrent.atomic.AtomicLong();
    public long reviewItems() { return reviewItems.get(); }

    private Confirmation retry(String reason) {
        consecutiveFailures++;
        recordFailure(reason);
        notice.failed("upload");
        return Confirmation.RETRY;
    }

    private Confirmation confirm(String raw) {
        try {
            JsonObject batch = JsonParser.parseString(raw).getAsJsonObject();
            PostResult r = post(raw);
            if (r.code != 200) return retry("HTTP " + r.code);
            Verdict verdict = verdictOf(r.body);
            if (verdict == Verdict.UNKNOWN) return retry("unconfirmed");
            JsonObject root = JsonParser.parseString(r.body).getAsJsonObject();
            if (!root.has("ok") || !root.get("ok").getAsBoolean()) return retry("missing envelope");
            JsonObject data = root.getAsJsonObject("data");
            String id = batch.get("batchId").getAsString();
            // The original v1 service did not echo batchId. Verify it whenever the field exists.
            if (data.has("batchId") && (!data.getAsJsonPrimitive("batchId").isString() ||
                !id.equals(data.get("batchId").getAsString()))) return retry("wrong batch");
            if (data.has("duplicate") && !data.getAsJsonPrimitive("duplicate").isBoolean())
                return retry("invalid duplicate marker");
            if (data.has("serverKey") && (auth == null || auth.mode() == cnkd.identity.tofu.AuthStrategy.Mode.HMAC)
                && !config.serverId.isEmpty() && !config.serverId.equals(data.get("serverKey").getAsString()))
                return retry("wrong server");
            int expected = batch.getAsJsonArray("observations").size() + batch.getAsJsonArray("matches").size();
            int received = count(data,"received");
            int skipped = count(data,"skipped");
            if ((long)received + skipped != expected) return retry("wrong count");
            if (verdict == Verdict.ACCEPTED && skipped == 0) {
                if (data.has("skippedItems") && data.getAsJsonArray("skippedItems").size() != 0)
                    return retry("unexpected skipped items");
                if (data.has("skippedRanges") && data.getAsJsonArray("skippedRanges").size() != 0)
                    return retry("unexpected skipped ranges");
                consecutiveFailures = 0;
                recordSuccess();
                notice.success("upload");
                return Confirmation.ACCEPTED;
            }
            if (skipped <= 0 || verdict != (received == 0 ? Verdict.REJECTED : Verdict.PARTIAL))
                return retry("inconsistent status");
            // Server-side validation failures are final. Save just the excluded items if known.
            JsonObject review = batch.deepCopy();
            if (data.has("skippedItems") || data.has("skippedRanges")) {
                review.add("observations",new com.google.gson.JsonArray());
                review.add("matches",new com.google.gson.JsonArray());
                Set<String> seen = new java.util.HashSet<>();
                for (String field : List.of("skippedItems","skippedRanges")) {
                    if (!data.has(field)) continue;
                    boolean range = field.equals("skippedRanges");
                    for (var entry : data.getAsJsonArray(field)) {
                        JsonObject item = entry.getAsJsonObject();
                        String stream = item.get("stream").getAsString();
                        if (!("observations".equals(stream) || "matches".equals(stream))) return retry("invalid skipped entries");
                        int from = count(item,range ? "start" : "index");
                        int size = range ? count(item,"count") : 1;
                        var originals = batch.getAsJsonArray(stream);
                        if (size <= 0 || size > originals.size()-from) return retry("invalid skipped entries");
                        for (int index=from; index<from+size; index++) {
                            if (!seen.add(stream+index)) return retry("invalid skipped entries");
                            review.getAsJsonArray(stream).add(originals.get(index));
                        }
                    }
                }
                if (seen.size()!=skipped) return retry("invalid skipped entries");
            } else review.addProperty("needsManualReconciliation",true);
            buffer.review(GSON.toJson(review),id);
            reviewItems.addAndGet(skipped);
            recordFailure("review " + skipped);
            consecutiveFailures = 0;
            notice.success("upload");
            return Confirmation.REVIEWED;
        } catch (Exception e) {
            return retry(e.getClass().getSimpleName());
        }
    }

    private static int count(JsonObject obj,String name) {
        var n = obj.getAsJsonPrimitive(name);
        if (!n.isNumber()) throw new IllegalArgumentException("count");
        int value = Integer.parseInt(n.getAsString());
        if (value < 0) throw new IllegalArgumentException("count");
        return value;
    }

    private final java.util.concurrent.atomic.AtomicLong malformedLines = new java.util.concurrent.atomic.AtomicLong();
    public long malformedLines() { return malformedLines.get(); }

    private static String replayBody(String raw) {
        try {
            JsonObject body = JsonParser.parseString(raw).getAsJsonObject();
            var id = body.getAsJsonPrimitive("batchId");
            if (id == null || !id.isString() || id.getAsString().isBlank()) return null;
            if (!body.has("observations") && !body.has("matches")) return null;
            boolean changed = false;
            for (String stream : List.of("observations", "matches")) {
                if (!body.has(stream)) {
                    body.add(stream, new com.google.gson.JsonArray());
                    changed = true;
                } else if (!body.get(stream).isJsonArray()) return null;
            }
            return changed ? GSON.toJson(body) : raw;
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    /** A temporary outage can never quarantine an entire day of unrelated records. */
    public void replayPending(int maxFiles) {
        if (!config.uploadEnabled || config.endpoint.isEmpty()) return;
        int handled = 0;
        for (Path file : buffer.pending()) {
            if (handled >= maxFiles) return;
            LocalBuffer.ReadResult read = buffer.readLines(file);
            if (!read.ok) {
                warnCorruptOnce(file, read.error);
                continue;
            }
            List<String> remaining = new ArrayList<>();
            boolean rewrite = false;
            long malformed = 0;
            try {
                for (int row = 0; row < read.lines.size(); row++) {
                    String raw = read.lines.get(row);
                    if (raw.isBlank()) continue;
                    String normalized = replayBody(raw);
                    if (normalized == null) {
                        // Preserve the exact source text. Commit the review copy before
                        // removing the line. A failed retry sees the same review key.
                        JsonObject rejected = new JsonObject();
                        rejected.addProperty("reason", "unreadable-batch");
                        rejected.addProperty("raw", raw);
                        buffer.review(GSON.toJson(rejected), "local:" + file.getFileName() + ":" + row + ":" + raw);
                        malformed++;
                        rewrite = true;
                        continue;
                    }
                    List<String> parts = splitBodyIfOversized(backfillServerId(normalized));
                    remaining.addAll(parts);
                    rewrite |= parts.size() != 1 || !raw.equals(parts.get(0));
                }
                // Freeze generated IDs and any legacy metadata before making a request.
                if (rewrite) {
                    buffer.keep(file, remaining);
                    if (malformed > 0 && malformedLines.getAndAdd(malformed) == 0)
                        log.warn("部分缓存行无法解析，已保存至 buffer/failed，请检查。其他批次继续补传。");
                    if (remaining.isEmpty()) continue;
                }
            } catch (java.io.IOException error) {
                warnCorruptOnce(file, "review or split commit");
                continue;
            }
            int consumed = 0;
            while (consumed < remaining.size() && handled < maxFiles) {
                if (confirm(remaining.get(consumed)) == Confirmation.RETRY) break;
                consumed++;
                handled++;
            }
            try {
                if (consumed > 0 || remaining.isEmpty())
                    buffer.keep(file,remaining.subList(consumed,remaining.size()));
            } catch (java.io.IOException error) {
                warnCorruptOnce(file,"local commit");
                return;
            }
            if (consumed < remaining.size()) return;
        }
    }

    /**
     * ★★ 补传前回填 {@code serverId}（P0 缺陷修复）。
     *
     * <h2>为什么必须回填</h2>
     *
     * 已落盘的缓冲行里 {@code serverId} 是**空串**（写死在 JSON 文本里）——
     * 那是修复 {@code newPayload()} 之前的产物。而平台的 schema 要求
     * {@code serverId: z.string().min(1)}，空串**必然**被拒。
     *
     * <p>{@code replayPending} 原本是**原样重发**这些行，于是积压的
     * ~12.7KB 数据**永远发不出去**：每次补传都被拒 → 文件保留 →
     * 下次再发同样的空值 → 死循环。
     *
     * <p>⇒ 只修 {@code newPayload()} 不够，**补传路径必须同样回填**。
     *
     * <h2>★ 为什么在 post() 之前改 body 不会导致签名失配</h2>
     *
     * {@code post(String body)} 内部：
     * <pre>
     *   byte[] payload = body.getBytes(UTF_8);                    // 发送的就是这个 body
     *   conn.setRequestProperty("X-CNKD-Signature", a.signature(ts, body));  // 签的也是它
     * </pre>
     * 签名覆盖的**正是 {@code post()} 收到的那个字符串**。因此在这里
     * 「解析 → 回填 → 重新序列化」之后再把**新字符串**交给 {@code post()}，
     * 签名会自动覆盖新 body，**不会失配**。
     *
     * <h2>★ 为什么用 JsonObject 而不是反序列化成 Payload</h2>
     *
     * 反序列化成 {@code Payload} 再序列化会**丢掉未知字段**：
     * 缓冲文件可能是**旧版插件**写的，或将来版本加了新字段；
     * 用强类型往返会把它们静默抹掉 —— 那是**数据损失**，且不报错。
     *
     * <p>{@code JsonObject} 保留全部原始字段，只改我们关心的那一个，
     * 是**最小侵入**的做法。
     *
     * <h2>★ 容错：解析失败不丢数据</h2>
     *
     * 解析失败（JSON 非法 / 不是对象）时**原样返回原字符串**并记日志。
     * 它仍会被平台拒绝，但**数据不会丢**（文件保留），且运维能看到日志。
     * 丢弃一行才是真正不可逆的损失。
     *
     * @param line 缓冲文件里的一行（完整 payload JSON）
     * @return 回填后的 JSON；无需回填或解析失败时返回原字符串
     */
    String backfillServerId(String line) {
        if (line == null || line.trim().isEmpty()) {
            return line;
        }
        try {
            com.google.gson.JsonElement parsed =
                com.google.gson.JsonParser.parseString(line);
            if (parsed == null || !parsed.isJsonObject()) {
                // 不是 JSON 对象 —— 原样重发（数据宝贵，不丢）
                log.warn("补传行不是 JSON 对象，原样重发（保留数据）");
                return line;
            }
            com.google.gson.JsonObject obj = parsed.getAsJsonObject();

            com.google.gson.JsonElement sid = obj.get("serverId");
            boolean empty = (sid == null)
                || sid.isJsonNull()
                || (sid.isJsonPrimitive() && sid.getAsString().trim().isEmpty());

            if (!empty) {
                return line;                 // 已有值 → 不动（避免覆盖正确数据）
            }

            // ★ 复用与 newPayload() **同一个**方法 —— 两条路径绝不漂移。
            //   若这里另写一份逻辑，将来改了推导规则就会一边新一边旧。
            String resolved = resolvePayloadServerId();
            if (resolved == null || resolved.trim().isEmpty()) {
                // 推导不出（极罕见）→ 原样重发，让它被平台拒绝并保留文件
                log.warn("补传回填失败：推导出的 serverId 为空，原样重发");
                return line;
            }
            obj.addProperty("serverId", resolved.trim());

            // ★ 顺带回填 gamePort（0 视为未知 → 用当前值补上）。
            //   旧缓冲行没有这个字段，平台会默认 0 → 名字退化为纯 IP。
            try {
                com.google.gson.JsonElement gp = obj.get("gamePort");
                boolean gpMissing = (gp == null)
                    || gp.isJsonNull()
                    || (gp.isJsonPrimitive() && gp.getAsInt() == 0);
                if (gpMissing) {
                    int port = safeGamePort();
                    if (port > 0) {
                        obj.addProperty("gamePort", port);
                    }
                }
            } catch (Throwable ignored) {
                // 端口只是增强信息，回填失败不影响主流程
            }

            return GSON.toJson(obj);
        } catch (Throwable t) {
            // JSON 非法 → 原样重发（数据宝贵），记日志供运维发现
            log.warn("补传回填解析失败，原样重发（保留数据）：" + t.getMessage());
            return line;
        }
    }

    /**
     * ★★ S-3：把一条**可能超限**的补传 body 切成多条。
     *
     * <h2>为什么补传路径也需要切分</h2>
     *
     * 关停落盘在修复前会把 {@code queue.drain()} 的残余（最多 2867 条观测）
     * 原样写成**一个超限批次**。这类历史缓冲文件仍然存在于已部署的实例上 ——
     * 只修关停路径**救不了它们**，补传时照样被平台整批拒收。
     *
     * <p>所以两条路径都要切：关停路径负责「不再产生超限批次」，
     * 本方法负责「消化已经存在的超限批次」。
     *
     * <h2>★ 为什么用 JsonObject 而不是反序列化成 Payload</h2>
     *
     * 缓冲文件可能是**旧版插件**写的，或将来版本加了新字段。
     * 用强类型往返会**静默抹掉未知字段** —— 那是数据损失。
     * {@code JsonObject} 保留全部原始字段，只动
     * {@code observations} / {@code matches} 两个数组。
     *
     * <h2>★ 为什么切分要保持「观测与对局各自成批」</h2>
     *
     * 与 {@link #splitByPlatformLimits} 同一理由：两者上限不同
     * （1000 vs 100），混在一批里「哪个先到」难以推理。
     *
     * <h2>容错</h2>
     *
     * 解析失败、字段类型不对、数组不存在 → **原样返回单元素列表**
     * （让原来的 {@code post()} 逻辑处理它，不改变既有行为）。
     * 这里绝不丢数据：切不出来就原样发。
     *
     * @param body 已回填 serverId 的 JSON body
     * @return 需要发送的 body 列表（至少 1 条；未超限时就是原 body）
     */
    List<String> splitBodyIfOversized(String body) {
        try {
            com.google.gson.JsonElement parsed = JsonParser.parseString(body);
            if (parsed == null || !parsed.isJsonObject()) {
                return java.util.Collections.singletonList(body);
            }
            com.google.gson.JsonObject obj = parsed.getAsJsonObject();

            com.google.gson.JsonArray obs = jsonArrayOrNull(obj, "observations");
            com.google.gson.JsonArray matches = jsonArrayOrNull(obj, "matches");
            int obsSize = obs == null ? 0 : obs.size();
            int matchSize = matches == null ? 0 : matches.size();

            if (obsSize <= MAX_OBS_PER_BATCH && matchSize <= MAX_MATCHES_PER_BATCH) {
                return java.util.Collections.singletonList(body);   // 未超限 → 原样
            }

            List<String> out = new ArrayList<>();
            // 观测分批
            for (int i = 0; i < obsSize; i += MAX_OBS_PER_BATCH) {
                com.google.gson.JsonObject part = obj.deepCopy();
                com.google.gson.JsonArray slice = new com.google.gson.JsonArray();
                for (int j = i; j < Math.min(i + MAX_OBS_PER_BATCH, obsSize); j++) {
                    slice.add(obs.get(j));
                }
                part.add("observations", slice);
                part.add("matches", new com.google.gson.JsonArray());   // 本批不含对局
                // 每批用独立 batchId，避免平台侧按 batchId 去重时误判为重复
                part.addProperty("batchId", stablePartId(body,"observations",i));
                out.add(GSON.toJson(part));
            }
            // 对局分批
            for (int i = 0; i < matchSize; i += MAX_MATCHES_PER_BATCH) {
                com.google.gson.JsonObject part = obj.deepCopy();
                com.google.gson.JsonArray slice = new com.google.gson.JsonArray();
                for (int j = i; j < Math.min(i + MAX_MATCHES_PER_BATCH, matchSize); j++) {
                    slice.add(matches.get(j));
                }
                part.add("matches", slice);
                part.add("observations", new com.google.gson.JsonArray());
                part.addProperty("batchId", stablePartId(body,"matches",i));
                out.add(GSON.toJson(part));
            }

            log.warn("补传批次超出平台上限（观测 " + obsSize + "/" + MAX_OBS_PER_BATCH
                + "，对局 " + matchSize + "/" + MAX_MATCHES_PER_BATCH
                + "），已切分为 " + out.size() + " 批分别上报"
                + "（避免整批被拒后进入无重试路径）");
            return out;
        } catch (Throwable t) {
            // 解析/切分失败 → 原样发送，绝不丢数据
            log.warn("补传批次切分失败，按原样发送：" + t.getMessage());
            return java.util.Collections.singletonList(body);
        }
    }

    private static String stablePartId(String body, String stream, int offset) {
        return UUID.nameUUIDFromBytes((stream + ":" + offset + ":" + body)
            .getBytes(StandardCharsets.UTF_8)).toString();
    }

    /** 取 JSON 数组字段；不存在或类型不对时返回 null。 */
    private static com.google.gson.JsonArray jsonArrayOrNull(
            com.google.gson.JsonObject obj, String key) {
        com.google.gson.JsonElement e = obj.get(key);
        return (e != null && e.isJsonArray()) ? e.getAsJsonArray() : null;
    }

    /**
     * 告警一个损坏的缓冲文件（**同名只告警一次**）。
     *
     * <h2>为什么要「只一次」</h2>
     *
     * {@code replayPending} 是**周期性**调用的（{@code Reporter.java:660}，
     * 随自适应节拍每 10s~300s 一次）。一个永久损坏的文件会一直留在
     * {@code pending()} 里，若每次都告警，日志会被同一句话刷满 ——
     * 运维反而看不到**新**出现的损坏文件。
     *
     * <p>「告警一次」既保证问题**可见**，又不淹没其它信息。
     *
     * <h2>为什么用文件名而不是路径做键</h2>
     *
     * 缓冲文件名含日期（{@code buffer-yyyyMMdd.jsonl}），同一天内唯一；
     * 用文件名可避免「目录被移动后重复告警」。
     *
     * <p>集合大小有上限：缓冲文件数受 {@code bufferMaxMb} 约束，
     * 实际很小；仍设一个上限防御极端情况，超出后清空重来
     * （宁可多告警一次，也不要无界增长）。
     */
    private void warnCorruptOnce(Path file, String error) {
        String key = file.getFileName() == null ? file.toString() : file.getFileName().toString();
        synchronized (corruptWarned) {
            if (corruptWarned.size() > 500) {
                corruptWarned.clear();       // 防御无界增长
            }
            if (!corruptWarned.add(key)) {
                return;                      // 已经告警过 → 静默跳过，避免刷屏
            }
        }
        corruptFiles.incrementAndGet();
        log.error("缓冲文件损坏或读写失败，已保留原文件，不计为已补传，"
            + "请人工检查（数据未被丢弃）：" + key + " —— " + error);
    }

    /** 已告警过的损坏文件名（避免周期性刷屏）。 */
    private final Set<String> corruptWarned = new java.util.HashSet<>();

    /** 累计发现的损坏文件数（供状态行/测试断言）。 */
    private final java.util.concurrent.atomic.AtomicLong corruptFiles =
        new java.util.concurrent.atomic.AtomicLong();

    /**
     * 累计发现损坏缓冲文件的次数。
     *
     * <p>暴露出来是为了让**状态行**与**测试**都能观察到 ——
     * 否则「损坏文件被保留」这件事虽然做对了，却没人看得见。
     */
    public long corruptFileCount() {
        return corruptFiles.get();
    }

    /**
     * 当前退避毫秒数（指数退避，上限 5 分钟）。
     */
    public long backoffMillis() {
        if (consecutiveFailures <= 1) {
            return 0;
        }
        long ms = 1000L * (1L << Math.min(consecutiveFailures - 1, 9));
        return Math.min(ms, MAX_BACKOFF_MS);
    }

    /**
     * 一次 POST 的结果：状态码 + 响应体。
     *
     * <p>★ 必须把响应体带回来：平台**刻意用 HTTP 200 表达数据被拒**
     * （见 `ingest.service.ts` 的注释：「否则插件会当作网络故障落盘重试，
     * 造成死循环」）。只看状态码会把「整批被拒」当成成功，
     * 进而让补传路径删掉缓冲文件 → **数据永久消失且无痕迹**。
     */
    private static final class PostResult {
        final int code;
        final String body;

        PostResult(int code, String body) {
            this.code = code;
            this.body = body == null ? "" : body;
        }
    }

    private PostResult post(String body) throws Exception {
        URL url = new URL(config.endpoint);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        try {
            long ts = System.currentTimeMillis();
            byte[] payload = body.getBytes(StandardCharsets.UTF_8);

            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");

            // ★ 认证头按策略生成。两种模式的签名覆盖内容相同
            //   （"<timestamp>.<body>"），只是算法不同：
            //     HMAC  →  Authorization: Bearer <token>
            //     TOFU  →  Authorization: CNKD-Ed25519 <serverId> + 公钥头
            cnkd.identity.tofu.AuthStrategy a = this.auth;
            if (a != null) {
                conn.setRequestProperty("Authorization", a.authorizationHeader());
                conn.setRequestProperty("X-CNKD-Timestamp", String.valueOf(ts));
                conn.setRequestProperty("X-CNKD-Signature", a.signature(ts, body));

                // TOFU 专属头：公钥随请求发送，网站据此做首次注册（TOFU）
                String pub = a.publicKeyHeader();
                if (pub != null) {
                    conn.setRequestProperty("X-CNKD-Public-Key", pub);
                }
                String sid = a.tofuServerIdHeader();
                if (sid != null) {
                    conn.setRequestProperty("X-CNKD-Server-Id", sid);
                } else {
                    conn.setRequestProperty("X-CNKD-Server-Id", config.serverId);
                }
            } else {
                // 未注入策略（既有测试路径）→ 保持原有 HMAC 行为不变
                conn.setRequestProperty("Authorization", "Bearer " + config.token);
                conn.setRequestProperty("X-CNKD-Server-Id", config.serverId);
                conn.setRequestProperty("X-CNKD-Timestamp", String.valueOf(ts));
                conn.setRequestProperty("X-CNKD-Signature", sign(ts, body));
            }

            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload);
            }
            int code = conn.getResponseCode();
            // 必须消费流，否则连接不释放；同时**保留内容**用于判定处置结论
            String respBody = readAll(
                code >= 400 ? conn.getErrorStream() : conn.getInputStream());
            return new PostResult(code, respBody);
        } finally {
            conn.disconnect();
        }
    }

    /** HMAC-SHA256(timestamp + "." + body, token) 的十六进制小写。 */
    private String sign(long timestamp, String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(config.token.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] out = mac.doFinal((timestamp + "." + body).getBytes(StandardCharsets.UTF_8));
        return toHex(out);
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    /**
     * 读尽响应体并返回文本。
     *
     * <p>取代原来的 {@code drain(...)}：那个版本把内容读进
     * {@code ByteArrayOutputStream} 后**直接丢弃**，
     * 导致插件无法判断服务端的处置结论（见 {@link #verdictOf}）。
     *
     * <p>上限 64 KB —— 平台响应很小（几百字节），这个上限只是防御
     * 「服务端返回巨大响应」导致的内存问题。
     */
    private static String readAll(InputStream in) {
        if (in == null) {
            return "";
        }
        try (InputStream is = in) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            int total = 0;
            while ((n = is.read(buf)) > 0 && total < 65536) {
                bos.write(buf, 0, n);
                total += n;
            }
            return bos.toString(StandardCharsets.UTF_8.name());
        } catch (Exception ignored) {
            // 读响应体失败不影响状态码判定（返回空串 → verdictOf 保守当作 ACCEPTED）
            return "";
        }
    }

    /** 供服务端参考：本插件使用的签名算法说明。 */
    public static String signatureAlgorithm() {
        return "HMAC-SHA256(hex) over \"<timestamp>.<body>\", header X-CNKD-Signature";
    }

    /** 供测试/诊断：验证签名实现。 */
    public static String signForTest(String token, long ts, String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(token.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return toHex(mac.doFinal((ts + "." + body).getBytes(StandardCharsets.UTF_8)));
    }

    /** 供测试：SHA-256 十六进制。 */
    public static String sha256Hex(String s) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return toHex(md.digest(s.getBytes(StandardCharsets.UTF_8)));
    }
}
