package cnkd.identity;

/**
 * 封禁引擎适配接口。
 *
 * <p><b>为什么要有这层接口</b>：真正的封禁能力在服务端引擎里
 * （{@code net.rwhps.server.net.Administration}），而引擎类无法在单元测试中
 * 实例化（需要完整服务端运行时）。若 {@link BanListSync} 直接依赖引擎类型，
 * 那「闲时判定 / 容量上限 / 解封同步」这些<b>最需要测试</b>的逻辑就全都测不了。
 *
 * <p>因此把「引擎能力」收敛成这一个窄接口，生产用 {@link EngineBanBridge} 实现，
 * 测试用假实现驱动。这与插件既有的 {@link LogSink} 抽象是同一手法。
 */
public interface BanEngine {

    /**
     * 引擎侧是否已封禁。
     *
     * <p><b>性能警告</b>：引擎实现是 {@code Administration.isIpBanned}，
     * 内部做两次 {@code Seq.contains}，而 {@code Seq} 背后是无哈希索引的
     * {@code ObjectArrayList} —— <b>O(n) 线性扫描</b>。
     * 因此本方法<b>绝不可</b>放在进服回调或每批次循环里调用；
     * 插件侧的热路径查询一律走 {@link BanListSync#isBanned}（O(1)）。
     */
    boolean isBanned(String ip, String ip24);

    /** 引擎侧封禁精确 IP。 */
    boolean banIp(String ip);

    /** 引擎侧解封精确 IP。 */
    boolean unbanIp(String ip);

    /** 引擎侧封禁 /24 段。 */
    boolean banIp24(String ip24);

    /** 引擎侧解封 /24 段。 */
    boolean unbanIp24(String ip24);

    /**
     * ★ 批量封禁精确 IP。
     *
     * <p><b>为什么必须是 bulk</b>：{@code Administration.banIp(ip)} 内部
     * <b>先做一次 {@code Seq.contains} 去重</b> → 单次即 O(n)，
     * 逐条灌 N 条就是 <b>O(n²)</b>（实测 1 万条：bulk 6.1ms vs 逐条 94ms）。
     * 更严重的是 {@code banIp} 尾部会调
     * {@code StartModePersistentAccessSupport.recordBanIp}，
     * 在 {@code persistRuntimeChanges=true} 时<b>把整份名单重新序列化写盘</b>
     * —— 逐条灌 N 条就是最多 N 次全文件重写。bulk 不经过该方法。
     *
     * <p>实现方必须写入 {@code getBannedIPs()} 返回的 <b>Seq 本体</b>
     * （字节码证实该 getter 是 {@code getfield + areturn}，无防御性拷贝），
     * 否则写入不会影响引擎的建连判定。
     *
     * <h2>★★ 返回值语义（S-1 修复：这是本接口最重要的契约）</h2>
     *
     * 修复前本方法是 {@code void}，引擎未就绪时**静默 return** ——
     * 调用方无法感知，于是把「没写进去」当成「已写进去」记入
     * {@code BanListSync.managed}，该批封禁**永不重试**（见 S-1）。
     *
     * <p>现在必须返回「**真正写入引擎**的那些条目」：
     * <ul>
     *   <li><b>全部成功</b> → 返回入参的全部内容</li>
     *   <li><b>引擎不可用 / 目标列表为 null</b> → 返回<b>空集</b>
     *       （调用方不得记入 managed ⇒ 下轮自动重试）</li>
     *   <li><b>部分成功</b> → 只返回成功的那部分（失败的下轮重试）</li>
     * </ul>
     *
     * <p>⚠️ <b>不要用「返回 null 表示失败」</b>这类隐式契约 ——
     * {@code null} 很容易被调用方顺手当空集处理，又会退化成静默失败。
     * **一律返回集合**（失败就是空集），语义无歧义。
     *
     * <p>⚠️ 返回的条目必须是**入参的原始形式**（平台格式），
     * 不是引擎内部格式 —— 调用方的 {@code managed} 存的是平台格式，
     * 两者混用会让 diff 基准漂移（每轮重复推送）。
     *
     * @param ips 要封禁的精确 IP（平台格式）
     * @return **真正写入引擎**的条目；一个都没写入时返回空集（绝不返回 null）
     */
    java.util.Set<String> banIpBulk(java.util.Set<String> ips);

    /**
     * ★ 批量封禁 /24 段。理由同 {@link #banIpBulk}。
     *
     * <h2>★★ 返回值语义（同 banIpBulk，但有一处关键差异）</h2>
     *
     * 段需要**格式转换**（平台 {@code x.y.z.0} → 引擎 {@code [IPV4]-<long>}）。
     * 修复前 {@code toEngineSegments} 会把**转换失败的段静默丢弃** ——
     * 与 S-1 是同一族缺陷（静默丢弃 + 无重试）。
     *
     * <p>⇒ 本方法只返回**转换成功且真正写入**的段，
     * 转换失败的**不返回** ⇒ 调用方不记入 managed ⇒ 下轮重试。
     * 同时实现方应**告警**，让运维能发现「某个段永远转不了」。
     *
     * @param segments 要封禁的 /24 段（**平台格式** {@code x.y.z.0}）
     * @return **真正写入引擎**的段（**平台格式**，不是引擎内部格式）；
     *         一个都没写入时返回空集（绝不返回 null）
     */
    java.util.Set<String> banIp24Bulk(java.util.Set<String> segments);

    /** 仅在后台闲时核对引擎内容。未实现快照的第三方引擎保留原行为。 */
    default java.util.Set<String> missingManaged(java.util.Set<String> expected) {
        return java.util.Collections.emptySet();
    }

    /** 只遍历一次引擎列表，避免每条规则分别调用线性查找。 */
    static java.util.Set<String> findMissing(java.util.Set<String> expected,
            Iterable<String> exact, Iterable<String> segments,
            java.util.Set<String> ownedExact, java.util.Set<String> ownedSegments,
            java.util.function.Function<String,String> encode) {
        java.util.Set<String> ips = new java.util.HashSet<>();
        java.util.Set<String> nets = new java.util.HashSet<>();
        for (String value : exact) ips.add(value);
        for (String value : segments) nets.add(value);
        java.util.Set<String> missing = new java.util.HashSet<>();
        for (String item : expected) {
            boolean present = BanList.hasSuffix(item)
                ? nets.contains(encode.apply(BanList.stripSuffix(item))) : ips.contains(item);
            if (!present) missing.add(item);
        }
        ownedExact.retainAll(ips);
        ownedSegments.retainAll(nets);
        return missing;
    }

    /** 引擎侧当前精确 IP 封禁条数。 */
    int exactCount();

    /** 引擎侧当前 /24 段封禁条数。 */
    int segmentCount();
}
