package cnkd.identity;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 「名字 → connectHexID」映射。
 *
 * <p><b>为什么必须有这个类</b>：服务端 {@code GameOverData} 的
 * {@code allPlayerList} / {@code winPlayerList} / {@code playerData} 的 key
 * <b>全是玩家名，不是 ID</b>（见 GameHessData.kt:78-88）。
 * 不建立映射，网站就只能按名字聚合，<b>玩家一改名就断链</b>。
 *
 * <p>映射来源：{@code PlayerJoinEvent} 时记录当前在场玩家的 name→id。
 * 因为玩家可能改名或重名，这里保留<b>最近一次</b>观测，并在结算时按当前在场快照优先匹配。
 */
public final class NameIndex {

    /** name(lowercase) → 最近一次观测到的身份 */
    private final Map<String, Entry> byName = new ConcurrentHashMap<>();

    public static final class Entry {
        public final String connectHexId;
        public final String name;
        public final long at;

        public Entry(String connectHexId, String name, long at) {
            this.connectHexId = connectHexId;
            this.name = name;
            this.at = at;
        }
    }

    /** 玩家进服时记录。 */
    public void remember(String name, String connectHexId) {
        if (name == null || name.isEmpty() || connectHexId == null || connectHexId.isEmpty()) {
            return;
        }
        byName.put(key(name), new Entry(connectHexId, name, System.currentTimeMillis()));
    }

    /** 玩家离开时不立即删除——结算可能在其后到达。仅在超过 maxAgeMs 后清理。 */
    public void evictOlderThan(long maxAgeMs) {
        long cutoff = System.currentTimeMillis() - maxAgeMs;
        byName.entrySet().removeIf(e -> e.getValue().at < cutoff);
    }

    /**
     * 按名字查 ID。查不到返回 null（调用方需标记 unmapped，保留原名）。
     */
    public Entry lookup(String name) {
        if (name == null || name.isEmpty()) {
            return null;
        }
        return byName.get(key(name));
    }

    /**
     * 把一组名字批量翻译成参与者列表。
     *
     * <p>AI 判定：名字以 {@code AI-} 开头，或 ID 以 {@code AI-} 开头。
     * 按用户决策，<b>AI 保持记录</b>，只是标记 {@code ai=true}。
     */
    public List<Payload.MatchPlayer> translate(List<String> names) {
        List<Payload.MatchPlayer> out = new ArrayList<>(names.size());
        for (String name : names) {
            Payload.MatchPlayer mp = new Payload.MatchPlayer();
            mp.name = name;
            mp.ai = isAiName(name);

            Entry e = lookup(name);
            if (e != null) {
                mp.connectHexId = e.connectHexId;
                mp.mapped = true;
                if (isAiId(e.connectHexId)) {
                    mp.ai = true;
                }
            } else {
                mp.connectHexId = null;
                mp.mapped = false;
            }
            out.add(mp);
        }
        return out;
    }

    public int size() {
        return byName.size();
    }

    public void clear() {
        byName.clear();
    }

    /** AI 名字特征：AI-简单 / AI-普通 等（PrivateClassLinkAIPlayer.kt:22）。 */
    public static boolean isAiName(String name) {
        return name != null && name.startsWith("AI-");
    }

    /** AI 的 connectHexID 特征：AI-<8位随机>（PrivateClassLinkAIPlayer.kt:26）。 */
    public static boolean isAiId(String id) {
        return id != null && id.startsWith("AI-");
    }

    private static String key(String name) {
        return name.trim().toLowerCase(Locale.ROOT);
    }

    /** 调试用：导出当前映射快照。 */
    public Map<String, String> snapshot() {
        Map<String, String> m = new LinkedHashMap<>();
        for (Map.Entry<String, Entry> e : byName.entrySet()) {
            m.put(e.getValue().name, e.getValue().connectHexId);
        }
        return m;
    }
}
