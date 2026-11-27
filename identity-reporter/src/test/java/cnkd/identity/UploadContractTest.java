package cnkd.identity;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * ★★ 上报链路契约测试：批次切分 + 响应体解析。
 *
 * <h2>为什么必须有这个测试</h2>
 *
 * 平台的 {@code ingestBatchSchema} 用 zod {@code .max()} 限制单批条数
 * （观测 1000 / 对局 100），超限时 {@code safeParse} <b>整体失败</b>
 * （不截断），返回 {@code status:"rejected"} 且 <b>HTTP 200</b>。
 *
 * 插件修复前只看状态码，于是：
 * <ol>
 *   <li>关停落盘用无上限的 {@code queue.drain()} 把残余打成一批
 *       （最多 2867 条观测）→ <b>整批被拒</b>；</li>
 *   <li>插件认为成功 → 补传时 {@code buffer.remove(f)} <b>删掉缓冲文件</b>
 *       → <b>数据永久消失且无任何痕迹</b>。</li>
 * </ol>
 *
 * <p>本测试用<b>真实平台响应体样本</b>驱动 {@code verdictOf}，
 * 并验证切分逻辑确实按上限拆分。
 *
 * <p>⚠️ 与既有测试的差别：既有的 {@code PlatformContractTest} 只验证
 * <b>请求</b>侧的字段契约；本测试验证<b>响应</b>侧的处置语义 ——
 * 那是修复前完全没被覆盖的一半。
 */
public final class UploadContractTest {

    private static int passed = 0;
    private static int failed = 0;

    private static void check(String label, boolean ok, String detail) {
        if (ok) {
            passed++;
            System.out.println("  [PASS] " + label);
        } else {
            failed++;
            System.out.println("  [FAIL] " + label + (detail.isEmpty() ? "" : "  -> " + detail));
        }
    }

    private static void check(String label, boolean ok) {
        check(label, ok, "");
    }

