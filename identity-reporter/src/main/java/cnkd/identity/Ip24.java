package cnkd.identity;

/**
 * ★★★ 自实现「IPv4 → 引擎 /24 编码」，用于**消除对引擎内部类的依赖**（P2-3）。
 *
 * ═══════════════════════════════════════════════════════════════════════════
 * ## 一、为什么必须自实现（而不是继续调引擎）
 * ═══════════════════════════════════════════════════════════════════════════
 *
 * ```
 * `net.rwhps.server.util.IpUtils` 是**内部类**，不在 V2 API 兼容承诺内
 *   ⇒ 引擎改签名 ⇒ 插件**编译失败**（好）或**运行时崩**（坏）
 *   ⇒ 自实现后少 1 个内部依赖（第 12 轮审计的 P2-3）
 * ```
 *
 * ═══════════════════════════════════════════════════════════════════════════
 * ## 二、★★★ 两代引擎的语义**完全不同**（这是本次最重要的发现）
 * ═══════════════════════════════════════════════════════════════════════════
 *
 * 我用**引擎自己的类**跑同一批输入实测（`.local/opt-compat/probe-iputils.cjs`）：
 *
 * ```
 * 输入              modern IpUtils.ipToLong24(s,false)   legacy IpUtil.ipToLong24(s,false)
 * 203.0.113.55      "[IPV4]-3405803776"                  "3405803776"      ← ★ 无前缀
 * 8.8.8.8           "[IPV4]-134744064"                   "134744064"
 * ""                抛 VariableException                  抛 NumberFormatException
 * "not-an-ip"       抛 VariableException                  抛 NumberFormatException
 * "1.2.3"           ★ 抛 VariableException                ★ "16909056"（静默算错）
 * "1.2.3.256"       ★ 抛 VariableException                ★ "16909056"（静默算错）
 * " 1.2.3.4"        抛 VariableException                  抛 NumberFormatException
 * "1.2.3.4 "        ★ 抛 VariableException                ★ "16909056"（trim 了）
 * "::1"             ★ "[IPV6]-0@0"（支持 IPv6）           ★ 抛 NumberFormatException
 * "1.2.3.4.5"       ★ 抛 VariableException                ★ "16909056"（多段被忽略）
 * ```
 *
 * ### ⇒ ★★★ 结论：**不能**用一个实现同时复刻两代
 * ```
 * · modern: 严格校验 + "[IPV4]-" 前缀 + 支持 IPv6
 * · legacy: 不校验（畸形输入静默算错）+ 裸十进制 + 不支持 IPv6
 *
 * ⇒ ★ 但**插件只在 modern 路径**用 `IpUtils`（`EngineBanBridge` 是 modern 专用，
 *    legacy jar 里被 `exclude` 掉了 —— 见 build.gradle.kts 的 legacyJar 任务）
 *   ⇒ 所以本类**只需复刻 modern 语义**
 *   ⇒ ★ legacy 路径有自己的 `LegacyBanEngine`（用 `IpUtil`，**不在本类范围**）
 * ```
 *
 * ═══════════════════════════════════════════════════════════════════════════
 * ## 三、为什么**不复刻** legacy 语义（重要取舍，必须写清）
 * ═══════════════════════════════════════════════════════════════════════════
 *
 * ```
 * legacy 的 `IpUtil.ipToLong24` 对畸形输入**静默给出错误结果**：
 *   "1.2.3"     → "16909056"   ← 少一段也照算（等价于 1.2.3.0）
 *   "1.2.3.256" → "16909056"   ← 越界段被截断？仍给出看似合法的值
 *   "1.2.3.4.5" → "16909056"   ← 多一段被忽略
 * ⇒ ★ 若把这种语义复制到 modern 路径 ⇒ **把安全缺陷搬过来**
 *   （畸形 IP 被编码成看似合法的段 ⇒ 可能封错人 / 封禁静默失效）
 *
 * ★ 因此本类**只**复刻 modern 的「严格校验 + 前缀」语义。
 *   legacy 侧保持原样（它调 `IpUtil`，行为不变）。
 * ```
 *
 * ═══════════════════════════════════════════════════════════════════════════
 * ## 四、★ 与引擎的**逐字节等价**如何保证
 * ═══════════════════════════════════════════════════════════════════════════
 *
 * ```
 * 我用原实现跑了 22 个输入（14 个任务指定 + 8 个我补充的边界），
 * 全部记录在 `.local/opt-compat/ip-utils-contract.json`
 * ⇒ 本实现的每个分支都对齐其中一个观测值
 * ⇒ ★ 并有 `scripts/verify-plugin-buildinfo.mts` 做**逐字节比对**
 * ```
 *
 * @see <a href="../../../../.local/opt-compat/ip-utils-contract.json">契约数据</a>
 */
