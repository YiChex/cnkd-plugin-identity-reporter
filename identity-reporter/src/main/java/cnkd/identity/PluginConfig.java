package cnkd.identity;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 插件配置。
 *
 * <p><b>关键约定</b>：配置缺失或无效时，插件必须降级为「仅本地落盘、不上报」并打日志，
 * <b>绝不抛异常</b>。这是第三方服主接入时的安全底线——配置写错不能拖垮服务端。
 */
public final class PluginConfig {

    /** 上报地址。为空表示不启用上报。 */
    public String endpoint = "";
    /** 服务器 ID（网站分配）。 */
    public String serverId = "";
    /** 服务器密钥（网站分配）。 */
    public String token = "";
    /** 展示名。 */
    public String serverName = "";
    /** 单批最大条数。 */
    public int batchSize = 100;
    /** 攒批间隔（秒）。赛事场景建议调小（如 10），降低到站延迟。 */
    public int flushIntervalSeconds = 30;

    /**
     * linger 攒批窗口（毫秒）。首条事件到达后再等这么久，把「几乎同时」的
     * 事件攒成一批，避免每名玩家进服就发一次 HTTP POST。
     *
     * <ul>
     *   <li>{@code 0} —— 关闭攒批（回到「首条即发」）。仅用于排障对比。</li>
     *   <li>{@code 2000}（默认）—— 攒批与时效的平衡点。</li>
     * </ul>
     *
     * <p><b>为什么默认 2 秒</b>：进服潮（开局/重连）通常集中在数秒内，
     * 2 秒足以把几十条观测并成一批；而对「关键证据」的延迟影响
     * 由事件打断补偿（结算、短会话离服、队列积压过半都会立即交付），
     * 所以这 2 秒只作用于「不着急的常规进服记录」。
     */
    public int lingerMs = 2000;

    /** 内存队列容量。满了丢弃并计数，绝不阻塞游戏线程。 */
    public int queueCapacity = 4096;
    /** 本地缓冲上限（MB）。断网时落盘，恢复后补传。 */
    public int bufferMaxMb = 32;
    /** 是否上报（false = 仅本地落盘，用于调试）。 */
    public boolean uploadEnabled = true;
    /** 日志级别：quiet / normal / verbose。 */
    public String logLevel = "normal";

    /**
     * 原始观测模式（<b>赛事/代打判定场景应保持 true</b>）。
     *
     * <ul>
     *   <li>{@code true}（默认）—— <b>不做去重</b>，每次进服/离服都原样上报。
     *       保留完整时间线，代价是重连会产生多条记录。</li>
     *   <li>{@code false} —— 启用 5 分钟去重窗口，压掉重连噪声。
     *       适合长期运行的公开服。</li>
     * </ul>
     *
     * <p><b>为什么赛事场景必须用 true</b>：代打判定的核心证据是
     * 「同一 ID 在短时间内的 IP / 名字 / 行为跳变」。
     * 去重会把这些跳变<b>直接抹掉</b>——被折叠的那次可能正是换人的那一刻。
     */
    public boolean rawObservationMode = true;

    /** 是否记录离服事件（会话配对）。代打判定依赖「谁在什么时候离开」。 */
    public boolean recordSessions = true;

    /** 会话追踪表上限（防无界增长）。 */
    public int sessionTrackLimit = 4096;

    // ------------------------------------------------------------------
    // 云端封禁同步
    // ------------------------------------------------------------------

    /** 是否启用云端封禁名单同步。 */
    public boolean banSyncEnabled = true;

    /**
     * 闲时拉取间隔（秒）。
     *
     * <p><b>为什么是 5 分钟</b>：封禁名单不是秒级时效的数据，
     * 而拉取必须等「非对局中且无真人」的窗口。间隔太短会让绝大多数轮次
     * 撞上非闲时、白白空转；5 分钟既够及时，又能保证闲时窗口足够长。
     */
    public int banSyncIntervalSeconds = 300;

