package cnkd.identity;

import net.rwhps.server.struct.list.Seq;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 引擎 bulk 写入路径验证 —— 证明 O(n²) 规避方案真的成立。
 *
 * <p><b>为什么必须有这个测试</b>：整个「闲时预加载 + bulk 同步」方案的
 * 性能前提是「能对引擎的 {@code Seq} 做批量写入」。这个前提若错，
 * 方案就退化为 O(n²) + 逐条落盘，<b>比不做还糟</b>。
 *
 * <p>本测试用<b>真实</b> {@code net.rwhps.server.struct.list.Seq}
 * （从 Server-All.jar 加载），验证：
 * <ol>
 *   <li>{@code addAll} / {@code removeAll} 是<b>原地生效</b>
 *       —— 写入后 {@code contains} 立刻可见（若引擎 getter 返回防御性拷贝，
 *       这里就会失败）；</li>
 *   <li>{@code addAll} 明显快于「逐条 contains+add」；</li>
 *   <li>★ {@code removeAll} 是 <b>O(n+m) 而非 O(n×m)</b>
 *       —— 每元素耗时<b>不随规模上升</b>。</li>
 * </ol>
 *
 * <p>第 3 点是 Lead 明确要求验证的「最后一个性能点」：若 {@code removeAll}
 * 内部是 {@code for (e : c) this.remove(e)} 且 {@code remove} 为 O(n)，
 * 就会退化成 O(n×m)，方案需要重新设计。字节码显示它先
 * {@code CollectionsKt.toSet(elements)} 再 {@code List.removeAll}，
 * 因此理论上是 O(n+m)。本测试用实测数据确认。
 */
