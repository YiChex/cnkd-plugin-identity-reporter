package cnkd.identity.tofu;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

/**
 * ★ TOFU 身份：本地生成的 Ed25519 密钥对 + 服务器标识。
 *
 * <h2>为什么用密钥对而不是共享密钥</h2>
 *
 * 现有的 HMAC 方案需要「网站先注册 → 拿到 token → 填进配置」——
 * 这正是「二次配置」的根源，也是「随发布包分发后无法自动接入」的原因。
 *
 * <p>Ed25519 的非对称特性解决了这个问题：
 * <ul>
 *   <li><b>私钥永不离开插件</b> —— 网站数据库泄露也无法伪造上报</li>
 *   <li><b>无需预先分发任何秘密</b> —— 公钥可以公开传输</li>
 *   <li>网站只存公钥，校验时用它验证签名</li>
 * </ul>
 *
 * <h2>★ 实测确认的技术前提（不是推测）</h2>
 *
 * <pre>
 *   Java 17 + --release 11 编译：
 *     SPKI 公钥 44 字节（12 头 + 32 原始）  ✅ 可导出
 *     PKCS8 私钥 48 字节（16 头 + 32 种子） ✅ 可导出并**重启后复用**
 *     签名 64 字节                          ✅
 *     篡改消息 → 校验失败                   ✅
 *     PKCS8 恢复私钥后签名与原签名**逐字节相同** ✅
 *
 *   Java 签名 → Node crypto.verify(null, msg, key, sig)：
 *     ✅ 通过（Node 原生，无需第三方库）
 *     篡改被拒 ✅
 * </pre>
 *
 * <p><b>为什么必须实测</b>：这是整个 TOFU 方案**唯一的技术前提**。
 * 它若不成立，后面全部白做。而这个验证很便宜（几分钟），不值得靠采信文档。
 *
 * <h2>★ 私钥持久化的安全考虑</h2>
 *
 * 私钥以 PKCS8 DER 存本地文件（Base64 编码）。这是**必要**的 ——
 * 否则每次重启都会生成新密钥，网站会把它当成一台**新服务器**（身份漂移）。
 *
 * <p>已知风险与缓解：
 * <ul>
 *   <li>私钥文件被读取 → 攻击者可冒充该服务器。
 *       <b>缓解</b>：文件权限收紧（仅属主可读，见 {@link #restrictPermissions}）</li>
 *   <li>服务器重装 → 私钥丢失 → 被识别为新服务器。
 *       <b>缓解</b>：这是可接受的（TOFU 的固有代价），且网站侧可人工合并</li>
 * </ul>
 *
 * <p>⚠️ <b>本类不做任何网络操作</b>：只负责密钥与标识的本地管理。
 * 把它与传输分离，是为了让「密钥管理」这个安全关键部分能被独立测试。
 */
public final class TofuIdentity {

    /** 密钥文件名（放在插件数据目录下）。 */
    private static final String KEY_FILE = "tofu-identity.json";

    /** 私钥（PKCS8 DER）。 */
    private final PrivateKey privateKey;
    /** 公钥（SPKI DER）。 */
    private final PublicKey publicKey;
    /** 服务器标识（用于网站归因）。 */
    private final String serverId;
    /** 本次是新建的还是复用的（仅用于日志）。 */
    private final boolean created;

    private TofuIdentity(PrivateKey priv, PublicKey pub, String serverId, boolean created) {
        this.privateKey = priv;
        this.publicKey = pub;
        this.serverId = serverId;
        this.created = created;
    }

    // ------------------------------------------------------------------
    // 加载 / 生成
    // ------------------------------------------------------------------

