package cnkd.identity;

/**
 * 闲时判定。
 *
 * <p><b>为什么单独抽出来</b>：用户的硬性要求是
 * 「<b>不要在游戏对局过程中，或有真人位于战役室时加载</b>」。
 * 这条判定是整个封禁同步的<b>唯一闸门</b>，必须能被独立测试
 * （对局中 / 有真人 / 空闲 三种状态），而不是埋在引擎调用里靠人工审查。
 *
 * <p>生产实现见 {@link EngineBanBridge#isIdle()}，判据为：
 * <pre>
 *   !room.isStartGame() && playerManage.countConnectedHumanPlayers() == 0
 * </pre>
 * 两个 API 都是引擎自己在用的现成方法，不新增服务端调用。
 */
public interface IdleGate {

    /**
     * 当前是否处于「可以安全做网络拉取」的闲时。
     *
     * <p>返回 {@code false} 时调用方必须<b>完全跳过</b>拉取与加载 ——
     * 不是「延后一点做」，而是本轮什么都不做。
     */
    boolean isIdle();
}
