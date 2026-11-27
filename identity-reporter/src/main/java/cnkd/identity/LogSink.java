package cnkd.identity;

/**
 * 日志抽象。
 *
 * <p>刻意不直接依赖服务端的 {@code Log}：一是便于单元测试，
 * 二是避免插件日志污染服务端主日志链路。
 * 由 {@link ServerLogSink} 适配到服务端日志。
 */
public interface LogSink {

    void info(String message);

    void warn(String message);

    void error(String message);

    void error(String message, Throwable error);
}