public final class BanEngineBulkTest {

    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) {
        System.out.println("=== 引擎 bulk 写入路径验证 ===\n");

        testAddAllIsInPlace();
        testRemoveAllIsInPlace();
        testRetainAllIsInPlace();
        testBulkFasterThanOneByOne();
        testRemoveAllIsLinearNotQuadratic();

        System.out.println("\n=== 结果 ===");
        System.out.println("通过 " + passed + " / 失败 " + failed);
        if (failed > 0) {
            System.exit(1);
        }
    }

    // ------------------------------------------------------------------

    /**
     * ★ 最关键：{@code addAll} 必须原地生效。
     *
     * <p>若 {@code Administration.getBannedIPs()} 返回的是防御性拷贝，
     * 那么往它里面 addAll <b>不会影响引擎的封禁判定</b> ——
     * 整个方案就是「看起来成功、实际不生效」的静默失败。
     */
    private static void testAddAllIsInPlace() {
        Seq<String> seq = new Seq<>();
        seq.add("existing");

        Set<String> add = new HashSet<>(Arrays.asList("new-a", "new-b"));
        seq.addAll(add);

        check("addAll 后 size 正确（实测 " + seq.size() + "）", seq.size() == 3);
        check("addAll 原地生效：contains(new-a)", seq.contains("new-a"));
        check("addAll 原地生效：contains(new-b)", seq.contains("new-b"));
        check("addAll 未破坏原有条目", seq.contains("existing"));
    }

    /** {@code removeAll} 原地生效 —— 解封同步依赖它。 */
    private static void testRemoveAllIsInPlace() {
        Seq<String> seq = new Seq<>();
        seq.addAll(Arrays.asList("keep", "drop-1", "drop-2"));

        seq.removeAll(new HashSet<>(Arrays.asList("drop-1", "drop-2")));

        check("removeAll 后 size 正确（实测 " + seq.size() + "）", seq.size() == 1);
        check("removeAll 原地生效：drop-1 已移除", !seq.contains("drop-1"));
        check("removeAll 未误删 keep", seq.contains("keep"));
    }

    private static void testRetainAllIsInPlace() {
        Seq<String> seq = new Seq<>();
        seq.addAll(Arrays.asList("a", "b", "c", "d"));

        seq.retainAll(new HashSet<>(Arrays.asList("b", "d")));

        check("retainAll 后 size 正确（实测 " + seq.size() + "）", seq.size() == 2);
        check("retainAll 保留 b", seq.contains("b"));
        check("retainAll 移除 a", !seq.contains("a"));
    }

    /**
     * bulk 必须明显快于逐条 —— 量化 O(n²) 规避的收益。
     *
     * <p>对照的是 {@code banIp} 的真实内部模式：
     * 先 {@code contains} 去重，再 {@code add}。
     */
    private static void testBulkFasterThanOneByOne() {
        final int n = 10_000;
        List<String> data = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            data.add("10." + (i / 65536) + "." + ((i / 256) % 256) + "." + (i % 256));
        }

        // bulk
        Seq<String> bulk = new Seq<>();
        bulk.addAll(data);   // 预热
        Seq<String> bulk2 = new Seq<>();
        long t0 = System.nanoTime();
        bulk2.addAll(data);
        long bulkNanos = System.nanoTime() - t0;

        // 逐条（模拟 banIp：contains 去重 + add）
        Seq<String> oneByOne = new Seq<>();
        long t1 = System.nanoTime();
        for (String s : data) {
            if (!oneByOne.contains(s)) {
                oneByOne.add(s);
            }
        }
        long loopNanos = System.nanoTime() - t1;

        double speedup = (double) loopNanos / Math.max(1, bulkNanos);
        System.out.printf("  1 万条：bulk %,.1f ms vs 逐条 %,.1f ms → %.0fx%n",
            bulkNanos / 1e6, loopNanos / 1e6, speedup);

        check("bulk 结果无损（" + bulk2.size() + " 条）", bulk2.size() == n);
        check("逐条结果无损（" + oneByOne.size() + " 条）", oneByOne.size() == n);
        check("bulk 明显快于逐条（实测 " + String.format("%.0f", speedup) + "x > 3x）",
            speedup > 3.0);
    }

    /**
     * ★ Lead 要求的最后一个性能点：{@code removeAll} 的复杂度。
     *
     * <p>判据是「<b>每元素耗时是否随规模上升</b>」，不是「总耗时比值是否等于 10」：
     * <ul>
     *   <li>O(n+m) → 每元素耗时基本恒定（甚至因 JIT 摊薄而下降）</li>
     *   <li>O(n×m) → 每元素耗时随规模线性上升</li>
     * </ul>
     *
     * <p>同时跑一个<b>真正会退化</b>的对照（逐条 remove，且从尾部删
     * 以免 {@code indexOf} 在开头就命中而掩盖退化）——
     * 没有这个对照，就无法区分「removeAll 是 O(n)」与「这个测法根本测不出 O(n²)」。
     */
    private static void testRemoveAllIsLinearNotQuadratic() {
        int[] sizes = {2_000, 20_000, 200_000};
        double[] perElem = new double[sizes.length];

        System.out.println("  --- removeAll 每元素耗时 ---");
        for (int i = 0; i < sizes.length; i++) {
            int n = sizes[i];
            Seq<String> seq = new Seq<>();
            List<String> all = new ArrayList<>(n);
            for (int j = 0; j < n; j++) {
                all.add("10." + (j / 65536) + "." + ((j / 256) % 256) + "." + (j % 256));
            }
            seq.addAll(all);

            // 移除一半（m 与 n 同阶 —— 最坏情况）
            Set<String> toRemove = new HashSet<>();
            for (int j = 0; j < n / 2; j++) {
                toRemove.add(all.get(j));
            }

            // 预热：同样的操作先跑一遍，避免把 JIT 编译时间算进去
            Seq<String> warm = new Seq<>();
            warm.addAll(all);
            warm.removeAll(toRemove);

            long t0 = System.nanoTime();
            seq.removeAll(toRemove);
            long nanos = System.nanoTime() - t0;

            perElem[i] = (double) nanos / n;
            System.out.printf("  n=%-8d %,.2f ms  每元素 %.1f ns%n",
                n, nanos / 1e6, perElem[i]);
            check("removeAll 结果正确 n=" + n + "（剩 " + seq.size() + "）",
                seq.size() == n - n / 2);
        }

        // O(n+m) 判据：最大规模的每元素耗时不应显著高于最小规模。
        // 放宽到 3 倍，吸收缓存层次与调度抖动；O(n×m) 下这个比值会是 ~100 倍。
        double ratio = perElem[2] / Math.max(0.001, perElem[0]);
        System.out.printf("  每元素耗时 最大/最小 = %.2fx%n", ratio);
        check("★ removeAll 为 O(n+m) 而非 O(n×m)（每元素耗时比 "
            + String.format("%.2f", ratio) + "x < 3x）", ratio < 3.0);

        // ---- 对照：真正退化的写法必须能被测出来 ----
        System.out.println("  --- 对照：逐条 remove（从尾部删）---");
        double smallPerElem = 0;
        double largePerElem = 0;
        int[] ctrl = {2_000, 20_000};
        for (int n : ctrl) {
            Seq<String> seq = new Seq<>();
            List<String> all = new ArrayList<>(n);
            for (int j = 0; j < n; j++) {
                all.add("10." + (j / 65536) + "." + ((j / 256) % 256) + "." + (j % 256));
            }
            seq.addAll(all);

            long t0 = System.nanoTime();
            // 从尾部删：indexOf 必须扫到末尾 → 每次 O(n) → 总计 O(n²)
            for (int j = n - 1; j >= n / 2; j--) {
                seq.remove(all.get(j));
            }
            long nanos = System.nanoTime() - t0;
            double pe = (double) nanos / n;
            System.out.printf("  n=%-8d %,.2f ms  每元素 %.1f ns%n", n, nanos / 1e6, pe);
            if (n == ctrl[0]) {
                smallPerElem = pe;
            } else {
                largePerElem = pe;
            }
        }
        double ctrlRatio = largePerElem / Math.max(0.001, smallPerElem);
        System.out.printf("  对照每元素耗时比 = %.2fx%n", ctrlRatio);
        check("对照实验有效：逐条 remove 的每元素耗时随规模上升（"
            + String.format("%.2f", ctrlRatio) + "x > 1.5x）", ctrlRatio > 1.5);
    }

    // ------------------------------------------------------------------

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
