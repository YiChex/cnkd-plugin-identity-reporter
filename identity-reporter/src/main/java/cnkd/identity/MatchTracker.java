package cnkd.identity;

import cnkd.identity.platform.ServerStateReader;


import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 对局跟踪与兜底检测。
 *
 * <p>解决服务端对局数据的<b>三个坑</b>（见 docs/VERIFICATION-NOTES-CN.md §2）：
 * <ol>
 *   <li>{@code gameOverData} 可空 —— 事件照常 fire 但没数据</li>
 *   <li>只有一个队获胜时才生成数据 —— 平局/多队获胜恒为 null</li>
 *   <li>生存模式下结算事件可能被<b>完全跳过</b>（连事件都不发）</li>
 * </ol>
 *
 * <p><b>对策</b>：插件自己维护「本局名单」。
 * <ul>
 *   <li>{@code ServerGameStartEvent} → 开始一局，快照当前在场玩家</li>
 *   <li>{@code PlayerJoinEvent} → 局中加入的也记入本局</li>
 *   <li>{@code ServerGameOverEvent} → 有数据就用数据，没数据就用自维护名单收尾</li>
 *   <li><b>定时兜底</b> → 检测到「之前在局中、现在不在局中」但没收到事件 → 主动收尾</li>
 * </ul>
 */
public final class MatchTracker {

    private final LogSink log;

    /**
     * 回调路径的错误日志降频器。
     *
     * <p><b>为什么这里也需要</b>：{@link #finish} 是在
     * {@code ServerGameOverEvent} 回调里被调用的，而 {@link #applyServerData}
     * 的 catch 分支会调 {@code log.error(msg, throwable)}——服务端该重载
     * 会持 {@code errorLogLock} 做同步磁盘 write + flush。
     * 也就是说「回调内同步磁盘 I/O」不止插件主类那一处，
     * 解析结算数据失败时同样会阻塞回调。必须一起降频。
     */
    private final CallbackErrorLog callbackErrors;

    /**
     * ★ 房间状态读取器（平台解耦）。
     *
     * <p>重构前本类直接 import 引擎的 {@code HeadlessModuleManage}
     * —— 那个类在旧版 HPS 里不存在，**仅此一行**就让整个插件
     * 无法在旧版加载。现在改为注入，本类零引擎依赖。
     *
     * <p>为 null 时降级为「不在对局」（保守方向，见 isRoomPlaying 的说明）。
     */
    private final ServerStateReader serverState;

    /**
     * 本局名单：<b>按 connectHexID 去重</b>，不是按名字。
     *
     * <p>⚠️ 服务端<b>没有</b>玩家名唯一性校验（Event.kt:62 只检查非空与长度），
     * 同名玩家可以同时在场。若按名字做 key，后进者会覆盖先到者，
     * 导致结算时无法发现同名歧义、静默错配。所以这里用 ID 作 key。
     *
     * <p><b>为什么是 ConcurrentHashMap 而不是 LinkedHashMap</b>：
     * 本字段被三类线程并发访问——{@link #onPlayerPresent}（PlayerJoinEvent →
     * {@code Dispatchers.IO} 协程）、{@link #onGameStart} / {@link #finish}
     * （事件协程，或 30 秒兜底任务所在的 Quartz 线程经
     * {@link #sampleAndDetectFallback}）。无同步的 HashMap 在并发扩容下
     * 结构性损坏，极端情况会形成环状链表并让 {@code get/put} <b>死循环</b>
     * ——那会永久占住一个 IO 池槽位，而 IO 池（上限 64）一旦耗尽，
     * await 型事件会连带阻塞游戏线程。<b>这条链路正是本插件「不拖慢游戏」
     * 这一核心安全属性的底层依赖，所以必须是无锁安全容器。</b>
     *
     * <p>改用 ConcurrentHashMap 的代价：迭代顺序从「插入顺序」变为「散列顺序」。
     * 已核实该顺序未被语义依赖——{@link #finish} 的兜底分支与
     * {@link #currentRosterEntries} 都只做遍历/按名字过滤，不依赖先后。
     *
     * <p>残留说明（不扩大本次改动范围）：{@code MatchPlayer} 的字段本身非
     * volatile，并发写同一玩家时个别字段可能读到稍旧的值。这只会让
     * 「同一玩家的某次快照字段短暂不一致」，不会破坏容器结构，
     * 也不会像 HashMap 那样演变成死循环。
     */
    private final Map<String, Payload.MatchPlayer> currentRoster = new ConcurrentHashMap<>();
    private volatile boolean inMatch = false;
    private volatile long matchStartedAt = 0L;
    private volatile String currentMatchId = null;
    private volatile String lastMapName = "";

    /** 兜底检测用：上一轮采样时是否在局中 */
    private volatile boolean lastSampleInMatch = false;

    public MatchTracker(LogSink log) {
        this(log, new CallbackErrorLog(log, "对局结算"));
    }

    public MatchTracker(LogSink log, CallbackErrorLog callbackErrors) {
        this(log, callbackErrors, null);
    }

