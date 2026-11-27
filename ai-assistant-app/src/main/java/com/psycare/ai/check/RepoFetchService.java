package com.psycare.ai.check;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.DosFileAttributeView;
import java.time.Duration;
import java.util.Comparator;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/**
 * 把公开仓库浅克隆到临时目录。
 *
 * <p>三条设计约束：
 * <ol>
 *   <li><b>必须用参数数组，不能拼命令行字符串。</b>仓库地址虽已过白名单，
 *       但 owner/repo 仍来自用户输入，拼 shell 等于把注入点留在最外层；</li>
 *   <li><b>必须禁掉交互式认证。</b>{@code GIT_TERMINAL_PROMPT=0}，
 *       否则遇到需要凭据的仓库时 git 会等输入，把整个请求线程挂死到超时；</li>
 *   <li><b>必须限并发。</b>克隆是重 IO 操作，几个请求同时进来就能把磁盘和带宽打满。</li>
 * </ol>
 */
@Service
public class RepoFetchService {

    private static final Logger log = LoggerFactory.getLogger(RepoFetchService.class);

    /** 同时进行的克隆数上限。超出后排队，避免并发把机器打爆。 */
    private final Semaphore permits = new Semaphore(2);

    private final Path workRoot;
    private final int timeoutSeconds;

    /** 缓存的 git 可用性探测结果：null = 还没探测过。 */
    private final AtomicBoolean gitAvailable = new AtomicBoolean(true);

    public RepoFetchService(@Value("${repo-check.fetch.work-dir:}") String workDir,
                            @Value("${repo-check.fetch.timeout-seconds:120}") int timeoutSeconds) {
        this.workRoot = (workDir == null || workDir.isBlank())
                ? Paths.get(System.getProperty("java.io.tmpdir"), "repo-check")
                : Paths.get(workDir);
        this.timeoutSeconds = timeoutSeconds;
        try {
            Files.createDirectories(this.workRoot);
        } catch (IOException e) {
            throw new IllegalStateException("无法创建临时工作目录: " + this.workRoot, e);
        }
    }

    /**
     * 浅克隆仓库。
     *
     * @param url   已通过白名单校验的地址
     * @param onLog 阶段性日志回调（用于 SSE 推送「正在拉取 xxx」）
     */
    public FetchedRepo fetch(RepoUrl url, Consumer<String> onLog) {
        if (!gitAvailable.get()) {
            onLog.accept("未检测到 git 命令，改用压缩包下载");
            return fetchArchive(url, onLog);
        }
        // 先花几秒探一下 github.com 通不通。不通就直接走压缩包 ——
        // 不探的话，git clone 遇到静默丢包会一直卡到 120 秒超时才降级，用户以为卡死了。
        if (!gitHostReachable()) {
            onLog.accept("github.com 当前不可达，改用 codeload 下载压缩包");
            return fetchArchive(url, onLog);
        }
        try {
            return fetchByGit(url, onLog);
        } catch (FetchException e) {
            String msg = e.getMessage() == null ? "" : e.getMessage();
            // 只有网络类失败才值得降级：地址写错、私有仓库换条路结果一样，
            // 降级只会让错误信息更绕。
            if (msg.contains("网络不可达") || msg.contains("克隆超时")) {
                onLog.accept("git 直连失败（" + msg + "），改用 codeload 下载压缩包");
                return fetchArchive(url, onLog);
            }
            throw e;
        }
    }