    /**
     * 本地封禁名单容量上限。
     *
     * <p><b>★ 这不是「优化参数」，而是性能红线。</b>
     * 引擎在<b>每次建连</b>时都会调 {@code Administration.isIpBanned}，
     * 其内部是两次 {@code Seq.contains}（背后是无哈希索引的
     * {@code ObjectArrayList}）→ <b>O(n)</b>。该调用位于引擎自己的全局
     * {@code NetConnectNewEvent} 监听器里，<b>插件无法短路</b>
     * （事件无优先级机制，且派发用 {@code eachAll} 遍历全部监听器、无提前返回）。
     *
     * <p>因此<b>进服延迟直接由名单规模决定</b>：实测 1 万条约 30 µs、
     * 10 万条约 758 µs。<b>限制规模是控制进服延迟的唯一手段。</b>
     *
     * <p>超限时<b>拒绝整批加载</b>（不是截断）——截断会造成「部分封禁生效」
     * 的静默不一致状态，比不封更危险。
     */
    public int banMaxEntries = 10000;

    /**
     * /24 段封禁的容量上限（默认 200，与平台 {@code maxSegmentEntries} 对齐）。
     *
     * <p><b>为什么段的配额远低于精确 IP</b>：一条 /24 最多覆盖 <b>256</b> 个地址，
     * 误封时的受害面是精确 IP 的 256 倍。平台侧注释明确写了这个理由，
     * 并把默认配额定为 200（vs 精确 10000）。
     *
     * <p>引擎侧同样是两个独立列表（{@code bannedIPs} / {@code bannedIP24}），
     * 所以这里也必须<b>分别</b>校验 —— 混在一起算会让段挤占精确的额度。
     */
    public int banMaxSegmentEntries = 200;

    /**
     * 封禁名单拉取地址。为空时由 {@link #endpoint} 推导
     * （把 {@code /api/ingest/v1/batch} 换成 {@code /ban/v1/sync}）。
     */
    public String banEndpoint = "";

    /**
     * 是否把云端名单灌入引擎的 {@code Administration}。
     *
     * <p><b>语义</b>：控制的是「<b>是否真的把封禁写进引擎</b>」，不是「是否启用封禁功能」。
     *
     * <ul>
     *   <li>{@code true}（默认）—— 名单同时进入插件 HashSet 与引擎。
     *       引擎建连时的那遍检查会真正拦截。</li>
     *   <li>{@code false} —— <b>危险降级开关，仅供排障</b>。
     *       插件仍会拉取、仍会记录、{@link BanListSync#isBanned} 仍返回 true，
     *       但<b>不会写进引擎，因此引擎不会拦截任何人</b>
     *       —— 实际效果等于「封禁不生效」。</li>
     * </ul>
     *
     * <p>之所以保留这个开关：当怀疑「引擎封禁写入导致异常」时，
     * 可以关掉它来隔离问题，而不必停用整个插件。
     * <b>生产环境必须保持 true。</b>
     */
    public boolean banApplyToEngine = true;

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    /**
     * ★ 内置默认上报地址 —— 「零配置接入」的关键。
     *
     * <h2>为什么内置</h2>
     *
     * 需求是「插件随服务端发布包分发，首次启动自动注册上报」。
     * 若 endpoint 仍需手填，就谈不上零配置。
     *
     * <p>内置一个**官方地址**作为默认值，服主不填也能工作。
     * 自建/私有部署的服主可以在 config.json 里覆盖它。
     *
     * <h2>⚠️ 为什么这个值必须显式可覆盖</h2>
     *
     * 硬编码且不可覆盖会让私有部署无法使用。因此取值优先级是：
     * <pre>
     *   config.json 里的 endpoint（非空）  >  本内置默认值
     * </pre>
     */
    public static final String DEFAULT_ENDPOINT =
        "https://eirs.cnkd.fun/api/v1/ingest/v1/batch";

    /**
     * ★ 是否启用「自动注册（TOFU）」。
     *
     * <p>{@code true}（默认）且 {@code token} 为空时，插件会用本地生成的
     * Ed25519 密钥对签名上报，由平台侧首次见到公钥时自动注册。
     *
     * <p><b>为什么要给一个开关</b>：TOFU 依赖平台侧支持。
     * 若平台尚未支持，服主可以把这项设为 {@code false} 来**明确关闭**
     * 自动注册（此时无 token = 不上报），避免无意义的失败重试。
     */
    public boolean autoRegister = true;

