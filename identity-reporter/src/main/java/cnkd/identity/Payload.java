package cnkd.identity;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 上报载荷。一次批量 = 若干身份观测 + 若干对局记录。
 */
public final class Payload {

    /** 身份观测：某玩家在某时刻的连接身份。 */
    public static final class Observation {
        public String connectHexId;
        public String name;
        public String ip;
        public String ipLong24;
        public String ipCountry;
        public String ipCountryAll;
        public int position;
        public int team;
        public boolean ai;
        public boolean admin;
        public String connection;

        /**
         * ★★★ <b>引擎的「服务端」构建标识</b> —— <b>不是客户端版本</b>。
         *
         * <p>⚠️⚠️ <b>字段名是历史遗留，语义已在第 9 轮更正。</b>
         * 它的值来自 {@code AbstractNetConnect.getVersion()}，而该方法的
         * <b>返回值是硬编码常量</b>，与连接的客户端<b>无关</b>。
         *
         * <h2>根因证据（{@code javap} 反编译生产 {@code Server-All.jar}）</h2>
         * <pre>
         * net.rwhps.server.plugin.internal.headless.inject.net.GameVersionServer:
         *   public java.lang.String getVersion();
         *     Code:
         *        0: ldc   #125   // String "1.15 RW-HPS"   ← ★ 硬编码常量
         *        2: areturn
         * </pre>
         *
         * <p>引擎里 <b>只有两个</b>类继承 {@code AbstractNetConnect}（即只有两处
         * 实现 {@code getVersion()}），<b>两处都是硬编码</b>：
         * <ul>
         *   <li>{@code GameVersionServer.getVersion()} → {@code "1.15 RW-HPS"}</li>
         *   <li>{@code GameVersionRelay.getVersion()}  → {@code "1.15 RELAY"}</li>
         * </ul>
         *
         * <p>换其它方法也<b>拿不到</b>真实客户端版本：
         * <ul>
         *   <li>{@code getClientVersion()} → 返回 {@code getSupportedVersionInt()}，
         *       而后者在构造函数里被 {@code sipush 176} 硬编码</li>
         *   <li>{@code getSupportedversionGame()} → 构造函数里 {@code ldc "1.15"} 硬编码</li>
         *   <li>{@code ConnectionAgreement}（连接协商对象）<b>没有版本字段</b>
         *       （只有 {@code useAgreement} / {@code ip} / {@code ipLong24} / {@code id}）</li>
         *   <li>{@code GameInputStream} 的 {@code parseVersion} 是<b>调用方传入的
         *       int</b>（解析模式），<b>不是从流里读的版本</b></li>
         * </ul>
         *
         * <p>⇒ ★★ <b>真正的客户端版本在本引擎中不可得</b> ——
         * 这是<b>引擎的能力边界</b>，不是插件的 bug。
         * <b>请勿再尝试「换个方法取客户端版本」</b>（已穷举，见上）。
         *
         * <h2>那为什么还要保留这个字段</h2>
         *
         * <p>它<b>是有效信息</b>：记录<b>服务端引擎</b>的构建标识。
         * 将来引擎升级（如 {@code 1.16 RW-HPS}），这个值会变 ——
         * 那是「服务端换版本了」的<b>真实信号</b>，可用于把观测按引擎版本分组。
         *
         * <p>⇒ 因此：<b>保留字段，但如实标注来源</b>
         * （见 {@link #clientVersionSource}），
         * 网站侧据此<b>不</b>把它当作客户端指纹分量。
         */
        public String clientVersion;

        /**
         * ★ {@link #clientVersion} 的<b>来源标注</b>（第 9 轮新增）。
         *
         * <p>取值见平台侧契约 {@code CLIENT_VERSION_SOURCES}：
         * <ul>
         *   <li>{@code "engine-server-build"} —— 来自引擎 {@code getVersion()}，
         *       即<b>服务端</b>构建标识（当前<b>唯一</b>可能值）</li>
         *   <li>{@code "legacy-unlabeled"} —— 老版本插件未上报来源，
         *       网站侧按 {@code engine-server-build} 保守处理</li>
         *   <li>{@code "unknown"} —— 引擎不提供，字段为空</li>
         * </ul>
         *
         * <p><b>为什么必须有这个字段</b>：仅靠 {@code clientVersion} 的值，
         * 网站侧<b>无法判断</b>它到底是客户端版本还是服务端版本 ——
         * 若误当成客户端版本，会把它算进指纹分量，而它是常量
         * ⇒ <b>对区分度贡献为 0</b>，却让代码看起来「用了三个分量」。
         *
         * <p>⇒ 显式标注来源后，网站侧可以用 {@code isRealClientVersion()}
         * 判断该分量此刻<b>是否有效</b>，并在无效时如实降级。
         */
        public String clientVersionSource = "engine-server-build";

