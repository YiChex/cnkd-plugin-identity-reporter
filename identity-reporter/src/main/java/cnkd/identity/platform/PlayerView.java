package cnkd.identity.platform;

/**
 * ★ 玩家身份的**不可变值对象** —— 抽象层与核心层之间唯一的数据载体。
 *
 * <h2>为什么是值对象，而不是直接传引擎的 Player</h2>
 *
 * <ol>
 *   <li><b>核心层零引擎依赖</b>：{@code cnkd.identity.Reporter} 等 18 个
 *       文件不需要 import 任何 {@code net.rwhps.*}，因此可以脱离服务端
 *       运行时做单测（现有 13 个测试类正是这么跑的）。</li>
 *   <li><b>生命周期安全</b>：引擎对象的引用在离服后可能失效
 *       （旧版实测 {@code Player.con} 在离服事件里是 {@code null}）。
 *       在回调里**立刻读出**并复制成值对象，避免拿着失效引用到处跑。</li>
 *   <li><b>适配面最小</b>：支持一个新版本只需实现「怎么读值」。</li>
 * </ol>
 *
 * <h2>★ 为什么所有字段都允许为 null</h2>
 *
 * 两代引擎里这些 getter 都可能失败：
 * <ul>
 *   <li>离服时连接已断开 → IP 系列全为 null（由 {@code SessionTracker}
 *       用进服时缓存的值补齐，这是既有设计）</li>
 *   <li>{@code getVersion()} 是 abstract，个别实现未覆写 → 抛异常</li>
 *   <li>客户端未上报国家 → {@code getIpCountry()} 返回 null</li>
 * </ul>
 *
 * 因此**读失败一律降级为 null，而不是让整条身份记录丢失** ——
 * UID 与名字才是主数据，IP 是附加信息。
 *
 * <p>本类刻意做成不可变（字段 final + 构造器赋值）：
 * 它在事件线程上创建、在上报线程上使用，不可变天然线程安全，
 * 无需任何同步。
 */
public final class PlayerView {

    /** 引擎侧的连接标识（十六进制字符串）。核心层的「身份 ID」。 */
    public final String connectHexId;

    /** 玩家名（可为空串，但不应为 null）。 */
    public final String name;

    /** 精确 IP（点分十进制）。读不到时为 null。 */
    public final String ip;

    /**
     * /24 网段。
     *
     * <p>⚠️ 注意格式：两代引擎返回的都是 {@code [IPV4]-<long>} 形式
     * （如 {@code [IPV4]-3405803776}），**不是**点分十进制。
     * 这不是本层要转换的东西 —— 上报时保持引擎原样，
     * 由平台侧解析（平台已支持该格式）。详见
     * {@code docs/} 里关于引擎 IP 格式的说明。
     */
    public final String ipLong24;

    /** 国家（短）。读不到时为 null。 */
    public final String ipCountry;

    /** 国家（全称，含省市）。读不到时为 null。 */
    public final String ipCountryAll;

    /** 座位号。 */
    public final int position;

    /** 队伍。 */
    public final int team;

    /** 是否为 AI。 */
    public final boolean ai;

    /** 是否为管理员。 */
    public final boolean admin;

    /** 连接协议（{@code TCP-NIO} / {@code UDP-BIO} / ...）。读不到时为 null。 */
    public final String connectionAgreement;

    /**
     * 客户端协议版本（{@code AbstractNetConnect.getVersion()}）。
     *
     * <p>⚠️ <b>这不是设备标识</b>：同版本的所有客户端取值完全相同。
     * 它只与 {@code connectionAgreement}、{@code ipLong24} 一起构成
     * 一个**弱指纹**，用于发现「同一 UID 短时间内多个客户端环境」。
     */
    public final String clientVersion;

    /**
     * ★ 第 9 轮：{@link #clientVersion} 的**来源标注**。
     *
     * <h2>为什么必须标注（根因，已用 javap 穷举实证）</h2>
     *
     * <p>{@code AbstractNetConnect.getVersion()} 在本引擎里返回的是
     * <b>服务端构建标识</b>（硬编码常量），<b>不是客户端版本</b>：
     * <pre>
     *   GameVersionServer.getVersion():
     *     Code:  0: ldc  #125  // String "1.15 RW-HPS"   ← 硬编码
     *            2: areturn
     *   构造函数:
     *     30: ldc  #37  // String "1.15"                 ← 硬编码
     *     36: sipush 176                                 ← 协议号硬编码
     * </pre>
     *
     * <p>全 jar 仅 <b>2 个类</b>继承 {@code AbstractNetConnect}
     * （{@code GameVersionServer} / {@code GameVersionRelay}），
     * 两者的 {@code getVersion()} <b>都是常量</b>；且
     * {@code getClientVersion()} / {@code getSupportedversionGame()} 同样硬编码，
     * {@code ConnectionAgreement} 无版本字段
     * ⇒ <b>真实客户端版本在本引擎中结构性不可得</b>（能力边界）。
     *
     * <h2>不标注的后果</h2>
     *
     * <p>网站侧仅看 {@code clientVersion} 的值<b>无法判断</b>它是不是客户端版本。
     * 若误当成客户端版本并算进指纹分量，而它是常量
     * ⇒ 对区分度贡献为 <b>0</b>，却让代码看起来「用了三个分量」。
     *
     * <p>⇒ 显式标注后，网站侧可用 {@code isRealClientVersion()} 判断该分量
     * 此刻<b>是否有效</b>，并在无效时如实降级（而不是假装它是有效的）。
     *
     * <p>⚠️ <b>不要删除 {@code clientVersion}</b>：它记录的是<b>服务端</b>版本，
     * 引擎升级时它会变，那是真实信号。
     */
    public final String clientVersionSource;

