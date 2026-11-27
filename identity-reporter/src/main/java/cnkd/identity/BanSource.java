package cnkd.identity;

import java.util.List;

/**
 * 云端封禁名单来源。
 *
 * <p>返回的每一项是一个 IP 字面量：
 * <ul>
 *   <li>{@code 203.0.113.7} —— 精确 IP</li>
 *   <li>{@code 203.0.113.0/24} —— /24 段（带 {@code /24} 后缀）</li>
 * </ul>
 * 用「同一列表 + 后缀区分粒度」而不是两个接口，是因为云端下发天然是一张
 * 统一名单，拆成两个来源反而要处理两者不同步的问题。
 *
 * <p><b>失败语义</b>：实现可以抛异常，由 {@link BanListSync} 捕获并降级 ——
 * 拉取失败<b>绝不能</b>影响游戏，也绝不能清空已有封禁。
 */
public interface BanSource {

    /**
     * 拉取全量封禁名单。
     *
     * @throws Exception 网络 / 解析失败。调用方会捕获，保留现有名单不变。
     */
    List<String> fetch() throws Exception;

    /**
     * 最近一次 {@link #fetch()} 响应携带的版本号；{@code null} 表示不参与短路。
     *
     * <p><b>为什么要版本短路</b>：拉取是网络操作（已由闲时预加载移出建连路径），
     * 但<b>应用名单是引擎写入</b>——而引擎写入在
     * {@code persistRuntimeChanges=true} 时会触发整份名单落盘。
     * 版本未变时整次跳过，可以省掉这次不必要的写入。
     */
    default String lastVersion() {
        return null;
    }
}