        public long at;

        // ---- 可信度标记（见 docs/IDENTITY-TRUST-RISK-ANALYSIS-CN.md）----

        /**
         * 身份质量：
         * <ul>
         *   <li>{@code invalid} —— connectHexId 为空 / N/A / 纯空白。
         *       <b>网站必须排除在聚合之外</b>，否则所有这类玩家会被合并成一个。</li>
         *   <li>{@code weak} —— 本服首次见到该 ID（无历史可比对）。</li>
         *   <li>{@code strong} —— 本服有该 ID 的历史观测，且 IP 变化在合理范围。</li>
         * </ul>
         */
        public String identityQuality = "weak";

        /**
         * 身份来源。恒为 {@code client-declared} —— 诚实标注：
         * connectHexID 由游戏客户端提供，服务端<b>未做格式/唯一性/防伪校验</b>。
         */
        public String identitySource = "client-declared";

        /**
         * IP 稳定性（与同 ID 的上次观测比对）：
         * {@code stable} / {@code changed} / {@code changed-segment} / {@code unknown}
         */
        public String ipStability = "unknown";

        /** 该观测被折叠的次数（重连去重）。首次为 1。 */
        public int seenCount = 1;

        /** 同一观测窗口内的最后更新时间（去重时用）。 */
        public long lastSeenAt;

        // ---- 会话配对（代打判定的核心证据链）----

        /**
         * 事件类型：{@code join} / {@code leave}。
         *
         * <p>只有进服记录时，看不出「局中途离开又换 IP 回来」——
         * 而那正是代打最典型的特征。所以离服事件必须记录。
         */
        public String eventType = "join";

        /** 本次会话 ID。join 与 leave 共享同一值，便于网站配对。 */
        public String sessionId;

        /** 上一次会话 ID（重连串联）。可为 null。 */
        public String previousSessionId;

        /** 本次会话时长（毫秒）。仅 leave 有意义。 */
        public long durationMs;

        /**
         * 离服时刻的**静默毫秒数** = now - 引擎的 lastReceivedTime。
         *
         * <p><b>为什么必须有它</b>：平台为它建了列（`identity_claims.silence_ms`）
         * 并写了契约文档，用途是区分「掉线」与「主动离开」——
         * 这是代打判定的重要维度。
         *
         * <p>⚠️ 但平台侧 `.default(0)`，而 **0 的语义是「刚刚还在活动」**
         * （最低可疑度）。插件此前从未发送该字段，于是**每一条 leave
         * 都被记成 0** —— 语义完全反转：真正「掉线很久」的玩家
         * 看起来比主动离开的还正常。
         *
         * <p>取值来源：`AbstractNetConnect.getLastReceivedTime()`
         * （已用 javap 确认存在）。join 事件恒为 0（见采集处注释）。
         */
        public long silenceMs;

        /**
         * 连接协议（`getUseConnectionAgreement()` 的返回值）。
         *
         * <p>⚠️ 与 {@link #connection} <b>同值</b>，是**刻意的冗余**。
         *
         * <p><b>为什么需要这个冗余字段</b>：平台侧的弱指纹读取的是
         * `connectionAgreement`，而插件一直只发 `connection` ——
         * 键名不一致导致指纹**静默少一维**（「连接协议」完全丢失），
         * `client-switch` / `multi-client` 的判别力显著下降，且不报任何错。
         *
         * <p>平台现已兼容两种键名（`o.connectionAgreement ?? o.connection`），
         * 这里再补发一份是为了让**契约显式**：
         * 两个名字都在，任何一侧单独看都不会误以为「字段没实现」。
         *
         * <p>代价可忽略：字符串极短（如 `TCP-NIO`），且 Gson 会省略 null。
         */
        public String connectionAgreement;

        /**
         * 进服时该 IP 是否命中云端封禁名单。
         *
         * <p><b>为什么值得记录</b>：引擎在建连阶段就会拦掉封禁 IP
         * （{@code EventGlobal} 的 {@code NetConnectNewEvent} 监听器）。
         * 因此一条 {@code banned=true} 的进服记录意味着<b>封禁没生效</b>
         * —— 可能是引擎名单未同步，或玩家绕过了建连检查。
         * 这是唯一能在数据侧发现「封禁静默失效」的信号，比事后排查可靠。
         *
         * <p>取值来自插件本地 HashSet（O(1)），<b>不调用</b>引擎那个 O(n) 查询。
         */
        public boolean banned;

