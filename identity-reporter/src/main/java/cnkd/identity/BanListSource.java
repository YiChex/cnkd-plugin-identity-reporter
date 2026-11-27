package cnkd.identity;

/**
 * 能给出<b>完整封禁名单</b>（含 exact/segment 粒度与 {@code unchanged} 信号）的来源。
 *
 * <p>比 {@link BanSource} 更强：{@code BanSource} 只返回扁平字符串列表，
 * 调用方只能靠 {@code /24} 后缀<b>反推</b>粒度；而平台的 {@code segment}
 * 值是归一化后的 {@code x.y.z.0}（不带后缀），反推必然失败。
 *
 * <p>因此实现本接口的来源可以避免那次猜测。{@link BanListSync} 会优先
 * 走这条路径（见 {@code syncNow()} 的 instanceof 分支）。
 */
public interface BanListSource extends BanSource {

    /**
     * 拉取完整名单快照。
     *
     * @return 名单；{@code unchanged=true} 时表示「版本未变、无需应用」
     * @throws Exception 网络 / 解析失败。调用方会捕获并保留现有名单。
     */
    BanList fetchList() throws Exception;
}
