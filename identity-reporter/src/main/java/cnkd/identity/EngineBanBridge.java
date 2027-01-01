package cnkd.identity;

import net.rwhps.server.data.global.Data;
import net.rwhps.server.game.manage.HeadlessModuleManage;
import net.rwhps.server.game.manage.PlayerManage;
import net.rwhps.server.game.room.ServerRoom;
import net.rwhps.server.net.Administration;
import net.rwhps.server.struct.list.Seq;
/*
  ★★★ R13-2 (P2-3)：**移除了 `import net.rwhps.server.util.IpUtils;`**

  ## 为什么（消除 1 个内部依赖）
  ```
  `IpUtils` 是引擎**内部类**，不在 V2 API 兼容承诺内
    ⇒ 引擎改签名 ⇒ 插件编译失败或运行时崩
  ⇒ 改用自实现的 `cnkd.identity.Ip24`（同包，无需 import）
    ⇒ ★ 插件引擎依赖从 30 → 29（详见 scripts/verify-plugin-buildinfo.mts）
  ```

  ## ★ 为什么自实现是**安全的**（逐字节等价已验证）
  ```
  用**引擎自己的 IpUtils** 跑了 22 个输入（14 任务指定 + 8 我补充的边界），
  与本类逐一比对：
    · 21 个**逐字节相同**
    · 1 个（IPv6 "::1"）**有意不同** —— 引擎返回 "[IPV6]-0@0"，
      但其语义**无文档可依** ⇒ 本类拒绝（抛异常）⇒ 保守跳过
  ⇒ 证据: `.local/opt-compat/equivalence.json`
  ```

  ## ⚠️ 已知取舍（如实声明）
  ```
  ① 异常**类型**不同（引擎 VariableException / 本类 IllegalArgumentException）
     ⇒ 调用方 `catch (Throwable)` ⇒ **行为等价**
  ② IPv6 输入本类抛异常（引擎返回编码）
     ⇒ 该段被跳过 ⇒ **保守方向**（不写错值），且可被「转换失败计数」发现
  ```
*/

import java.util.HashSet;
import java.util.Set;

/**
 * 真实引擎适配：把 {@link BanEngine} 与 {@link IdleGate} 接到服务端引擎上。
 *
 * <p>本类是<b>唯一</b>直接依赖引擎封禁相关类型的插件代码。把引擎耦合收在这一处，
 * 是为了让 {@link BanListSync} 的「闲时判定 / 容量红线 / 解封同步」逻辑
 * 可以在没有服务端运行时的单元测试里被完整驱动（用假实现）。
 *
 * <h2>引擎 API 路径（javap 实证）</h2>
 * <pre>
 *   Data.core.getAdmin()                  → Administration（引擎自身 RelayAdminApiSupport 的用法）
 *   Administration.getBannedIPs()         → Seq&lt;String&gt;（返回【本体】，非防御性拷贝）
 *   Administration.bannedIP24             → public final 字段
 *   HeadlessModuleManage.INSTANCE.getHps().getRoom()  → ServerRoom
 *   ServerRoom.isStartGame() / getPlayerManage()
 *   PlayerManage.countConnectedHumanPlayers()
 * </pre>
 *
 * <p><b>为什么用 bulk</b>：见 {@link BanEngine#banIpBulk} 的说明 ——
 * 逐条 {@code banIp} 既 O(n²) 又可能触发逐条落盘。
 */
public class EngineBanBridge implements BanEngine, IdleGate {

    private final LogSink log;
    // Only records inserted by this process may be removed from the runtime list.
    private final Set<String> insertedExact = new HashSet<>();
    private final Set<String> insertedSegments = new HashSet<>();

    public EngineBanBridge(LogSink log) {
        this.log = log;
    }

    @Override
    public Set<String> missingManaged(Set<String> expected) {
        Administration admin = admin();
        if (admin == null) throw new IllegalStateException("引擎未就绪");
        return BanEngine.findMissing(expected, admin.getBannedIPs(), admin.bannedIP24,
            insertedExact, insertedSegments, EngineBanBridge::toEngineSegment);
    }