        public Observation() {
        }
    }

    /** 对局中的一名参与者。 */
    public static final class MatchPlayer {
        public String connectHexId;   // 可能为 null（映射不到 / AI / 同名歧义）
        public String name;
        public boolean ai;
        public boolean mapped;        // 是否成功映射到 connectHexId
        /**
         * 同名歧义：本局有 ≥2 个玩家叫这个名字，无法确定结算数据归属。
         * 此时 {@code connectHexId} 为 null、{@code mapped} 为 false，
         * 但 {@code name} 仍可信。网站应据此区分「没采集到」与「无法判定」。
         */
        public boolean ambiguous;
        public int team;
        public boolean survive;
        public boolean winner;
        public int unitsKilled;
        public int unitsLost;
        public int buildingsKilled;
        public int buildingsLost;
        public int experimentalsKilled;
        public int experimentalsLost;

        public MatchPlayer() {
        }
    }

    /** 一局对局。 */
    public static final class Match {
        public String matchId;
        public String mapName;
        public String replayName;
        public long startedAt;
        public long endedAt;
        public int durationSeconds;
        public boolean hasVerdict;     // gameOverData 是否为 null
        public String verdictSource;   // event / fallback
        public List<String> winners = new ArrayList<>();
        public List<MatchPlayer> players = new ArrayList<>();

        public Match() {
        }
    }

    public String serverId;
    public String serverName;

    /**
     * 游戏端口（引擎 {@code getPort()}）。
     *
     * <h2>为什么需要上报它</h2>
     *
     * 平台的 TOFU 自动注册用「来源 IP」生成展示名（{@code [自动] 纯IP}）。
     * 但生产实测：**17 个节点 IP 每个承载多台实例**
     * （{@code 36.138.100.120} → 11 台、{@code 139.155.96.171} → 8 台），
     * 于是出现**重名**：{@code [自动] 106.75.227.65} ×2、
     * {@code [自动] 103.236.84.205} ×2 —— 管理员无法区分是哪台实例。
     *
     * 端口是**同一 IP 上区分实例**的天然标识（同一台机器不会有两个实例
     * 监听同一端口），因此上报它即可让平台生成 {@code [自动] IP:端口}。
     *
     * <h2>★ 取不到就是 0，绝不编造</h2>
     *
     * 0 是「未知」的哨兵值：平台侧据此**降级为纯 IP 命名**
     * （与 {@code server-naming.ts} 的既有纪律一致 ——
     * 编造一个端口会生成「看起来正确但指向别的实例」的名字，比没有更危险）。
     *
     * 老版本插件不上报本字段时，JSON 里没有这个键，平台侧默认 0 —— 向后兼容。
     */
    public int gamePort;

    /** 来源插件标识。用于网站区分不同插件的数据（多插件接入时的路由依据）。 */
    public String pluginId;
    public String pluginVersion;
    public String batchId;
    public long sentAt;
    public final List<Observation> observations = new ArrayList<>();
    public final List<Match> matches = new ArrayList<>();

    /**
     * A repeated join or a leave in the same request adds no prior history
     * for a weak join. Work on a wire copy so a split can reconsider
     * each part independently. Replays always use the bytes saved previously.
     */
    String encodeNewBatch(Gson gson) {
        if (observations.size() < 2) return gson.toJson(this);
        Map<String, String> weakJoins = new HashMap<>();
        JsonObject body = null;
        for (int i = 0; i < observations.size(); i++) {
            Observation event = observations.get(i);
            if (event == null || event.sessionId == null || event.sessionId.isBlank()
                    || IdentityQualityTracker.isInvalidId(event.connectHexId)) continue;
            if ("join".equals(event.eventType) && "weak".equals(event.identityQuality)) {
                weakJoins.putIfAbsent(event.sessionId, event.connectHexId.trim());
            } else if (("join".equals(event.eventType) || "leave".equals(event.eventType))
                    && "strong".equals(event.identityQuality)
                    && event.connectHexId.trim().equalsIgnoreCase(weakJoins.get(event.sessionId))) {
                if (body == null) body = gson.toJsonTree(this).getAsJsonObject();
                body.getAsJsonArray("observations").get(i).getAsJsonObject().addProperty("identityQuality", "weak");
            }
        }
        return body == null ? gson.toJson(this) : gson.toJson(body);
    }

    public int totalRecords() {
        int n = observations.size();
        for (Match m : matches) {
            n += 1 + m.players.size();
        }
        return n;
    }

    public boolean isEmpty() {
        return observations.isEmpty() && matches.isEmpty();
    }
}
