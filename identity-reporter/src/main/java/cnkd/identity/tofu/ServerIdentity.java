package cnkd.identity.tofu;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.File;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;

/**
 * ★ 服务器标识推导 —— TOFU 自动注册时用来给网站归因。
 *
 * <h2>为什么需要它</h2>
 *
 * 现有 HMAC 方案里 {@code serverId} 由网站生成（{@code srv_xxx}）。
 * TOFU 模式下没有网站预先分配，插件必须**自己产生一个稳定标识**。
 *
 * <p>「稳定」是关键：标识变了，网站就会把它当成**另一台服务器**
 * （身份漂移，见评估文档 R6）。因此推导规则必须：
 * <ol>
 *   <li>同一台服务器多次启动 → **同一个值**</li>
 *   <li>不依赖会变的运行时状态（如随机端口、内存地址）</li>
 * </ol>
 *
 * <h2>★★ 取值优先级（本轮修复：删掉了引擎的 SERVER_ID）</h2>
 *
 * <pre>
 *   1. ServerConfig.json 的 gameplay.serverID  —— 服主真正配置的，每实例不同
 *   2. hostname                                  —— 每台机器不同
 *   3. 主网卡 IP 的哈希                           —— 同机多实例会相同，但比库常量好
 * </pre>
 *
 * <h3>⛔ 为什么**不再**使用引擎的 {@code Data.SERVER_ID}</h3>
 *
 * 它看着最权威（「引擎认定的身份」），实际是个**库常量**：
 *
 * <pre>
 *   javap -constants net.rwhps.server.data.global.Data
 *     → SERVER_ID = "net.rwhps.server"        ← 编译进 jar 的常量字符串
 *
 *   sha256("net.rwhps.server")[0:16] = 19fbe36110c2dede
 *     → 与线上 9 台实例的 serverId 完全命中（srv-19fbe36110c2dede-…）
 * </pre>
 *
 * 后果：**所有实例的 serverId 完全相同**，等于零区分度 ——
 * 「同节点多实例」在平台上无法区分（报告 §3.4）。
 *
 * <p>一个永远返回同一个值的「数据源」不是数据源，是常量。把它放在第一优先级
 * 会让后面所有回退**永远不执行**（这正是一直没被发现的原因）。
 * 因此**必须删除**，而不是降到后面 —— 留着它，新实例仍会拿到常量。
 *
 * <h3>为什么不能指望引擎的配置 API</h3>
 *
 * <pre>
 *   javap -p net.rwhps.server.data.base.BaseConfig
 *     → 有 getServerName() / getPort() / getDefStartCommand()
 *     → **没有 getServerID()**
 * </pre>
 *
 * 即引擎**不通过配置 API 暴露 serverID**。而 {@code data/ServerConfig.json}
 * 里确实有 {@code gameplay.serverID}（实测各实例不同：
 * {@code dSihm} / {@code cAPdq} / {@code limYR}）⇒ 只能自己解析那个 JSON 文件。
 *
 * <h2>★ 关于 ServerConfig.json 的路径层级（实测修正契约）</h2>
 *
 * 契约 §2.3 写的是 {@code <dataDir>/../ServerConfig.json}，
 * 但**实测差一级**。真实层级：
 *
 * <pre>
 *   &lt;实例根&gt;/data/                        ← ServerConfig.json 在这里
 *   ├── ServerConfig.json
 *   └── plugins/
 *       ├── cnkd-identity-reporter.jar
 *       └── &lt;插件名&gt;/                     ← dataDir 实际指向这里
 *           └── tofu-identity.json
 * </pre>
 *
 * 而 {@code dataDir} = {@code engine.dataDirectory()} =
 * {@code getPluginDataFileUtils().getFile()}，即 {@code <根>/data/plugins/<插件名>}。
 * ⇒ 正确路径是 {@code ../../ServerConfig.json}（**上溯两级**）。
 *
 * <p>为稳妥起见，本类**不硬编码单一层级**，而是按候选列表依次尝试，
 * 最后再「向上逐级探测」兜底 —— 因为插件数据目录的位置在两代引擎上
 * （{@code getPluginDataFileUtils()} / {@code getPluginDataFileUtil()}）
 * 以及不同部署布局下可能不同。**硬编码层级迟早会错。**
 *
 * <h2>★ 为什么取不到时返回空串而不是抛异常</h2>
 *
 * 调用方（{@link TofuIdentity}）会用公钥指纹兜底。
 * 本类只负责「尽力推导」，失败是**正常情况**（引擎未就绪、权限受限、
 * 配置文件缺失等），不是错误。**插件不能因为读不到一个可选配置而挂掉。**
 */
public final class ServerIdentity {

    private ServerIdentity() {
    }