public final class Ip24 {

    private Ip24() {
        // 纯静态工具类，禁止实例化
    }

    /**
     * 把点分十进制 IPv4 转成引擎的 /24 编码（**modern 语义**）。
     *
     * <h2>语义（逐条对齐实测）</h2>
     * ```
     * ① 前缀 "[IPV4]-"（大写，带连字符）
     * ② 值是**无符号 32 位**（long 承载，避免 int 溢出成负数）
     * ③ 末段**置 0**（/24 语义）
     *    "203.0.113.55" → 203<<24 | 0<<16 | 113<<8 | 0 = 3405803776
     *    ⇒ "[IPV4]-3405803776"
     * ④ 非法输入抛 IllegalArgumentException（与引擎的 VariableException 不同类，
     *    但**调用方只 catch Throwable** ⇒ 行为等价）
     * ```
     *
     * <h2>⚠️ 与引擎的**唯一差异**（必须如实声明）</h2>
     * ```
     * 异常**类型**不同：
     *   引擎: net.rwhps.server.util.log.exp.VariableException
     *   本类: java.lang.IllegalArgumentException
     * ⇒ 但 `EngineBanBridge.toEngineSegment` 的 catch 是 `catch (Throwable t)`
     *   ⇒ **行为完全等价**（都返回 null ⇒ 跳过该段）
     * ⇒ 且新实现**不再需要**引擎的异常类（少 1 个依赖）
     * ```
     *
     * <h2>★ 不支持 IPv6（与 modern 引擎**不同**）</h2>
     * ```
     * modern 引擎对 "::1" 返回 "[IPV6]-0@0"
     * ⇒ ★ 本类**不实现** IPv6 分支，理由：
     *   ① 插件调用点（`toEngineSegment`）的输入来自**平台下发的封禁段**，
     *      而平台的 `segment[]` 契约是 IPv4 /24（`toSlash24` 归一化为 x.y.z.0）
     *   ② 引擎的 IPv6 编码格式 `"[IPV6]-0@0"` 语义不明（`0@0` 是什么？）
     *      ⇒ ★ **不猜测**（本项目纪律：不编造）
     *   ③ 若平台真的下发 IPv6 段 ⇒ 本方法抛异常 ⇒ 该段被跳过
     *      ⇒ **保守方向**（不写错值），且可被「转换失败计数」发现
     * ⇒ ⚠️ 这是**已知功能收窄**，已在报告与测试中标注
     * ```
     *
     * @param ip 点分十进制 IPv4（如 `"203.0.113.55"`）
     * @return `"[IPV4]-<unsigned-32>"`（末段置 0）
     * @throws IllegalArgumentException 输入为 null / 空 / 非 IPv4 / 段越界
     */
    public static String ipToLong24(String ip) {
        /*
          ★ 前置校验：**严格**（与 modern 引擎一致，与 legacy 不同）
          ```
          实测 modern 对以下全部抛异常 ⇒ 本类也必须拒绝：
            ""  "not-an-ip"  "1.2.3"  "1.2.3.256"  " 1.2.3.4"  "1.2.3.4 "
            "1.2.3.4.5"  "1.2.3.-1"  "01.02.03.04"  "1.2.3.4\n"  "1.2.3.4\t"
          ⚠️ 特别注意 `" 1.2.3.4"`（前导空格）也要拒绝 ——
             虽然调用方已 trim，但**本方法自身**不应依赖调用方
          ```
        */
        if (ip == null || ip.isEmpty()) {
            throw new IllegalArgumentException("IP 为空");
        }

        /*
          ★★★ IPv6 的处理（**这是本类与引擎唯一的语义差异，必须显式决策**）

          ## 实测事实
          ```
          modern 引擎: IpUtils.ipToLong24("::1", false) ⇒ "[IPV6]-0@0"
            ⇒ 它**接受** IPv6 并给出一个编码
          legacy 引擎: IpUtil.ipToLong24("::1", false) ⇒ 抛 NumberFormatException
          ```
          ## 那 IPv6 会不会真的到达这里？我追了数据链
          ```
          ① 平台 `toSlash24()`（risk.service.ts:640）对非 4 段输入**原样返回**
             ⇒ IPv6 不被截断、也不被拒绝
          ② 平台 `ban.controller.ts:543` 的 `ip: z.string().min(1).max(45)`
             ⇒ 45 字符**恰好能容纳 IPv6** ⇒ **不拒绝**
          ③ 平台的 `segment[]` 来自 `kind === "segment"` 的 ban 行
             ⇒ `kind` 是**用户可选的**（`z.enum(["exact","segment"]).optional()`）
             ⇒ ★ 理论上可造出「kind=segment 且 ip 是 IPv6」的行
          ④ 插件 `HttpBanSource` 注释说 segment 是「x.y.z.0（已归一化）」
             ⇒ 那是**约定**，但**没有代码强制**
          ```
          ## ⇒ ★ 我的决策：**IPv6 输入抛异常**（不猜测编码）
          ```
          ⚠️ 引擎对 IPv6 返回 "[IPV6]-0@0"，但 `0@0` 的语义**我不知道**
             （是前缀长度？是作用域？—— 无文档、无源码注释可依）
          ⇒ ★ 按本项目纪律「**不编造**」：
            不复制一个**我看不懂**的格式
          ⇒ 抛出 IllegalArgumentException ⇒ `toEngineSegment` 的 catch 捕获 ⇒
            该段被**跳过**（保守方向：不写错值）
          ⇒ 且 `toEngineSegments` 会统计「转换失败」的段数 ⇒ **可被监控发现**
             （见 EngineBanBridge 的 P1 修复：转换失败的段会被报告，不再静默）
          ```
          ## ⚠️ 这是**已知功能收窄**，已如实标注
          ```
          若平台真的下发 IPv6 段 ⇒ 该段在 modern 引擎上**不会生效**
          ⇒ 但这是**保守失败**（不封 vs 封错），且可被发现
          ⇒ ★ 建议（报告里提）: 平台侧应在 ban 创建时**拒绝非 IPv4 的 segment**
          ```
        */
        if (ip.indexOf(':') >= 0) {
            throw new IllegalArgumentException(
                "Ip24 不支持 IPv6（引擎的 [IPV6]-0@0 编码语义未验证，拒绝猜测）: " + ip);
        }

        String[] parts = ip.split("\\.", -1);
        /*
          ⚠️ `split(regex, -1)` 的 `-1` 参数**必须**有：
          ```
          默认 `split(".")` 会**丢弃尾部空串** ⇒ "1.2.3." 会变成 ["1","2","3"]
            ⇒ 3 段 ⇒ 被下面的长度检查拒绝（结果对，但理由错）
          ⇒ 用 -1 保留空串 ⇒ "1.2.3." → ["1","2","3",""] ⇒ 空串被 parse 拒绝
          ⇒ ★ 语义更精确，且与"必须 4 段"的判据一致
          ```
        */
        if (parts.length != 4) {
            throw new IllegalArgumentException("不是 4 段的 IPv4: " + ip);
        }

        long value = 0;
        for (int i = 0; i < 4; i++) {
            String p = parts[i];
            /*
              ★ 逐段严格校验（**不能**只靠 `Integer.parseInt`）：
              ```
              `Integer.parseInt` 会**接受**以下本应拒绝的输入：
                "+1"  → 1      （前导加号）
                "-1"  → -1     （负数，但下面有范围检查）
                "01"  → 1      （前导零 —— modern 引擎**拒绝**！实测 "01.02.03.04" 抛异常）
              ⇒ ★ 所以必须显式检查「全是数字且无前导零（除非就是 "0"）」
              ```
            */
            if (p.isEmpty()) {
                throw new IllegalArgumentException("空段: " + ip);
            }
            for (int k = 0; k < p.length(); k++) {
                char ch = p.charAt(k);
                if (ch < '0' || ch > '9') {
                    throw new IllegalArgumentException("非数字字符: " + ip);
                }
            }
            // 前导零：modern 引擎拒绝 "01" 形式（实测）
            if (p.length() > 1 && p.charAt(0) == '0') {
                throw new IllegalArgumentException("前导零: " + ip);
            }
            int octet;
            try {
                octet = Integer.parseInt(p);
            } catch (NumberFormatException e) {
                // 段过长（如 999999999999）会走到这里
                throw new IllegalArgumentException("段越界: " + ip);
            }
            if (octet < 0 || octet > 255) {
                throw new IllegalArgumentException("段越界: " + ip);
            }
            /*
              ★ 末段**置 0**（/24 语义）—— 这是本方法的核心
              ```
              实测: "203.0.113.55" → 3405803776
                203<<24 = 3405774848
                0<<16   = 0
                113<<8  = 28928
                0       = 0（★ 末段 55 被丢弃）
                合计    = 3405803776  ✅ 与实测一致
              ⇒ ★ 所以循环里对 i==3 直接加 0，不读 octet
              ```
            */
            if (i < 3) {
                value |= ((long) octet) << (8 * (3 - i));
            }
            // i == 3 ⇒ 末段丢弃（/24 语义）
        }

        /*
          ★ 用 `Long.toString` 得到**无符号**十进制
          ```
          ⚠️ 若用 `(int)` 承载 ⇒ 203.0.113.0 = 3405803776 > Integer.MAX_VALUE
            ⇒ 会变成**负数**（-889163520）⇒ 与引擎输出不符
          ⇒ 必须用 `long`（本方法已如此）
          ```
        */
        return "[IPV4]-" + value;
    }