    /**
     * ★ 带「房间是否在对局中」判定的构造器（平台解耦）。
     *
     * <h2>为什么要注入而不是自己读引擎</h2>
     *
     * 重构前本类直接 {@code import HeadlessModuleManage} 并调用
     * {@code INSTANCE.getHps().getRoom().isStartGame()}。而
     * {@code HeadlessModuleManage} 在**旧版 HPS 里不存在**
     * （旧版在 {@code data.player.PlayerManage}），
     * 于是这**一行**就让整个插件无法在旧版上加载。
     *
     * <p>现在改为注入 {@link ServerStateReader}：
     * <ul>
     *   <li>本类不再 import 任何 {@code net.rwhps.*} → 可脱离服务端单测</li>
     *   <li>两代引擎各自的读法由适配器实现</li>
     *   <li>传入 {@code null} 时**降级为「不在对局」**（保守方向，
     *       与 {@code ServerStateReader} 的容错约定一致）</li>
     * </ul>
     *
     * @param serverState 房间状态读取器；可为 null（视为不可用）
     */
    public MatchTracker(LogSink log, CallbackErrorLog callbackErrors,
                        ServerStateReader serverState) {
        this.log = log;
        this.callbackErrors = callbackErrors;
        this.serverState = serverState;
    }

    // ------------------------------------------------------------------

    /** 开局。快照当前在场玩家作为本局初始名单。 */
    public void onGameStart() {
        currentRoster.clear();
        inMatch = true;
        matchStartedAt = System.currentTimeMillis();
        currentMatchId = "m" + Long.toString(matchStartedAt, 36) + "-"
            + UUID.randomUUID().toString().substring(0, 6);
        lastSampleInMatch = true;
        log.info("对局开始：" + currentMatchId);
    }

    /**
     * 局中加入（也覆盖开局前的进服）。
     *
     * <p>按 {@code connectHexId} 去重——<b>不按名字</b>。
     * 同名玩家会各自成为独立条目，结算时才能被识别为歧义。
     */
    public void onPlayerPresent(String name, String connectHexId, boolean ai, int team) {
        if (name == null || name.isEmpty()) {
            return;
        }
        String key = (connectHexId != null && !connectHexId.isEmpty())
            ? connectHexId
            : "name:" + name.trim().toLowerCase(java.util.Locale.ROOT);

        // 用 computeIfAbsent 而不是「get 判空再 put」：后者在两名线程同时
        // 首次见到同一玩家时会让双方各建一个对象，后写者覆盖先写者，
        // 于是先写者后续的字段赋值落在一个已不在表里的对象上而静默丢失。
        // 该 lambda 只做一次对象分配，不含 I/O 或外部调用，不会拖长桶锁。
        Payload.MatchPlayer mp = currentRoster.computeIfAbsent(key, k -> {
            Payload.MatchPlayer fresh = new Payload.MatchPlayer();
            fresh.name = name;
            return fresh;
        });
        mp.connectHexId = connectHexId;
        mp.mapped = connectHexId != null && !connectHexId.isEmpty();
        mp.ai = ai || NameIndex.isAiName(name) || NameIndex.isAiId(connectHexId);
        mp.team = team;
    }

    public boolean inMatch() {
        return inMatch;
    }

    public String currentMatchId() {
        return currentMatchId;
    }

    /**
     * 结算：用服务端数据（若有）补全，否则用自维护名单。
     *
     * @param data 服务端 GameOverData，可为 null
     * @return 可上报的对局；若当前不在局中则返回 null
     */
    public Payload.Match finish(Object data, NameIndex nameIndex) {
        if (!inMatch) {
            // 没收到开局事件也可能有结算（例如中途接管的实例）
            if (data == null) {
                return null;
            }
            matchStartedAt = System.currentTimeMillis();
            currentMatchId = "m" + Long.toString(matchStartedAt, 36) + "-"
                + UUID.randomUUID().toString().substring(0, 6);
        }

        Payload.Match match = new Payload.Match();
        match.matchId = currentMatchId;
        match.startedAt = matchStartedAt;
        match.endedAt = System.currentTimeMillis();

        if (data != null) {
            match.verdictSource = "event";
            match.hasVerdict = true;
            applyServerData(match, data, nameIndex);
        } else {
            match.verdictSource = "fallback";
            match.hasVerdict = false;
            match.durationSeconds = (int) ((match.endedAt - match.startedAt) / 1000L);
            match.mapName = lastMapName;
            match.players.addAll(currentRoster.values());
        }

        // 重置状态
        currentRoster.clear();
        inMatch = false;
        lastSampleInMatch = false;
        matchStartedAt = 0L;
        currentMatchId = null;

        return match;
    }