    /**
     * 快速探测 github.com 是否可达。
     *
     * <p>5 秒下结论：能握手就返回 true。探测失败不代表克隆一定失败
     * （可能是瞬时抖动），但既然连根路径都打不开，clone 基本没戏，
     * 早 5 秒降级比晚 120 秒超时体验好得多。
     */
    private boolean gitHostReachable() {
        try {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(5))
                    .followRedirects(HttpClient.Redirect.NORMAL)
                    .build();
            HttpRequest request = HttpRequest.newBuilder(URI.create("https://github.com"))
                    .timeout(Duration.ofSeconds(5))
                    .header("User-Agent", "repo-check/1.0")
                    .GET()
                    .build();
            HttpResponse<Void> resp = client.send(request, HttpResponse.BodyHandlers.discarding());
            return resp.statusCode() > 0;
        } catch (Exception e) {
            log.debug("github.com 探测失败: {}", e.getMessage());
            return false;
        }
    }

    /**
     * 主路径：git 浅克隆。
     *
     * <p>只在 github.com 的 443 可达时有效。国内网络下这个域名经常被间歇性阻断
     * （表现为克隆一个仓库成功、隔两分钟同一个仓库超时），所以必须配
     * {@link #fetchArchive} 兜底。
     */
    private FetchedRepo fetchByGit(RepoUrl url, Consumer<String> onLog) {
        Path target = workRoot.resolve("rc-" + UUID.randomUUID().toString().substring(0, 8));
        boolean acquired = false;
        try {
            acquired = permits.tryAcquire(timeoutSeconds, TimeUnit.SECONDS);
            if (!acquired) {
                throw new FetchException("当前排队任务过多，请稍后重试");
            }
            onLog.accept("正在克隆 " + url.canonical() + "（浅克隆，仅最新提交）");

            runGit(target.getParent(),
                    "clone", "--depth", "1", "--single-branch", "--no-tags", "--quiet",
                    url.cloneUrl(), target.getFileName().toString());

            String sha = runGit(target, "rev-parse", "HEAD").trim();
            String branch = runGit(target, "rev-parse", "--abbrev-ref", "HEAD").trim();
            long size = directorySize(target);

            onLog.accept("克隆完成：" + shortSha(sha) + " @ " + branch);
            return new FetchedRepo(target, sha, branch, size);

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            deleteQuietly(target);
            throw new FetchException("克隆被中断");
        } catch (IOException e) {
            deleteQuietly(target);
            throw new FetchException("克隆失败：" + e.getMessage());
        } catch (RuntimeException e) {
            deleteQuietly(target);
            throw e;
        } finally {
            if (acquired) {
                permits.release();
            }
        }
    }

    /**
     * 降级路径：从 codeload 下载 zip 再解压。
     *
     * <p>为什么不降级到 tar.gz：tar 格式 Java 没有内置支持，要么引第三方依赖，
     * 要么自己手写 512 字节块解析；而 codeload 同时提供 zip，{@code ZipInputStream}
     * 是标准库自带的。为一条兜底路径引入新依赖不划算。
     *
     * <p>{@code codeload.github.com} 与 {@code github.com} 不是同一个域名，实测
     * 前者在后者被阻断时仍可访问 —— 这正是这条兜底存在的意义。
     *
     * <p>commit sha 从 zip 的 archive comment 读（GitHub 会把 sha 写在这里），
     * 所以降级不会让报告失去可追溯性。
     */
    private FetchedRepo fetchArchive(RepoUrl url, Consumer<String> onLog) {
        Path target = workRoot.resolve("rc-" + UUID.randomUUID().toString().substring(0, 8))
                .toAbsolutePath().normalize();
        // 只探最常见的两个默认分支名，覆盖绝大多数仓库；
        // 更精确的做法是调 api.github.com 拿 default_branch，但那个域名同样可能不通。
        for (String branch : new String[]{"main", "master"}) {
            Path zip = null;
            try {
                onLog.accept("正在下载 " + branch + " 分支压缩包");
                zip = downloadZip(url, branch);
                String sha = readArchiveComment(zip);
                unzipInto(zip, target);
                long size = directorySize(target);
                String shaOrUnknown = (sha == null || sha.isBlank()) ? "unknown" : sha;
                onLog.accept("下载完成：" + shortSha(shaOrUnknown) + " @ " + branch);
                return new FetchedRepo(target, shaOrUnknown, branch, size);
            } catch (Exception e) {
                deleteQuietly(target);
                deleteQuietly(zip);
                log.debug("压缩包下载失败: {}@{}, 原因: {}", url.slug(), branch, e.getMessage());
            }
        }
        throw new FetchException("无法访问 GitHub：git 克隆与压缩包下载都失败了。"
                + "请检查网络，或给 git 配置代理（git config --global http.proxy http://127.0.0.1:端口）");
    }

    private Path downloadZip(RepoUrl url, String branch) throws IOException, InterruptedException {
        String zipUrl = "https://codeload.github.com/" + url.getOwner() + "/" + url.getRepo()
                + "/zip/refs/heads/" + branch;
        Path zip = workRoot.resolve("rc-" + UUID.randomUUID().toString().substring(0, 8) + ".zip");

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(20))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        HttpRequest request = HttpRequest.newBuilder(URI.create(zipUrl))
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .header("User-Agent", "repo-check/1.0")
                .GET()
                .build();

        HttpResponse<Path> response = client.send(request, HttpResponse.BodyHandlers.ofFile(zip));
        if (response.statusCode() != 200) {
            Files.deleteIfExists(zip);
            throw new IOException("HTTP " + response.statusCode());
        }
        // 兜一层体积保护：解压前先看压缩包大小，异常大的直接放弃
        if (Files.size(zip) > 200L * 1024 * 1024) {
            Files.deleteIfExists(zip);
            throw new IOException("压缩包超过 200MB");
        }
        return zip;
    }

    /** GitHub 的 zip 会把 commit sha 写进 archive comment，是降级路径下唯一的 sha 来源。 */
    private static String readArchiveComment(Path zip) {
        try (ZipFile zf = new ZipFile(zip.toFile())) {
            String comment = zf.getComment();
            if (comment != null && comment.trim().matches("[0-9a-fA-F]{40}")) {
                return comment.trim();
            }
        } catch (IOException ignored) {
            // 没有 comment 就退回 unknown，不影响扫描
        }
        return null;
    }

    /**
     * 解压到目标目录，并剥掉 zip 顶层的 {@code {repo}-{branch}/} 前缀。
     *
     * <p>⚠️ 必须做 <b>zip slip</b> 校验：entry 名字里可以带 {@code ../}，
     * 若不校验就能把文件写到目标目录之外。GitHub 官方生成的包不会这样，
     * 但这条校验不能依赖"上游可信"。
     */
    private static void unzipInto(Path zip, Path target) throws IOException {
        Files.createDirectories(target);
        String prefix = null;
        try (ZipInputStream zin = new ZipInputStream(Files.newInputStream(zip), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zin.getNextEntry()) != null) {
                String name = entry.getName();
                if (prefix == null) {
                    int slash = name.indexOf('/');
                    prefix = slash > 0 ? name.substring(0, slash + 1) : "";
                }
                String relative = name.startsWith(prefix) ? name.substring(prefix.length()) : name;
                if (relative.isEmpty()) {
                    continue;
                }
                Path dest = target.resolve(relative).normalize();
                if (!dest.startsWith(target)) {
                    throw new IOException("压缩包内存在非法路径: " + name);
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(dest);
                } else {
                    Files.createDirectories(dest.getParent());
                    Files.copy(zin, dest, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    /** 释放临时目录。扫描结束必须调用，否则临时目录会一直堆着。 */
    public void release(FetchedRepo repo) {
        if (repo != null) {
            deleteQuietly(repo.dir());
        }
    }

    private String runGit(Path workDir, String... args) throws IOException {
        String[] cmd = new String[args.length + 1];
        cmd[0] = "git";
        System.arraycopy(args, 0, cmd, 1, args.length);

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(workDir == null ? workRoot.toFile() : workDir.toFile());
        // 禁掉交互式认证：没有凭据时直接失败，不要挂起等输入
        pb.environment().put("GIT_TERMINAL_PROMPT", "0");
        // 关掉全局凭据助手，避免读到本机已存的 github 凭据而"意外成功"
        pb.environment().put("GIT_ASKPASS", "echo");
        pb.redirectErrorStream(true);

        Process process;
        try {
            process = pb.start();
        } catch (IOException e) {
            gitAvailable.set(false);
            throw new FetchException("未找到 git 命令，请确认服务器已安装 git 并加入 PATH");
        }

        StringBuilder output = new StringBuilder();
        Thread reader = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    output.append(line).append('\n');
                }
            } catch (IOException ignored) {
                // 进程被强杀时流会关闭，属正常情况
            }
        });
        reader.setDaemon(true);
        reader.start();

        try {
            boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                throw new FetchException("克隆超时（超过 " + timeoutSeconds + " 秒），仓库可能过大");
            }
            reader.join(2000);
            if (process.exitValue() != 0) {
                String detail = output.toString().trim();
                // 只截第一行有效信息，完整 git 日志对用户没有价值
                String firstLine = detail.isEmpty() ? "未知错误"
                        : detail.lines().filter(l -> !l.isBlank()).findFirst().orElse("未知错误");
                throw new FetchException("仓库不可访问：" + sanitizeGitError(firstLine));
            }
            return output.toString();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            throw new FetchException("克隆被中断");
        }
    }

    /** git 的英文报错对用户不友好，转成能看懂的提示。 */
    private static String sanitizeGitError(String raw) {
        String s = raw;
        if (s.contains("Repository not found") || s.contains("not found")) {
            return "仓库不存在或不是公开仓库";
        }
        if (s.contains("Could not resolve host") || s.contains("unable to access")) {
            return "网络不可达，无法连接 github.com";
        }
        if (s.contains("Authentication") || s.contains("could not read Username")) {
            return "这是私有仓库，暂只支持公开仓库";
        }
        return s.length() > 160 ? s.substring(0, 160) + "…" : s;
    }

    private static long directorySize(Path dir) {
        try (Stream<Path> s = Files.walk(dir)) {
            return s.filter(Files::isRegularFile).mapToLong(p -> {
                try {
                    return Files.size(p);
                } catch (IOException e) {
                    return 0L;
                }
            }).sum();
        } catch (IOException e) {
            return 0L;
        }
    }

    /**
     * 删目录，尽量删干净。
     *
     * <p>Windows 上 git 打出来的 pack 文件（{@code objects/pack/*.idx/.pack/.rev}）
     * 带 DOS 只读属性，直接 delete 会抛 {@code AccessDeniedException}。
     * 早先的实现把它当「句柄未释放」忽略掉，结果每次检测都在磁盘上留一个约 600KB 的空壳
     * ——文件删不掉，父目录就永远删不掉。所以第一次删失败时先清只读位再试一次。
     */
    private static void deleteQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> s = Files.walk(dir)) {
            s.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException first) {
                    if (clearReadOnly(p)) {
                        try {
                            Files.deleteIfExists(p);
                        } catch (IOException ignored) {
                            log.debug("临时文件仍无法删除: {}", p);
                        }
                    }
                }
            });
        } catch (IOException e) {
            log.warn("临时目录清理失败: {}", dir, e);
        }
    }

    /** 清掉 DOS 只读属性。非 Windows 平台取不到该视图，返回 false 表示无能为力。 */
    private static boolean clearReadOnly(Path p) {
        DosFileAttributeView view = Files.getFileAttributeView(p, DosFileAttributeView.class);
        if (view == null) {
            return false;
        }
        try {
            view.setReadOnly(false);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    static String shortSha(String sha) {
        return sha != null && sha.length() > 7 ? sha.substring(0, 7) : sha;
    }

    /** 克隆结果。dir 必须由调用方通过 {@link #release} 释放。 */
    public record FetchedRepo(Path dir, String commitSha, String branch, long sizeBytes) {
    }

    /** 拉取失败（网络 / 超时 / 私有仓库 / 无 git），消息可直接展示给用户。 */
    public static class FetchException extends RuntimeException {
        public FetchException(String message) {
            super(message);
        }
    }
}