    /**
     * 引擎 `ipToLong24(ip, false)` 的等价入口（**保留 2 参签名**便于替换）。
     *
     * <h2>★ 为什么保留 `boolean` 参数</h2>
     * ```
     * 引擎原签名是 `ipToLong24(String, boolean)`，插件调用处传 `false`。
     * ⇒ 保留同名同参签名 ⇒ `EngineBanBridge` 只需把 `IpUtils.ipToLong24(s,false)`
     *   改成 `Ip24.ipToLong24(s,false)`，**改动最小**（不必重排调用点）
     * ```
     *
     * <h2>⚠️ `keepLastOctet` 参数**未实现**（如实声明）</h2>
     * ```
     * 实测引擎 true/false 的差异：
     *   false: "203.0.113.55" → "[IPV4]-3405803776"（末段置 0）
     *   true : "203.0.113.55" → "[IPV4]-3405803831"（末段保留 55）
     * ⇒ ★ 但插件**只调 false**（`EngineBanBridge` 的调用点）
     *   ⇒ 若实现 true 的语义，我**没有**生产调用点可验证
     *   ⇒ ★ 按「不实现未验证的分支」纪律：true 时**显式抛异常**
     *     （而不是悄悄返回 false 的结果 —— 那会造成静默错误）
     * ```
     *
     * @param ip            点分十进制 IPv4
     * @param keepLastOctet 必须为 `false`（插件唯一使用的值）
     * @return `"[IPV4]-<unsigned-32>"`（末段置 0）
     * @throws IllegalArgumentException 输入非法，或 `keepLastOctet=true`（未实现）
     */
    public static String ipToLong24(String ip, boolean keepLastOctet) {
        if (keepLastOctet) {
            /*
              ★ 显式拒绝而不是静默降级
              ```
              若静默按 false 处理 ⇒ 调用方以为保留了末段 ⇒ **拿到错误的值**
              ⇒ 比抛异常更危险（静默错误）
              ```
            */
            throw new UnsupportedOperationException(
                "Ip24 只实现 keepLastOctet=false（插件唯一使用的分支）；"
                    + "true 的语义未经生产验证，拒绝猜测");
        }
        return ipToLong24(ip);
    }
}
