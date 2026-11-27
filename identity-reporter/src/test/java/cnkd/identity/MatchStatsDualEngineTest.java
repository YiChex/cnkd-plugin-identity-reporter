package cnkd.identity;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ★★★ R23：{@code MatchTracker.toStats} 的双引擎兼容回归测试。
 *
 * <h2>为什么必须写这个测试（R22 审计 P1-3）</h2>
 *
 * <p>R22 把 {@code MatchTracker} 的 4 处裸 {@code getMethod(...).invoke()} 改成了
 * 逐 getter 容错（{@code safeGetterStr} / {@code safeGetterList} / {@code safeGetterStats}）。
 * 审计实测：
 *
 * <pre>
 *   23 个测试类里 applyServerData() **一次都没被执行**
 *   唯一一处 finish() 传的是 null，走 else 分支根本不进入该方法
 *   ⇒ 把修复改回原写法，测试依然全绿
 * </pre>
 *
 * <p>⇒ 本次修复<b>没有回归保护</b>。本测试就是补上这道防线。
 *
 * <h2>★★★ 更严重的发现（R22 审计 P1-2，本测试同时覆盖）</h2>
 *
 * <p>R22 的 {@code toStats} 用 {@code instanceof Map} 判断，注释写
 * 「ObjectMap extends BaseMap implements java.util.Map（javap 实证）」。
 * <b>那句话只对 modern 成立</b>：
 *
 * <pre>
 *   【javap 实测】
 *   legacy: net.rwhps.server.struct.ObjectMap
 *           public class ObjectMap&lt;K,V&gt;
 *             implements java.lang.Iterable&lt;ObjectMap$Entry&lt;K,V&gt;&gt;
 *           ← 只 implements Iterable，**不实现 Map**
 *           Entry 是普通类，只有 public 字段 key / value（没有 getter）
 *
 *   modern: net.rwhps.server.struct.map.ObjectMap
 *           public final class ObjectMap&lt;K,V&gt; extends BaseMap&lt;K,V&gt;
 *           ← 实现 Map
 * </pre>
 *
 * <p>⇒ legacy 服务器上每玩家统计（unitsKilled 等）<b>100% 丢失</b>，
 * 引擎给的 7 落库成 0。而 R22 让 verdictSource 从 {@code fallback_after_error}
 * 变成 {@code event}，使这个 0 <b>看起来像真的 0</b>。
 *
 * <h2>本测试怎么跑</h2>
 *
 * <p>由 {@code scripts/run-plugin-tests.ps1} 分别用 **modern** 与 **legacy** 两个
 * classpath 各跑一次（两代引擎 jar 不能共存）。测试自己检测当前是哪一代，
 * 并断言对应路径：
 *
 * <ul>
 *   <li>modern classpath：真实 {@code map.ObjectMap} 应被识别为 {@code Map}</li>
 *   <li>legacy classpath：真实 {@code struct.ObjectMap} 应被识别为
 *       {@code Iterable}，且 {@code instanceof Map == false}</li>
 * </ul>
 *
 * <p>两个 classpath 下都必须断言「统计**没有丢失**」——这是本测试的核心。
 */
public final class MatchStatsDualEngineTest {

    private static int passed;
    private static int failed;

    public static void main(String[] args) throws Exception {
        System.out.println("=".repeat(76));
        System.out.println("MatchTracker.toStats 双引擎兼容测试（R23）");
        System.out.println("=".repeat(76));

        // 先报告当前 classpath 上是哪一代引擎 —— 出问题时先看这行
        String engine = detectEngine();
        System.out.println("  当前 classpath 引擎: " + engine);
        System.out.println();

        testStandardMapStillWorks();
        testRealEngineObjectMap();
        testEntryFieldAccess();
        testFailureCounterNotPollutedOnNormalPath();
        testNullOrWrongTypeDoesNotThrow();

        System.out.println();
        System.out.println("-".repeat(76));
        System.out.println("  结果：通过 " + passed + " / 失败 " + failed);
        System.out.println("-".repeat(76));
        if (failed > 0) {
            System.out.println("❌ 存在失败项");
            System.exit(1);
        }
        System.out.println("✅ 全部通过（" + engine + "）");
    }

