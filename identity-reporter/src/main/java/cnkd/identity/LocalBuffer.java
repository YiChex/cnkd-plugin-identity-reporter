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
 * <p>保留旧的每日 JSONL，新增数据一批一文件。达到上限时保留早先未确认的数据并计数。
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

    /** Worker-only scheduling hint. Do not sort or materialize the backlog on each wake. */
    synchronized boolean hasPending() {
        try (DirectoryStream<Path> paths = Files.newDirectoryStream(dir, PREFIX + "*" + SUFFIX)) {
            return paths.iterator().hasNext();
        } catch (IOException | java.nio.file.DirectoryIteratorException e) {
            // Let the normal replay scan handle diagnostics and recovery.
            return true;
        }
    }

    private long discarded;
    private boolean warned;
    private boolean scanWarned;
    // One writer owns this directory. Reconcile external maintenance periodically
    // and on restart, instead of enumerating every old batch for every new event.
    private long occupied = -1;
    private long scannedAt;

    private void reconcileCapacity(int incoming) throws IOException {
        long now = System.nanoTime();
        long age = now - scannedAt;
        if (occupied < 0 || age >= 30_000_000_000L
                || (occupied + incoming > maxBytes && age >= 1_000_000_000L)) {
            occupied = pendingBytes() + reviewBytes();
            scannedAt = now;
        }
    }

    private void adjust(long delta) {
        if (occupied >= 0) occupied += delta;
    }

    public synchronized void append(Object batchPayload) {
        stage(GSON.toJson(batchPayload));
    }

    public synchronized long discardedBatches() { return discarded; }
    synchronized Path stage(String raw) {
        byte[] data = (raw + "\n").getBytes(StandardCharsets.UTF_8);
        Path file = dir.resolve(PREFIX + System.currentTimeMillis() + "-" + java.util.UUID.randomUUID() + SUFFIX);
        try {
            Files.createDirectories(dir);
            reconcileCapacity(data.length);
            if (occupied + data.length > maxBytes) throw new IOException("capacity");
            atomic(file,data);
            adjust(data.length);
            warned = false;
            return file;
        } catch (IOException e) {
            discarded++;
            if (!warned) log.error("上报缓存已满或无法写入，已保留原有未确认数据。");
            warned = true;
            return null;
        }
    }

    synchronized void review(String raw, String id) throws IOException {
        Path folder = Files.createDirectories(dir.resolve("failed"));
        Path file = folder.resolve(java.util.UUID.nameUUIDFromBytes(id.getBytes(StandardCharsets.UTF_8)) + SUFFIX);
        byte[] bytes = (raw+"\n").getBytes(StandardCharsets.UTF_8);
        if (!Files.exists(file)) {
            atomic(file,bytes);
            adjust(bytes.length);
        }
        else if (!java.util.Arrays.equals(Files.readAllBytes(file),bytes))
            throw new IOException("conflicting review content");
    }

    private long reviewBytes() throws IOException {
        Path failed = dir.resolve("failed");
        if (!Files.isDirectory(failed)) return 0;
        long result = 0;
        try (DirectoryStream<Path> paths = Files.newDirectoryStream(failed,"*"+SUFFIX)) {
            for (Path p : paths) result += Files.size(p);
        }
        return result;
    }

    synchronized void keep(Path file, List<String> remaining) throws IOException {
        long old = Files.size(file);
        if (remaining.isEmpty()) {
            Files.delete(file);
            adjust(-old);
        } else {
            byte[] bytes = (String.join("\n",remaining)+"\n").getBytes(StandardCharsets.UTF_8);
            atomic(file,bytes);
            adjust(bytes.length - old);
        }
    }

    private static void atomic(Path path, byte[] bytes) throws IOException {
        Path temp = Files.createTempFile(path.getParent(),"batch-", ".part");
        try {
            Files.write(temp,bytes,java.nio.file.StandardOpenOption.SYNC);
            Files.move(temp,path,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temp); }
    }

    /** 列出待补传文件，按文件名（含日期）升序。 */
    public synchronized List<Path> pending() {
        List<Path> out = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, PREFIX + "*" + SUFFIX)) {
            for (Path p : ds) {
                out.add(p);
            }
            scanWarned = false;
        } catch (IOException e) {
            if (!scanWarned) log.error("扫描本地缓冲失败，保留未确认文件。");
            scanWarned = true;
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
            // Uploader emits a single actionable notice per damaged file.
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
            if (Files.exists(file)) keep(file, java.util.Collections.emptyList());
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
            occupied = -1;
        } catch (IOException e) {
            log.error("隔离缓冲文件失败：" + file.getFileName(), e);
        }
    }

    private long pendingBytes() throws IOException {
        long sum = 0;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, PREFIX + "*" + SUFFIX)) {
            for (Path p : ds) sum += Files.size(p);
        }
        return sum;
    }

    public synchronized long totalBytes() {
        try {
            return pendingBytes();
        } catch (IOException ignored) {
            return 0;
        }
    }
}
