package cnkd.identity;

import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * 一份云端封禁名单快照。
 *
 * <p><b>为什么 exact 与 segment 必须分开携带</b>：它们要进入引擎的
 * <b>不同列表</b>（{@code bannedIPs} vs {@code bannedIP24}）。
 * 平台侧已经明确告诉我们每条属于哪一类（响应里的 {@code exact} /
 * {@code segment} 两个数组），插件<b>不应再自己反推</b>
 * —— 反推等于把平台已知的信息丢掉再猜一遍，一旦两侧规则不一致就会
 * <b>静默错位</b>：把精确 IP 误塞进 /24 列表会封掉 256 倍范围。
 *
 * <p>平台侧的 {@code segment} 值已归一化为 {@code x.y.z.0}（<b>不带</b>
 * {@code /24} 后缀），本类保持原样，只在内部表示时区分。
 */
public final class BanList {

    /** 精确 IP（对应引擎 {@code bannedIPs}）。 */
    private final Set<String> exact;
    /** /24 段网络地址，形如 {@code 198.51.100.0}（对应引擎 {@code bannedIP24}）。 */
    private final Set<String> segment;

    /** 平台侧版本号（内容哈希）。null 表示无版本信息。 */
    private final String version;

    /**
     * 平台侧告知「版本未变」。
     *
     * <p>此时响应<b>不含</b> exact/segment 数组（省约 150KB），
     * 调用方应据此<b>整次跳过</b>同步（连引擎写入都不做）。
     */
    private final boolean unchanged;

    private BanList(Set<String> exact, Set<String> segment, String version, boolean unchanged) {
        this.exact = Collections.unmodifiableSet(exact);
        this.segment = Collections.unmodifiableSet(segment);
        this.version = version;
        this.unchanged = unchanged;
    }

    /** 构造「有内容」的名单。 */
    public static BanList of(Set<String> exact, Set<String> segment, String version) {
        return new BanList(new HashSet<>(exact), new HashSet<>(segment), version, false);
    }

    /** 构造「版本未变」的信号（不含内容）。 */
    public static BanList unchanged(String version) {
        return new BanList(new HashSet<>(), new HashSet<>(), version, true);
    }

    public Set<String> exact() {
        return exact;
    }

    public Set<String> segment() {
        return segment;
    }

    public String version() {
        return version;
    }

    public boolean isUnchanged() {
        return unchanged;
    }

    /** 条目总数（不含 /24 后缀）。 */
    public int size() {
        return exact.size() + segment.size();
    }

    public boolean isEmpty() {
        return exact.isEmpty() && segment.isEmpty();
    }

    /**
     * 规范化一条 IP / 段文本。
     *
     * <p>统一小写、去空白、去行尾注释。接受平台归一化后的
     * {@code x.y.z.0}（无后缀）与早期契约的 {@code x.y.z.0/24}（带后缀）
     * 两种写法 —— 后者由 {@link #stripSuffix} 去掉，两者都归为「段」。
     *
     * @return 规范化结果；无效项返回 null（跳过）
     */
    static String normalize(String item) {
        if (item == null) {
            return null;
        }
        String s = item.trim().toLowerCase(Locale.ROOT);
        // 去掉可能的分支标记（如 "203.0.113.7 # 备注"）
        int hash = s.indexOf('#');
        if (hash >= 0) {
            s = s.substring(0, hash).trim();
        }
        return s.isEmpty() ? null : s;
    }

    /** 去掉 {@code /24} 后缀（早期契约写法）。 */
    static String stripSuffix(String s) {
        if (s != null && s.endsWith("/24")) {
            return s.substring(0, s.length() - 3).trim();
        }
        return s;
    }

    /** 是否带 {@code /24} 后缀。 */
    static boolean hasSuffix(String s) {
        return s != null && s.endsWith("/24");
    }

    @Override
    public String toString() {
        return "BanList{exact=" + exact.size() + ", segment=" + segment.size()
            + ", version=" + version + ", unchanged=" + unchanged + "}";
    }
}