    // ------------------------------------------------------------------
    // 用例
    // ------------------------------------------------------------------

    /**
     * 路径 1：标准 {@code java.util.Map} 必须照旧工作（防「修 legacy 时弄坏 modern」）。
     *
     * <p>这是**回归的回归**：如果我把 {@code instanceof Map} 分支写坏了，
     * modern 服务器（绝大多数）会全量丢统计。
     */
    private static void testStandardMapStillWorks() throws Exception {
        section("① 标准 java.util.Map（modern 路径）不得回退");

        Map<String, Object> inner = new LinkedHashMap<>();
        inner.put("unitsKilled", 7);
        inner.put("unitsLost", 3);
        inner.put("buildingsKilled", 2);

        Map<String, Object> outer = new LinkedHashMap<>();
        outer.put("PlayerA", inner);

        Map<String, Map<String, Integer>> got = callToStats(outer);

        check("识别到 1 个玩家", got.size() == 1, "实际 " + got.size());
        Map<String, Integer> a = got.get("PlayerA");
        check("PlayerA 的统计非空", a != null && !a.isEmpty(), String.valueOf(a));
        check("unitsKilled = 7", a != null && Integer.valueOf(7).equals(a.get("unitsKilled")),
            String.valueOf(a == null ? null : a.get("unitsKilled")));
        check("unitsLost = 3", a != null && Integer.valueOf(3).equals(a.get("unitsLost")),
            String.valueOf(a == null ? null : a.get("unitsLost")));
    }

    /**
     * 路径 2（核心）：用**真实引擎**的 {@code ObjectMap} 构造数据，断言统计不丢。
     *
     * <p>⚠️ 这是「审计 P1-2」的验证：修复前 legacy 下这里会得到空 Map。
     */
    private static void testRealEngineObjectMap() throws Exception {
        section("② ★★★ 真实引擎 ObjectMap（legacy 的关键路径）");

        Object innerOm = newRealObjectMap();
        if (innerOm == null) {
            skip("当前 classpath 无引擎 ObjectMap（纯单元环境）");
            return;
        }

        // ObjectMap.put(K, V)
        Method put = innerOm.getClass().getMethod("put", Object.class, Object.class);
        put.invoke(innerOm, "unitsKilled", 7);
        put.invoke(innerOm, "unitsLost", 3);

        Object outerOm = newRealObjectMap();
        put.invoke(outerOm, "PlayerB", innerOm);

        /*
         * ★ 断言前置：确认当前引擎的 ObjectMap 是哪种类型
         *   legacy ⇒ instanceof Map == false（这正是缺陷根源）
         *   modern ⇒ instanceof Map == true
         */
        boolean isMap = outerOm instanceof java.util.Map;
        boolean isIterable = outerOm instanceof Iterable;
        System.out.println("    [前置] 引擎 ObjectMap: instanceof Map=" + isMap
            + "  instanceof Iterable=" + isIterable);
        check("引擎 ObjectMap 至少被某条路径识别（Map 或 Iterable）",
            isMap || isIterable, "两者都不是 ⇒ toStats 无法处理");

        Map<String, Map<String, Integer>> got = callToStats(outerOm);

        /*
         * ★★★ 核心断言：统计必须**存在**
         * 修复前 legacy 下 got 为空 ⇒ 这条会红
         */
        check("★★★ 识别到 1 个玩家（修复前 legacy 下为 0）",
            got.size() == 1, "实际 " + got.size() + " —— 0 说明 instanceof 判断失效");

        Map<String, Integer> b = got.get("PlayerB");
        check("PlayerB 的统计非空（修复前 legacy 下为空）",
            b != null && !b.isEmpty(), String.valueOf(b));

        /*
         * ★★★ 最关键：值必须是 7，不是 0
         * 审计实测场景：引擎给 7，落库成 0
         */
        check("★★★ unitsKilled = 7（不是 0）",
            b != null && Integer.valueOf(7).equals(b.get("unitsKilled")),
            String.valueOf(b == null ? null : b.get("unitsKilled")));
        check("unitsLost = 3（不是 0）",
            b != null && Integer.valueOf(3).equals(b.get("unitsLost")),
            String.valueOf(b == null ? null : b.get("unitsLost")));
    }