    /**
     * 取引擎的 {@code Administration}；引擎未就绪时返回 {@code null}。
     *
     * <h2>★ 为什么是 {@code protected} 而不是 {@code private}（可测性接缝）</h2>
     *
     * 这个方法返回 {@code null} 的分支是 **S-1 缺陷的核心**
     * （「引擎未就绪 → 静默 return → 调用方以为成功」）。
     * 但它在单测里**无法自然触发** —— 实测发现：
     *
     * <pre>
     *   测试 JVM 里 Data.core.getAdmin() 返回一个**可用的** Administration
     *   （Data.core = net.rwhps.server.core.Application，
     *    getBannedIPs() 返回可写 Seq）
     *   且 Data.core 是 public static final，**无法置空**
     * </pre>
     *
     * ⇒ 若保持 {@code private}，该分支**永远测不到** ——
     * 这正是变异测试发现的缺口：把「未就绪 → 返回空集」改成
     * 「未就绪 → 返回入参（假装成功）」，所有断言**照常通过**。
     *
     * <p>把方法放开到 {@code protected} 并允许子类覆写，
     * 单测就能构造一个「引擎永远未就绪」的桥，从而**真正验证该分支**。
     * 这是**最小**的接缝：不引入新接口、不改调用方、不影响生产行为。
     *
     * <p>⚠️ 类也因此从 {@code final} 改为非 final —— 仅为允许测试子类。
     * 生产代码仍只使用本类自身。
     */
    protected Administration admin() {
        try {
            return Data.core == null ? null : Data.core.getAdmin();
        } catch (Throwable t) {
            // 引擎未就绪（插件加载早期）一律当作「无引擎」，绝不抛出
            return null;
        }
    }

    // ------------------------------------------------------------------
    // BanEngine
    // ------------------------------------------------------------------

    /**
     * 引擎侧是否已封禁。
     *
     * <p><b>性能红线：这是 O(n) 的。</b>内部两次 {@code Seq.contains}，
     * 而 {@code Seq} 背后是无哈希索引的 {@code ObjectArrayList}。
     * 实测 1 万条约 30 µs、10 万条约 758 µs。
     *
     * <p><b>绝不可</b>在进服回调或任何热路径上调用 ——
     * 热路径请用 {@link BanListSync#isBanned}（O(1)）。
     * 本方法仅用于诊断 / 校验。
     */
    @Override
    public boolean isBanned(String ip, String ip24) {
        Administration admin = admin();
        if (admin == null) {
            return false;
        }
        return admin.isIpBanned(ip == null ? "" : ip, ip24 == null ? "" : ip24);
    }

    @Override
    public boolean banIp(String ip) {
        Administration admin = admin();
        return admin != null && banIpBulk(java.util.Collections.singleton(ip)).contains(ip);
    }

    @Override
    public boolean unbanIp(String ip) {
        Administration admin = admin();
        return admin != null && release(admin.getBannedIPs(), insertedExact, ip, false);
    }

    @Override
    public boolean banIp24(String ip24) {
        Administration admin = admin();
        if (admin == null) {
            return false;
        }
        // ⚠️ 必须转成引擎原生格式 —— 见 toEngineSegments 的说明
        String native24 = toEngineSegment(ip24);
        return native24 != null && banIp24Bulk(java.util.Collections.singleton(ip24)).contains(ip24);
    }

    @Override
    public boolean unbanIp24(String ip24) {
        Administration admin = admin();
        if (admin == null) {
            return false;
        }
        // 解封同样要用原生格式，否则删不掉（列表里存的是 [IPV4]-<long>）
        String native24 = toEngineSegment(ip24);
        return native24 != null && release(admin.bannedIP24, insertedSegments, native24, true);
    }

