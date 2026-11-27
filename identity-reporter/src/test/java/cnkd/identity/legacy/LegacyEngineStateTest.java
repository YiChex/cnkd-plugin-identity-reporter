package cnkd.identity.legacy;

import net.rwhps.server.data.global.Data;
import net.rwhps.server.game.Rules;
import net.rwhps.server.data.player.PlayerManage;

/**
 * ★ 旧版引擎状态读取的**运行时**验证（P2 / P3 回归）。
 *
 * <h2>为什么需要这个测试</h2>
 *
 * P2 和 P3 的共同特征是：**编译通过、单元测试全绿、运行时静默失效**。
 *
 * <pre>
 *   P2: 我用了 Application.getServer() —— 该方法在旧版**不存在**，
 *       反射调用恒抛 NoSuchMethodException，被 catch 吞掉 → 返回 null
 *       → isIdle() 恒 false → 封禁同步 100% 从不执行。
 *
 *   P3: 我断定「旧版拿不到对局状态」→ isRoomPlaying() 恒 false
 *       → MatchTracker 30 秒就提前收尾 → 每局多一条废记录，
 *         且真实记录的 connectHexId 全为 null。
 * </pre>
 *
 * 两者都**不报错**，只在行为上静默偏离。因此必须有测试**真正去调**
 * 这些 API，而不是只检查源码里有没有写。
 *
 * <h2>本测试做什么</h2>
 *
 * 直接调用修复后使用的真实 API 路径，验证：
 * <ol>
 *   <li>{@code Data.game} 可访问（P2 的正确入口）</li>
 *   <li>{@code Rules.getPlayerManage()} 真的能拿到对象（P2 的核心）</li>
 *   <li>{@code Rules.isStartGame()} 真的可调用（P3 的核心）</li>
 *   <li>★ <b>反证</b>：旧版 {@code Application} 确实**没有** {@code getServer()}
 *       —— 锁定「曾经用错的那条路径」，防止有人再改回去</li>
 * </ol>
 *
 * <h2>运行前提</h2>
 *
 * 必须在**旧版引擎 jar** 的 classpath 下运行
 * （见 {@code run-plugin-tests.ps1} 的双引擎分组：本类在
 * {@code cnkd.identity.legacy} 包下，会自动用 legacy jar 编译与运行）。
 *
 * <p>注意：本测试**不启动服务端**，因此 {@code Data.game} 可能为 null
 * （引擎未初始化）。这没关系 —— 我们要验证的是「**API 存在且可调用**」，
 * 而不是「引擎当前处于什么状态」。真正的状态判定已在
 * {@code LegacyServerState} 里做了 null 保护。
 */
public final class LegacyEngineStateTest {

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