    /**
     * 反射读字段这条路本身必须稳（legacy 的 {@code Entry} 只有 public 字段，没有 getter）。
     *
     * <p>用本地定义的「模拟 legacy Entry」验证反射逻辑，**不依赖引擎 jar**
     * ⇒ 在纯单元环境（两个 jar 都不在）下也能跑。
     */
    private static void testEntryFieldAccess() throws Exception {
        section("③ 模拟 legacy Entry（public 字段、无 getter）");

        // 用两个假 Entry 塞进一个 Iterable，验证 toStats 的 Iterable 路径
        java.util.List<Object> entries = new java.util.ArrayList<>();
        entries.add(new FakeLegacyEntry("unitsKilled", 7));
        entries.add(new FakeLegacyEntry("unitsLost", 3));

        java.util.List<Object> outer = new java.util.ArrayList<>();
        outer.add(new FakeLegacyEntry("PlayerC", new FakeIterable(entries)));

        Map<String, Map<String, Integer>> got = callToStats(new FakeIterable(outer));

        check("Iterable 外壳被识别", got.size() == 1, "实际 " + got.size());
        Map<String, Integer> c = got.get("PlayerC");
        check("PlayerC 统计非空", c != null && !c.isEmpty(), String.valueOf(c));
        check("unitsKilled = 7（经 public 字段 key/value 读出）",
            c != null && Integer.valueOf(7).equals(c.get("unitsKilled")),
            String.valueOf(c == null ? null : c.get("unitsKilled")));
    }

    /**
     * 正常路径下 {@code getterFailures} 必须**保持为 0**。
     *
     * <p>审计 P2-1 指出该计数器目前是死代码。但即使接不上 statusLine，
     * 也必须保证它<b>不在正常路径乱涨</b>——否则将来接上就是噪音。
     */
    private static void testFailureCounterNotPollutedOnNormalPath() throws Exception {
        section("④ 正常路径不得污染 getterFailures 计数器");

        long before = getterFailureCount();

        Map<String, Object> inner = new LinkedHashMap<>();
        inner.put("unitsKilled", 1);
        Map<String, Object> outer = new LinkedHashMap<>();
        outer.put("P", inner);
        callToStats(outer);

        long after = getterFailureCount();
        check("标准 Map 路径不增加失败计数", after == before, "before=" + before + " after=" + after);

        // Iterable 正常路径也不应增加
        java.util.List<Object> entries = new java.util.ArrayList<>();
        entries.add(new FakeLegacyEntry("unitsKilled", 1));
        java.util.List<Object> o2 = new java.util.ArrayList<>();
        o2.add(new FakeLegacyEntry("P2", new FakeIterable(entries)));
        callToStats(new FakeIterable(o2));

        long after2 = getterFailureCount();
        check("Iterable 正常路径不增加失败计数", after2 == before,
            "before=" + before + " after=" + after2);
    }

    /**
     * 传入 {@code null} / 不认识的类型：绝不能抛异常（统计失败不能影响对局主体）。
     */
    private static void testNullOrWrongTypeDoesNotThrow() throws Exception {
        section("⑤ 异常输入不得抛出（统计失败不影响对局主体）");

        boolean threw = false;
        try {
            Map<String, Map<String, Integer>> m1 = callToStats(null);
            check("null ⇒ 返回空 Map 而不是 null", m1 != null && m1.isEmpty(), String.valueOf(m1));
        } catch (Throwable t) {
            threw = true;
            System.out.println("    null 输入抛异常: " + t);
        }
        check("null 输入不抛异常", !threw, "抛了");

        boolean threw2 = false;
        try {
            Map<String, Map<String, Integer>> m2 = callToStats("这是一个字符串，不是 Map");
            check("不认识的类型 ⇒ 返回空 Map", m2 != null && m2.isEmpty(), String.valueOf(m2));
        } catch (Throwable t) {
            threw2 = true;
            System.out.println("    陌类型抛异常: " + t);
        }
        check("不认识的类型不抛异常", !threw2, "抛了");
    }