    public static PluginConfig load(Path dataDir, LogSink log) {
        Path file = dataDir.resolve("config.json");
        PluginConfig cfg = new PluginConfig();

        if (!Files.isRegularFile(file)) {
            // 首次运行：写一份带注释说明的默认配置
            cfg.writeDefault(file, log);
            // ★ 必须 normalize —— 否则内置默认 endpoint 不会被应用，
            //   首次启动就会因为「endpoint 为空」而拒绝上报，
            //   整个「零配置」目标当场落空。
            //   （我第一版漏了这行，是自查时发现的。）
            cfg.normalize();
            log.info("未找到 config.json，已生成默认配置。"
                + "零配置模式：将使用内置上报地址 + 自动注册（TOFU）。");
            return cfg;
        }

        try {
            String raw = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            JsonObject obj = JsonParser.parseString(raw).getAsJsonObject();
            PluginConfig parsed = GSON.fromJson(obj, PluginConfig.class);
            if (parsed != null) {
                cfg = parsed;
            }
        } catch (Exception e) {
            log.error("config.json 解析失败，本次将仅本地落盘、不上报", e);
            cfg.uploadEnabled = false;
            return cfg;
        }

        cfg.normalize();

        // ★ 零配置判定（本次改动的核心）
        //
        //   旧逻辑：endpoint / serverId / token 任一为空 → 不上报
        //   新逻辑：只要 endpoint 可用（含内置默认值），就能上报：
        //             · 有 token  → HMAC（现有服务器，行为不变）
        //             · 无 token  → Ed25519 + TOFU 自动注册（新）
        //
        //   ⚠️ 注意 serverId 不再参与判定 —— TOFU 模式下它由插件自己推导。
        if (cfg.endpoint.isEmpty()) {
            log.warn("上报地址为空且内置默认值不可用，本次仅本地落盘、不上报");
            cfg.uploadEnabled = false;
        } else if (cfg.token.isEmpty() && !cfg.autoRegister) {
            log.warn("未配置 token 且已关闭自动注册（autoRegister=false），"
                + "本次仅本地落盘、不上报");
            cfg.uploadEnabled = false;
        }
        return cfg;
    }

    private void normalize() {
        if (endpoint == null) endpoint = "";
        if (serverId == null) serverId = "";
        if (token == null) token = "";
        if (serverName == null) serverName = "";
        if (logLevel == null) logLevel = "normal";
        if (banEndpoint == null) banEndpoint = "";
        endpoint = endpoint.trim();
        serverId = serverId.trim();
        token = token.trim();
        banEndpoint = banEndpoint.trim();

        // ★ 零配置：endpoint 留空时用内置默认值。
        //
        //   为什么放在 normalize 而不是 load：
        //     这样**任何**构造路径（含单测直接 new）都能拿到默认值，
        //     不会出现「load 过的有默认值、直接 new 的没有」这种分叉。
        //
        //   ⚠️ 这是「可覆盖的默认」而不是「硬编码」：
        //     config.json 里填了非空值就优先用它（上面的 trim 之后非空）。
        if (endpoint.isEmpty()) {
            endpoint = DEFAULT_ENDPOINT;
        }

        // ★ 上限 **100**（不是 1000）—— 必须与平台 `MAX_MATCHES_PER_BATCH` 一致。
        //
        // 平台用 zod `.max()` 校验单批数组长度，超限时 `safeParse` **整体失败**
        // （不截断）→ 返回 `status: "rejected"` 且 HTTP 200。
        // 而本配置同时决定**观测与对局**两个队列的单批上限
        // （见 EventQueue 的构造），所以：
        //   若把 batchSize 调到 200，单批对局数就可能超过平台的 100
        //   → **整批（含所有观测）被拒** → 插件当成功 → 数据静默丢失。
        //
        // 第一版上限是 1000，与平台的对局上限（100）不一致 —— 是个陷阱：
        // 默认值 100 恰好压线通过，但运维按注释调大就会踩中。
        batchSize = clamp(batchSize, 1, 100);
        flushIntervalSeconds = clamp(flushIntervalSeconds, 5, 3600);
        // linger 允许为 0（关闭攒批），上限 30 秒——再长就会明显拖慢到站时效
        lingerMs = clamp(lingerMs, 0, 30_000);
        queueCapacity = clamp(queueCapacity, 64, 1 << 20);
        bufferMaxMb = clamp(bufferMaxMb, 1, 4096);
        sessionTrackLimit = clamp(sessionTrackLimit, 64, 1 << 20);
        // 闲时拉取间隔下限 30 秒：更短没有意义（名单非秒级数据，且要等闲时窗口）
        banSyncIntervalSeconds = clamp(banSyncIntervalSeconds, 30, 24 * 3600);
        // 上限下限 1：允许把红线调紧（例如小服设 1000），但不允许设成 0/负数
        banMaxEntries = clamp(banMaxEntries, 1, 1_000_000);
        banMaxSegmentEntries = clamp(banMaxSegmentEntries, 1, 1_000_000);
    }