    /**
     * 定时兜底检测。
     *
     * <p>若上一轮在局中、这一轮已不在局中，且没有收到结算事件
     * （表现为 {@link #inMatch()} 仍为 true 但房间已不在对局），
     * 则主动收尾一局。
     *
     * @return 需要兜底上报的对局；否则 null
     */
    public Payload.Match sampleAndDetectFallback(NameIndex nameIndex) {
        boolean roomPlaying = isRoomPlaying();
        Payload.Match fallback = null;

        if (lastSampleInMatch && !roomPlaying && inMatch) {
            // 之前在对局中，现在房间已不在对局，但我们没收到结算事件
            log.warn("检测到对局已结束但未收到结算事件（服务端可能跳过了结算），"
                + "使用自维护名单兜底收尾：" + currentMatchId);
            fallback = finish(null, nameIndex);
        }
        lastSampleInMatch = roomPlaying;
        return fallback;
    }

    /**
     * 房间是否处于对局中。
     *
     * <p>★ 重构后不再直接读引擎 —— 委托给注入的
     * {@link ServerStateReader#isRoomPlaying()}。两代引擎各自的读法
     * 由适配器实现（旧版没有 {@code HeadlessModuleManage}，
     * 这正是重构前那一行让整个插件无法在旧版加载的原因）。
     *
     * <p>未注入或读取失败时返回 {@code false}（=「不在对局」）：
     * 这是保守方向 —— 兜底检测会认为「房间已不在对局」从而触发收尾，
     * 而那正是引擎不可用时的**期望行为**
     * （宁可多收尾一次，也不要永远卡在「认为还在对局」）。
     */
    private boolean isRoomPlaying() {
        ServerStateReader s = this.serverState;
        if (s == null) {
            return false;
        }
        try {
            return s.isRoomPlaying();
        } catch (Throwable t) {
            // 引擎未就绪等情况一律当作「不在对局」
            return false;
        }
    }