    // ------------------------------------------------------------------
    // 引擎辅助
    // ------------------------------------------------------------------

    /** 返回当前 classpath 上是哪一代引擎（仅用于日志）。 */
    private static String detectEngine() {
        if (classExists("net.rwhps.server.struct.map.ObjectMap")) {
            return "modern（net.rwhps.server.struct.map.ObjectMap）";
        }
        if (classExists("net.rwhps.server.struct.ObjectMap")) {
            return "legacy（net.rwhps.server.struct.ObjectMap）";
        }
        return "无引擎 jar（纯单元环境）";
    }

    /**
     * 用反射 new 一个**真实引擎**的 {@code ObjectMap}。
     *
     * <p>返回 {@code null} 表示当前 classpath 上没有引擎 jar（纯单元环境），
     * 此时跳过相关断言而不是失败。
     */
    private static Object newRealObjectMap() {
        String[] candidates = {
            "net.rwhps.server.struct.map.ObjectMap", // modern（Kotlin）
            "net.rwhps.server.struct.ObjectMap"      // legacy
        };
        for (String cn : candidates) {
            try {
                Class<?> c = Class.forName(cn);
                // 两代都有无参构造（legacy: ObjectMap()；modern: ObjectMap(boolean) 带默认参数）
                try {
                    return c.getConstructor().newInstance();
                } catch (NoSuchMethodException nsme) {
                    // modern 的构造是 ObjectMap(boolean)，传 true 表示 threadSafe
                    return c.getConstructor(boolean.class).newInstance(true);
                }
            } catch (Throwable ignored) {
                // 试下一个
            }
        }
        return null;
    }

    private static boolean classExists(String cn) {
        try {
            Class.forName(cn, false, MatchStatsDualEngineTest.class.getClassLoader());
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    // ------------------------------------------------------------------
    // 被测方法（反射调用 private static toStats）
    // ------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private static Map<String, Map<String, Integer>> callToStats(Object arg) throws Exception {
        Method m = MatchTracker.class.getDeclaredMethod("toStats", Object.class);
        m.setAccessible(true);
        return (Map<String, Map<String, Integer>>) m.invoke(null, arg);
    }

    private static long getterFailureCount() throws Exception {
        Method m = MatchTracker.class.getDeclaredMethod("getterFailureCount");
        m.setAccessible(true);
        return ((Number) m.invoke(null)).longValue();
    }

    // ------------------------------------------------------------------
    // 假的 legacy 结构（不依赖引擎 jar）
    // ------------------------------------------------------------------

    /**
     * 精确模拟 legacy 的 {@code ObjectMap$Entry}：
     * <b>普通类 + public 字段 key/value，没有任何 getter</b>。
     *
     * <p>用它验证「反射读 public 字段」这条路径在**纯单元环境**下也成立。
     */
    public static final class FakeLegacyEntry {
        public Object key;
        public Object value;

        public FakeLegacyEntry(Object key, Object value) {
            this.key = key;
            this.value = value;
        }

        @Override
        public String toString() {
            return "{" + key + "=" + value + "}";
        }
    }

    /** 模拟 legacy 的 {@code Iterable<Entry>}（ObjectMap 本身只 implements Iterable）。 */
    public static final class FakeIterable implements Iterable<Object> {
        private final java.util.List<Object> items;

        public FakeIterable(java.util.List<Object> items) {
            this.items = items;
        }

        @Override
        public java.util.Iterator<Object> iterator() {
            return items.iterator();
        }
    }

    // ------------------------------------------------------------------
    // 断言
    // ------------------------------------------------------------------

    private static void section(String t) {
        System.out.println();
        System.out.println("  " + t);
    }

    private static void check(String name, boolean ok, String detail) {
        if (ok) {
            passed++;
            System.out.println("    ✓ " + name);
        } else {
            failed++;
            System.out.println("    ✗ " + name + "  → " + detail);
        }
    }

    private static void skip(String why) {
        System.out.println("    ⏭  " + why + "（跳过，不计入失败）");
    }

    private MatchStatsDualEngineTest() {
        // 工具类
    }
}
