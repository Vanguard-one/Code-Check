package com.psycare.ai.check;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 一次扫描的只读上下文：文件清单 + 文本读取 + 二进制判定。
 *
 * <p>为什么不让每个 Checker 自己遍历目录：四个 Checker 各走一遍
 * {@code Files.walk} 会让 IO 放大四倍，而且「跳过哪些目录」的规则会散落四处、
 * 迟早不一致。统一在这里构建一次，Checker 只负责读已经筛好的清单。
 */
public class ScanContext implements AutoCloseable {

    /** 单个仓库最多分析的文件数，超出的只计入 skipped，不参与规则匹配。 */
    public static final int MAX_FILES = 5000;

    /** 单个文本文件读取上限，超出部分截断（避免 min.js / 巨型 CSV 拖垮扫描）。 */
    public static final int MAX_FILE_BYTES = 1024 * 1024;

    /**
     * 整段路径里出现这些目录名就跳过。
     *
     * <p>第三方依赖和构建产物是最主要的误报来源：{@code node_modules} 里的
     * {@code .cmd} 属于别人写的包，不代表本项目绑定 Windows；{@code target}
     * 里还有编译出的 class。不全跳过的话，报告会被噪声淹没。
     */
    private static final Set<String> IGNORED_DIRS = Set.of(
            ".git", "node_modules", "target", "dist", "build", "out", "vendor",
            ".idea", ".vscode", ".gradle", ".mvn", "__pycache__", ".venv", "venv",
            ".next", ".nuxt", "coverage", "bower_components", ".tox", ".mypy_cache"
    );

    /** 明确不读内容的二进制后缀。 */
    private static final Set<String> BINARY_EXT = Set.of(
            "png", "jpg", "jpeg", "gif", "bmp", "ico", "webp", "svgz",
            "ttf", "otf", "woff", "woff2", "eot",
            "zip", "jar", "war", "ear", "tar", "gz", "tgz", "bz2", "xz", "7z", "rar",
            "class", "exe", "dll", "so", "dylib", "bin", "dat", "db", "sqlite",
            "mp3", "mp4", "avi", "mov", "wav", "flac", "webm",
            "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "pyc"
    );

    private final Path root;
    private final List<Path> files;
    private final int skippedFiles;
    private final long totalBytes;

    private ScanContext(Path root, List<Path> files, int skippedFiles, long totalBytes) {
        this.root = root;
        this.files = files;
        this.skippedFiles = skippedFiles;
        this.totalBytes = totalBytes;
    }

    public static ScanContext load(Path root) throws IOException {
        List<Path> kept = new ArrayList<>();
        int[] skipped = {0};
        long[] bytes = {0};

        try (Stream<Path> stream = Files.walk(root, 32)) {
            stream.forEach(p -> {
                if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                    return;
                }
                Path rel = root.relativize(p);
                if (isIgnored(rel)) {
                    return;
                }
                if (kept.size() >= MAX_FILES) {
                    skipped[0]++;
                    return;
                }
                kept.add(rel);
                try {
                    bytes[0] += Files.size(p);
                } catch (IOException ignored) {
                    // 拿不到大小就当 0，不影响扫描
                }
            });
        }
        return new ScanContext(root, kept, skipped[0], bytes[0]);
    }

    private static boolean isIgnored(Path relative) {
        for (Path seg : relative) {
            if (IGNORED_DIRS.contains(seg.toString().toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    /** 全部待分析文件（相对仓库根的路径）。 */
    public List<Path> files() {
        return files;
    }

    public int skippedFiles() {
        return skippedFiles;
    }

    public long totalBytes() {
        return totalBytes;
    }

    /** 按后缀筛文件，后缀不带点。 */
    public List<Path> filesWithExt(String... exts) {
        Set<String> set = new HashSet<>(Arrays.asList(exts));
        return files.stream().filter(p -> set.contains(ext(p))).toList();
    }

    /** 文件名等于给定值（大小写不敏感），返回第一处匹配。 */
    public Path findByName(String name) {
        String target = name.toLowerCase(Locale.ROOT);
        return files.stream()
                .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).equals(target))
                .findFirst()
                .orElse(null);
    }

    /** 只看仓库根目录下的某个文件（README 必须落在根，子目录里的不算）。 */
    public Path findAtRoot(String name) {
        String target = name.toLowerCase(Locale.ROOT);
        return files.stream()
                .filter(p -> p.getNameCount() == 1)
                .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).equals(target))
                .findFirst()
                .orElse(null);
    }

    /** 根目录下任意一个以某前缀开头的文件（README.md / README.rst …）。 */
    public Path findAtRootStartingWith(String prefix) {
        String target = prefix.toLowerCase(Locale.ROOT);
        return files.stream()
                .filter(p -> p.getNameCount() == 1)
                .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).startsWith(target))
                .findFirst()
                .orElse(null);
    }

    /** 是否存在某个文件（任意层级）。 */
    public boolean anyFileNamed(String name) {
        return findByName(name) != null;
    }

    /** 是否为文本文件：后缀不在二进制黑名单里，且前 8KB 不含 NUL。 */
    public boolean isText(Path relative) {
        if (BINARY_EXT.contains(ext(relative))) {
            return false;
        }
        Path abs = root.resolve(relative);
        try (var in = Files.newInputStream(abs)) {
            byte[] head = in.readNBytes(8192);
            for (byte b : head) {
                if (b == 0) {
                    return false;
                }
            }
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** 读全文；超过 {@link #MAX_FILE_BYTES} 截断。读失败返回 null，调用方自行跳过。 */
    public String read(Path relative) {
        if (!isText(relative)) {
            return null;
        }
        Path abs = root.resolve(relative);
        try (var in = Files.newInputStream(abs)) {
            byte[] data = in.readNBytes(MAX_FILE_BYTES);
            return new String(data, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    /** 仓库根的绝对路径。 */
    public Path root() {
        return root;
    }

    private static String ext(Path p) {
        String name = p.getFileName().toString();
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    public static String extOf(Path p) {
        return ext(p);
    }

    @Override
    public void close() {
        // 目录清理由 RepoFetchService 负责（它持有临时目录的生命周期），这里不重复删
    }
}
