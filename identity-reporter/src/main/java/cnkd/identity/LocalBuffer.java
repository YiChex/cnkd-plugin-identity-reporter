package cnkd.identity;

import com.google.gson.Gson;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * 本地落盘缓冲。
 *
 * <p>上报失败时把批次写成文件，网络恢复后按时间顺序补传。
 * 有总量上限（{@code bufferMaxMb}），超限时<b>删最旧的</b>，绝不无限增长。
 *
 * <p>文件格式：一行一个批次（JSONL），便于追加与部分读取。
 */
public final class LocalBuffer {

    private static final Gson GSON = new Gson();
    private static final String PREFIX = "buffer-";
    private static final String SUFFIX = ".jsonl";

    private final Path dir;
    private final long maxBytes;
    private final LogSink log;

    public LocalBuffer(Path dataDir, int maxMb, LogSink log) {
        this.dir = dataDir.resolve("buffer");
        this.maxBytes = (long) maxMb * 1024L * 1024L;
        this.log = log;
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            log.error("创建 buffer 目录失败：" + dir, e);
        }
    }

    /** 把一个批次追加到当前缓冲文件。 */
    public synchronized void append(Object batchPayload) {
        try {
            enforceLimit();
            Path file = dir.resolve(PREFIX + dayStamp() + SUFFIX);
            String line = GSON.toJson(batchPayload) + System.lineSeparator();
            Files.write(file,
                line.getBytes(StandardCharsets.UTF_8),
                Files.exists(file)
                    ? java.nio.file.StandardOpenOption.APPEND
                    : java.nio.file.StandardOpenOption.CREATE);
        } catch (Exception e) {
            // 落盘失败也不能影响游戏
            log.error("写入本地缓冲失败（该批次将丢失）", e);
        }
    }

    /** 列出待补传文件，按文件名（含日期）升序。 */
    public synchronized List<Path> pending() {
        List<Path> out = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, PREFIX + "*" + SUFFIX)) {
            for (Path p : ds) {
                out.add(p);
            }
        } catch (IOException e) {
            log.error("扫描本地缓冲失败", e);
        }
        out.sort((a, b) -> a.getFileName().toString().compareTo(b.getFileName().toString()));
        return out;
    }

    /**
     * 读取一个文件里的全部行。
     *
     * <h2>★★ 为什么返回 {@link ReadResult} 而不是 {@code List<String>}（S-2 修复）</h2>
     *
     * 原实现把「读取失败」和「文件是空的」都表达成**空列表**：
     * <pre>
     *   catch (IOException e) { log.error(...); return new ArrayList<>(); }
     * </pre>
     *
     * 于是调用方（{@code Uploader.replayPending}）无法区分两者，产生**静默数据丢失**：
     * <pre>
     *   List&lt;String&gt; lines = buffer.readLines(f);   // 读失败 → 空列表
     *   boolean allOk = true;                        // ← 循环一次都不进，保持 true
     *   if (allOk) { buffer.remove(f); handled++; }  // ← 删掉损坏文件，还计为「已补传」
     * </pre>
     *
     * <b>实测</b>：一个非法 UTF-8 的缓冲文件 → {@code POSTs attempted = 0}、
     * 文件被删除、日志打印「已补传 1 个缓冲文件，剩余 0 个」——
     * **数据没了，而且所有信号都显示成功。**
     *
     * <p>⇒ 必须把「读失败」变成**调用方无法忽略**的显式信号。
     * 损坏的文件**不删、不计已补传**，保留下来让运维能人工处理
     * （数据宝贵：宁可留着一个坏文件，也不能悄悄丢掉）。
     *
     * @return 读取结果；{@link ReadResult#ok} 为 false 表示**读失败**（≠ 空文件）
     */
    public ReadResult readLines(Path file) {
        try {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            return ReadResult.success(lines);
        } catch (IOException e) {
            // ★ 与「空文件」明确区分：这是**失败**，调用方不得删除该文件
            log.error("读取缓冲文件失败（文件保留，不视为已补传）："
                + file.getFileName() + " —— " + e, e);
            return ReadResult.failure(e.toString());
        }
    }

    /**
     * 读取结果：**显式区分「成功」与「失败」**。
     *
     * <p>为什么不用 {@code null} 表示失败：{@code null} 容易被调用方
     * 顺手用 `!= null` 挡掉后继续走成功路径（本缺陷正是这类写法造成的）。
     * 用一个带 {@code ok} 标志的值对象，调用方必须**显式**处理失败分支。
     */
    public static final class ReadResult {
        /** true = 读取成功（lines 可能为空，那是合法的空文件）；false = 读取失败。 */
        public final boolean ok;
        /** 读到的行（仅当 ok 为 true 时有意义）。 */
        public final List<String> lines;
        /** 失败原因（仅当 ok 为 false 时有意义）。 */
        public final String error;

        private ReadResult(boolean ok, List<String> lines, String error) {
            this.ok = ok;
            this.lines = lines;
            this.error = error;
        }

        static ReadResult success(List<String> lines) {
            return new ReadResult(true, lines, "");
        }

        static ReadResult failure(String error) {
            return new ReadResult(false, new ArrayList<>(), error);
        }
    }

    /** 补传成功后删除文件。 */
    public synchronized void remove(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            log.error("删除缓冲文件失败：" + file.getFileName(), e);
        }
    }

    /** 把文件移到 failed/ 子目录（避免反复重试同一个坏文件）。 */
    public synchronized void quarantine(Path file) {
        try {
            Path failed = dir.resolve("failed");
            Files.createDirectories(failed);
            Files.move(file, failed.resolve(file.getFileName()),
                StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            log.error("隔离缓冲文件失败：" + file.getFileName(), e);
        }
    }

    public long totalBytes() {
        long sum = 0;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, PREFIX + "*" + SUFFIX)) {
            for (Path p : ds) {
                sum += Files.size(p);
            }
        } catch (IOException ignored) {
            // 统计失败不影响主流程
        }
        return sum;
    }

    /** 超限时从最旧开始删，直到降到上限的 80%。 */
    private void enforceLimit() {
        List<Path> files = pending();
        long total = 0;
        for (Path p : files) {
            try {
                total += Files.size(p);
            } catch (IOException ignored) {
                // 单文件读大小失败，跳过
            }
        }
        if (total <= maxBytes) {
            return;
        }
        long target = (long) (maxBytes * 0.8);
        for (Path p : files) {
            if (total <= target) {
                break;
            }
            try {
                long sz = Files.size(p);
                Files.deleteIfExists(p);
                total -= sz;
                log.warn("本地缓冲超限，已删除最旧文件：" + p.getFileName());
            } catch (IOException ignored) {
                // 删除失败则继续尝试下一个
            }
        }
    }

    private static String dayStamp() {
        return new java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.ROOT)
            .format(new java.util.Date());
    }
}