    public static void main(String[] args) {
        System.out.println("=== 旧版引擎状态读取验证（P2 / P3 回归）===");

        // ------------------------------------------------------------------
        System.out.println("\n--- [A] ★★ P2：PlayerManage 的正确获取路径必须存在 ---");
        // ------------------------------------------------------------------
        //
        // 修复前的错误路径是 Data.core.getServer().getPlayerManage()。
        // 正确路径是 Data.game.getPlayerManage()。

        try {
            // 1) Data.game 字段存在且类型正确
            Rules rules = Data.game;
            check("★★ Data.game 可访问（类型 " + Rules.class.getSimpleName() + "）", true);

            // 2) Rules.getPlayerManage() 方法存在（这是 P2 的核心）
            java.lang.reflect.Method m = Rules.class.getMethod("getPlayerManage");
            check("★★ Rules.getPlayerManage() 存在，返回 "
                + m.getReturnType().getSimpleName(), true);

            // 3) 方法可调用（rules 可能为 null —— 引擎未启动，属正常）
            if (rules != null) {
                PlayerManage pm = rules.getPlayerManage();
                check("★ 运行时调用 getPlayerManage() 成功（返回 "
                    + (pm == null ? "null（引擎未就绪，正常）" : pm.getClass().getSimpleName()) + "）",
                    true);
            } else {
                check("★ Data.game 为 null（本测试未启动服务端，属正常）", true);
            }
        } catch (Throwable t) {
            check("★★ Data.game / getPlayerManage() 可访问", false, t.toString());
        }

        // ------------------------------------------------------------------
        System.out.println("\n--- [B] ★★ P3：Rules.isStartGame() 必须存在 ---");
        // ------------------------------------------------------------------
        //
        // 修复前我断定「旧版拿不到对局状态」，于是 isRoomPlaying() 恒 false。
        // 实际上旧版**有** Rules.isStartGame()。

        try {
            java.lang.reflect.Method m = Rules.class.getMethod("isStartGame");
            check("★★ Rules.isStartGame() 存在，返回 "
                + m.getReturnType().getSimpleName(), true);
            check("★★ 返回类型是 boolean（可直接用于 isRoomPlaying）",
                m.getReturnType() == boolean.class, m.getReturnType().toString());

            Rules rules = Data.game;
            if (rules != null) {
                boolean playing = rules.isStartGame();
                check("★ 运行时调用 isStartGame() 成功（当前 = " + playing + "）", true);
            }
        } catch (Throwable t) {
            check("★★ Rules.isStartGame() 可访问", false, t.toString());
        }

        // ------------------------------------------------------------------
        System.out.println("\n--- [C] ★★ 反证：旧版 Application 没有 getServer() ---");
        // ------------------------------------------------------------------
        //
        // 这一条锁定「我曾经用错的那条路径」。
        // 若将来有人（或我）再把 resolvePlayerManage 改回 getServer()，
        // 本测试会失败并明确指出原因。

        try {
            Class<?> app = Class.forName("net.rwhps.server.core.Application");
            boolean hasGetServer;
            try {
                app.getMethod("getServer");
                hasGetServer = true;
            } catch (NoSuchMethodException e) {
                hasGetServer = false;
            }
            check("★★ 旧版 Application **没有** getServer()（证明旧路径必然失败）",
                !hasGetServer,
                hasGetServer ? "竟然有？那 P2 的分析需要重做" : "");

            // 同时确认它**有** getAdmin()（我们在别处正确使用了它）
            boolean hasGetAdmin;
            try {
                app.getMethod("getAdmin");
                hasGetAdmin = true;
            } catch (NoSuchMethodException e) {
                hasGetAdmin = false;
            }
            check("★ 旧版 Application 有 getAdmin()（封禁桥用的就是它）", hasGetAdmin);
        } catch (Throwable t) {
            check("★★ Application 反射检查", false, t.toString());
        }

        // ------------------------------------------------------------------
        System.out.println("\n--- [D] ★★ IpUtil（单数）与 IpUtils（复数）是两个不同的类 ---");
        // ------------------------------------------------------------------
        //
        // P1 的根因是我查了 IpUtils（复数）不存在，就断定「旧版没有 IP 工具类」。
        // 实际上旧版是 IpUtil（单数），且输出格式与新版**不同**。

        try {
            Class<?> util = Class.forName("net.rwhps.server.util.IpUtil");
            java.lang.reflect.Method m = util.getMethod("ipToLong24", String.class, boolean.class);
            String v = (String) m.invoke(null, "203.0.113.55", false);
            check("★★ 旧版 IpUtil.ipToLong24 存在，203.0.113.55 → \"" + v + "\"", true);
            check("★★ 输出是**裸十进制**（不含 [IPV4]- 前缀）—— 这是 P1 的关键",
                v != null && v.matches("\\d+"), String.valueOf(v));
        } catch (Throwable t) {
            check("★★ IpUtil.ipToLong24 可访问", false, t.toString());
        }

        try {
            Class.forName("net.rwhps.server.util.IpUtils");
            check("★ 旧版**没有** IpUtils（复数）—— 这正是我当初误判的原因", false,
                "居然有？那要重新核对");
        } catch (ClassNotFoundException e) {
            check("★ 旧版**没有** IpUtils（复数）—— 记录这个易混淆点", true);
        }

        System.out.println("\n=== 结果 ===");
        System.out.println("通过 " + passed + " / 失败 " + failed);
        if (failed > 0) {
            System.exit(1);
        }
    }
}
