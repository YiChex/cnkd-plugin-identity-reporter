package cnkd.identity;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 攒批效果实测 —— 对比「修复前语义」与「修复后语义」的批大小。
 *
 * <p>这是对 P0-2（攒批失效）的<b>量化证据</b>，不是单元测试：
 * 它直接驱动 {@link EventQueue}，模拟「每 300ms 进 1 人、持续 6 秒」的
 * 进服节奏，分别按两种 poll 语义收集批次，最后打印批大小对比。
 *
 * <p>为什么值得单独写：设计文档给出的预期是「每 300ms 1 人 → 批大小 ≈6.7」，
 * 该数字此前<b>没有可复现产物</b>（见文档 §5.2）。本程序把那个数字变成
 * 可复跑的证据。
 */
public final class BatchLingerBench {

    public static void main(String[] args) throws Exception {
        System.out.println("=== 攒批效果实测（每 300ms 进 1 人，共 6 秒）===\n");

        // 修复前语义 = lingerMs 0（首条即返回）
        Result before = run(0L, 300L, 20);
        // 修复后语义 = lingerMs 2000（默认配置）
        Result after = run(2000L, 300L, 20);

        System.out.println("\n--- 对比 ---");
        System.out.printf("修复前(linger=0)   : %d 条数据 → %d 次批交付，平均批大小 %.2f%n",
            before.records, before.batches, before.avgBatch());
        System.out.printf("修复后(linger=2000): %d 条数据 → %d 次批交付，平均批大小 %.2f%n",
            after.records, after.batches, after.avgBatch());
        // POST 次数降低倍数 = 批交付次数之比（不是平均批大小之比）
        System.out.printf("POST 次数降低       : %.1f 倍（%d → %d 次）%n",
            (double) before.batches / after.batches, before.batches, after.batches);

        boolean ok = true;
        // 核心断言：修复前批大小恒为 1，修复后必须 > 1
        ok &= check("修复前平均批大小 ≈ 1（攒批确实失效）", before.avgBatch() < 1.5);
        ok &= check("修复后平均批大小 > 1（攒批生效）", after.avgBatch() > 1.5);
        ok &= check("修复后批大小显著大于修复前", after.avgBatch() > before.avgBatch() * 2);
        ok &= check("数据不丢失：两种模式记录数一致",
            before.records == after.records && after.records == 20);

        System.out.println("\n=== " + (ok ? "实测通过" : "实测失败") + " ===");
        if (!ok) {
            System.exit(1);
        }
    }

    private static final class Result {
        int records;
        int batches;
        double avgBatch() {
            return batches == 0 ? 0 : (double) records / batches;
        }
    }

    /**
     * 跑一轮：按 intervalMs 投放 total 条，用给定 linger 收集直到取完。
     */
    private static Result run(long lingerMs, long intervalMs, int total) throws Exception {
        EventQueue q = new EventQueue(4096);
        Result r = new Result();

        Thread feeder = new Thread(() -> {
            try {
                for (int i = 0; i < total; i++) {
                    Payload.Observation o = new Payload.Observation();
                    o.connectHexId = "ID_" + i;
                    o.name = "玩家" + i;
                    o.at = System.currentTimeMillis();
                    q.offer(o);
                    Thread.sleep(intervalMs);
                }
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }, "bench-feeder");
        feeder.setDaemon(true);
        feeder.start();

        // 收集：直到拿到全部 total 条
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (r.records < total && System.nanoTime() < deadline) {
            EventQueue.Batch b = q.poll(100, 500, lingerMs);
            if (!b.isEmpty()) {
                r.batches++;
                r.records += b.observations.size() + b.matches.size();
            }
        }
        feeder.join(2000);

        System.out.printf("  linger=%-5d → %d 条 / %d 批 / 平均 %.2f%n",
            lingerMs, r.records, r.batches, r.avgBatch());
        return r;
    }

    private static boolean check(String label, boolean ok) {
        System.out.println((ok ? "  [PASS] " : "  [FAIL] ") + label);
        return ok;
    }
}