    private boolean release(Seq<String> target, Set<String> owned, String key, boolean segment) {
        if (!owned.contains(key)) return true;
        try {
            // A local decision can be made *after* the plugin inserted the address.
            var persistent = Data.INSTANCE.getConfigPersistentAccess();
            if (!(segment ? persistent.getBannedIP24() : persistent.getBannedIPs()).contains(key))
                target.remove(key);
            owned.remove(key);
            return true;
        } catch (LinkageError | RuntimeException unavailable) {
            // Older hosts lack ownership information. Never delete an ambiguous local decision.
            return false;
        }
    }

    private void insertMissing(Seq<String> target, Set<String> owned, Set<String> wanted) {
        Set<String> missing = new HashSet<>(wanted);
        for (String existing : target) missing.remove(existing);
        target.addAll(missing);
        owned.addAll(missing);
    }

    /**
     * 批量封禁精确 IP。
     *
     * <p>直接对 {@code getBannedIPs()} 返回的 <b>Seq 本体</b>调 {@code addAll}。
     * 字节码已证实该 getter 是 {@code getfield + areturn}，<b>无拷贝</b>，
     * 因此写入立即影响引擎的建连判定。
     *
     * <p>{@code BaseSeq.addAll} 是 O(m)；{@code BaseSeq.removeAll} 内部先
     * {@code CollectionsKt.toSet(elements)} 再 {@code List.removeAll}，
     * 也是 O(n+m) 而非 O(n×m)（已实测：每元素耗时随规模下降，215→48ns）。
     *
     * <h2>★★ S-1 修复：返回「真正写入的条目」</h2>
     *
     * 修复前是 {@code void} + {@code admin == null → return} ——
     * 引擎未就绪时**调用方完全无感**，于是把没写进去的条目记入
     * {@code BanListSync.managed}，**该批封禁永不重试**
     * （平台显示已同步、{@code isBanned} 返回 true、日志正常，两侧都无报错）。
     *
     * <p>现在：**写不进去就返回空集** ⇒ 调用方不记入 managed ⇒ 下轮自动重试。
     */
    @Override
    public Set<String> banIpBulk(Set<String> ips) {
        if (ips == null || ips.isEmpty()) {
            return java.util.Collections.emptySet();
        }
        Administration admin = admin();
        if (admin == null) {
            // ★ 引擎未就绪：**明确返回空集**（不是静默 void return）
            //   调用方据此不记入 managed，下一轮会重试。
            log.warn("引擎未就绪，批量封禁 " + ips.size() + " 条精确 IP **未写入**"
                + "（不计入 managed，下轮将重试）");
            return java.util.Collections.emptySet();
        }
        Seq<String> target = admin.getBannedIPs();
        if (target == null) {
            log.warn("引擎封禁列表不可用（getBannedIPs 返回 null），"
                + "批量封禁 " + ips.size() + " 条精确 IP **未写入**（下轮重试）");
            return java.util.Collections.emptySet();
        }
        insertMissing(target, insertedExact, ips);
        // 写入成功 → 返回全部入参（引擎的 addAll 不会部分失败）
        return new HashSet<>(ips);
    }

