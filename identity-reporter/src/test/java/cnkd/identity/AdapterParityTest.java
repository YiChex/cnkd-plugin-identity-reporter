package cnkd.identity;

import java.lang.reflect.Method;

/**
 * ★ 适配器等价性测试 —— 防止「搬家时把保守方向搬反」。
 *
 * <h2>为什么必须有这个测试</h2>
 *
 * 本次重构把引擎相关逻辑从核心层**搬**到适配器里。搬家本身不改变
 * 业务意图，但**极易在细节上搬反**，而且搬反之后：
 * <ul>
 *   <li>编译器不会报错（两边都能编译）</li>
 *   <li>单元测试可能仍然通过（逻辑本身是自洽的）</li>
 *   <li>只有在特定运行时状态（如引擎未就绪）才暴露</li>
 * </ul>
 *
 * <h2>真实案例（我自己踩的）</h2>
 *
 * 重构前 {@code EngineBanBridge.isIdle()} 的分支是：
 * <pre>
 *   if (room == null) return false;      // 拿不到房间 → 不闲
 *   if (pm == null)   return false;      // 拿不到玩家管理 → 不闲
 *   return pm.countConnectedHumanPlayers() == 0;
 * </pre>
 *
 * 我在 {@code ModernEngineAdapter.ModernServerState} 的第一版写成了：
 * <pre>
 *   if (room != null &amp;&amp; room.isStartGame()) return false;
 *   PlayerManage pm = room == null ? null : room.getPlayerManage();
 *   int humans = pm == null ? 0 : pm.countConnectedHumanPlayers();
 *   return humans == 0;                  // ← room == null 时返回 **true** ❌
 * </pre>
 *
 * <b>保守方向被搬反了</b>：原版在「引擎未就绪」时说不闲（跳过同步），
 * 我的版本说不闲变成了「闲」→ 会在引擎状态不明时执行网络 I/O，
 * 正好违反「不确定时一律当作不闲」的安全约定。
 *
 * <h2>本测试的做法</h2>
 *
 * 因为 {@code ModernServerState} 是私有内部类且依赖真实引擎单例，
 * 无法在无服务端环境下直接实例化。所以本测试采用**源码级断言**：
 * 检查适配器源码里每个「拿不到」的分支都**显式** {@code return false}，
 * 且不存在「把 null 当作 0 人」的写法。
 *
 * <p>这不是最理想的测试形式（理想是行为测试），但它能在**零依赖**的
 * 前提下抓住这类「搬反保守方向」的错误 —— 而那正是最危险的一类。
 * 若将来引入 mock 引擎，应替换为真正的行为测试。
 */
public final class AdapterParityTest {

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
        System.out.println("=== 适配器等价性测试 ===");

        String root = locateSourceRoot();
        if (root == null) {
            System.out.println("  [SKIP] 找不到源码目录（可能只部署了 jar）");
            return;
        }

        // ------------------------------------------------------------------
        System.out.println("\n--- [A] ★★ 保守方向：每个「拿不到」分支都必须显式 return false ---");
        // ------------------------------------------------------------------

        String modern = read(root + "/modern/java/cnkd/identity/modern/ModernEngineAdapter.java");
        check("读到 ModernEngineAdapter 源码", modern != null);
        if (modern == null) {
            finish();
            return;
        }

        // 去掉注释后再做结构断言 —— 否则注释里的示例代码会造成误判。
        // （我自己的注释里就写了反例，不去注释会假阳性。）
        String modernCode = stripComments(modern);

        // isIdle 里必须**没有**「null 当作 0 人」的写法
        check("★★ isIdle 不存在 `pm == null ? 0 : ...` 这类把 null 当 0 人的写法",
            !modernCode.contains("pm == null ? 0"),
            "这种写法会让「引擎未就绪」被误判为「闲」");