    public static void main(String[] args) throws Exception {
        System.out.println("=== 上报链路契约测试 ===");

        Uploader uploader = newUploader();

        // ------------------------------------------------------------------
        System.out.println("\n--- [A] 响应体解析：HTTP 200 的三种语义 ---");
        // ------------------------------------------------------------------
        //
        // 样本取自平台真实响应形状（见 ingest.service.ts 的返回结构）。

        check("★ status=accepted → ACCEPTED",
            verdict(uploader, "{\"ok\":true,\"data\":{\"status\":\"accepted\",\"received\":5}}")
                .equals("ACCEPTED"));

        check("★★ status=rejected → REJECTED（修复前被当成功）",
            verdict(uploader, "{\"ok\":true,\"data\":{\"status\":\"rejected\","
                + "\"received\":0,\"skipped\":0}}").equals("REJECTED"));

        check("★★ status=partial → PARTIAL（有记录被跳过）",
            verdict(uploader, "{\"ok\":true,\"data\":{\"status\":\"partial\","
                + "\"received\":990,\"skipped\":10}}").equals("PARTIAL"));

        // ---- 保守方向：看不懂就当作接收 ----
        //
        // 这很重要：若把「响应体看不懂」当失败，服务端一改响应格式
        // 插件就会**无限重传**（失败→落盘→补传→再失败）。
        check("★ 空响应体 → ACCEPTED（保守：不制造重传风暴）",
            verdict(uploader, "").equals("ACCEPTED"));
        check("★ 非 JSON → ACCEPTED（保守）",
            verdict(uploader, "<html>502</html>").equals("ACCEPTED"));
        check("★ 无 status 字段 → ACCEPTED（保守）",
            verdict(uploader, "{\"ok\":true,\"data\":{\"received\":1}}").equals("ACCEPTED"));
        check("★ status 为未知值 → ACCEPTED（保守）",
            verdict(uploader, "{\"data\":{\"status\":\"weird\"}}").equals("ACCEPTED"));

        // ---- 顶层直接带 status 也要认（平台结构变化时的兼容）----
        check("★ status 在顶层也能识别（兼容）",
            verdict(uploader, "{\"status\":\"rejected\"}").equals("REJECTED"));

        // ---- 大小写不敏感 ----
        check("★ 大小写不敏感（Rejected / REJECTED）",
            verdict(uploader, "{\"data\":{\"status\":\"Rejected\"}}").equals("REJECTED")
                && verdict(uploader, "{\"data\":{\"status\":\"REJECTED\"}}").equals("REJECTED"));

        // ------------------------------------------------------------------
        System.out.println("\n--- [B] 批次切分：按平台上限拆分 ---");
        // ------------------------------------------------------------------

        // B1. 未超限 → 原样返回（不拆分，避免无谓的多一次请求）
        Payload small = new Payload();
        for (int i = 0; i < 100; i++) {
            small.observations.add(new Payload.Observation());
        }
        List<Payload> parts1 = split(uploader, small);
        check("★ 未超限（100 观测）→ 不拆分", parts1.size() == 1,
            "拆成了 " + parts1.size() + " 批");

        // B2. 观测超限 → 按 1000 拆分
        //
        // 这正是关停落盘的场景：queue.drain() 可产生最多 2867 条观测。
        Payload big = new Payload();
        for (int i = 0; i < 2867; i++) {
            big.observations.add(new Payload.Observation());
        }
        List<Payload> parts2 = split(uploader, big);
        check("★★ 2867 观测 → 拆成 3 批（1000+1000+867）", parts2.size() == 3,
            "拆成了 " + parts2.size() + " 批");
        int total2 = 0;
        boolean allWithinLimit = true;
        for (Payload p : parts2) {
            total2 += p.observations.size();
            if (p.observations.size() > 1000) {
                allWithinLimit = false;
            }
        }
        check("★★ 每批都不超过平台上限 1000", allWithinLimit);
        check("★★ 拆分后**总数不变**（一条都没丢）", total2 == 2867,
            "拆分后 " + total2 + " 条");

        // B3. 对局超限 → 按 100 拆分
        Payload bigMatch = new Payload();
        for (int i = 0; i < 250; i++) {
            bigMatch.matches.add(new Payload.Match());
        }
        List<Payload> parts3 = split(uploader, bigMatch);
        check("★★ 250 对局 → 拆成 3 批（100+100+50）", parts3.size() == 3,
            "拆成了 " + parts3.size() + " 批");
        int total3 = 0;
        boolean matchWithinLimit = true;
        for (Payload p : parts3) {
            total3 += p.matches.size();
            if (p.matches.size() > 100) {
                matchWithinLimit = false;
            }
        }
        check("★★ 每批对局不超过 100", matchWithinLimit);
        check("★ 拆分后对局总数不变", total3 == 250, "拆分后 " + total3 + " 条");

        // B4. 观测与对局同时超限 → 各自成批
        Payload both = new Payload();
        for (int i = 0; i < 1500; i++) {
            both.observations.add(new Payload.Observation());
        }
        for (int i = 0; i < 150; i++) {
            both.matches.add(new Payload.Match());
        }
        List<Payload> parts4 = split(uploader, both);
        // 1500 → 2 批观测；150 → 2 批对局；共 4 批
        check("★★ 观测与对局同时超限 → 共 4 批（2+2）", parts4.size() == 4,
            "拆成了 " + parts4.size() + " 批");
        int obsTotal = 0, matchTotal = 0;
        for (Payload p : parts4) {
            obsTotal += p.observations.size();
            matchTotal += p.matches.size();
            // 每批不应同时含观测与对局（分开成批，便于推理）
            check("", p.observations.isEmpty() || p.matches.isEmpty(),
                "同一批里混了观测与对局");
        }
        check("★ 观测总数保持 1500", obsTotal == 1500, String.valueOf(obsTotal));
        check("★ 对局总数保持 150", matchTotal == 150, String.valueOf(matchTotal));

        // B5. 边界：恰好等于上限 → 不拆分
        Payload exact = new Payload();
        for (int i = 0; i < 1000; i++) {
            exact.observations.add(new Payload.Observation());
        }
        check("★ 边界：恰好 1000 观测 → 不拆分（不浪费一次请求）",
            split(uploader, exact).size() == 1);

        // B6. 边界：上限 +1 → 拆成 2 批
        Payload over = new Payload();
        for (int i = 0; i < 1001; i++) {
            over.observations.add(new Payload.Observation());
        }
        check("★ 边界：1001 观测 → 拆成 2 批",
            split(uploader, over).size() == 2);

        // ------------------------------------------------------------------
        System.out.println("\n--- [C] ★★ 负向对照：证明上面的断言有区分力 ---");
        // ------------------------------------------------------------------
        //
        // 若 verdictOf 恒定返回 ACCEPTED（即修复前的行为），
        // 那么 rejected/partial 的断言会失败 —— 这正是它们存在的意义。

        boolean rejectedDetected = verdict(uploader,
            "{\"data\":{\"status\":\"rejected\"}}").equals("REJECTED");
        check("★★ 负向对照：verdictOf 对 rejected 不是恒真的 ACCEPTED",
            rejectedDetected, "若恒返回 ACCEPTED 说明解析没生效");

        // 拆分上限必须真实生效：构造一个必然超限的载荷，
        // 断言「若按上限切分则每批都合规」——若 split 是空操作，这里会失败。
        boolean splitActuallyWorks = parts2.size() > 1;
        check("★★ 负向对照：split 不是空操作（2867 条确实被拆开）",
            splitActuallyWorks, "若返回 1 批说明切分没生效");

        System.out.println("\n=== 结果 ===");
        System.out.println("通过 " + passed + " / 失败 " + failed);
        if (failed > 0) {
            System.exit(1);
        }
    }

    /** 反射调用私有 verdictOf，返回枚举名。 */
    private static String verdict(Uploader u, String body) throws Exception {
        Method m = Uploader.class.getDeclaredMethod("verdictOf", String.class);
        m.setAccessible(true);
        Object v = m.invoke(u, body);
        return String.valueOf(v);
    }

    /** 反射调用私有 splitByPlatformLimits。 */
    @SuppressWarnings("unchecked")
    private static List<Payload> split(Uploader u, Payload p) throws Exception {
        Method m = Uploader.class.getDeclaredMethod("splitByPlatformLimits", Payload.class);
        m.setAccessible(true);
        return (List<Payload>) m.invoke(u, p);
    }

    private static Uploader newUploader() throws Exception {
        PluginConfig cfg = new PluginConfig();
        cfg.endpoint = "https://example.invalid/api/v1/ingest/v1/batch";
        cfg.serverId = "srv_test";
        cfg.token = "tok_test";
        cfg.uploadEnabled = true;

        LogSink log = new LogSink() {
            @Override public void info(String m) { }
            @Override public void warn(String m) { }
            @Override public void error(String m) { }
            @Override public void error(String m, Throwable t) { }
        };

        // LocalBuffer 需要目录；用临时目录
        // ⚠️ 构造签名是 `(Path dataDir, int maxMb, LogSink log)` ——
        //    第二个参数是**int 上限**，不是 PluginConfig。
        java.nio.file.Path tmp = java.nio.file.Files.createTempDirectory("cnkd-upload-test");
        LocalBuffer buffer = new LocalBuffer(tmp, cfg.bufferMaxMb, log);
        return new Uploader(cfg, buffer, log);
    }
}