    /** 从服务端 GameOverData 提取字段。用反射避免编译期强耦合到具体类。 */
    private void applyServerData(Payload.Match match, Object data, NameIndex nameIndex) {
        try {
            Class<?> cls = data.getClass();
            /*
             * ★★★ 第 12 轮修复：`getGameTime` 必须**单独容错**，不能让整块降级。
             *
             * ## 缺陷（实测确认，且在**部署路径**上）
             * ```
             * modern 引擎: net.rwhps.server.game.event.game.ServerGameOverEvent$GameOverData
             *   ⇒ **有** getGameTime()  （javap 实测: public final int getGameTime();）
             * legacy 引擎: net.rwhps.server.data.event.GameOverData
             *   ⇒ ★ **没有** getGameTime()（构造器只有 5 个参数，无 gameTime）
             *
             * 而本方法是 `applyServerData` 的**第一行**就调 getGameTime
             *   ⇒ 抛 NoSuchMethodException
             *   ⇒ 被下面 catch (Throwable) 吞掉
             *   ⇒ 走降级: players.clear() + 自维护名单
             * ```
             *
             * ## 后果（★ 不是崩溃，是**静默数据丢失**）
             * ```
             * legacy 模式下**每一局**都走 catch ⇒ 丢失:
             *   · durationSeconds（对局时长）
             *   · mapName / replayName
             *   · winners（胜负）
             *   · 每个玩家的 unitsKilled / unitsLost / buildingsKilled / ... **全部统计**
             * ⇒ 只剩「自维护名单」（只有名字与 ID，没有结算数据）
             * ⇒ 日志只有一行 warn（且走降频器）⇒ **极难发现**
             * ```
             *
             * ## 为什么 legacy 缺这个字段
             * ```
             * legacy 的 GameOverData 是旧版引擎的数据类，构造参数里**没有对局时长**。
             *   ⇒ 这不是「我们写错了」，而是**旧版引擎没有提供这个信息**
             *   ⇒ ★ 正确做法: **能拿就拿，拿不到就留 0**（而不是整块放弃）
             * ```
             *
             * ## 修法
             * ```
             * 用 `getDeclaredMethod` 探测**是否存在**，存在才 invoke；
             *   不存在 ⇒ durationSeconds 保持 0（后续 startedAt 计算也会跳过）
             * ⇒ ★ 其余 5 个方法（mapName/replayName/玩家列表/胜负/统计）
             *   **在 legacy 上全部存在**（javap 实测）⇒ 可以正常解析
             * ⇒ ★★ 这样 legacy 也能拿到**除对局时长外**的全部结算数据
             * ```
             *
             * ⚠️ 为什么不用 `getMethod` + try-catch 包住单行：
             *   那需要嵌套 try，且 `NoSuchMethodException` 与「调用失败」混在一起。
             *   `getDeclaredMethod` 探测 + 存在性判断**语义更清晰**（「能力探测」而非「试错」）。
             */
            Integer gameTime = readOptionalInt(cls, data, "getGameTime");
            match.durationSeconds = gameTime != null ? gameTime : 0;

            /*
             * ★★★ R22 修复：每个 getter **单独** try/catch，而不是整块放弃
             *
             * ## 问题（生产实测：64.7% 对局结算降级）
             * ```
             * 修复前：整段共用一个 catch，任意一个 getter 抛错
             *   ⇒ match.players.clear() 清空全部玩家
             *   ⇒ verdictSource = fallback_after_error
             *   ⇒ ★ 只剩「自维护名单」（有名字与 ID，但**没有任何结算数据**）
             *
             * 生产实测（R21 审计）：
             *   · fallback_after_error : 1,174 局（64.8%）
             *   · fallback             :   378 局（20.9%）
             *   · event（正常）         :   260 局（ 14.3%）
             *   · 降级的 12 台服务器**全部是 legacy 引擎**（connection='TCP'）
             *   · 后果：1,098 局（60.8%）一个玩家记录都没有
             * ```
             *
             * ## 为什么「整块放弃」是错的
             * ```
             * 结算数据有 6 个独立维度：
             *   mapName / replayName / winners / 玩家列表 / 每玩家统计 / 对局时长
             * ⇒ 某一个 getter 在旧引擎上不存在
             *   **不应该**让其余 5 个维度一起丢失
             *
             * ★ 第 12 轮修 `getGameTime` 时已确立「能力探测」的正确思路，
             *   但那次只修了**一个字段**，其余 getter 仍在同一个 catch 里
             *   ⇒ 本次把同一思路应用到**其余全部 getter**
             * ```
             *
             * ## 修法
             * ```
             * 每个 getter 独立 try/catch：
             *   · 拿不到 ⇒ 该字段留默认值（"" / 空列表 / 空 Map）
             *   · 其余照常解析
             * ⇒ 最坏情况：只丢 1 个维度，而不是丢掉整局结算
             * ```
             */
            match.mapName = safeGetterStr(cls, data, "getMapName");
            match.replayName = safeGetterStr(cls, data, "getReplayName");
            if (match.durationSeconds > 0) {
                match.startedAt = match.endedAt - match.durationSeconds * 1000L;
            }

            List<String> all = safeGetterList(cls, data, "getAllPlayerList");
            List<String> win = safeGetterList(cls, data, "getWinPlayerList");

            // 统计：ObjectMap<String, ObjectMap<String,Integer>>
            Map<String, Map<String, Integer>> stats = safeGetterStats(cls, data, "getPlayerData");

            // ★ 用本局自维护名单做权威翻译（见 resolveIdentity 的说明）
            List<NameIndex.Entry> roster = new ArrayList<>(currentRosterEntries());

            for (String name : all) {
                Payload.MatchPlayer mp = new Payload.MatchPlayer();
                mp.name = name;
                mp.ai = NameIndex.isAiName(name);
                mp.winner = win.contains(name);

                Resolved r = resolveIdentity(name, roster, nameIndex);
                mp.connectHexId = r.connectHexId;
                mp.mapped = r.connectHexId != null;
                mp.ambiguous = r.ambiguous;
                if (NameIndex.isAiId(r.connectHexId)) {
                    mp.ai = true;
                }

                /*
                 * ★★★ R28 修复：`team` 与 `survive` 之前在**结算路径里从未赋值**
                 *
                 * ## 生产实测（2026-11-13，全库 4,975 行 match_players）
                 * ```
                 *   verdict_source = event（有结算，唯一权威）:
                 *        team = 0 共 3,234 行，team ≠ 0 共 **0** 行
                 *   ⇒ 所有有结算的对局，team 全是 0
                 *
                 *   verdict_source = fallback / fallback_after_error（不可靠）:
                 *        team 有非 0 值（因为走的是 roster 回填路径，
                 *        而 roster 在 onPlayerPresent 里**确实**赋了 team）
                 * ```
                 *
                 * ## 根因
                 * ```
                 * applyServerData 的循环里只赋 name/ai/winner/connectHexId/mapped/
                 * ambiguous/统计数，**没有 mp.team，也没有 mp.survive**。
                 * ⇒ `team` 一直用 Java 默认值 0
                 * ⇒ 平台上「常关联队友」若按 team 分组，会把**所有玩家算成同一队**
                 *   （包括敌人）⇒ 产出完全错误的结果。
                 * ```
                 *
                 * ## 修法：从本局 roster 回填
                 * ```
                 * currentRoster 由 onPlayerPresent(name, hexId, ai, team) 填充，
                 * 其中的 team **来自引擎**，是权威值。
                 * ⇒ 按 connectHexId（或名字，当 hexId 缺失时）在 roster 里查同一个人，
                 *   取其 team / survive。
                 * ⚠️ 结算名单与 roster 的匹配必须**优先用 connectHexId**：
                 *   同名玩家在同一局是合法的，只按名字会张冠李戴。
                 * ```
                 */
                Payload.MatchPlayer fromRoster = findInRoster(r.connectHexId, name);
                if (fromRoster != null) {
                    mp.team = fromRoster.team;
                    mp.survive = fromRoster.survive;
                }

                Map<String, Integer> s = stats.get(name);
                if (s != null) {
                    mp.unitsKilled = nz(s.get("unitsKilled"));
                    mp.unitsLost = nz(s.get("unitsLost"));
                    mp.buildingsKilled = nz(s.get("buildingsKilled"));
                    mp.buildingsLost = nz(s.get("buildingsLost"));
                    mp.experimentalsKilled = nz(s.get("experimentalsKilled"));
                    mp.experimentalsLost = nz(s.get("experimentalsLost"));
                }
                match.players.add(mp);
            }
            match.winners.addAll(win);
            if (match.mapName != null && !match.mapName.isEmpty()) {
                lastMapName = match.mapName;
            }
        } catch (Throwable t) {
            // 服务端数据结构变化时降级为自维护名单。
            // 走降频器：这条路径在结算回调里，直接 log.error 会写磁盘。
            callbackErrors.error("解析服务端结算数据失败，降级为自维护名单", t);
            match.verdictSource = "fallback_after_error";
            match.hasVerdict = false;

            /*
             * ★★★ R28 修复：降级时**必须保留已解析出的基础事实**
             *
             * ## 生产实测（2026-11-13，全库 4,849 局）
             * ```
             *   fallback_after_error : 3,370 局（69.5%）
             *     · 其中 duration_seconds = 0 : 3,370 局（**100%**）
             *     · 其中 map_name = ''       : 3,370 局（**100%**）
             *   ⇒ 这 3,370 局在平台上表现为「时长 0、无地图」的**纯空壳**
             *     ⇒ 既不能用于对局统计，也无法判定是否有效局
             * ```
             *
             * ## 根因
             * ```
             * 降级分支只做了 players.clear() + 回填 roster，
             * 却**没有**写 durationSeconds / mapName ——
             * 而这两项在上面的 try 块里**可能已经成功取到了**：
             *   · durationSeconds 由 readOptionalInt(getGameTime) 赋值（单独容错，
             *     不会抛异常，只是可能为 0）
             *   · mapName 由 safeGetterStr(getMapName) 赋值（同样单独容错）
             * ⇒ 例外是**更靠后的**代码抛的（玩家名解析/统计转换），
             *   而前面拿到的时长与地图被**白白丢弃**。
             * ```
             *
             * ## 修法
             * ```
             * 降级时：不丢弃任何已解析字段
             *   ① durationSeconds 若仍为 0，用「局时长」兜底
             *      （endedAt - startedAt，由本类自己记录，100% 可得）
             *   ② mapName 若为空，用 lastMapName 兜底（上一局地图名）
             * ⇒ 降级局也从「纯空壳」变成「有时长、有地图、有玩家名单」，
             *   使得 `MatchesService` 的「无结算但有效」判定对它们生效。
             * ```
             *
             * ⚠️ 为什么不用 lastMapName **覆盖**非空 mapName：
             *    mapName 若已成功取到，那是**本局的真实值**；
             *    用上一局的值覆盖会造成「地图张冠李戴」，比空值更有害。
             *    ⇒ 只在为空时兜底。
             *
             * ⚠️ 兜底时长的语义要写清：它是**墙钟时长**（插件视角），
             *    不保证等于引擎的 gameTime。但对「是否值得计入有效局」这个用途，
             *    墙钟时长已经足够（且有下界保证：真实打了才可能有这个时长）。
             */
            if (match.durationSeconds <= 0 && match.endedAt > 0 && match.startedAt > 0) {
                long wall = (match.endedAt - match.startedAt) / 1000L;
                if (wall > 0) {
                    match.durationSeconds = (int) Math.min(Integer.MAX_VALUE, wall);
                }
            }
            if (match.mapName == null || match.mapName.isEmpty()) {
                match.mapName = lastMapName == null ? "" : lastMapName;
            }
            if (match.replayName == null) {
                match.replayName = "";
            }

            match.players.clear();
            match.players.addAll(currentRoster.values());
        }
    }

