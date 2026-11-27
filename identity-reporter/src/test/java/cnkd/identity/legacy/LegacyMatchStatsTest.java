package cnkd.identity.legacy;

import java.lang.reflect.Method;
import java.util.Map;

/**
 * ★★★ R23：在 **legacy 引擎 classpath** 下验证 {@code MatchTracker.toStats} 不丢统计。
 *
 * <h2>为什么这个测试必须单独放在 {@code cnkd.identity.legacy} 包</h2>
 *
 * <p>{@code scripts/run-plugin-tests.ps1} 按<b>包名</b>把测试分成两组：
 *
 * <pre>
 *   cnkd.identity.legacy.*  → 用 libs/Server-All-legacy.jar 编译并运行
 *   其它包                  → 用 libs/Server-All.jar 编译并运行
 * </pre>
 *
 * <p>两个引擎 jar <b>不能共存</b>（8475 个同名类签名不同）。所以想验证
 * legacy 行为，测试类<b>必须</b>放在 {@code cnkd.identity.legacy} 包下。
 *
 * <h2>★★★ 这个测试要证伪什么（R22 审计 P1-2）</h2>
 *
 * <p>R22 的 {@code toStats} 依赖 {@code instanceof Map} 判断，注释写着
 * 「ObjectMap extends BaseMap implements java.util.Map（javap 实证）」。
 * <b>那句话只对 modern 成立</b>：
 *
 * <pre>
 *   【javap 实测，本测试会在运行时再确认一次】
 *   legacy: net.rwhps.server.struct.ObjectMap
 *           public class ObjectMap&lt;K,V&gt;
 *             implements java.lang.Iterable&lt;ObjectMap$Entry&lt;K,V&gt;&gt;
 *           ⇒ instanceof Map == **false**
 *           Entry 是普通类，只有 public 字段 key / value（**无 getter**）
 *
 *   modern: net.rwhps.server.struct.map.ObjectMap extends BaseMap
 *           ⇒ instanceof Map == true
 * </pre>
 *
 * <p><b>后果</b>：legacy 服务器上 {@code unitsKilled} 等 6 个字段恒为 0
 * （引擎实际给的是 7），且 R22 让 verdictSource 从
 * {@code fallback_after_error} 变成 {@code event}，使这批 0
 * <b>看起来像真的 0</b> —— 比「统计丢了」更糟。
 *
 * <h2>本测试怎么造假数据</h2>
 *
 * <p>用<b>真实的</b> legacy {@code ObjectMap}（反射 new），而不是
 * {@code HashMap} —— 那正是缺陷的关键：{@code HashMap} 能过，
 * 真实引擎对象过不了。
 */
public final class LegacyMatchStatsTest {

    private static int passed;
    private static int failed;

