package cnkd.identity;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Per-plugin incident; the host's global logging policy is untouched. */
final class ServiceNotice {
    private final LogSink log;
    private final boolean quiet;
    private final Map<String,Long> first = new HashMap<>(), recovered = new HashMap<>();
    private final Map<String,Integer> attempts = new HashMap<>();
    private boolean announced;
    ServiceNotice(PluginConfig config, LogSink log) {
        this.log = log;
        quiet = "quiet".equalsIgnoreCase(config.logLevel);
    }
    private long now() { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime()); }
    synchronized void failed(String lane) {
        long at = now();
        if (recovered.remove(lane) != null) {
            attempts.remove(lane);
            first.remove(lane);
        }
        long start = first.computeIfAbsent(lane,k -> at);
        int attemptsNow = attempts.merge(lane,1,Integer::sum);
        if (!announced && !quiet && at-start >= 60000 && attemptsNow >= 3) {
            announced = true;
            log.warn("EIRS 暂不可用，保留现有名单和待传记录，后台继续重试。");
        }
    }
    synchronized void success(String lane) {
        if (!first.containsKey(lane)) return;
        long at = now();
        if (at-recovered.computeIfAbsent(lane,k -> at) < 30000) return;
        first.remove(lane);
        attempts.remove(lane);
        recovered.remove(lane);
        if (announced && first.isEmpty()) {
            announced = false;
            log.info("EIRS 已恢复。");
        }
    }
}
