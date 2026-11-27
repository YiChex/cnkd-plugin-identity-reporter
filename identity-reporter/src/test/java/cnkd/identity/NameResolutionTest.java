package cnkd.identity;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 名字映射解析测试 —— 重点验证同名歧义处理。
 *
 * <p>服务端<b>没有</b>玩家名唯一性校验（Event.kt:62 只检查非空与长度 ≤30），
 * 所以同名玩家可以同时在场。这会让「按名字翻译 ID」产生错配。
 * 本测试确认插件在这种情况下<b>拒绝猜测</b>而不是随便挑一个。
 */
public final class NameResolutionTest {

    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) throws Exception {
        System.out.println("=== 名字映射解析测试 ===\n");

        testUniqueNameResolves();
        testUnknownNameStaysUnmapped();
        testDuplicateNamesInRosterAreAmbiguous();
        testRosterTakesPriorityOverGlobalIndex();
        testGlobalIndexIsFallback();
        testAiDetection();

        System.out.println("\n=== 结果 ===");
        System.out.println("通过 " + passed + " / 失败 " + failed);
        if (failed > 0) {
            System.exit(1);
        }
    }

    // ------------------------------------------------------------------

    /** 唯一名字：本局名单里有，应解析成功。 */
    private static void testUniqueNameResolves() throws Exception {
        MatchTracker t = new MatchTracker(silentLog());
        t.onGameStart();
        t.onPlayerPresent("玩家甲", "ID_AAA", false, 0);

        Resolved r = resolve(t, "玩家甲", new NameIndex());
        check("唯一名字可解析", "ID_AAA".equals(r.connectHexId) && !r.ambiguous);
    }

    /** 本局名单和全局映射都没有：应为 unmapped，不是 ambiguous。 */
    private static void testUnknownNameStaysUnmapped() throws Exception {
        MatchTracker t = new MatchTracker(silentLog());
        t.onGameStart();
        t.onPlayerPresent("玩家甲", "ID_AAA", false, 0);

        ResolveResult r = resolveRaw(t, "陌生人", new NameIndex());
        check("陌生人保持 unmapped", r.connectHexId == null && !r.ambiguous);
    }

    /** ★ 核心：同名两人同局 → 必须 ambiguous，不能瞎猜。 */
    private static void testDuplicateNamesInRosterAreAmbiguous() throws Exception {
        MatchTracker t = new MatchTracker(silentLog());
        t.onGameStart();
        // 两个不同 ID 的玩家用了同一个名字
        t.onPlayerPresent("小明", "ID_FIRST", false, 0);
        t.onPlayerPresent("小明", "ID_SECOND", false, 1);

        ResolveResult r = resolveRaw(t, "小明", new NameIndex());
        check("同名两人 → 拒绝猜测（ambiguous）",
            r.connectHexId == null && r.ambiguous);
    }

    /** 本局名单优先于全局映射（全局映射可能过期/串号）。 */
    private static void testRosterTakesPriorityOverGlobalIndex() throws Exception {
        MatchTracker t = new MatchTracker(silentLog());
        t.onGameStart();
        t.onPlayerPresent("玩家甲", "ID_ROSTER", false, 0);

        NameIndex global = new NameIndex();
        global.remember("玩家甲", "ID_STALE");   // 过期的全局记录

        Resolved r = resolve(t, "玩家甲", global);
        check("本局名单优先于全局映射", "ID_ROSTER".equals(r.connectHexId));
    }

    /** 本局名单没有时，回落到全局映射。 */
    private static void testGlobalIndexIsFallback() throws Exception {
        MatchTracker t = new MatchTracker(silentLog());
        t.onGameStart();
        // 本局名单为空

        NameIndex global = new NameIndex();
        global.remember("玩家乙", "ID_GLOBAL");

        Resolved r = resolve(t, "玩家乙", global);
        check("全局映射兜底生效", "ID_GLOBAL".equals(r.connectHexId) && !r.ambiguous);
    }

    /** AI 识别。 */
    private static void testAiDetection() {
        check("AI 名字识别", NameIndex.isAiName("AI-简单"));
        check("AI ID 识别", NameIndex.isAiId("AI-x7Kp2mQ9"));
        check("真人名字不误判", !NameIndex.isAiName("小明"));
        check("真人 ID 不误判", !NameIndex.isAiId("A1B2C3D4"));
    }

    // ------------------------------------------------------------------

    /** 通过反射调用私有的 resolveIdentity。 */
    private static Resolved resolve(MatchTracker t, String name, NameIndex idx) throws Exception {
        ResolveResult r = resolveRaw(t, name, idx);
        if (r.ambiguous) {
            return new Resolved(null, true);
        }
        return new Resolved(r.connectHexId, false);
    }

    private static final class Resolved {
        final String connectHexId;
        final boolean ambiguous;

        Resolved(String id, boolean amb) {
            this.connectHexId = id;
            this.ambiguous = amb;
        }
    }

    private static final class ResolveResult {
        String connectHexId;
        boolean ambiguous;
    }

    @SuppressWarnings("unchecked")
    private static ResolveResult resolveRaw(MatchTracker t, String name, NameIndex idx)
            throws Exception {
        // currentRosterEntries() 是 private，用反射拿
        Method rosterM = MatchTracker.class.getDeclaredMethod("currentRosterEntries");
        rosterM.setAccessible(true);
        List<NameIndex.Entry> roster = (List<NameIndex.Entry>) rosterM.invoke(t);

        Method m = MatchTracker.class.getDeclaredMethod(
            "resolveIdentity", String.class, List.class, NameIndex.class);
        m.setAccessible(true);
        Object out = m.invoke(t, name, roster, idx);

        // out 是私有内部类 Resolved
        java.lang.reflect.Field fId = out.getClass().getDeclaredField("connectHexId");
        java.lang.reflect.Field fAmb = out.getClass().getDeclaredField("ambiguous");
        fId.setAccessible(true);
        fAmb.setAccessible(true);

        ResolveResult r = new ResolveResult();
        r.connectHexId = (String) fId.get(out);
        r.ambiguous = fAmb.getBoolean(out);
        return r;
    }

    private static LogSink silentLog() {
        return new LogSink() {
            @Override public void info(String m) { }
            @Override public void warn(String m) { System.out.println("    [warn] " + m); }
            @Override public void error(String m) { System.out.println("    [error] " + m); }
            @Override public void error(String m, Throwable t) { System.out.println("    [error] " + m); }
        };
    }

    private static void check(String label, boolean ok) {
        if (ok) {
            passed++;
            System.out.println("  [PASS] " + label);
        } else {
            failed++;
            System.out.println("  [FAIL] " + label);
        }
    }
}