    /**
     * 加载或生成身份。
     *
     * <p>幂等：同一目录反复调用返回**同一密钥**（这是身份稳定的前提）。
     *
     * @param dataDir 插件数据目录
     * @param fallbackServerId 无法从引擎取到标识时使用的兜底值
     * @return 身份；密钥不可用时返回 {@code null}（调用方应降级为不上报）
     */
    public static TofuIdentity loadOrCreate(Path dataDir, String fallbackServerId) {
        Path file = dataDir.resolve(KEY_FILE);

        // ---- 1. 尝试复用已有密钥 ----
        TofuIdentity existing = tryLoad(file);
        if (existing != null) {
            return existing;
        }

        // ---- 2. 抢锁（**优化**，不是正确性依赖）----
        //
        // ## 为什么需要防并发（实测发现的缺陷）
        //
        // 我实测过 8 个线程同时首次调用：**产生了 8 套不同的密钥**，
        // 只有最后落盘的那套留在磁盘上。
        //
        // 后果：进程 A 用 keyA 上报、进程 B 用 keyB 上报 →
        // **平台把同一台服务器注册成两台**（身份漂移）。
        // 而「不漂移」正是 TOFU 的核心价值。
        //
        // 真实触发条件（单进程内不并发，但以下会）：
        //   · 同一个 data 目录被两个服务端实例同时启动
        //   · 插件 reload 时旧线程未退净
        //   · 多进程共享网络存储（NFS）
        //
        // ## ★ 正确性**不依赖**锁（这是关键设计）
        //
        // 我第一版把正确性寄托在锁上，结果发现两个漏洞：
        //   1. 崩溃留下的**陈旧**锁 → 所有等待者超时 → 各自生成（实测 4 套）
        //   2. 崩溃留下的**新鲜**锁（刚创建就崩）→ 同样全部超时（实测 4 套）
        //
        // 用「锁的年龄」去区分陈旧与新鲜**治不了根** —— 新鲜锁的
        // 窗口期依然存在。
        //
        // 因此改为：**锁只是避免重复生成密钥的优化**；
        // 真正的裁决由第 3 步的**原子创建**完成 ——
        // 谁先原子地创建了密钥文件谁就是赢家，输的一方**读赢家的密钥**。
        // 这样无论锁处于什么状态，最终都收敛到同一套密钥。
        Path lock = dataDir.resolve(KEY_FILE + ".lock");
        boolean iOwnLock = false;
        try {
            Files.createFile(lock);
            iOwnLock = true;
        } catch (java.nio.file.FileAlreadyExistsException already) {
            // 别人可能正在生成 → 等他一会儿（纯优化：省一次无用的密钥生成）
            //
            // ⚠️ 等不到也**没关系** —— 下面第 3 步的原子创建会保证收敛。
            //    这正是「不依赖锁」的体现。
            for (int i = 0; i < 20; i++) {          // 最多等 2 秒
                try {
                    Thread.sleep(100);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
                TofuIdentity other = tryLoad(file);
                if (other != null) {
                    return other;
                }
            }
        } catch (IOException io) {
            // 锁不可用（只读目录等）→ 直接走原子创建路径，不阻断
        }

        try {
            // ---- 3. 生成新密钥 ----
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("Ed25519");
            KeyPair kp = kpg.generateKeyPair();

            String serverId = (fallbackServerId == null || fallbackServerId.isEmpty())
                ? "srv-" + shortHash(kp.getPublic().getEncoded())
                : fallbackServerId;

            TofuIdentity mine = new TofuIdentity(
                kp.getPrivate(), kp.getPublic(), serverId, true);

            // ★★★ 原子创建：**正确性的真正来源**
            //
            // 用 CREATE_NEW 语义写入：只有一个调用者能成功创建该文件。
            // 失败的一方（FileAlreadyExistsException）说明别人先写了，
            // 于是**读取赢家的密钥**并返回它 —— 收敛到同一套。
            //
            // 为什么这才是正确做法（而不是靠锁）：
            //   锁可能因崩溃留下陈旧/新鲜残留，导致所有等待者超时后
            //   各自生成密钥（我实测过：陈旧锁 4 并发 → 4 套密钥）。
            //   而「原子创建」由文件系统保证只有一个赢家，
            //   **无论锁处于什么状态**都成立。
            boolean iWon = mine.persistCreateNew(file);

            if (iWon) {
                return mine;                       // 我是赢家
            }

            // ★★★ 我输了 → **轮询等待**赢家把内容写完，再读它。
            //
            // ## 为什么不能「立刻读一次，读不到就自己写」
            //
            // 这是我实测踩到的第二个坑（第一版就是这么写的）：
            //   CREATE_NEW 成功 ≠ 内容已写完 —— 文件先被创建，内容随后写入。
            //   输家在这一瞬间去读，会读到**空文件或半截内容** →
            //   tryLoad 返回 null → 输家走「兜底」用自己的密钥 REPLACE_EXISTING
            //   **把赢家的密钥覆盖掉** → 最终 4 个线程 4 套密钥（实测复现）。
            //
            //   即：输家的「兜底写入」把正确的收敛机制破坏了。
            //
            // 正确做法：输家**必须耐心等待**赢家写完。只有确认赢家
            // 真的没能写出可用内容（例如它写完前崩了），才允许自己写。
            for (int i = 0; i < 50; i++) {          // 最多等 5 秒
                TofuIdentity winner = tryLoad(file);
                if (winner != null) {
                    return winner;                 // ★ 收敛到赢家的密钥
                }
                try {
                    Thread.sleep(100);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }

            // 等满 5 秒仍读不到 → 赢家很可能在写完前崩了（留下空/坏文件）。
            // 此时才用自己的密钥兜底（覆盖坏文件），保证本次运行有身份可用。
            try {
                mine.persist(file);
            } catch (IOException e) {
                // 由调用方记录（本类不依赖 LogSink，保持可独立测试）
            }
            return mine;
        } catch (Exception e) {
            // Ed25519 不可用（JDK 过旧等）→ 返回 null，调用方降级
            return null;
        } finally {
            // 释放锁：只释放自己创建的（避免误删别人的锁）
            if (iOwnLock) {
                try {
                    Files.deleteIfExists(lock);
                } catch (IOException ignored) {
                    // 尽力而为
                }
            }
        }
    }

    /** 尝试从文件恢复；不存在或损坏时返回 null。 */
    private static TofuIdentity tryLoad(Path file) {
        try {
            if (!Files.isRegularFile(file)) {
                return null;
            }
            String json = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);

            String privB64 = extract(json, "privateKeyPkcs8");
            String pubB64 = extract(json, "publicKeySpki");
            String serverId = extract(json, "serverId");
            if (privB64 == null || pubB64 == null) {
                return null;
            }

            KeyFactory kf = KeyFactory.getInstance("Ed25519");
            PrivateKey priv = kf.generatePrivate(
                new PKCS8EncodedKeySpec(Base64.getDecoder().decode(privB64)));
            PublicKey pub = kf.generatePublic(
                new X509EncodedKeySpec(Base64.getDecoder().decode(pubB64)));

            return new TofuIdentity(priv, pub,
                serverId == null ? "" : serverId, false);
        } catch (Exception e) {
            // 文件损坏 → 当作不存在，重新生成（不抛异常：插件不能因密钥文件损坏而挂）
            return null;
        }
    }

    /**
     * ★ 原子地「创建新文件」写入身份。
     *
     * <p>这是**并发正确性的真正来源**（锁只是优化）：
     * 文件系统保证只有一个调用者能创建成功，输的一方会拿到
     * {@code FileAlreadyExistsException} 并去读赢家的密钥。
     *
     * <p>与 {@link #persist} 的区别：
     * <ul>
     *   <li>{@code persist} —— REPLACE_EXISTING，会**覆盖**已有文件</li>
     *   <li>{@code persistCreateNew} —— CREATE_NEW，已存在则**失败**</li>
     * </ul>
     * 并发路径必须用后者；覆盖语义会让后写者把先写者的身份挤掉。
     *
     * @return true = 我是赢家（文件由我创建）；false = 别人先创建了
     */
    private boolean persistCreateNew(Path file) {
        String json = renderJson();
        try {
            // CREATE_NEW：原子，已存在则抛 FileAlreadyExistsException
            Files.write(file, json.getBytes(StandardCharsets.UTF_8),
                java.nio.file.StandardOpenOption.CREATE_NEW,
                java.nio.file.StandardOpenOption.WRITE);
            restrictPermissions(file);
            return true;
        } catch (java.nio.file.FileAlreadyExistsException lost) {
            return false;                 // 别人先创建 → 调用方去读它
        } catch (IOException e) {
            // 其他 IO 错误（只读目录等）：退化为「尽力写入」，
            // 让本次运行至少有一个可用身份（可能不持久）
            try {
                persist(file);
                return true;
            } catch (IOException ignored) {
                // 完全写不进去 → 本次运行用内存里的身份（重启会换）
                return true;
            }
        }
    }

    /** 渲染身份 JSON（persist 与 persistCreateNew 共用，避免两处格式漂移）。 */
    private String renderJson() {
        return "{\n"
            + "  \"_comment\": \"TOFU 身份。删除此文件会让本服务器被识别为新服务器。\",\n"
            + "  \"serverId\": \"" + serverId + "\",\n"
            + "  \"publicKeySpki\": \"" + Base64.getEncoder().encodeToString(publicKey.getEncoded()) + "\",\n"
            + "  \"privateKeyPkcs8\": \"" + Base64.getEncoder().encodeToString(privateKey.getEncoded()) + "\",\n"
            + "  \"algorithm\": \"Ed25519\"\n"
            + "}\n";
    }

    /** 写入磁盘。原子替换（先写临时文件再 move），避免半截文件。 */
    private void persist(Path file) throws IOException {
        String json = renderJson();

        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.write(tmp, json.getBytes(StandardCharsets.UTF_8));
        try {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicFailed) {
            // 某些文件系统不支持 ATOMIC_MOVE → 退化为普通 move
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
        restrictPermissions(file);
    }

    /**
     * 收紧私钥文件权限（仅属主可读写）。
     *
     * <p>⚠️ <b>尽力而为</b>：POSIX 权限在 Windows 上无效，而本插件
     * 在两代 HPS 上都跑（Windows 服主很多）。因此这里失败**不报错**，
     * 只在文档里说明「Windows 上需自行确保目录权限」。
     */
    private static void restrictPermissions(Path file) {
        try {
            java.io.File f = file.toFile();
            f.setReadable(false, false);
            f.setReadable(true, true);
            f.setWritable(false, false);
            f.setWritable(true, true);
        } catch (Throwable ignored) {
            // 尽力而为
        }
    }

    // ------------------------------------------------------------------
    // 签名
    // ------------------------------------------------------------------

    /**
     * 用私钥签名。
     *
     * <p>签名内容与现有 HMAC 方案**保持一致**：{@code "<timestamp>.<body>"}。
     * 这样服务端可以用同一套「时间戳 + 消息」结构，只是换一种校验算法。
     *
     * @return Base64 签名；失败返回 {@code null}
     */
    public String sign(long timestamp, String body) {
        try {
            Signature s = Signature.getInstance("Ed25519");
            s.initSign(privateKey);
            s.update((timestamp + "." + body).getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(s.sign());
        } catch (Exception e) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // 取值
    // ------------------------------------------------------------------

    /** 公钥（SPKI DER 的 Base64）—— 随上报请求发送，网站用它做 TOFU 注册。 */
    public String publicKeyBase64() {
        return Base64.getEncoder().encodeToString(publicKey.getEncoded());
    }

    /** 服务器标识。 */
    public String serverId() {
        return serverId;
    }

    /** 本次是否新建了密钥（用于日志区分「首次接入」与「正常启动」）。 */
    public boolean isNewlyCreated() {
        return created;
    }

    /** 公钥指纹（前 16 hex），用于日志与人工核对 —— 不泄露私钥。 */
    public String fingerprint() {
        return shortHash(publicKey.getEncoded());
    }

    // ------------------------------------------------------------------

    /** 从极简 JSON 里取字符串字段（不引入 Gson 依赖，保持本类可独立测试）。 */
    private static String extract(String json, String key) {        String needle = "\"" + key + "\"";
        int i = json.indexOf(needle);
        if (i < 0) {
            return null;
        }
        int colon = json.indexOf(':', i + needle.length());
        if (colon < 0) {
            return null;
        }
        int q1 = json.indexOf('"', colon + 1);
        if (q1 < 0) {
            return null;
        }
        int q2 = json.indexOf('"', q1 + 1);
        if (q2 < 0) {
            return null;
        }
        return json.substring(q1 + 1, q2);
    }

    /** SHA-256 前 16 hex。 */
    private static String shortHash(byte[] data) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(data);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                sb.append(String.format("%02x", d[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            return "unknown";
        }
    }
}
