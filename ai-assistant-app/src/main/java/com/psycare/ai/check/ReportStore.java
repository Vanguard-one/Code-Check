package com.psycare.ai.check;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import jakarta.annotation.PostConstruct;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 报告存储：一个报告一个 JSON 文件，内存里保留索引。
 *
 * <p>为什么是文件而不是内存 Map：原有 {@code ConsultSessionService} 用内存 Map，
 * 服务一重启历史全没，交付时这是第一个会被问倒的点。报告本身是**不可变快照**，
 * 天然适合落成文件，且不需要引入数据库依赖。
 *
 * <p>为什么不直接上 SQLite：列表只需要按时间倒序 + 按 owner 过滤，内存索引完全够；
 * 引入 JDBC 依赖换来的是连接池、事务、迁移脚本一堆和本题无关的复杂度。
 * 记录量级到达需要分页查询时再换，接口已经隔离在 {@link #list(String)} 后面。
 */
@Service
public class ReportStore {

    private static final Logger log = LoggerFactory.getLogger(ReportStore.class);

    /** 每人保留的报告条数上限，超出删最旧的，避免磁盘无限增长。 */
    private static final int MAX_PER_OWNER = 100;

    /** owner 只允许这些字符，同时防住路径穿越（{@code ../}）。 */
    private static final String OWNER_PATTERN = "[A-Za-z0-9_-]{1,64}";

    private final ObjectMapper mapper;
    private final Path baseDir;

    /** owner -> 该 owner 的报告（按扫描时间倒序）。 */
    private final Map<String, List<ScanReport>> index = new ConcurrentHashMap<>();

    public ReportStore(ObjectMapper mapper,
                       @Value("${repo-check.store.dir:./data/reports}") String storeDir) {
        this.mapper = mapper;
        this.baseDir = Paths.get(storeDir).toAbsolutePath().normalize();
    }

    @PostConstruct
    public void init() {
        try {
            Files.createDirectories(baseDir);
        } catch (IOException e) {
            log.error("报告目录创建失败: {}", baseDir, e);
            return;
        }
        // 启动时把磁盘上的报告读回内存，保证重启后历史还在
        try (var owners = Files.list(baseDir)) {
            owners.filter(Files::isDirectory).forEach(this::loadOwner);
        } catch (IOException e) {
            log.warn("历史报告加载失败", e);
        }
        log.info("报告存储就绪: {}，已加载 {} 位使用者的记录", baseDir, index.size());
    }

    private void loadOwner(Path ownerDir) {
        String owner = ownerDir.getFileName().toString();
        if (!isValidOwner(owner)) {
            return;
        }
        List<ScanReport> reports = new ArrayList<>();
        try (var files = Files.list(ownerDir)) {
            files.filter(p -> p.getFileName().toString().endsWith(".json")).forEach(p -> {
                try {
                    reports.add(mapper.readValue(p.toFile(), ScanReport.class));
                } catch (IOException e) {
                    log.warn("跳过损坏的报告文件: {}", p, e);
                }
            });
        } catch (IOException e) {
            log.warn("读取目录失败: {}", ownerDir, e);
            return;
        }
        reports.sort(Comparator.comparing(ScanReport::getScannedAt,
                Comparator.nullsLast(Comparator.reverseOrder())));
        index.put(owner, reports);
    }

    public void save(ScanReport report) {
        String owner = normalizeOwner(report.getOwner());
        report.setOwner(owner);
        try {
            Path dir = baseDir.resolve(owner);
            Files.createDirectories(dir);
            mapper.writerWithDefaultPrettyPrinter()
                    .writeValue(dir.resolve(report.getId() + ".json").toFile(), report);
        } catch (IOException e) {
            // 落盘失败不影响本次结果返回，但必须留日志 —— 否则用户会发现"报告列表里没有刚测的那条"
            log.error("报告落盘失败: {}", report.getId(), e);
        }

        List<ScanReport> list = index.computeIfAbsent(owner, k -> new ArrayList<>());
        synchronized (list) {
            /*
             * 同一个 id 只能有一条。
             *
             * 检测流程会存两次：分数算完先存一次（让 done 之后立刻能查到），
             * 接入建议生成完再存一次（补 aiReview）。如果这里只 add，
             * 列表里就会出现两条一模一样的报告 —— 而磁盘上始终只有一个文件（同 id 同名被覆盖），
             * 点进去看到的内容也完全一样，用户只会觉得「怎么凭空多了一份」。
             *
             * 所以 save 的语义是 upsert，不是 append。
             */
            list.removeIf(r -> Objects.equals(report.getId(), r.getId()));
            list.add(0, report);
            while (list.size() > MAX_PER_OWNER) {
                ScanReport oldest = list.remove(list.size() - 1);
                deleteFile(owner, oldest.getId());
            }
        }
    }

    public ScanReport get(String owner, String id) {
        String key = normalizeOwner(owner);
        List<ScanReport> list = index.get(key);
        if (list == null) {
            return null;
        }
        synchronized (list) {
            return list.stream().filter(r -> r.getId().equals(id)).findFirst().orElse(null);
        }
    }

    /** 列表只返回摘要，不把每条报告的几十个 findings 一起塞给前端。 */
    public List<ReportSummary> list(String owner) {
        String key = normalizeOwner(owner);
        List<ScanReport> list = index.get(key);
        if (list == null) {
            return List.of();
        }
        synchronized (list) {
            return list.stream().map(ReportSummary::of).toList();
        }
    }

    /**
     * 清空某个 owner 的全部报告（内存索引 + 磁盘文件一起删）。
     *
     * <p>为什么要有这个能力：前端「清空会话」的语义是「回到刚打开的状态」，
     * 而报告是这份状态里唯一会跨请求存活的东西 —— 只清前端状态的话，
     * 刷新一次列表，历史又全回来了，用户会认为按钮没生效。
     *
     * <p>返回值是**实际删掉的内存记录条数**，用于给用户一句「已删除 N 份报告」。
     * 文件删除失败只记日志不抛：索引已经清了，列表不会再显示它，
     * 留一个孤儿文件比让整个清空操作失败更可接受。
     *
     * @param owner 匿名单 ID，非法值会被归入 anonymous（与查询口径一致）
     * @return 清掉的报告条数
     */
    public int clearOwner(String owner) {
        String key = normalizeOwner(owner);
        List<ScanReport> removed = index.remove(key);
        int count = removed == null ? 0 : removed.size();

        Path dir = baseDir.resolve(key);
        if (Files.isDirectory(dir)) {
            try (var files = Files.list(dir)) {
                files.forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException e) {
                        log.warn("报告文件删除失败: {}", p, e);
                    }
                });
            } catch (IOException e) {
                log.warn("报告目录清理失败: {}", dir, e);
            }
        }
        return count;
    }

    private void deleteFile(String owner, String id) {
        try {
            Files.deleteIfExists(baseDir.resolve(owner).resolve(id + ".json"));
        } catch (IOException e) {
            log.warn("旧报告清理失败: {}/{}", owner, id, e);
        }
    }

    /** 非法 owner 一律归入 anonymous，避免用它拼路径。 */
    public static String normalizeOwner(String owner) {
        if (owner == null || !owner.matches(OWNER_PATTERN)) {
            return "anonymous";
        }
        return owner;
    }

    private static boolean isValidOwner(String s) {
        return s.equals("anonymous") || s.matches(OWNER_PATTERN);
    }

    /** 列表项：报告卡片需要的全部字段，不含明细。 */
    public record ReportSummary(
            String id, String repoUrl, int score, String grade, String gradeLabel,
            String scannedAt, String commitSha, String status,
            int highCount, int mediumCount, int lowCount
    ) {
        static ReportSummary of(ScanReport r) {
            int high = 0;
            int medium = 0;
            int low = 0;
            for (Finding f : r.getFindings()) {
                switch (f.getSeverity()) {
                    case HIGH -> high++;
                    case MEDIUM -> medium++;
                    default -> low++;
                }
            }
            return new ReportSummary(r.getId(), r.getRepoUrl(), r.getScore(), r.getGrade(),
                    ScanReport.gradeLabel(r.getGrade()), r.getScannedAt(), r.getCommitSha(),
                    r.getStatus(), high, medium, low);
        }
    }
}