    @SuppressWarnings("unchecked")
    private static List<String> toList(Object seq) {
        List<String> out = new ArrayList<>();
        if (seq == null) {
            return out;
        }
        // Seq extends java.util.List（javap 实证）
        if (seq instanceof Iterable) {
            for (Object o : (Iterable<Object>) seq) {
                out.add(str(o));
            }
        }
        return out;
    }

    // ------------------------------------------------------------------
    // ★ R22：逐 getter 安全调用（拿不到就留默认值，不整块放弃）
    // ------------------------------------------------------------------

    /**
     * 安全调用返回 String 的 getter。
     *
     * <p>为什么需要它：见 {@code finish()} 里的 R22 说明 ——
     * 整块 catch 会让「一个 getter 不存在」升级成「整局结算丢失」。
     *
     * @return 取值结果；方法不存在／调用失败 ⇒ 返回空串
     */
    private static String safeGetterStr(Class<?> cls, Object data, String method) {
        try {
            return str(cls.getMethod(method).invoke(data));
        } catch (Throwable t) {
            getterFailures.incrementAndGet();
            return "";
        }
    }

    /**
     * 安全调用返回玩家列表的 getter。
     *
     * @return 列表；失败 ⇒ 空列表
     */
    @SuppressWarnings("unchecked")
    private static List<String> safeGetterList(Class<?> cls, Object data, String method) {
        try {
            return toList(cls.getMethod(method).invoke(data));
        } catch (Throwable t) {
            getterFailures.incrementAndGet();
            return new ArrayList<>();
        }
    }