    /**
     * 推导封禁名单拉取地址。
     *
     * <p><b>平台真实路由</b>（已实测）：
     * <pre>
     *   GET /api/v1/ban/v1/servers/&lt;serverKey&gt;/active
     * </pre>
     * 其中 {@code /api/v1} 是平台的全局前缀（{@code main.ts} 的
     * {@code GLOBAL_PREFIX}），{@code ban/v1} 是 {@code BanController} 的
     * 控制器前缀。注意 {@code serverKey} 是<b>路径参数</b>，取自
     * {@link #serverId}（两者是同一个值：平台注册时输出的 {@code srv_xxx}）。
     *
     * <p>推导规则：从 {@code endpoint} 里截出到 {@code /api/v1} 为止的基址，
     * 再拼上封禁路由。
     * <pre>
     *   https://eirs.cnkd.fun/api/v1/ingest/v1/batch
     *   → https://eirs.cnkd.fun/api/v1/ban/v1/servers/srv_xxx/active
     * </pre>
     *
     * <p><b>推导失败返回空串</b>（调用方据此跳过同步）——
     * 猜一个错误的地址去发请求，比不同步更糟。
     */
    public String resolvedBanEndpoint() {
        if (banEndpoint != null && !banEndpoint.isEmpty()) {
            return banEndpoint;
        }
        if (endpoint == null || endpoint.isEmpty()) {
            return "";
        }
        // 定位全局前缀 /api/v1（不是 /api/ —— 前缀本身带版本号）
        int idx = endpoint.indexOf("/api/v1/");
        if (idx <= 0) {
            // 兼容只写到 /api/v1（无尾斜杠）的写法
            idx = endpoint.indexOf("/api/v1");
            if (idx <= 0) {
                return "";
            }
        }
        String base = endpoint.substring(0, idx) + "/api/v1";
        if (serverId == null || serverId.isEmpty()) {
            // 没有 serverKey 就拼不出路由 —— 不猜
            return "";
        }
        return base + "/ban/v1/servers/" + urlEncodePath(serverId) + "/active";
    }

    /** 路径段编码：serverKey 形如 {@code srv_xxx}，正常无需转义，但防御异常输入。 */
    private static String urlEncodePath(String s) {
        try {
            return java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20");
        } catch (Exception e) {
            return s;
        }
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private void writeDefault(Path file, LogSink log) {
        try {
            Files.createDirectories(file.getParent());
            JsonObject o = new JsonObject();
            o.addProperty("_comment", "填写 endpoint/serverId/token 后重启服务端生效。留空则仅本地落盘、不上报。");
            o.addProperty("_comment2", "赛事/代打判定场景：rawObservationMode 保持 true（不去重），flushIntervalSeconds 建议 10。");
            o.addProperty("endpoint", "");
            o.addProperty("serverId", "");
            o.addProperty("token", "");
            o.addProperty("serverName", "");
            o.addProperty("batchSize", 100);
            o.addProperty("flushIntervalSeconds", 30);
            o.addProperty("lingerMs", 2000);
            o.addProperty("queueCapacity", 4096);
            o.addProperty("bufferMaxMb", 32);
            o.addProperty("uploadEnabled", true);
            o.addProperty("logLevel", "normal");
            o.addProperty("rawObservationMode", true);
            o.addProperty("recordSessions", true);
            o.addProperty("sessionTrackLimit", 4096);
            o.addProperty("_comment3", "云端封禁：只在【非对局中且无真人】时才拉取与应用，避免影响进服速度。");
            o.addProperty("_comment4", "banMaxEntries 是性能红线而非可选优化：引擎每次建连都会线性扫描该名单，1 万条约 30µs、10 万条约 758µs。超限将整批拒绝加载。");
            o.addProperty("banSyncEnabled", true);
            o.addProperty("banSyncIntervalSeconds", 300);
            o.addProperty("banMaxEntries", 10000);
            o.addProperty("banEndpoint", "");
            o.addProperty("banApplyToEngine", true);
            Files.write(file, GSON.toJson(o).getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            log.error("写入默认 config.json 失败", e);
        }
    }
}