    public static void main(String[] args) throws Exception {
        System.out.println("=".repeat(76));
        System.out.println("legacy 引擎：MatchTracker.toStats 统计不丢（R23）");
        System.out.println("=".repeat(76));

        /*
         * ★ 前置断言：确认**真实**跑在 legacy 引擎上
         * 若这条不成立，整个测试无意义（可能在 modern classpath 下误跑）
         */
        boolean hasLegacy = classExists("net.rwhps.server.struct.ObjectMap");
        boolean hasModern = classExists("net.rwhps.server.struct.map.ObjectMap");
        System.out.println("  引擎探测: legacy ObjectMap=" + hasLegacy
            + "  modern ObjectMap=" + hasModern);
        check("★★ 必须跑在 legacy 引擎 classpath（否则本测试无效）",
            hasLegacy && !hasModern,
            "legacy=" + hasLegacy + " modern=" + hasModern);

        if (!hasLegacy) {
            System.out.println("\n  ⏭  legacy 引擎不在 classpath —— 无法验证，跳过");
            System.exit(0);
        }

        System.out.println();

        // ---------------------------------------------------------------
        // ① 先证伪前提：legacy ObjectMap **不是** java.util.Map
        // ---------------------------------------------------------------
        Object om = newObjectMap();
        if (om == null) {
            System.out.println("  ❌ 无法构造 legacy ObjectMap");
            System.exit(1);
        }

        boolean isMap = om instanceof java.util.Map;
        boolean isIterable = om instanceof Iterable;
        System.out.println("  [关键事实] legacy ObjectMap: instanceof Map=" + isMap
            + "  instanceof Iterable=" + isIterable);

        check("★★★ legacy ObjectMap **不是** java.util.Map（这是缺陷根源）",
            !isMap, "竟然是 Map —— 那 R22 的 instanceof 判断本应有效");
        check("★★ legacy ObjectMap 是 Iterable（修复要走的路径）",
            isIterable, "也不是 Iterable ⇒ 无路径可取");

        // ---------------------------------------------------------------
        // ② 核心：塞入真实统计值，断言 toStats 能取出来且**值正确**
        // ---------------------------------------------------------------
        Method put = om.getClass().getMethod("put", Object.class, Object.class);

        Object innerOm = newObjectMap();
        put.invoke(innerOm, "unitsKilled", 7);
        put.invoke(innerOm, "unitsLost", 3);
        put.invoke(innerOm, "buildingsKilled", 2);
        put.invoke(innerOm, "buildingsLost", 1);
        put.invoke(innerOm, "survive", 1);

        Object outerOm = newObjectMap();
        put.invoke(outerOm, "PlayerLegacy", innerOm);

        Map<String, Map<String, Integer>> got = callToStats(outerOm);

        check("★★★ 识别到 1 个玩家（修复前 legacy 下为 0）",
            got.size() == 1,
            "实际 " + got.size() + " —— 0 说明 instanceof Map 判断失效（正是 P1-2 缺陷）");

        Map<String, Integer> p = got.get("PlayerLegacy");
        check("★★★ 该玩家的统计非空（修复前为空 Map）",
            p != null && !p.isEmpty(),
            String.valueOf(p));

        /*
         * ★★★ 最关键的三条：值必须是引擎给的真实值，不能是 0
         * 审计实测场景：引擎给 7，落库成 0
         */
        check("★★★ unitsKilled = 7（不是 0）",
            p != null && Integer.valueOf(7).equals(p.get("unitsKilled")),
            String.valueOf(p == null ? null : p.get("unitsKilled")));
        check("★★★ unitsLost = 3（不是 0）",
            p != null && Integer.valueOf(3).equals(p.get("unitsLost")),
            String.valueOf(p == null ? null : p.get("unitsLost")));
        check("★★ buildingsKilled = 2",
            p != null && Integer.valueOf(2).equals(p.get("buildingsKilled")),
            String.valueOf(p == null ? null : p.get("buildingsKilled")));
        check("★ survive = 1",
            p != null && Integer.valueOf(1).equals(p.get("survive")),
            String.valueOf(p == null ? null : p.get("survive")));

        // ---------------------------------------------------------------
        // ③ 多玩家场景（真实对局是多人的）
        // ---------------------------------------------------------------
        Object om2 = newObjectMap();
        put.invoke(om2, "unitsKilled", 0);
        put.invoke(om2, "unitsLost", 9);
        put.invoke(outerOm, "PlayerTwo", om2);

        Map<String, Map<String, Integer>> got2 = callToStats(outerOm);
        check("★ 2 个玩家都识别到", got2.size() == 2, "实际 " + got2.size());
        check("★ 第二个玩家的 unitsLost = 9（0 与真实值要能区分）",
            got2.get("PlayerTwo") != null
                && Integer.valueOf(9).equals(got2.get("PlayerTwo").get("unitsLost")),
            String.valueOf(got2.get("PlayerTwo")));

        // ---------------------------------------------------------------
        // ④ 正常路径不得污染 getterFailures
        // ---------------------------------------------------------------
        long before = getterFailureCount();
        callToStats(outerOm);
        long after = getterFailureCount();
        check("正常路径不增加 getterFailures", after == before,
            "before=" + before + " after=" + after);

        System.out.println();
        System.out.println("-".repeat(76));
        System.out.println("  结果：通过 " + passed + " / 失败 " + failed);
        System.out.println("-".repeat(76));
        if (failed > 0) {
            System.out.println("❌ 存在失败项");
            System.exit(1);
        }
        System.out.println("✅ 全部通过（legacy）");
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    /** 反射构造**真实的** legacy {@code ObjectMap}。 */
    private static Object newObjectMap() {
        try {
            Class<?> c = Class.forName("net.rwhps.server.struct.ObjectMap");
            return c.getConstructor().newInstance();
        } catch (Throwable t) {
            try {
                Class<?> c = Class.forName("net.rwhps.server.struct.ObjectMap");
                return c.getConstructor(int.class).newInstance(16);
            } catch (Throwable t2) {
                return null;
            }
        }
    }

    private static boolean classExists(String cn) {
        try {
            Class.forName(cn, false, LegacyMatchStatsTest.class.getClassLoader());
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Map<String, Integer>> callToStats(Object arg) throws Exception {
        Method m = Class.forName("cnkd.identity.MatchTracker")
            .getDeclaredMethod("toStats", Object.class);
        m.setAccessible(true);
        return (Map<String, Map<String, Integer>>) m.invoke(null, arg);
    }

    private static long getterFailureCount() throws Exception {
        Method m = Class.forName("cnkd.identity.MatchTracker")
            .getDeclaredMethod("getterFailureCount");
        m.setAccessible(true);
        return ((Number) m.invoke(null)).longValue();
    }

    private static void check(String name, boolean ok, String detail) {
        if (ok) {
            passed++;
            System.out.println("  ✓ " + name);
        } else {
            failed++;
            System.out.println("  ✗ " + name + "  → " + detail);
        }
    }

    private LegacyMatchStatsTest() {
        // 工具类
    }
}