    /**
     * 批量封禁 /24 段。
     *
     * <h2>★★ S-1 修复：返回「真正写入的段」，并暴露转换失败</h2>
     *
     * 修复前有两个静默失败叠加：
     * <ol>
     *   <li>{@code admin == null → return}（void，调用方无感）</li>
     *   <li>{@code toEngineSegments} 把 {@code ipToLong24} **转换失败的段静默丢弃**
     *       —— 那些段既没写进引擎，又被调用方当成「已同步」记入 managed</li>
     * </ol>
     * 两者都会让段封禁**永久不生效且无重试**。
     *
     * <p>现在返回**转换成功且真正写入**的段（平台格式），
     * 转换失败的**不返回** ⇒ 调用方下轮重试 ⇒ 不再静默丢失。
     */
    @Override
    public Set<String> banIp24Bulk(Set<String> segments) {
        if (segments == null || segments.isEmpty()) {
            return java.util.Collections.emptySet();
        }
        Administration admin = admin();
        if (admin == null) {
            log.warn("引擎未就绪，批量封禁 " + segments.size() + " 个 /24 段 **未写入**"
                + "（不计入 managed，下轮将重试）");
            return java.util.Collections.emptySet();
        }
        // bannedIP24 是 public final 字段，无需 getter
        Seq<String> target = admin.bannedIP24;
        if (target == null) {
            log.warn("引擎 /24 封禁列表不可用（bannedIP24 为 null），"
                + "批量封禁 " + segments.size() + " 个段 **未写入**（下轮重试）");
            return java.util.Collections.emptySet();
        }

        // ★ 逐段转换，记录**哪些段成功转换** —— 转换失败的不能算「已写入」
        Set<String> convertedNative = new HashSet<>(segments.size());
        Set<String> written = new HashSet<>(segments.size());
        Set<String> failed = new HashSet<>();
        for (String seg : segments) {
            String native24 = toEngineSegment(seg);
            if (native24 == null) {
                failed.add(seg);
                continue;
            }
            convertedNative.add(native24);
            written.add(seg);            // ★ 返回**平台格式**（managed 存的是平台格式）
        }

        if (!convertedNative.isEmpty()) {
            insertMissing(target, insertedSegments, convertedNative);
        }
        if (!failed.isEmpty()) {
            // ★ 必须告警：这些段**没有**写进引擎，且不会被记入 managed（下轮重试）。
            //   若某个段永远转不了，运维会持续看到这条告警 —— 那是**期望行为**，
            //   总好过静默丢弃。
            log.warn("有 " + failed.size() + " 个 /24 段**无法转换为引擎格式**，"
                + "未写入引擎、不计入 managed（下轮将重试）：" + failed);
        }
        return written;
    }

    /**
     * 把平台的 {@code x.y.z.0} 段转换成<b>引擎原生格式</b>。
     *
     * <h2>★ 为什么必须转换（这是一个真实的、静默的安全漏洞）</h2>
     *
     * 引擎的 {@code bannedIP24} 列表里存<b>不是</b>点分十进制，而是
     * {@code [IPV4]-<long>} 形式：
     *
     * <pre>
     * IpUtils.ipToLong24("203.0.113.55", false) == "[IPV4]-3405803776"
     * </pre>
     *
     * 依据（均已实测确认）：
     * <ul>
     *   <li>{@code ConnectionAgreement} 构造时用
     *       {@code IpUtils.ipToLong24(ip, false)} 生成 {@code ipLong24}</li>
     *   <li>{@code Administration.isIpBanned(ip, ip24)} 的实现是
     *       {@code bannedIPs.contains(ip) || (ip24.length() > 0 &&
     *       bannedIP24.contains(ip24))} —— <b>精确字符串比较</b></li>
     *   <li>引擎自身封段走 {@code banIp24(getIpLong24())}，即同一格式</li>
     * </ul>
     *
     * <p>而平台下发的 {@code segment} 是 {@code 198.51.100.0}（点分十进制）。
     * 直接写入会让 {@code contains()} <b>永远返回 false</b> ——
     * <b>/24 段封禁 100% 不生效，且完全静默</b>：平台显示「已同步 N 条」、
     * 插件状态行显示「引擎 0+N」，运维无从察觉，被判定应整段封禁的 IP
     * 可以正常进服。
     *
     * <p><b>为什么用 {@code IpUtils.ipToLong24} 而不是自己拼字符串</b>：
     * 格式（前缀、long 的位数、IPv6 分支）是引擎的实现细节，
     * 自己拼接会在引擎改格式时静默失效 —— 那正是这个 bug 的成因。
     * 调用引擎自己的转换函数，格式永远一致。
     *
     * <p>⚠️ {@code BanListSync.managed} 必须继续保存<b>平台格式</b>
     * （否则 diff 基准漂移，每轮都会重复推送），因此转换只发生在
     * 写入引擎的这一层。
     */
    private static Set<String> toEngineSegments(Set<String> segments) {
        Set<String> converted = new HashSet<>(segments.size());
        for (String seg : segments) {
            String native24 = toEngineSegment(seg);
            if (native24 != null) {
                converted.add(native24);
            }
        }
        return converted;
    }