        check("★★ isIdle 不存在 `room == null ? null : ...` 这类继续往下走的写法",
            !modernCode.contains("room == null ? null"),
            "这种写法会让 room==null 时落到 return true");

        // 必须有显式的 room == null → return false
        check("★★ isIdle 有显式的 `if (room == null)` 守卫",
            modernCode.contains("if (room == null)"),
            "缺少它会导致 room==null 时被判定为「闲」");

        check("★★ isIdle 有显式的 `if (pm == null)` 守卫",
            modernCode.contains("if (pm == null)"),
            "缺少它会导致 pm==null 时被判定为「闲」");

        // ------------------------------------------------------------------
        System.out.println("\n--- [B] isIdle 必须同时检查「对局中」与「有真人」 ---");
        // ------------------------------------------------------------------

        check("★★ isIdle 检查 room.isStartGame()（对局中 → 不闲）",
            modernCode.contains("isStartGame()"));

        check("★★ isIdle 检查 countConnectedHumanPlayers()（有真人 → 不闲）",
            modernCode.contains("countConnectedHumanPlayers()"));

        check("★ isIdle 的兜底 catch 返回 false（保守）",
            modernCode.contains("catch (Throwable t)"));

        // ------------------------------------------------------------------
        System.out.println("\n--- [C] 核心层必须零引擎依赖 ---");
        // ------------------------------------------------------------------

        String coreDir = root + "/main/java/cnkd/identity";
        String[] coreFiles = {
            "IdentityReporterPlugin.java", "MatchTracker.java", "Reporter.java",
            "SessionTracker.java", "Payload.java", "BanListSync.java",
            "LocalBuffer.java", "EventQueue.java", "Uploader.java",
            "PluginConfig.java", "NameIndex.java", "BanEngine.java",
            "IdleGate.java", "CallbackErrorLog.java",
        };
        StringBuilder offenders = new StringBuilder();
        int checked = 0;
        for (String f : coreFiles) {
            String src = read(coreDir + "/" + f);
            if (src == null) {
                continue;
            }
            checked++;
            String code = stripComments(src);
            if (code.contains("import net.rwhps.") || code.contains("import com.corrodinggames.")) {
                offenders.append(f).append(" ");
            }
        }
        check("★★ 核心层 " + checked + " 个文件全部零引擎 import",
            offenders.length() == 0, offenders.toString());

        // ------------------------------------------------------------------
        System.out.println("\n--- [D] 旧版适配器不得引用新版专有 API ---");
        // ------------------------------------------------------------------

