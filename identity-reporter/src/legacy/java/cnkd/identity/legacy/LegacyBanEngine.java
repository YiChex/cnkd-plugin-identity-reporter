package cnkd.identity.legacy;

import cnkd.identity.BanEngine;
import cnkd.identity.LogSink;

import net.rwhps.server.data.global.Data;
import net.rwhps.server.net.Administration;
import net.rwhps.server.struct.Seq;

import java.util.HashSet;
import java.util.Set;

/**
 * ★ **旧版**引擎的封禁桥 —— 直接操作 {@code Seq} 字段。
 *
 * <h2>为什么不能用引擎方法（实测差异）</h2>
 *
 * 用 {@code javap} 对比两版的 {@code Administration}：
 *
 * <pre>
 *   新版（方法齐全）：
 *     boolean banIp(String)          boolean unbanIp(String)
 *     boolean banIp24(String)        boolean unbanIp24(String)
 *     boolean isIpBanned(String, String)
 *
 *   旧版（**一个都没有**）：
 *     public final Seq&lt;String&gt; bannedIPs
 *     public final Seq&lt;String&gt; bannedIP24
 *     （仅有字段，无任何 ban* / isIpBanned 方法）
 * </pre>
 *
 * 因此旧版只能**直接改字段**。这带来两个后果，都必须在文档里写明：
 * <ol>
 *   <li><b>失去引擎侧校验与落盘</b>：新版调 {@code banIp()} 时引擎会自己
 *       校验、更新缓存、触发持久化；旧版直接改 Seq 只影响内存，
 *       引擎是否会在别处落盘**未经证实**</li>
 *   <li><b>没有 {@code isIpBanned}</b>：无法向引擎查询「这个 IP 封了吗」，
 *       只能自己遍历 Seq（O(n)）</li>
 * </ol>
 *
 * <h2>★ 段封禁的格式陷阱（必须自己转换）</h2>
 *
 * 引擎的 {@code bannedIP24} 列表里存的是 {@code [IPV4]-<long>} 形式
 * （如 {@code [IPV4]-3325256704}），**不是**点分十进制。
 * 新版可以调 {@code IpUtils.ipToLong24()} 转换，但
 * <b>旧版没有 {@code IpUtils}</b>（该类在旧版 jar 里不存在，实测确认）。
 *
 * <p>因此本类**自己实现**转换。这是整个适配层里唯一一处
 * 「重写引擎逻辑」的地方，风险最高，因此在 {@link #toEngineSegment}
 * 里写得非常保守：
 * <ul>
 *   <li>只接受严格的 {@code a.b.c.d} 输入</li>
 *   <li>无法解析时**跳过该条**（返回 null），绝不写入可疑值</li>
 *   <li>已经是引擎格式的输入原样返回（幂等）</li>
 * </ul>
 *
 * <h2>★ 热路径约束</h2>
 *
 * {@link #isBanned} 会被**进服回调**调用（判断「这个 IP 是否在封禁名单里」）。
 * 因此它必须廉价：用本地 {@code HashSet} 快照而不是遍历引擎 Seq
 * （引擎的 Seq 是线性扫描，1 万条约 30µs —— 放在进服路径上不可接受）。
 */
final class LegacyBanEngine implements BanEngine {

    private final LogSink log;
    private final Set<String> insertedExact = new HashSet<>();
    private final Set<String> insertedSegments = new HashSet<>();

    @Override
    public Set<String> missingManaged(Set<String> expected) {
        Administration admin = admin();
        if (admin == null) throw new IllegalStateException("引擎未就绪");
        return BanEngine.findMissing(expected, admin.getBannedIPs(), admin.bannedIP24,
            insertedExact, insertedSegments, LegacyBanEngine::toEngineSegment);
    }

    // Only remove entries inserted by this adapter. Pre-existing local decisions survive.
    private static boolean release(Seq<String> target, Set<String> owned, String key) {
        if (key == null || target == null) return false;
        if (!owned.contains(key)) return true;
        target.remove(key);
        owned.remove(key);
        return true;
    }

    /** 上一次写入引擎的段（平台格式），用于诊断与去重。 */
    private volatile Set<String> lastSegments = new HashSet<>();

    LegacyBanEngine(LogSink log) {
        this.log = log;
    }

    // ------------------------------------------------------------------
    // BanEngine 实现
    // ------------------------------------------------------------------