    /**
     * ServerConfig.json 相对插件数据目录的候选路径（按命中概率排序）。
     *
     * <p>⚠️ 顺序有讲究：把**实测命中**的 {@code ../../} 放第一位，
     * 契约写的 {@code ../} 放第二位（兼容「插件目录直接在 data/ 下」的布局）。
     */
    private static final String[] CONFIG_CANDIDATES = {
        "../../ServerConfig.json",
        "../ServerConfig.json",
        "../../../ServerConfig.json"
    };

    /** 向上逐级探测的最大层数（兜底，防止布局差异导致彻底取不到）。 */
    private static final int MAX_UPWARD_PROBE = 4;

    /** 缓存的配置值。{@code null} = 尚未读取；{@code ""} = 已读但取不到。 */
    private static volatile String cachedConfigServerId = null;

    /** 缓存命中来源（仅用于日志/排障，不参与逻辑）。 */
    private static volatile String cachedSource = "";

    /**
     * 推导服务器标识（**主入口**，四级回退）。
     *
     * <pre>
     *   1. engineServerId  —— 由 EngineAdapter 提供
     *                         modern: BeanServerConfig.getServerID()（每实例不同）
     *                         legacy: null（该引擎无此概念）
     *   2. ServerConfig.json 的 gameplay.serverID  —— 文件探测兜底
     *   3. hostname
     *   4. 主网卡 IP
     * </pre>
     *
     * <p><b>为什么引擎值优先于文件</b>：引擎 API 读的是**已经解析并生效**的配置，
     * 而文件可能被手改但未重载；且引擎 API 天然跨版本稳定（文件路径与
     * 字段名都可能变）。文件探测是**兜底**，不是主路径。
     *
     * @param engineServerId 引擎自报的 serverId（可为 null/空）；
     *                       来自 {@link cnkd.identity.platform.EngineAdapter#engineServerId()}
     * @param dataDir        插件数据目录（{@code engine.dataDirectory()}）；
     *                       可为 {@code null}（跳过文件探测）
     * @return 稳定标识；全部推导失败时返回空串
     */
    public static String derive(String engineServerId, Path dataDir) {
        // ---- 1. 引擎 API（最可靠）----
        //
        // ⚠️ 这里必须排除库常量 —— 见 isUsable() 的 poison value 检查。
        //    若调用方误传 Data.SERVER_ID（"net.rwhps.server"），
        //    它会被拒绝，从而**不会**退回到「所有实例同一个值」的老缺陷。
        if (isUsable(engineServerId)) {
            return "srv-" + shortHash(engineServerId.trim());
        }

        // ---- 2. ServerConfig.json 的 gameplay.serverID（文件兜底）----
        String fromConfig = configServerId(dataDir);
        if (isUsable(fromConfig)) {
            return "srv-" + shortHash(fromConfig.trim());
        }

        // ---- 3. hostname ----
        String host = hostname();
        if (isUsable(host)) {
            return "srv-" + shortHash(host.trim());
        }

        // ---- 4. 主网卡 IP ----
        String ip = primaryIp();
        if (isUsable(ip)) {
            return "srv-" + shortHash(ip.trim());
        }

        // ---- 全部失败 ----
        return "";
    }

    /**
     * 从「引擎 serverId」推导（**单参形式，无文件探测**）。
     *
     * <h2>★ 语义（这是既有契约，不要改）</h2>
     *
     * <pre>
     *   值可用   → "srv-" + sha256(值)[0:16]      ← 不同输入必须得到不同标识
     *   值不可用 → 回退 hostname / 主网卡 IP
     * </pre>
     *
     * <p>{@code TofuTest} 明确断言了两条：
     * <ul>
     *   <li>{@code derive("my-server-id")} 两次调用结果相同（确定性）</li>
     *   <li>{@code derive("my-server-id") != derive("another-id")}（**不同输入不同标识**）</li>
     * </ul>
     * 因此**不能忽略入参**。
     *
     * <h2>★ 那为什么还安全？（毒值防线在 isUsable 里）</h2>
     *
     * 本轮缺陷的根因是「调用方传库常量 {@code Data.SERVER_ID}」。
     * 该常量 {@code "net.rwhps.server"} 已被 {@link #isUsable} 列为**毒值** ——
     * 传进来会被拒绝并回退 hostname，**不会**产生「所有实例相同」的哈希。
     *
     * <p>⇒ 防线放在 {@code isUsable} 而不是「忽略入参」：
     * 这样既保住了「不同输入不同标识」的既有契约，又挡住了库常量。
     *
     * <p>新代码建议用 {@link #derive(String, Path)} —— 它能多一层文件探测兜底。
     *
     * @param engineServerId 引擎自报的 serverId（可为 null/空/占位值）
     * @return 稳定标识；全部推导失败时返回空串
     */
    public static String derive(String engineServerId) {
        return derive(engineServerId, null);
    }