    /**
     * 安全调用返回统计数据（ObjectMap）的 getter。
     *
     * @return Map；失败 ⇒ 空 Map（玩家仍会被记录，只是没有击杀/损失数字）
     */
    private static Map<String, Map<String, Integer>> safeGetterStats(
        Class<?> cls, Object data, String method) {
        try {
            Object playerData = cls.getMethod(method).invoke(data);
            return toStats(playerData);
        } catch (Throwable t) {
            getterFailures.incrementAndGet();
            return new HashMap<>();
        }
    }

    /**
     * 累计 getter 失败次数（进程级）。
     *
     * <p>★ 为什么必须计数：这是「这台服的引擎缺哪个方法」的唯一线索。
     * 只有计数才能在 {@code statusLine()} 里暴露「结算在降级」，
     * 否则运维只会看到「结算数据莫名其妙不太对」。
     */
    private static final java.util.concurrent.atomic.AtomicLong getterFailures =
        new java.util.concurrent.atomic.AtomicLong(0L);

    /** 供 {@code Reporter.statusLine()} 读取。 */
    public static long getterFailureCount() {
        return getterFailures.get();
    }

    // ------------------------------------------------------------------
    // 身份解析：本局名单优先，全局映射兜底
    // ------------------------------------------------------------------

    /** 本局名单快照。 */
    private List<NameIndex.Entry> currentRosterEntries() {
        List<NameIndex.Entry> out = new ArrayList<>(currentRoster.size());
        for (Payload.MatchPlayer mp : currentRoster.values()) {
            if (mp.connectHexId != null && !mp.connectHexId.isEmpty()) {
                out.add(new NameIndex.Entry(mp.connectHexId, mp.name, matchStartedAt));
            }
        }
        return out;
    }

    /**
     * 在本局 roster 里找「同一个人」，用于回填 {@code team} / {@code survive}。
     *
     * <p>★ R28 新增：{@code applyServerData} 之前从未给结算玩家赋 {@code team}，
     * 导致生产上**所有有结算对局的 team 都是 0**（见调用处注释）。
     *
     * <h2>匹配优先级（不能只用名字）</h2>
     * <ol>
     *   <li><b>connectHexId 精确匹配</b> —— 权威。同名玩家同局是合法的，
     *       只按名字会张冠李戴，把 A 的队号给 B。</li>
     *   <li><b>名字唯一匹配</b> —— 仅当 hexId 缺失（未映射的玩家）时退化使用。
     *       且**必须唯一**：若 roster 里有 ≥2 个同名，返回 null 而不是瞎猜。</li>
     * </ol>
     *
     * @param connectHexId 结算名单里解析出的身份（可能为 null）
     * @param name         结算名单里的名字（可信）
     * @return roster 中的对应条目；找不到或有歧义 ⇒ {@code null}
     */
    private Payload.MatchPlayer findInRoster(String connectHexId, String name) {
        // 1) 身份精确匹配
        if (connectHexId != null && !connectHexId.isEmpty()) {
            for (Payload.MatchPlayer mp : currentRoster.values()) {
                if (connectHexId.equals(mp.connectHexId)) {
                    return mp;
                }
            }
        }
        // 2) 名字唯一匹配（退化路径）
        if (name != null && !name.isEmpty()) {
            String key = name.trim().toLowerCase(java.util.Locale.ROOT);
            Payload.MatchPlayer found = null;
            for (Payload.MatchPlayer mp : currentRoster.values()) {
                if (mp.name != null
                    && mp.name.trim().toLowerCase(java.util.Locale.ROOT).equals(key)) {
                    if (found != null) {
                        // 同名 ≥2 ⇒ 无法判定，宁可返回 null
                        return null;
                    }
                    found = mp;
                }
            }
            return found;
        }
        return null;
    }

    /**
     * 把一个「结算名单里的名字」解析成 connectHexID。
     *
     * <p><b>解析顺序（重要）</b>：
     * <ol>
     *   <li><b>本局名单</b>（{@code currentRoster}）—— 权威来源。
     *       它是本局开局/进服时按 {@code PlayerHess} 对象记录的，天然区分同名玩家。</li>
     *   <li><b>全局映射</b>（{@code NameIndex}）—— 兜底。用于「本局名单没有，
     *       但该玩家近期在本服出现过」的情况（例如兜底收尾时名单已清）。</li>
     * </ol>
     *
     * <p><b>同名冲突处理</b>：若本局名单里有 ≥2 个玩家叫同一个名字，
     * 无法确定结算数据属于谁 → <b>返回 null 并标记 ambiguous</b>，
     * 而不是随便挑一个（错配比缺失更糟）。
     * 网站侧应把 {@code ambiguous=true} 的记录视为「名字可信、ID 不可信」。
     */
    private Resolved resolveIdentity(String name, List<NameIndex.Entry> roster, NameIndex nameIndex) {
        if (name == null || name.isEmpty()) {
            return new Resolved(null, false);
        }
        String key = name.trim().toLowerCase(java.util.Locale.ROOT);

        // 1) 本局名单优先
        List<String> inRoster = new ArrayList<>(2);
        for (NameIndex.Entry e : roster) {
            if (e.name != null && e.name.trim().toLowerCase(java.util.Locale.ROOT).equals(key)) {
                inRoster.add(e.connectHexId);
            }
        }
        if (inRoster.size() == 1) {
            return new Resolved(inRoster.get(0), false);
        }
        if (inRoster.size() > 1) {
            // 同名多人同局：无法判定归属
            log.warn("本局出现 " + inRoster.size() + " 个同名玩家「" + name
                + "」，无法确定结算数据归属，该条将标记 ambiguous");
            return new Resolved(null, true);
        }

        // 2) 全局映射兜底
        NameIndex.Entry e = nameIndex.lookup(name);
        if (e != null) {
            return new Resolved(e.connectHexId, false);
        }
        return new Resolved(null, false);
    }