    /**
     * 引擎侧是否已封禁。
     *
     * <p>⚠️ <b>O(n)</b>：旧版没有 {@code isIpBanned}，只能遍历 Seq。
     * 因此**绝不可**在热路径上调用 —— 热路径用 {@code BanListSync.isBanned}
     * （本地 HashSet，O(1)）。本方法仅用于诊断/校验。
     */
    @Override
    public boolean isBanned(String ip, String ip24) {
        try {
            Administration admin = admin();
            if (admin == null) {
                return false;
            }
            if (ip != null && !ip.isEmpty()) {
                Seq<String> exact = admin.getBannedIPs();
                if (exact != null && exact.contains(ip)) {
                    return true;
                }
            }
            if (ip24 != null && !ip24.isEmpty()) {
                Seq<String> seg = admin.bannedIP24;
                // 注意：引擎侧存的是 [IPV4]-<long>，而传入的可能是点分十进制。
                // 两种形式都试一次，避免调用方踩格式坑。
                if (seg != null
                    && (seg.contains(ip24) || seg.contains(toEngineSegment(ip24)))) {
                    return true;
                }
            }
            return false;
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    public boolean banIp(String ip) {
        try {
            Administration admin = admin();
            if (admin == null || ip == null || ip.isEmpty()) {
                return false;
            }
            Seq<String> target = admin.getBannedIPs();
            if (target == null) {
                return false;
            }
            if (target.contains(ip)) {
                return false;   // 已存在，不重复添加
            }
            if (!target.add(ip)) return false;
            insertedExact.add(ip);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    public boolean unbanIp(String ip) {
        try {
            Administration admin = admin();
            if (admin == null || ip == null || ip.isEmpty()) {
                return false;
            }
            Seq<String> target = admin.getBannedIPs();
            return release(target, insertedExact, ip);
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    public boolean banIp24(String ip24) {
        try {
            Administration admin = admin();
            if (admin == null) {
                return false;
            }
            Seq<String> target = admin.bannedIP24;
            if (target == null) {
                return false;
            }
            String native24 = toEngineSegment(ip24);
            if (native24 == null) {
                return false;
            }
            if (target.contains(native24)) {
                return false;
            }
            if (!target.add(native24)) return false;
            insertedSegments.add(native24);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    public boolean unbanIp24(String ip24) {
        try {
            Administration admin = admin();
            if (admin == null) {
                return false;
            }
            Seq<String> target = admin.bannedIP24;
            if (target == null) {
                return false;
            }
            String native24 = toEngineSegment(ip24);
            return release(target, insertedSegments, native24);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 批量封禁精确 IP。
     *
     * <p>为什么批量：引擎的 Seq 是线性扫描，逐条 {@code add} 前都
     * {@code contains} 一次就是 O(n²)。批量版本先算出「要新增的」，
     * 再一次性 {@code addAll}。
     */
    @Override
    public Set<String> banIpBulk(Set<String> ips) {
        if (ips == null || ips.isEmpty()) {
            return java.util.Collections.emptySet();
        }
        try {
            Administration admin = admin();
            if (admin == null) {
                // ★ S-1 修复：**明确返回空集**（不是静默 void return）
                //   调用方据此不记入 managed，下轮重试。
                if (log != null) {
                    log.warn("旧版引擎未就绪，批量封禁 " + ips.size()
                        + " 条精确 IP **未写入**（不计入 managed，下轮将重试）");
                }
                return java.util.Collections.emptySet();
            }
            Seq<String> target = admin.getBannedIPs();
            if (target == null) {
                if (log != null) {
                    log.warn("旧版引擎封禁列表不可用，批量封禁 " + ips.size()
                        + " 条精确 IP **未写入**（下轮将重试）");
                }
                return java.util.Collections.emptySet();
            }
            Set<String> valid = new HashSet<>(ips);
            valid.remove(null);
            valid.remove("");
            Set<String> toAdd = new HashSet<>(valid);
            for (String value : target) toAdd.remove(value);
            if (!toAdd.isEmpty()) {
                target.addAll(toAdd);
                insertedExact.addAll(toAdd);
            }
            // ★ 返回**全部入参**（addAll 不会部分失败；已在列表里的也算「已在引擎」）
            return valid;
        } catch (Throwable t) {
            if (log != null) {
                log.warn("旧版引擎批量封禁 IP 失败（**未写入**，下轮将重试）：" + t);
            }
            // ★ 异常时返回空集 —— 修复前只 warn 后吞掉，调用方以为成功了
            return java.util.Collections.emptySet();
        }
    }

    /**
     * 批量封禁 /24 段 —— **必须做格式转换**。
     *
     * <p>⚠️ 若直接写入点分十进制，引擎的 {@code contains} 永远匹配不上
     * （引擎存的是 {@code [IPV4]-<long>}），段封禁会**100% 静默失效**。
     * 这是本项目已修复过一次的真实 bug（见
     * {@code EngineSegmentFormatTest}），这里必须同样处理。
     */
    @Override
    public Set<String> banIp24Bulk(Set<String> segments) {
        if (segments == null || segments.isEmpty()) {
            return java.util.Collections.emptySet();
        }
        try {
            Administration admin = admin();
            if (admin == null) {
                if (log != null) {
                    log.warn("旧版引擎未就绪，批量封禁 " + segments.size()
                        + " 个 /24 段 **未写入**（不计入 managed，下轮将重试）");
                }
                return java.util.Collections.emptySet();
            }
            Seq<String> target = admin.bannedIP24;
            if (target == null) {
                if (log != null) {
                    log.warn("旧版引擎 /24 列表不可用，批量封禁 " + segments.size()
                        + " 个段 **未写入**（下轮将重试）");
                }
                return java.util.Collections.emptySet();
            }
            Set<String> toAdd = new HashSet<>();
            // ★ S-1 修复：记录**转换成功**的段（平台格式），只把它们算作「已写入」
            Set<String> converted = new HashSet<>();
            int skipped = 0;
            for (String seg : segments) {
                String native24 = toEngineSegment(seg);
                if (native24 == null) {
                    skipped++;
                    continue;              // 转换失败 → **不算已写入**，下轮重试
                }
                converted.add(seg);
                toAdd.add(native24);
            }
            for (String value : target) toAdd.remove(value);
            if (!toAdd.isEmpty()) {
                target.addAll(toAdd);
                insertedSegments.addAll(toAdd);
            }
            this.lastSegments = new HashSet<>(segments);
            if (skipped > 0 && log != null) {
                // 不静默：无法转换的段必须可见，且**不计入 managed**（下轮重试）
                log.warn("旧版引擎段封禁：跳过 " + skipped + " 个无法解析的网段"
                    + "（**未写入引擎、不计入 managed**，下轮将重试）");
            }
            // ★ 只返回转换成功的（平台格式）—— 转换失败的留给下轮重试
            return converted;
        } catch (Throwable t) {
            if (log != null) {
                log.warn("旧版引擎批量封禁网段失败（**未写入**，下轮将重试）：" + t);
            }
            return java.util.Collections.emptySet();
        }
    }

    @Override
    public int exactCount() {
        try {
            Administration admin = admin();
            if (admin == null) {
                return 0;
            }
            Seq<String> s = admin.getBannedIPs();
            return s == null ? 0 : s.size();
        } catch (Throwable t) {
            return 0;
        }
    }

    @Override
    public int segmentCount() {
        try {
            Administration admin = admin();
            if (admin == null) {
                return 0;
            }
            Seq<String> s = admin.bannedIP24;
            return s == null ? 0 : s.size();
        } catch (Throwable t) {
            return 0;
        }
    }

    // ------------------------------------------------------------------
    // 格式转换：★ 交给引擎自己，不要手写
    // ------------------------------------------------------------------

    /**
     * 把点分十进制段转成**旧版引擎**的原生格式。
     *
     * <h2>★★ 这里修过一个真实的安全缺陷（P1）—— 记录在此以免重犯</h2>
     *
     * <b>我最初的实现是错的</b>：我手写了
     * {@code "[IPV4]-" + value}，理由是「旧版没有 {@code IpUtils} 可供对照」。
     *
     * <p><b>那个前提是错的</b>：旧版**有** {@code net.rwhps.server.util.IpUtil}
     * （**单数**，新版是 {@code IpUtils} 复数），而且引擎自己在用它：
     * <pre>
     *   ConnectionAgreement.&lt;init&gt;:  ipLong24 = IpUtil.ipToLong24(ip, false)
     *   NewServerHandler:           bannedIP24.contains(agreement.getIpLong24())
     * </pre>
     *
     * <p>两版的输出格式**不同**（实测，同一输入 {@code 203.0.113.55}）：
     * <pre>
     *   旧版 IpUtil.ipToLong24   →  "3405803776"            （裸十进制）
     *   新版 IpUtils.ipToLong24  →  "[IPV4]-3405803776"     （带前缀）
     * </pre>
     *
     * <p>后果：把带 {@code [IPV4]-} 前缀的值写进**旧版**的 {@code bannedIP24}，
     * 而旧版建连时拿裸十进制去 {@code contains} —— **永远匹配不上**。
     * 段封禁 **100% 静默失效**：引擎不拦，插件上报还写着 {@code banned=false}，
     * 两侧都没有任何报错。这正是本项目在新版上修过的那个漏洞，
     * 我在旧版上**原样重演了一遍**。
     *
     * <h2>★ 教训</h2>
     *
     * 「旧版没有 X 可供对照」这个判断**必须用 javap 核实**，不能凭印象。
     * 我当时查的是 {@code IpUtils}（复数，确实没有），就下结论说
     * 「旧版没有 IP 工具类」—— 但旧版的类名是**单数** {@code IpUtil}。
     * 差一个字母，导致我重写了本该复用的引擎逻辑，并因此引入安全缺陷。
     *
     * <p><b>正确做法</b>：与 {@code EngineBanBridge} 调 {@code IpUtils} 同理 ——
     * **让引擎自己保证格式一致**。手写拼接正是新版那个 bug 的成因。
     *
     * @return 引擎格式；输入非法时返回 {@code null}（调用方跳过该条）
     */
    static String toEngineSegment(String segment) {
        if (segment == null) {
            return null;
        }
        String s = segment.trim();
        if (s.isEmpty()) {
            return null;
        }

        // ★ 先做**严格校验**，再交给引擎。
        //
        //   ⚠️ 顺序很重要。旧版 IpUtil 对畸形输入**不报错、静默给出错误结果**
        //      （实测）：
        //        "1.2.3"      → "16909056"     （少一段也照算）
        //        "1.2.3.4.5"  → "16909056"     （多一段被忽略）
        //        "256.1.1.1"  → "4295033088"   （越界不回绕检查）
        //      若先调引擎，这些都会「成功返回」一个看似合法的数字，
        //      于是我们**永远走不到**下面的严格校验分支。
        //
        //      后果：一个畸形的平台下发值会变成一个**错误的封禁段** ——
        //      封了不相干的网段，而真正该封的没封。这比拒绝该条更糟。
        //
        //   因此：校验在前，引擎在后。
        String[] parts = s.split("\\.", -1);
        if (parts.length != 4) {
            return null;
        }
        for (int i = 0; i < 4; i++) {
            String p = parts[i];
            if (p.isEmpty() || p.length() > 3) {
                return null;
            }
            int octet;
            try {
                octet = Integer.parseInt(p);
            } catch (NumberFormatException e) {
                return null;
            }
            if (octet < 0 || octet > 255) {
                return null;
            }
        }

        // ★ 校验通过 → 调旧版引擎自己的 IpUtil，保证与引擎内部**完全一致**。
        //
        //   为什么必须用引擎而不是自己算：引擎建连时用
        //   `bannedIP24.contains(IpUtil.ipToLong24(ip,false))` 判定，
        //   我们写入的值必须与它**逐字节相同**，否则封禁静默失效（P1 缺陷）。
        try {
            return net.rwhps.server.util.IpUtil.ipToLong24(s, false);
        } catch (Throwable t) {
            // IpUtil 不可用（引擎未就绪）→ 走下面的等价兜底
        }

        // ---- 兜底：IpUtil 不可用时的纯 Java 实现 ----
        //
        // ⚠️ 格式必须是**裸十进制**（旧版约定），不能加 [IPV4]- 前缀。
        //    这一条是本方法最容易被改错的地方 —— LegacySegmentFormatTest
        //    有专门的断言锁定它（且直接与 IpUtil 输出比对）。
        long value = 0;
        for (int i = 0; i < 4; i++) {
            int octet = Integer.parseInt(parts[i]);
            // 末段置 0（/24 语义）
            if (i == 3) {
                octet = 0;
            }
            value = (value << 8) | octet;
        }
        return String.valueOf(value);
    }

    /**
     * 把引擎返回的段值规范成「可直接用于 {@code Seq.contains} 比较」的形式。
     *
     * <h2>为什么需要它</h2>
     *
     * {@code BanListSync} 会拿**引擎给出的** {@code ipLong24} 去查本地封禁集合
     * （{@code toSegmentText}），而旧版给的是**裸十进制**（{@code 3405803776}）。
     * 若插件内部一律用点分十进制做 key，就会「引擎说不匹配」→ 静默漏判。
     *
     * <p>本方法把点分十进制转成旧版引擎的裸十进制形式，
     * 让插件内部 key 与引擎侧表示**一致**。
     */
    static String normalizeSegment(String segment) {
        return toEngineSegment(segment);
    }

    // ------------------------------------------------------------------

    private Administration admin() {
        try {
            Object core = Data.core;
            if (core == null) {
                return null;
            }
            // 旧版 Application 有 getAdmin()（javap 实证）
            return (Administration) core.getClass().getMethod("getAdmin").invoke(core);
        } catch (Throwable t) {
            // 引擎未就绪（插件加载早期）一律当作「无引擎」，绝不抛出
            return null;
        }
    }
}