    /**
     * 单个段的转换。无法转换时返回 {@code null}（调用方跳过）。
     *
     * <p>已有 {@code [IPV4]-} 前缀的输入**原样返回** —— 让本方法幂等，
     * 避免「平台将来改下发原生格式」时被二次包装成
     * {@code [IPV4]-[IPV4]-...}。
     */
    private static String toEngineSegment(String segment) {
        if (segment == null || segment.isBlank()) {
            return null;
        }
        String s = segment.trim();
        if (s.regionMatches(true, 0, "[IPV4]-", 0, 7)
            || s.regionMatches(true, 0, "[IPV6]-", 0, 7)) {
            return s;
        }
        try {
            /*
              ★★★ R13-2 (P2-3)：从 `IpUtils.ipToLong24(s, false)` 改为自实现。

              ## 为什么改
              ```
              `IpUtils` 是引擎内部类 ⇒ 不在兼容承诺内 ⇒ 引擎改签名会崩
              ⇒ 自实现 `Ip24`（逐字节等价已验证 21/22，第 22 个是 IPv6 有意拒绝）
              ```

              ## ★ 为什么调用形式**完全不变**（仍是 `(s, false)`）
              ```
              `Ip24` 刻意保留了**同名同参**的 2 参重载：
                Ip24.ipToLong24(String, boolean)
              ⇒ 这样本处只需把 `IpUtils.` 换成 `Ip24.`，
                **不必重排参数或改控制流** ⇒ 改动面最小 ⇒ 出错概率最低
              ⇒ 且 `Ip24` 的 `true` 分支显式抛 UnsupportedOperationException
                （插件只用 false，未实现的分支不猜测）
              ```
            */
            String native24 = Ip24.ipToLong24(s, false);
            return (native24 == null || native24.isEmpty()) ? null : native24;
        } catch (Throwable t) {
            // 引擎转换失败（非法输入）→ 跳过该段，不影响其余段
            return null;
        }
    }

    @Override
    public int exactCount() {
        Administration admin = admin();
        if (admin == null) {
            return 0;
        }
        Seq<String> s = admin.getBannedIPs();
        return s == null ? 0 : s.size();
    }

    @Override
    public int segmentCount() {
        Administration admin = admin();
        if (admin == null) {
            return 0;
        }
        Seq<String> s = admin.bannedIP24;
        return s == null ? 0 : s.size();
    }

    // ------------------------------------------------------------------
    // IdleGate
    // ------------------------------------------------------------------

    /**
     * 闲时判定：<b>非对局中</b>且<b>无真人位于战役室</b>。
     *
     * <p>用的是引擎自己在用的两个现成 API，不新增任何服务端调用：
     * <pre>
     *   !room.isStartGame() && playerManage.countConnectedHumanPlayers() == 0
     * </pre>
     *
     * <p><b>保守失败</b>：引擎未就绪、或任一 API 抛异常时一律返回
     * {@code false}（视为「不闲」）。宁可不加载，也不能在玩家在场时
     * 去做网络拉取 —— 这是用户的硬性要求。
     */
    @Override
    public boolean isIdle() {
        try {
            if (!HeadlessModuleManage.INSTANCE.initHPS()) {
                return false;   // 引擎未就绪 → 保守当作不闲
            }
            ServerRoom room = HeadlessModuleManage.INSTANCE.getHps().getRoom();
            if (room == null) {
                return false;
            }
            if (room.isStartGame()) {
                return false;   // ★ 对局中 → 绝不加载
            }
            PlayerManage pm = room.getPlayerManage();
            if (pm == null) {
                return false;
            }
            // ★ 有真人位于战役室 → 绝不加载
            return pm.countConnectedHumanPlayers() == 0;
        } catch (Throwable t) {
            return false;   // 判定失败 → 保守当作不闲
        }
    }
}