    /**
     * 读取 {@code ServerConfig.json} 里的 {@code gameplay.serverID}。
     *
     * <p>只读一次并缓存（{@code derive} 在启动时调用一次，缓存避免重复 IO）。
     */
    private static String configServerId(Path dataDir) {
        String cached = cachedConfigServerId;
        if (cached != null) {
            return cached;
        }
        synchronized (ServerIdentity.class) {
            // 双重检查：并发首次调用时只读一次
            if (cachedConfigServerId != null) {
                return cachedConfigServerId;
            }
            String found = readConfigServerId(dataDir);
            if (!found.isEmpty()) {
                // cachedSource 已在 readConfigServerId 里设置
                cachedConfigServerId = found;
                return found;
            }
            cachedSource = "(未命中，回退 hostname)";
            cachedConfigServerId = "";
            return "";
        }
    }

    /** 实际读取逻辑（由 {@link #configServerId} 保证只进一次）。 */
    private static String readConfigServerId(Path dataDir) {
        if (dataDir == null) {
            return "";
        }

        // ---- 候选路径：先按已知相对路径试 ----
        for (String rel : CONFIG_CANDIDATES) {
            try {
                Path p = dataDir.resolve(rel).normalize();
                String v = tryReadServerId(p);
                if (isUsable(v)) {
                    cachedSource = p.toString();
                    return v.trim();
                }
            } catch (Throwable ignored) {
                // 单个候选失败不影响其他候选
            }
        }

        // ---- 兜底：从 dataDir 向上逐级找 ServerConfig.json ----
        try {
            Path dir = dataDir.toAbsolutePath().normalize();
            for (int i = 0; i < MAX_UPWARD_PROBE && dir != null; i++) {
                Path candidate = dir.resolve("ServerConfig.json");
                String v = tryReadServerId(candidate);
                if (isUsable(v)) {
                    cachedSource = candidate.toString();
                    return v.trim();
                }
                dir = dir.getParent();
            }
        } catch (Throwable ignored) {
            // 尽力而为
        }

        return "";
    }

    /**
     * 从指定文件读 {@code gameplay.serverID}；失败返回 {@code null}。
     *
     * <p><b>任何失败都返回 null，绝不抛异常</b>：文件不存在、无读权限、
     * JSON 非法、字段缺失、类型不对 —— 全部交给调用方回退。
     */
    private static String tryReadServerId(Path file) {
        try {
            if (file == null || !Files.isRegularFile(file)) {
                return null;
            }
            // 配置文件很小（几 KB），一次读完即可
            String json = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            return extractGameplayServerId(json);
        } catch (Throwable t) {
            // 权限/编码/IO 任何问题 → 当作读不到
            return null;
        }
    }

    /**
     * 从 ServerConfig.json 原文里取 {@code gameplay.serverID}。
     *
     * <p>用项目已有的 Gson（引擎 jar 提供，{@code compileOnly}）——
     * **不新增依赖**。Gson 的 {@code JsonParser.parseString} 对非法 JSON
     * 抛 {@code JsonSyntaxException}，因此这里整体包在 try/catch 里，
     * 满足「JSON 非法 → 回退，绝不抛异常」。
     *
     * <p>为什么不自己写解析器：Gson 已在本项目的依赖里
     * （{@code Uploader} 在用），且引擎 jar 的 modern/legacy 两个变体
     * **都带 Gson**（实测各 226 个条目）。既然现成、可靠、且契约要求，
     * 就没有理由手写一份 —— 手写解析器是额外的缺陷面。
     *
     * @return serverID；任何异常/缺失都返回 null
     */
    static String extractGameplayServerId(String json) {
        try {
            JsonElement root = JsonParser.parseString(json);
            if (root == null || !root.isJsonObject()) {
                return null;
            }
            JsonObject obj = root.getAsJsonObject();
            JsonElement gameplay = obj.get("gameplay");
            if (gameplay == null || !gameplay.isJsonObject()) {
                return null;
            }
            JsonElement id = gameplay.getAsJsonObject().get("serverID");
            if (id == null || id.isJsonNull() || !id.isJsonPrimitive()) {
                return null;
            }
            return id.getAsString();
        } catch (Throwable t) {
            // JsonSyntaxException / IllegalStateException / 任何解析问题
            return null;
        }
    }