    /** 解析结果。 */
    private static final class Resolved {
        final String connectHexId;
        final boolean ambiguous;

        Resolved(String connectHexId, boolean ambiguous) {
            this.connectHexId = connectHexId;
            this.ambiguous = ambiguous;
        }
    }

    /**
     * 把引擎的「每玩家统计 Map」转成普通 {@link Map}。
     *
     * <h2>★★★ R23 修复：两代引擎的 {@code ObjectMap} 类型完全不同</h2>
     *
     * <p>R22 之前这里写的是 {@code if (!(objectMap instanceof Map)) return out;}，
     * 注释还写着「ObjectMap extends BaseMap implements java.util.Map（javap 实证）」。
     * <b>那句话只对 modern 成立</b>，对 legacy 是错的：
     *
     * <pre>
     * 【javap 实测，本轮重新确认】
     *   legacy: net.rwhps.server.struct.ObjectMap
     *           public class ObjectMap&lt;K, V&gt;
     *             implements java.lang.Iterable&lt;ObjectMap$Entry&lt;K, V&gt;&gt;
     *           ← **只 implements Iterable**，不实现 Map
     *
     *   modern: net.rwhps.server.struct.map.ObjectMap
     *           public final class ObjectMap&lt;K, V&gt; extends BaseMap&lt;K, V&gt;
     *           ← Kotlin 实现，BaseMap 实现了 Map
     * </pre>
     *
     * <p><b>后果</b>：legacy 服务器上 {@code instanceof Map} 恒为 {@code false}
     * ⇒ 每玩家统计（unitsKilled / unitsLost / buildingsKilled …）<b>100% 丢失</b>
     * ⇒ 实际值是引擎给的 7，落库成 0。而且 R22 让 verdictSource 从
     * {@code fallback_after_error} 变成 {@code event}，
     * 使这个 0 <b>看起来像真的 0</b>，比「统计丢了」更糟。
     *
     * <h2>修法：三条取值路径，任一成功即可</h2>
     *
     * <ol>
     *   <li><b>java.util.Map</b>（modern，以及将来可能的实现）——
     *       走 {@code entrySet()}</li>
     *   <li><b>Iterable&lt;Entry&gt;</b>（legacy）——
     *       迭代出 {@code Entry}，再反射读它的 <b>public 字段</b>
     *       {@code key} / {@code value}（javap 确认：{@code public K key; public V value;}）</li>
     *   <li><b>each(Cons2)</b>（legacy 也有）——
     *       需要构造 {@code Cons2} 实例，太脆弱，<b>不使用</b>；
     *       路径 2 已能覆盖</li>
     * </ol>
     *
     * <h2>为什么用「反射读字段」而不是强类型转换</h2>
     *
     * <p>插件必须<b>同时</b>编译进 modern 与 legacy 两个 jar（两代引擎包路径不同），
     * 因此类路径上<b>不可能</b>同时有 legacy 的 {@code ObjectMap$Entry} 类型可引用
     * （modern 的 jar 里没有那个类）。只能用反射，且必须容忍失败。
     *
     * @param objectMap 引擎给的统计对象（可能是 Map，也可能是 legacy ObjectMap）
     * @return 归一化后的 {@code playerName -> (statName -> value)}
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Map<String, Integer>> toStats(Object objectMap) {
        Map<String, Map<String, Integer>> out = new LinkedHashMap<>();
        if (objectMap == null) {
            return out;
        }

        // ---- 路径 1：标准 java.util.Map（modern 引擎走这里）----
        if (objectMap instanceof Map) {
            try {
                for (Map.Entry<Object, Object> e : ((Map<Object, Object>) objectMap).entrySet()) {
                    out.put(str(e.getKey()), toInnerStats(e.getValue()));
                }
            } catch (Throwable ignored) {
                // 解析失败不影响对局主体
            }
            return out;
        }

        // ---- 路径 2：Iterable<Entry>（legacy 引擎走这里）----
        if (objectMap instanceof Iterable) {
            try {
                for (Object item : (Iterable<?>) objectMap) {
                    if (item == null) {
                        continue;
                    }
                    /*
                     * legacy 的 Entry 是普通类，字段是 public：
                     *   public K key;  public V value;
                     * ⇒ 直接读字段最快最稳（不需要 getter）
                     *
                     * ⚠️ 不用 getKey()/getValue()：javap 显示 legacy Entry **没有** getter
                     *    （只有 toString），用方法名会全部失败
                     */
                    Object k = readField(item, "key");
                    Object v = readField(item, "value");
                    if (k == null) {
                        continue;
                    }
                    out.put(str(k), toInnerStats(v));
                }
            } catch (Throwable ignored) {
                // 同上
            }
            return out;
        }

        /*
         * 两条路径都不匹配 ⇒ 记录一次失败（见 getterFailureCount）
         * ★ R23：以前这里是静默 return，导致「统计丢了」完全不可见
         */
        getterFailures.incrementAndGet();
        return out;
    }

    /**
     * 把「单个玩家的统计对象」转成 {@code statName -> value}。
     *
     * <p>与 {@link #toStats} 同理：modern 是 {@code Map}，legacy 是 {@code Iterable<Entry>}。
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Integer> toInnerStats(Object v) {
        Map<String, Integer> inner = new LinkedHashMap<>();
        if (v == null) {
            return inner;
        }
        if (v instanceof Map) {
            try {
                for (Map.Entry<Object, Object> ie : ((Map<Object, Object>) v).entrySet()) {
                    inner.put(str(ie.getKey()), toInt(ie.getValue()));
                }
            } catch (Throwable ignored) {
                // 忽略
            }
            return inner;
        }
        if (v instanceof Iterable) {
            try {
                for (Object item : (Iterable<?>) v) {
                    if (item == null) {
                        continue;
                    }
                    Object k = readField(item, "key");
                    Object val = readField(item, "value");
                    if (k == null) {
                        continue;
                    }
                    inner.put(str(k), toInt(val));
                }
            } catch (Throwable ignored) {
                // 忽略
            }
        }
        return inner;
    }

    /**
     * 反射读一个<b>字段</b>（不是 getter）。字段不存在或不可读时返回 {@code null}。
     *
     * <p>为什么单独抽出来：legacy 的 {@code Entry} 只有 public 字段
     * {@code key} / {@code value}，<b>没有 getter</b>（javap 实证）。
     */
    private static Object readField(Object target, String name) {
        try {
            java.lang.reflect.Field f = target.getClass().getField(name);
            return f.get(target);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 把统计值转 int。非 Number（含 null）⇒ 0。 */
    private static int toInt(Object v) {
        return v instanceof Number ? ((Number) v).intValue() : 0;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static int nz(Integer v) {
        return v == null ? 0 : v;
    }

    /**
     * ★ 反射读取一个**可选**的 int 属性；方法不存在或调用失败时返回 {@code null}。
     *
     * <h2>为什么需要「可选读取」而不是直接 getMethod</h2>
     *
     * <p>modern 与 legacy 两个引擎的 {@code GameOverData} <b>字段集不同</b>：
     * <pre>
     *   modern (ServerGameOverEvent$GameOverData): 有 getGameTime()
     *   legacy (data.event.GameOverData):          ★ 没有 getGameTime()
     * </pre>
     *
     * <p>若直接用 {@code getMethod(...)}，缺方法会抛 {@code NoSuchMethodException}，
     * 而调用方（{@link #applyServerData}）是<b>整块 try</b> —— 一旦抛异常，
     * 其余 5 个<b>本来可用</b>的方法（地图/回放/玩家列表/胜负/统计）也会被跳过，
     * 造成 legacy 模式下<b>每局静默丢失全部结算数据</b>。
     *
     * <p>因此这里把「方法存在性」当作<b>能力探测</b>：不存在就返回 {@code null}，
     * 让调用方决定默认值（{@code durationSeconds = 0}）。
     *
     * <p>⚠️ 用 {@code getDeclaredMethod} 而不是 {@code getMethod}：
     * 两个类的这些方法都是 {@code public final} 且<b>声明在自身</b>（javap 实测），
     * 用 declared 更精确；若将来变成继承来的，{@code getMethod} 更宽松 —— 两者都试一次。
     *
     * @param cls  目标类
     * @param data 目标实例
     * @param name 方法名（如 {@code "getGameTime"}）
     * @return 读取到的 int；方法不存在或返回非数字时 {@code null}
     */
    private static Integer readOptionalInt(Class<?> cls, Object data, String name) {
        java.lang.reflect.Method m = null;
        try {
            m = cls.getDeclaredMethod(name);
        } catch (NoSuchMethodException notDeclared) {
            // 回退到继承链查找（防止将来移到父类）
            try {
                m = cls.getMethod(name);
            } catch (NoSuchMethodException notFound) {
                return null;
            }
        }
        try {
            Object v = m.invoke(data);
            if (v instanceof Number) {
                return ((Number) v).intValue();
            }
            return null;
        } catch (Throwable invokeFailed) {
            /*
             * ⚠️ 刻意**不**向上抛：
             * 本方法的语义是「读一个可选字段」—— 读不到就该用默认值，
             * 而不是让整个结算解析降级（那是本次修复要消除的失败模式）。
             * 调用方会在 durationSeconds == 0 时跳过 startedAt 计算。
             */
            return null;
        }
    }
}
