package cnkd.identity;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 从云端拉取封禁名单（HTTP GET）。
 *
 * <p>运行在<b>上报线程</b>上，且<b>只在闲时</b>被调用（见
 * {@link BanListSync#syncIfDue}）—— 因此它产生的网络往返
 * <b>绝不会出现在建连或进服回调路径上</b>。这正是「闲时预加载」要保证的：
 * 把网络 I/O 移出对局与玩家在场时段，消除延迟尖峰。
 *
 * <h2>★ 响应契约（以平台<b>实测</b>响应为准，非文档推断）</h2>
 * 平台路由：{@code GET /api/v1/ban/v1/servers/<serverKey>/active}
 *
 * <p>响应被平台的统一信封包裹（{@code ResponseEnvelopeInterceptor}）：
 * <pre>
 * {
 *   "ok": true,
 *   "data": {
 *     "serverKey": "srv_xxx",
 *     "version": "e3b0c44298fc1c14",   // 内容哈希（含 kind），16 位十六进制
 *     "unchanged": false,               // true 时不回 exact/segment（省 ~150KB）
 *     "exact":   ["203.0.113.7"],       // 精确 IP
 *     "segment": ["198.51.100.0"],      // /24 段，已归一化为 x.y.z.0（无 /24 后缀）
 *     "totalCount": 1,
 *     "maxEntries": 10000,              // 平台侧配额（插件仍以自己的配置为准）
 *     "maxSegmentEntries": 200,
 *     "generatedAt": "2026-...Z"
 *   },
 *   "requestId": "..."
 * }
 * </pre>
 *
 * <p><b>为什么用平台给定的 {@code exact}/{@code segment} 两个数组，而不是
 * 自己从 {@code /24} 后缀反推 kind</b>：两者要进入引擎的<b>不同列表</b>
 * （{@code bannedIPs} vs {@code bannedIP24}）。反推等于把平台已知的信息
 * 丢给插件去猜，一旦两侧推导规则不一致就会<b>静默错位</b>
 * —— 把精确 IP 塞进 /24 列表会误封 256 倍范围。
 *
 * <p>同时保留早期简化契约的兼容分支（{@code ips} 字段 / 裸数组），
 * 便于联调与回退。
 */
public final class HttpBanSource implements BanListSource {

    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final int READ_TIMEOUT_MS = 10000;
    /** 响应体上限：防止服务端异常时把内存撑爆。 */
    private static final int MAX_BODY_BYTES = 8 * 1024 * 1024;

    private final PluginConfig config;
    private final LogSink log;

    /**
     * 认证策略（R7-3 注入）。
     *
     * <h2>★★★ 为什么必须注入它（本次修复的核心）</h2>
     *
     * <p>修复前，本类**硬编码**了 HMAC 三件套：
     * <pre>
     *   conn.setRequestProperty("Authorization", "Bearer " + config.token);
     *   conn.setRequestProperty("X-CNKD-Server-Id", config.serverId);
     *   conn.setRequestProperty("X-CNKD-Signature", sign(ts, endpoint));  // HMAC
     * </pre>
     *
     * <p>而 <b>TOFU 模式下 {@code config.token} 与 {@code config.serverId}
     * 恒为空串</b>（TOFU 就是零配置）⇒ 实际发出的是
     * {@code Authorization: Bearer }（空 token）+ 空 serverId。
     *
     * <p>更根本的是：<b>本类从未接入 {@link cnkd.identity.tofu.AuthStrategy}</b>
     * —— 而 {@link Uploader} 早已接入（它有 {@code setAuthStrategy}）。
     * 于是同一个「TOFU 零配置」的认知错误在这里<b>重复了一次</b>：
     * <pre>
     *   Uploader  → 已修（用 auth 的 serverId / 签名）
     *   本类       → 未修（仍用 config 的 token / serverId）
     *   ⇒ 封禁同步对 TOFU 服务器<b>从上线起就没工作过</b>
     * </pre>
     *
     * <h2>为什么用 setter 注入而不是改构造函数</h2>
     *
     * <p>照 {@link Uploader#setAuthStrategy} 的既有模式：
     * <b>setter 注入，不改构造函数</b> —— 改构造函数会连带改
     * {@code IdentityReporterPlugin} 的调用点（那里构造顺序较敏感）。
     *
     * <p>保持 {@code null} 时<b>行为完全不变</b>（回退到修复前的 HMAC 直连方式）
     * —— 这样既有单测（若构造时不注入）仍能通过。
     */
    private volatile cnkd.identity.tofu.AuthStrategy auth;

    /** 最近一次响应的 version（供 {@link BanListSync} 短路用）。 */
    private volatile String lastVersion;

    /** 最近一次拉取的完整快照。 */
    private volatile BanList lastList;

    /**
     * 已知的版本号，用于下次请求带上 {@code ?version=} 以命中平台短路。
     *
     * <p>由 {@link BanListSync} 在成功应用后回填（见 {@code setKnownVersion}）。
     */
    private volatile String appliedVersionHint;

    public HttpBanSource(PluginConfig config, LogSink log) {
        this.config = config;
        this.log = log;
    }

    /**
     * 注入认证策略（R7-3）。
     *
     * <p>照 {@link Uploader#setAuthStrategy} 的既有模式。
     *
     * <p><b>注入后</b>，本类的四个出站凭据全部来自 {@code AuthStrategy}：
     * <pre>
     *   Authorization     → auth.authorizationHeader()
     *   X-CNKD-Public-Key → auth.publicKeyHeader()      （TOFU 才发）
     *   X-CNKD-Signature  → auth.signature(ts, "")      （消息 = "&lt;ts&gt;."）
     *   serverId（地址）   → auth.tofuServerIdHeader()   （TOFU）
     *                        ?? config.serverId          （HMAC）
     * </pre>
     *
     * <p><b>不注入</b>时回退到修复前的 HMAC 直连方式（保持既有行为）。
     *
     * @param strategy 认证策略；{@code null} 表示回退到 config 直连
     */
    public void setAuthStrategy(cnkd.identity.tofu.AuthStrategy strategy) {
        this.auth = strategy;
    }

    /**
     * ★ 解析用于<b>地址推导</b>的 serverId。
     *
     * <h2>为什么需要它（R7-3 根因 1）</h2>
     *
     * <p>{@code PluginConfig.resolvedBanEndpoint()} 只看 {@code config.serverId}，
     * 而 <b>TOFU 模式下它恒为空</b> ⇒ 返回空串 ⇒
     * {@code fetch()} 抛 {@code IllegalStateException("封禁名单地址无法推导")}。
     *
     * <p>修法与 {@link Uploader#resolvePayloadServerId()} <b>同源</b>：
     * TOFU 模式下取 {@code auth.tofuServerIdHeader()}（它与
     * {@code Authorization: CNKD-Ed25519 <serverId>} 里的 serverId 是同一个值）。
     *
     * <p>⚠️ 优先级与 Uploader 一致：TOFU 身份的 serverId &gt; config.serverId。
     *
     * @return 非空的 serverId；都取不到时返回空串
     */
    private String resolveBanServerId() {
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
        return "";
    }

    /**
     * ★ 解析封禁名单地址：优先用 {@code config.banEndpoint}（显式配置），
     * 否则由 endpoint + <b>解析后的 serverId</b> 推导。
     *
     * <h2>为什么不直接用 {@code config.resolvedBanEndpoint()}</h2>
     *
     * <p>那个方法内部只认 {@code config.serverId} ⇒ TOFU 下恒返回空串
     * （见 {@link #resolveBanServerId} 的说明）。
     *
     * <p>本方法复用它的<b>前缀解析</b>逻辑（从 endpoint 定位 {@code /api/v1}），
     * 但把 serverId 换成解析后的值。
     *
     * <p>⚠️ 刻意<b>不改</b> {@code PluginConfig}：它是<b>共享可变对象</b>
     * （多线程共用），往里注入 serverId 会有竞态；且那样只能解决「地址」，
     * 解决不了「鉴权」（仍会发空 token）。
     *
     * @return 完整地址；无法推导时返回空串（调用方据此报错）
     */
    private String resolveBanEndpoint() {
        // ① 显式配置优先（与 config.resolvedBanEndpoint 的语义一致）
        String explicit = config.banEndpoint;
        if (explicit != null && !explicit.isEmpty()) {
            return explicit;
        }
        String ep = config.endpoint;
        if (ep == null || ep.isEmpty()) {
            return "";
        }
        // ② 定位全局前缀 /api/v1（不是 /api/ —— 前缀本身带版本号）
        int idx = ep.indexOf("/api/v1/");
        if (idx <= 0) {
            // 兼容只写到 /api/v1（无尾斜杠）的写法
            idx = ep.indexOf("/api/v1");
            if (idx <= 0) {
                return "";
            }
        }
        String base = ep.substring(0, idx) + "/api/v1";
        // ③ ★ 用**解析后**的 serverId（TOFU 下取自 auth，而不是 config）
        String sid = resolveBanServerId();
        if (sid.isEmpty()) {
            // 没有 serverId 就拼不出路由 —— 不猜
            return "";
        }
        return base + "/ban/v1/servers/" + urlEncodePath(sid) + "/active";
    }

    /** 路径段编码：serverKey 形如 {@code srv_xxx}，正常无需转义，但防御异常输入。 */
    private static String urlEncodePath(String s) {
        try {
            return java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20");
        } catch (Exception e) {
            return s;
        }
    }

    /**
     * 告知来源「当前已应用的版本」，下次拉取会带上 {@code ?version=}。
     *
     * <p>由 {@link BanListSync} 调用。带上后，平台在版本一致时只回
     * {@code {unchanged:true}}（不回数组），省掉约 150KB 传输。
     */
    public void setKnownVersion(String version) {
        this.appliedVersionHint = version;
    }

    private static String urlEncodeQuery(String s) {
        try {
            return java.net.URLEncoder.encode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    /** 最近一次成功拉取到的 version；null 表示响应未带 version。 */
    public String lastVersion() {
        return lastVersion;
    }

    /**
     * 拉取封禁名单。
     *
     * <p>返回 {@code List<String>} 是为了满足 {@link BanSource} 的既有契约；
     * 精确/段的区分保留在 {@link #lastList()} 里（{@link BanListSync} 消费它）。
     * 这里的扁平列表仅用于日志与兼容。
     */
    @Override
    public List<String> fetch() throws Exception {
        String base = resolveBanEndpoint();
        if (base.isEmpty()) {
            /*
             * ★★ R7-3：区分「**配置/代码缺陷**（不自愈）」与「瞬时网络故障」。
             *
             * ## 为什么要区分（Lead 的要求，也是本轮的主题）
             * ```
             * 现状：本异常被 BanListSync 捕获 ⇒ callbackErrors.error(...) ⇒ 降频
             *   ⇒ 用户看到的是「[事件回调 第 300 次] 拉取失败」——
             *     **看起来像网络抖动**（会自愈）
             *   ⇒ ★ 但「地址推导失败」**不会自愈** ——
             *     它是配置或代码缺陷，重启也不会好
             * ⇒ 运维会一直等它自己恢复，而它永远不会
             * ```
             * ## 做法
             * ```
             * 用 log.error（**不降频**）+ 明确的修复指引 + 诊断信息
             * ⇒ 让「不自愈」的失败**持续可见**
             * ```
             * ⚠️ 不会刷屏：本异常只在**每次 sync 尝试**时发生（默认 5 分钟一次），
             *    而不是在热路径上。且它**一旦修好就消失**。
             */
            String diag =
                "endpoint=" + (config.endpoint == null || config.endpoint.isEmpty() ? "(空)" : config.endpoint)
                    + " banEndpoint=" + (config.banEndpoint == null || config.banEndpoint.isEmpty() ? "(空)" : config.banEndpoint)
                    + " serverId=" + (config.serverId == null || config.serverId.isEmpty() ? "(空)" : config.serverId)
                    + " authMode=" + (auth == null ? "(未注入)" : String.valueOf(auth.mode()));
            log.error(
                "★ 封禁名单地址无法推导（**配置或代码缺陷，不会自愈**，重启无效）：\n"
                    + "  · 需要 endpoint 为 <base>/api/v1/ingest/v1/batch 形态，或显式配置 banEndpoint\n"
                    + "  · TOFU 模式下 serverId 取自认证策略（不是 config.serverId）\n"
                    + "  · 诊断：" + diag);
            throw new IllegalStateException(
                "封禁名单地址无法推导：请检查 endpoint 是否为 "
                    + "<base>/api/v1/ingest/v1/batch 形态，或显式配置 banEndpoint");
        }

        // ★ 带上 ?version=：平台版本一致时只回 {unchanged:true}，
        //   不回 ips 数组（1 万条约 150KB）。这是「闲时预加载」的关键优化 ——
        //   省掉的是**每次拉取的 150KB 传输**。
        //
        //   不带这个参数的话，平台的短路分支永远命中不了（插件每次都拿全量）。
        String endpoint = base;
        String known = appliedVersionHint;
        if (known != null && !known.isEmpty()) {
            endpoint = base + (base.contains("?") ? "&" : "?")
                + "version=" + urlEncodeQuery(known);
        }

        URL url = new URL(endpoint);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        try {
            long ts = System.currentTimeMillis();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestProperty("Accept", "application/json");

            /*
             * ═══════════════════════════════════════════════════════════════
             * ★★★ R7-3：四个出站凭据全部改为「**优先取 AuthStrategy**」
             * ═══════════════════════════════════════════════════════════════
             *
             * ## 修复前（硬编码 HMAC 三件套）
             * ```
             * Authorization  = "Bearer " + config.token      ← TOFU 下是 "Bearer "（空）
             * X-CNKD-Server-Id = config.serverId             ← TOFU 下是空串
             * X-CNKD-Signature = sign(ts, endpoint)          ← HMAC，密钥是空 token
             * ⇒ ★ 三个凭据在 TOFU 下**全部无效** ⇒ 平台 401
             * ```
             *
             * ## 修复后（与 `Uploader` 同源）
             * ```
             * auth != null（已注入）⇒ 用 auth 的四个方法
             * auth == null（未注入）⇒ **回退到修复前的方式**（保持既有行为）
             * ```
             *
             * ## ★ 签名消息：`"<ts>."`（空 body）而不是完整 URL
             * ```
             * · GET 请求没有 body ⇒ 消息取空串 ⇒ `"<ts>."`
             * · 这与平台侧 TOFU 路径的 `verifyEd25519Signature(pub, tsRaw, "", sig)` 一致
             * ⚠️ 修复前签的是**完整 URL**（含 `?version=`）——
             *   而 `?version=` 由**平台短路逻辑**决定是否附加 ⇒ 极易与平台理解分叉
             * ⇒ TOFU 是**新能力**，用语义清晰的「空 body」；
             *   HMAC 路径的平台侧**不验签**（见 ban.controller 的说明）⇒ 不受影响
             * ```
             */
            cnkd.identity.tofu.AuthStrategy a = this.auth;
            if (a != null) {
                conn.setRequestProperty("Authorization", a.authorizationHeader());
                conn.setRequestProperty("X-CNKD-Timestamp", String.valueOf(ts));
                // ★ 签名消息 = "<ts>."（空 body）—— 与平台 TOFU 验签一致
                conn.setRequestProperty("X-CNKD-Signature", a.signature(ts, ""));
                // ★ TOFU 才发公钥头（HMAC 返回 null）
                String pub = a.publicKeyHeader();
                if (pub != null && !pub.isEmpty()) {
                    conn.setRequestProperty("X-CNKD-Public-Key", pub);
                }
                // ★ serverId 用**解析后**的值（与地址推导同源）
                String sid = resolveBanServerId();
                if (!sid.isEmpty()) {
                    conn.setRequestProperty("X-CNKD-Server-Id", sid);
                }
            } else {
                // ---- 回退：修复前的 HMAC 直连（未注入 auth 时）----
                conn.setRequestProperty("Authorization", "Bearer " + config.token);
                conn.setRequestProperty("X-CNKD-Server-Id", config.serverId);
                conn.setRequestProperty("X-CNKD-Timestamp", String.valueOf(ts));
                // 与上报同一套签名方案，便于服务端统一校验
                conn.setRequestProperty("X-CNKD-Signature", sign(ts, endpoint));
            }

            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                // 必须消费流，否则连接不释放
                drain(code >= 400 ? conn.getErrorStream() : conn.getInputStream());
                throw new IllegalStateException("封禁名单接口返回 HTTP " + code);
            }
            String body = readBody(conn.getInputStream());
            BanList list = parseList(body);
            if (list.isUnchanged() && (known == null || !known.equals(list.version())))
                throw new IllegalStateException("未确认该名单版本");
            lastList = list;
            lastVersion = list.version();

            // 扁平视图仅用于兼容既有 BanSource 契约
            List<String> flat = new ArrayList<>(list.size());
            flat.addAll(list.exact());
            for (String seg : list.segment()) {
                flat.add(seg + "/24");   // 恢复后缀，便于旧调用方理解
            }
            return flat;
        } finally {
            conn.disconnect();
        }
    }

    /**
     * 解析响应为 {@link BanList}。
     *
     * <p>接受三种形态：
     * <ol>
     *   <li><b>平台正式契约</b>（已实测）——
     *       {@code {ok, data:{serverKey, version, unchanged, exact[], segment[], ...}, requestId}}</li>
     *   <li>{@code data} 直接平铺（未包信封时，便于本地 mock 与回退）</li>
     *   <li>早期简化契约 —— {@code {version, ips:[...]}} 或裸数组（保留兼容）</li>
     * </ol>
     *
     * <p><b>解析失败一律抛异常</b> —— 由 {@link BanListSync} 捕获并保留现有名单。
     * 绝不能在解析失败时返回空名单：那会被当成「云端解封了所有 IP」，
     * 从而误删全部封禁。
     */
    BanList parseList(String body) {
        if (body == null || body.trim().isEmpty()) {
            throw new IllegalStateException("封禁名单响应为空");
        }
        JsonElement root = JsonParser.parseString(body);

        // 形态 3a：裸数组（早期契约）
        if (root.isJsonArray()) {
            return fromFlatArray(root.getAsJsonArray(), null);
        }
        if (!root.isJsonObject()) {
            throw new IllegalStateException("封禁名单响应既不是对象也不是数组");
        }

        JsonObject obj = root.getAsJsonObject();

        // 形态 1：平台统一信封 {ok, data, requestId}
        // 解包后仍按形态 2/3 处理 data
        if (obj.has("ok") || obj.has("data")) {
            if (!obj.has("ok") || !obj.get("ok").isJsonPrimitive() ||
                !obj.getAsJsonPrimitive("ok").isBoolean() || !obj.get("ok").getAsBoolean()
                || !obj.has("data") || !obj.get("data").isJsonObject())
                throw new IllegalStateException("封禁名单响应信封不完整");
            obj = obj.getAsJsonObject("data");
        }
        if (obj.has("serverKey") && (auth == null || auth.mode() == cnkd.identity.tofu.AuthStrategy.Mode.HMAC)
            && config.serverId != null && !config.serverId.isBlank()
            && !config.serverId.equals(obj.get("serverKey").getAsString()))
            throw new IllegalStateException("名单不属于当前服务器");
        if (obj.has("unchanged") && (!obj.get("unchanged").isJsonPrimitive()
            || !obj.getAsJsonPrimitive("unchanged").isBoolean()))
            throw new IllegalStateException("名单版本标记无效");
        String version = optString(obj, "version");

        // 形态 1b：unchanged=true —— 平台不回数组，表示「版本未变」
        if (obj.has("unchanged") && !obj.get("unchanged").isJsonNull()
            && obj.get("unchanged").getAsBoolean()) {
            if (version == null || version.isBlank() || obj.has("exact") || obj.has("segment") || obj.has("ips"))
                throw new IllegalStateException("未变更的名单响应存在矛盾");
            return BanList.unchanged(version);
        }

        // 形态 1a：exact / segment 两个数组（平台正式契约）
        boolean hasExact = obj.has("exact") && obj.get("exact").isJsonArray();
        boolean hasSegment = obj.has("segment") && obj.get("segment").isJsonArray();
        if (obj.has("exact") || obj.has("segment")) {
            if (!hasExact || !hasSegment) throw new IllegalStateException("封禁名单不完整");
            BanList list = fromExactSegment(obj, version);
            int entries = obj.getAsJsonArray("exact").size() + obj.getAsJsonArray("segment").size();
            if (list.size() != entries || (obj.has("totalCount") &&
                (!obj.getAsJsonPrimitive("totalCount").isNumber()
                || !Integer.toString(entries).equals(obj.get("totalCount").getAsString()))))
                throw new IllegalStateException("封禁名单条数不符");
            return list;
        }

        // 形态 3b：早期简化契约 {version, ips:[...]}
        JsonElement ips = obj.get("ips");
        if (ips != null && ips.isJsonArray()) {
            return fromFlatArray(ips.getAsJsonArray(), version);
        }

        // 明确区分「字段缺失」与「空名单」：前者是契约错误，必须报错
        throw new IllegalStateException(
            "封禁名单响应缺少 exact/segment（或兼容字段 ips）数组。"
                + "已收到的字段：" + obj.keySet());
    }

    /** 兼容入口：返回扁平列表（保留给既有测试与诊断）。 */
    List<String> parse(String body) {
        BanList list = parseList(body);
        List<String> flat = new ArrayList<>(list.size());
        flat.addAll(list.exact());
        for (String seg : list.segment()) {
            flat.add(seg + "/24");
        }
        return flat;
    }

    /** 平台正式契约：exact 与 segment 分开。 */
    private static BanList fromExactSegment(JsonObject obj, String version) {
        Set<String> exact = new HashSet<>(), segment = new HashSet<>();
        for (String item : toStringList(obj.getAsJsonArray("exact")))
            exact.add(target(item,false));
        for (String item : toStringList(obj.getAsJsonArray("segment")))
            segment.add(target(item,true));
        return BanList.of(exact, segment, version);
    }

    /** Validate literal addresses locally. Never broaden an exact rule to an entire segment. */
    private static String target(String item, boolean segment) {
        String value = BanList.normalize(item);
        if (value == null || (!segment && BanList.hasSuffix(value)))
            throw new IllegalStateException("名单粒度无效");
        if (segment) value = BanList.stripSuffix(value);
        if (!segment && value.indexOf(':') >= 0 && value.matches("[0-9a-f:.]{2,45}")) {
            // URI parses a bracketed literal without resolving a host.
            if (java.net.URI.create("http://["+value+"]/").getHost()!=null) return value;
        }
        String[] parts = value.split("\\.",-1);
        if (parts.length != 4 || (segment && !"0".equals(parts[3])))
            throw new IllegalStateException("名单地址无效");
        for (String part : parts) {
            if (!part.matches("0|[1-9][0-9]{0,2}") || Integer.parseInt(part)>255)
                throw new IllegalStateException("名单地址超出范围");
        }
        return value;
    }

    /**
     * 早期简化契约：单一数组，靠 {@code /24} 后缀区分粒度。
     *
     * <p>保留这条分支是为了兼容与联调；正式契约请用 exact/segment。
     */
    private static BanList fromFlatArray(JsonArray arr, String version) {
        Set<String> exact = new HashSet<>();
        Set<String> segment = new HashSet<>();
        for (String s : toStringList(arr)) {
            String norm = BanList.normalize(s);
            boolean isSegment = BanList.hasSuffix(norm);
            if (!(isSegment ? segment : exact).add(target(s,isSegment)))
                throw new IllegalStateException("名单条目重复");
        }
        return BanList.of(exact, segment, version);
    }

    private static String optString(JsonObject obj, String key) {
        JsonElement e = obj.get(key);
        return (e != null && !e.isJsonNull()) ? e.getAsString() : null;
    }

    /** 最近一次拉取的完整快照（含 exact/segment 区分）。 */
    public BanList lastList() {
        return lastList;
    }

    /**
     * 拉取完整名单快照（推荐入口）。
     *
     * <p>与 {@link #fetch()} 共用同一段 HTTP 逻辑，但返回结构化的
     * {@link BanList}，保留平台给定的 exact/segment 粒度与 {@code unchanged} 信号。
     */
    @Override
    public BanList fetchList() throws Exception {
        fetch();   // 复用 HTTP 与解析逻辑，结果存入 lastList
        BanList list = lastList;
        if (list == null) {
            throw new IllegalStateException("拉取封禁名单后未获得快照");
        }
        return list;
    }

    private static List<String> toStringList(JsonArray arr) {
        List<String> out = new ArrayList<>(arr.size());
        for (JsonElement e : arr) {
            if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isString() || e.getAsString().isBlank())
                throw new IllegalStateException("非法名单条目");
            out.add(e.getAsString());
        }
        return out;
    }

    private static String readBody(InputStream in) throws Exception {
        if (in == null) {
            return "";
        }
        try (InputStream is = in) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            int total = 0;
            while ((n = is.read(buf)) > 0) {
                total += n;
                if (total > MAX_BODY_BYTES) {
                    throw new IllegalStateException("封禁名单响应超过 "
                        + MAX_BODY_BYTES + " 字节上限");
                }
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private String sign(long timestamp, String path) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(config.token.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] out = mac.doFinal((timestamp + "." + path).getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder(out.length * 2);
        for (byte b : out) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    private static void drain(InputStream in) {
        if (in == null) {
            return;
        }
        try (InputStream is = in) {
            byte[] buf = new byte[4096];
            int total = 0;
            while (is.read(buf) > 0 && total < 65536) {
                total += 4096;
            }
        } catch (Exception ignored) {
            // 丢弃响应体失败不影响结果判定
        }
    }
}