    /**
     * 引擎的 SERVER_ID 可能是一些「未配置」的占位值，需要排除。
     *
     * <h2>★ 为什么必须把库常量也列为「不可用」</h2>
     *
     * {@code net.rwhps.server.data.global.Data.SERVER_ID} 的值是**编译进
     * jar 的常量** {@code "net.rwhps.server"} —— 所有实例完全相同。
     *
     * <p>本轮修复的**根因**就是它：9 台实例的 serverId 全是它的哈希
     * {@code 19fbe36110c2dede}，零区分度。
     *
     * <p>把它显式列为 poison value 是一道**防御**：即使将来有人
     * 误把 {@code Data.SERVER_ID} 传进来（例如回退到已废弃的单参重载），
     * 也会在这里被拒绝并继续往下回退 —— **而不是静默地让所有实例又变成同一个值**。
     *
     * <p>「静默失败」是本项目反复出现的陷阱：这个值看着完全合法
     * （非空、非 null、长度正常），只有知道它的来历才认得出是常量。
     * 因此判断必须写在代码里，不能靠「调用方会传对」。
     */
    private static boolean isUsable(String s) {
        if (s == null) {
            return false;
        }
        String t = s.trim();
        if (t.isEmpty()) {
            return false;
        }
        String lower = t.toLowerCase();
        // 引擎未配置时常见的占位值
        if (lower.equals("null")
            || lower.equals("none")
            || lower.equals("unknown")
            || lower.equals("default")
            || lower.equals("0")) {
            return false;
        }
        // ★ 库常量：所有实例相同，零区分度（本轮缺陷的根因）
        if (lower.equals("net.rwhps.server")) {
            return false;
        }
        return true;
    }

    private static String hostname() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 主网卡 IP。
     *
     * <p>⚠️ 评估文档实测提示：直接取 {@code getLocalHost().getAddress()} 可能拿到
     * APIPA（169.254.x.x）或 Docker 网卡地址。这里做了过滤：
     * 排除回环、链路本地、以及常见的 Docker 网段。
     *
     * <p>仍然**不保证**拿到正确的对外 IP（多网卡机器上无法可靠判断），
     * 所以它只是第三优先级。
     */
    private static String primaryIp() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> nifs =
                java.net.NetworkInterface.getNetworkInterfaces();
            while (nifs != null && nifs.hasMoreElements()) {
                java.net.NetworkInterface nif = nifs.nextElement();
                if (!nif.isUp() || nif.isLoopback() || nif.isVirtual()) {
                    continue;
                }
                java.util.Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a.isLoopbackAddress() || a.isLinkLocalAddress()
                        || a.isAnyLocalAddress()) {
                        continue;
                    }
                    String ip = a.getHostAddress();
                    // 排除 Docker 默认网段（172.17-31.x）——它们不是对外身份
                    if (ip.startsWith("172.1") || ip.startsWith("172.2")
                        || ip.startsWith("172.3")) {
                        continue;
                    }
                    return ip;
                }
            }
        } catch (Throwable t) {
            // 忽略
        }
        return null;
    }

    /** SHA-256 前 16 hex。 */
    private static String shortHash(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                sb.append(String.format("%02x", d[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            return "unknown";
        }
    }

    // ------------------------------------------------------------------
    // 测试支持
    // ------------------------------------------------------------------

    /**
     * 清空配置缓存 —— **仅供单测**。
     *
     * <p>为什么需要：{@code derive} 只读一次并缓存，而单测要在同一个 JVM 里
     * 用**不同目录**反复验证。没有这个方法就只能靠反射改私有字段，
     * 或把每个用例放到独立 JVM（慢且脆）。
     *
     * <p>用 {@code public} 是因为测试类在 {@code cnkd.identity} 包下、
     * 而本类在 {@code cnkd.identity.tofu} —— 跨包了。
     * 方法名带 {@code ForTest} 以表明用途。
     */
    public static void resetCacheForTest() {
        synchronized (ServerIdentity.class) {
            cachedConfigServerId = null;
            cachedSource = "";
        }
    }

    /** 最近一次配置读取命中的路径（仅供排障/日志）。 */
    public static String lastConfigSource() {
        return cachedSource;
    }

    /**
     * 便捷入口：从字符串路径推导（供插件主类/排障使用）。
     *
     * <p>等价于 {@code derive(null, Paths.get(dataDirPath))} —— 只用文件探测。
     */
    public static String deriveFromDir(String dataDirPath) {
        if (dataDirPath == null || dataDirPath.trim().isEmpty()) {
            return derive(null, (Path) null);
        }
        try {
            return derive(null, Paths.get(dataDirPath));
        } catch (Throwable t) {
            // 路径非法（不同平台的分隔符等）→ 走无配置路径
            return derive(null, (Path) null);
        }
    }

    /** 便捷入口：从 File 推导。 */
    public static String deriveFromDir(File dataDir) {
        return dataDir == null ? derive(null, (Path) null) : derive(null, dataDir.toPath());
    }
}
