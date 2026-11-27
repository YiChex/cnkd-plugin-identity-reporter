package cnkd.identity.tofu;

import cnkd.identity.PluginConfig;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;

/**
 * ★ 认证策略：在 **HMAC（现有）** 与 **Ed25519（TOFU 新增）** 之间选择。
 *
 * <h2>为什么必须同时支持两种</h2>
 *
 * 已经接入的服务器用的是 HMAC + 预分配 token。**它们不能被打断** ——
 * 强行切到 Ed25519 会让所有现有服务器立即失去上报能力。
 *
 * <p>因此策略是：
 * <pre>
 *   配置里有 token  →  HMAC（现有行为，完全不变）
 *   配置里没 token  →  Ed25519 + TOFU 自动注册（新）
 * </pre>
 *
 * <p>这个顺序很重要：**有 token 就优先用 token**。
 * 否则一个已注册的服务器升级插件后会自动「重新注册」，产生重复身份。
 *
 * <h2>★ 本类为什么是可独立测试的纯逻辑</h2>
 *
 * 它不碰网络、不碰文件、不依赖引擎。所有输入通过构造器注入，
 * 因此可以在无服务端环境下直接单测「选哪条路径」「签名内容是什么」。
 * 这是刻意的 —— 认证是最不能出错的部分。
 */
public final class AuthStrategy {

    /** 认证模式。 */
    public enum Mode {
        /** 共享密钥 HMAC-SHA256（现有）。 */
        HMAC,
        /** Ed25519 签名 + TOFU 自动注册（新）。 */
        TOFU
    }

    private final Mode mode;
    private final String token;
    private final TofuIdentity identity;

    private AuthStrategy(Mode mode, String token, TofuIdentity identity) {
        this.mode = mode;
        this.token = token;
        this.identity = identity;
    }

    /**
     * 根据配置与身份决定使用哪种认证。
     *
     * @param config   插件配置
     * @param identity TOFU 身份（可为 null —— 例如 Ed25519 不可用）
     * @return 策略；**永不为 null**（最差返回一个「不可用」的 TOFU 策略，
     *         由 {@link #isUsable()} 判定）
     */
    public static AuthStrategy decide(PluginConfig config, TofuIdentity identity) {
        boolean hasToken = config != null
            && config.token != null
            && !config.token.trim().isEmpty();

        if (hasToken) {
            // ★ 有 token → 用 HMAC。绝不因为「能生成密钥」就改用 TOFU ——
            //   那会让已注册服务器产生重复身份。
            return new AuthStrategy(Mode.HMAC, config.token.trim(), identity);
        }
        return new AuthStrategy(Mode.TOFU, null, identity);
    }

    /** 当前模式。 */
    public Mode mode() {
        return mode;
    }

    /**
     * 策略是否可用。
     *
     * <p>TOFU 模式下若身份为 null（Ed25519 不可用 / 密钥生成失败），
     * 则**不可用** —— 调用方应降级为「仅本地落盘」而不是发出无签名的请求。
     */
    public boolean isUsable() {
        if (mode == Mode.HMAC) {
            return token != null && !token.isEmpty();
        }
        return identity != null;
    }

    /** 不可用的原因（用于日志）。可用时返回空串。 */
    public String unavailableReason() {
        if (isUsable()) {
            return "";
        }
        if (mode == Mode.HMAC) {
            return "token 为空";
        }
        return "Ed25519 身份不可用（密钥生成失败或 JDK 不支持）";
    }

    // ------------------------------------------------------------------
    // 请求头构造
    // ------------------------------------------------------------------

    /**
     * 生成 {@code Authorization} 头的值。
     *
     * <p>HMAC 模式：{@code Bearer <token>}（与现有完全一致）
     * <br>TOFU 模式：{@code CNKD-Ed25519 <serverId>}（token 位置放 serverId，
     * 真正的信任由签名建立）
     */
    public String authorizationHeader() {
        if (mode == Mode.HMAC) {
            return "Bearer " + token;
        }
        return "CNKD-Ed25519 " + (identity == null ? "" : identity.serverId());
    }

    /**
     * 生成签名头的值。
     *
     * <p>两种模式的签名**覆盖内容相同**：{@code "<timestamp>.<body>"}。
     * 这样服务端只需换校验算法，不必改消息结构。
     *
     * @return 签名；失败返回空串（调用方应放弃本批，不要发无签名请求）
     */
    public String signature(long timestamp, String body) {
        if (mode == Mode.HMAC) {
            return hmacHex(timestamp, body);
        }
        if (identity == null) {
            return "";
        }
        String s = identity.sign(timestamp, body);
        return s == null ? "" : s;
    }

    /**
     * TOFU 模式需要额外发送公钥头（HMAC 模式不需要）。
     *
     * @return Base64 公钥；HMAC 模式或身份不可用时返回 {@code null}
     */
    public String publicKeyHeader() {
        if (mode == Mode.TOFU && identity != null) {
            return identity.publicKeyBase64();
        }
        return null;
    }

    /** TOFU 模式下随请求发送的服务器标识；HMAC 模式返回 null。 */
    public String tofuServerIdHeader() {
        if (mode == Mode.TOFU && identity != null) {
            return identity.serverId();
        }
        return null;
    }

    /** HMAC-SHA256(timestamp + "." + body, token) 的十六进制小写。 */
    private String hmacHex(long timestamp, String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(token.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] out = mac.doFinal((timestamp + "." + body).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(out.length * 2);
            for (byte b : out) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }
}