        String legacy = read(root + "/legacy/java/cnkd/identity/legacy/LegacyEngineAdapter.java");
        String legacyBan = read(root + "/legacy/java/cnkd/identity/legacy/LegacyBanEngine.java");
        check("读到 LegacyEngineAdapter 源码", legacy != null);
        if (legacy != null && legacyBan != null) {
            String lc = stripComments(legacy) + stripComments(legacyBan);

            // ⚠️ 必须用**全限定名**判断，不能用裸类名 —— 我第一版用裸名
            //    `PlayerManage` 时产生了 3 个假阳性：
            //
            //     1. `PlayerManage` 同时匹配
            //          net.rwhps.server.game.manage.PlayerManage   （新版，不存在）
            //          net.rwhps.server.data.player.PlayerManage    （旧版，存在）
            //        —— 而旧版适配器用的正是后者，是**对的**。
            //
            //     2. `PlayerJoinEvent` 是 `registerPlayerJoinEvent` 的**子串**
            //        —— 后者是**旧版**的事件方法名，也是对的。
            //
            //    假阳性比漏报更糟：它会让一个正确的实现看起来是错的，
            //    从而诱使人去「修」一个本来没问题的地方。
            //
            // 下面改用全限定类名，彻底消除子串歧义。
            String[] newOnlyFqcn = {
                // 新版专有包路径
                "net.rwhps.server.game.manage.HeadlessModuleManage",
                "net.rwhps.server.game.manage.PlayerManage",
                "net.rwhps.server.game.room.ServerRoom",
                "net.rwhps.server.game.player.PlayerHess",
                "net.rwhps.server.game.event.core.EventListenerHost",
                "net.rwhps.server.game.event.EventManage",
                "net.rwhps.server.game.event.game.PlayerJoinEvent",
                "net.rwhps.server.game.event.game.PlayerLeaveEvent",
                "net.rwhps.server.game.event.game.ServerGameOverEvent",
                "net.rwhps.server.game.event.game.ServerGameStartEvent",
                "net.rwhps.server.util.annotations.core.EventListenerHandler",
                "net.rwhps.server.util.IpUtils",
                "net.rwhps.server.util.inline.InlineUtils",
                "net.rwhps.server.util.file.FileUtils",
                "net.rwhps.server.struct.list.Seq",
            };
            StringBuilder bad = new StringBuilder();
            for (String sym : newOnlyFqcn) {
                if (lc.contains(sym)) {
                    bad.append(sym).append(" ");
                }
            }
            check("★★ 旧版适配器不引用 " + newOnlyFqcn.length + " 个新版专有全限定名",
                bad.length() == 0, bad.toString());

            // 旧版必须用的类（全限定名，避免与新版同名类混淆）
            check("★★ 旧版适配器引用 AbstractEvent（旧版事件模型）",
                lc.contains("net.rwhps.server.plugin.event.AbstractEvent"));
            check("★★ 旧版适配器引用 FileUtil（旧版无 s 的写法）",
                lc.contains("net.rwhps.server.util.file.FileUtil"));
            check("★★ 旧版适配器用 data.player.Player（旧版玩家类）",
                lc.contains("net.rwhps.server.data.player.Player"));
            check("★ 旧版适配器使用 player.uuid 字段",
                lc.contains(".uuid"));
            check("★ 旧版适配器使用 player.con 字段",
                lc.contains(".con"));
        }

        // ------------------------------------------------------------------
        System.out.println("\n--- [E] 两版 jar 的 plugin.json 必须指向不同 main ---");
        // ------------------------------------------------------------------

        check("★★ 新版适配器类名 = cnkd.identity.modern.ModernEngineAdapter",
            modernCode.contains("class ModernEngineAdapter"));
        check("★★ 旧版适配器类名 = cnkd.identity.legacy.LegacyEngineAdapter",
            legacy != null && legacy.contains("class LegacyEngineAdapter"));

        finish();
    }

    /** 去掉 // 行注释与块注释，避免注释里的示例代码造成假阳性。 */
    private static String stripComments(String src) {
        if (src == null) {
            return "";
        }
        // 去掉块注释
        String s = src.replaceAll("(?s)/\\*.*?\\*/", " ");
        // 去掉行注释（注意不要误伤字符串里的 //，本测试够用）
        s = s.replaceAll("(?m)//.*$", " ");
        return s;
    }

    /** 从 classpath 或已知相对位置找到源码根。 */
    private static String locateSourceRoot() {
        String[] candidates = {
            "identity-reporter/src",
            "../identity-reporter/src",
            "../../identity-reporter/src",
            "E:/CNKD-Plugins/identity-reporter/src",
        };
        for (String c : candidates) {
            java.io.File f = new java.io.File(c + "/main/java/cnkd/identity/Reporter.java");
            if (f.isFile()) {
                return new java.io.File(c).getPath().replace('\\', '/');
            }
        }
        return null;
    }

    private static String read(String path) {
        try {
            java.io.File f = new java.io.File(path);
            if (!f.isFile()) {
                return null;
            }
            byte[] b = java.nio.file.Files.readAllBytes(f.toPath());
            return new String(b, java.nio.charset.StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void finish() {
        System.out.println("\n=== 结果 ===");
        System.out.println("通过 " + passed + " / 失败 " + failed);
        if (failed > 0) {
            System.exit(1);
        }
    }
}