    /**
     * 引擎最后一次收到该连接数据的时间（毫秒时间戳）。
     *
     * <p>仅离服事件有意义（用于算「静默时长」= 掉线还是主动离开）。
     * 读不到时为 0。
     */
    public final long lastReceivedTime;

    private PlayerView(Builder b) {
        this.connectHexId = b.connectHexId;
        this.name = b.name == null ? "" : b.name;
        this.ip = b.ip;
        this.ipLong24 = b.ipLong24;
        this.ipCountry = b.ipCountry;
        this.ipCountryAll = b.ipCountryAll;
        this.position = b.position;
        this.team = b.team;
        this.ai = b.ai;
        this.admin = b.admin;
        this.connectionAgreement = b.connectionAgreement;
        this.clientVersion = b.clientVersion;
        /*
         * ★ 默认 `"engine-server-build"` —— 与 {@code Payload} 的默认值一致。
         *
         * 为什么给默认值而不是允许 null：
         *   适配器取版本失败时会走 catch（只让该字段为 null），
         *   而 `clientVersion` 为 null 时来源**必然**也是引擎（没有别的来源）
         *   ⇒ 默认标注为引擎来源是**保守且正确**的。
         */
        this.clientVersionSource =
            b.clientVersionSource == null ? "engine-server-build" : b.clientVersionSource;
        this.lastReceivedTime = b.lastReceivedTime;
    }

    /** 是否有可用的连接信息（用于判断 IP 系列字段是否可信）。 */
    public boolean hasConnection() {
        return ip != null && !ip.isEmpty();
    }

    @Override
    public String toString() {
        return "PlayerView{id=" + connectHexId + ", name=" + name
            + ", ip=" + ip + ", ver=" + clientVersion + ", ai=" + ai + "}";
    }

    /** 构造器。适配器在事件回调里用它一次性读出所有字段。 */
    public static final class Builder {
        private String connectHexId;
        private String name;
        private String ip;
        private String ipLong24;
        private String ipCountry;
        private String ipCountryAll;
        private int position;
        private int team;
        private boolean ai;
        private boolean admin;
        private String connectionAgreement;
        private String clientVersion;
        /** ★ 第 9 轮：{@link PlayerView#clientVersionSource} 的暂存字段。 */
        private String clientVersionSource;
        private long lastReceivedTime;

        public Builder connectHexId(String v) {
            this.connectHexId = v;
            return this;
        }

        public Builder name(String v) {
            this.name = v;
            return this;
        }

        public Builder ip(String v) {
            this.ip = v;
            return this;
        }

        public Builder ipLong24(String v) {
            this.ipLong24 = v;
            return this;
        }

        public Builder ipCountry(String v) {
            this.ipCountry = v;
            return this;
        }

        public Builder ipCountryAll(String v) {
            this.ipCountryAll = v;
            return this;
        }

        public Builder position(int v) {
            this.position = v;
            return this;
        }

        public Builder team(int v) {
            this.team = v;
            return this;
        }

        public Builder ai(boolean v) {
            this.ai = v;
            return this;
        }

        public Builder admin(boolean v) {
            this.admin = v;
            return this;
        }

        public Builder connectionAgreement(String v) {
            this.connectionAgreement = v;
            return this;
        }

        public Builder clientVersion(String v) {
            this.clientVersion = v;
            return this;
        }

        /**
         * ★ 第 9 轮：标注 {@link #clientVersion} 的**来源**。
         *
         * <p>适配器调用它时传 {@code "engine-server-build"} ——
         * 因为引擎的 {@code getVersion()} 返回的是服务端构建标识（常量），
         * 详见 {@link PlayerView#clientVersionSource} 的根因说明。
         *
         * <p>⚠️ 这是**新增方法**：{@code Payload} 上虽有同名字段，
         * 但两者是<b>不同的类</b>（{@code Payload} 是上报结构，
         * {@code PlayerView} 是适配器输出）⇒ 必须各有一个，
         * 否则 legacy/modern 适配器调用时会**编译失败**。
         */
        public Builder clientVersionSource(String v) {
            this.clientVersionSource = v;
            return this;
        }

        public Builder lastReceivedTime(long v) {
            this.lastReceivedTime = v;
            return this;
        }

        public PlayerView build() {
            return new PlayerView(this);
        }
    }
}
