package com.psycare.ai.check.checker;

import com.psycare.ai.check.CheckCategory;
import com.psycare.ai.check.Finding;
import com.psycare.ai.check.ScanContext;
import com.psycare.ai.check.Severity;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 硬编码绝对路径检测。
 *
 * <p>这是整套规则里<b>误报率最高</b>的一项，误报控制比召回更重要 —— 一份到处是
 * 假警报的报告，接入方看两眼就不信了。三道过滤器：
 * <ol>
 *   <li>不扫文档：{@code .md} 里出现 {@code C:\} 是在讲解，不是代码缺陷；</li>
 *   <li>跳过整行注释：{@code // C:\temp} 是历史记录，不影响运行；</li>
 *   <li>不扫锁定文件：{@code package-lock.json} 里的路径来自依赖包自身，改不了也不该改。</li>
 * </ol>
 *
 * <p>仍然保留的行内注释误报（代码末尾 {@code // xxx}）不做处理 —— 判断它需要对
 * 每种语言的词法解析，收益不抵成本。漏掉的这几条会在报告里体现为 LOW，
 * 由人工判断比机器猜更可靠。
 */
@Component
public class HardcodedPathChecker implements Checker {

    /** 不扫描的文件后缀：文档与锁定文件。 */
    private static final Set<String> SKIP_EXT = Set.of("md", "markdown", "rst", "txt", "adoc");

    private static final Set<String> SKIP_NAMES = Set.of(
            "package-lock.json", "yarn.lock", "pnpm-lock.yaml", "composer.lock", "poetry.lock", "go.sum"
    );

    /** 代码类后缀：命中即 HIGH，因为这些路径会直接导致运行时找不到文件。 */
    private static final Set<String> CODE_EXT = Set.of(
            "java", "kt", "py", "js", "mjs", "cjs", "ts", "tsx", "jsx",
            "go", "rs", "php", "rb", "cs", "c", "cc", "cpp", "h", "hpp", "swift", "scala"
    );

    /** 配置类：命中为 MEDIUM，可通过改配置绕过。 */
    private static final Set<String> CONF_EXT = Set.of(
            "yml", "yaml", "json", "properties", "xml", "ini", "toml", "conf", "cfg", "env"
    );

    private static final Pattern[] PATTERNS = {
            // Windows 盘符：C:\ 或 C:/ ，前面不能紧跟字母数字（避免命中 URL 片段）
            Pattern.compile("(^|[^A-Za-z0-9_])[A-Za-z]:[\\\\/]"),
            // macOS / Linux 家目录下的具体用户路径
            Pattern.compile("/(?:Users|home)/[A-Za-z0-9._-]{1,32}/"),
            // file:// 本地文件 URL
            Pattern.compile("file:/{2,3}[A-Za-z]?[\\\\/]"),
            // 常见服务器部署绝对路径
            Pattern.compile("/(?:var|opt|srv|usr/local)/[A-Za-z0-9._-]+/"),
    };

    private static final int PER_FILE_LIMIT = 3;
    private static final int TOTAL_LIMIT = 20;

    @Override
    public CheckCategory category() {
        return CheckCategory.PATH;
    }

    @Override
    public void check(ScanContext ctx, List<Finding> out) {
        int total = 0;
        int suppressed = 0;

        for (Path file : ctx.files()) {
            if (total >= TOTAL_LIMIT) {
                break;
            }
            String ext = ScanContext.extOf(file);
            if (SKIP_EXT.contains(ext) || SKIP_NAMES.contains(file.getFileName().toString().toLowerCase())) {
                continue;
            }
            if (!ctx.isText(file)) {
                continue;
            }
            String text = ctx.read(file);
            if (text == null || text.isEmpty()) {
                continue;
            }

            int hitsInFile = 0;
            String[] lines = text.split("\n", -1);
            for (int i = 0; i < lines.length; i++) {
                if (hitsInFile >= PER_FILE_LIMIT || total >= TOTAL_LIMIT) {
                    suppressed++;
                    break;
                }
                String line = lines[i];
                if (isComment(line)) {
                    continue;
                }
                String matched = firstMatch(line);
                if (matched == null) {
                    continue;
                }
                Severity severity = severityOf(ext);
                out.add(new Finding(
                        "PATH-" + String.format("%02d", total + 1),
                        CheckCategory.PATH,
                        severity,
                        rel(file),
                        i + 1,
                        line.trim(),
                        "硬编码绝对路径：" + matched,
                        suggestionFor(severity)
                ));
                hitsInFile++;
                total++;
            }
        }

        if (suppressed > 0) {
            out.add(new Finding("PATH-99", CheckCategory.PATH, Severity.LOW, "/", null, null,
                    "另有 " + suppressed + " 处绝对路径未逐条列出（同一文件最多列 " + PER_FILE_LIMIT + " 条）",
                    "建议全局搜索盘符与家目录路径，统一改为配置项或相对路径"));
        }
    }

    /** 整行注释直接跳过：这类出现通常是历史遗留说明，不是当前缺陷。 */
    private static boolean isComment(String line) {
        String t = line.trim();
        if (t.isEmpty()) {
            return false;
        }
        return t.startsWith("//") || t.startsWith("#") || t.startsWith("*")
                || t.startsWith("/*") || t.startsWith("<!--") || t.startsWith("--")
                || t.startsWith("REM ") || t.startsWith("rem ") || t.startsWith(";");
    }

    private static String firstMatch(String line) {
        for (Pattern p : PATTERNS) {
            Matcher m = p.matcher(line);
            if (m.find()) {
                String hit = m.group().trim();
                return hit.length() > 40 ? hit.substring(0, 40) + "…" : hit;
            }
        }
        return null;
    }

    private static Severity severityOf(String ext) {
        if (CODE_EXT.contains(ext)) {
            return Severity.HIGH;
        }
        if (CONF_EXT.contains(ext)) {
            return Severity.MEDIUM;
        }
        return Severity.LOW;
    }

    private static String suggestionFor(Severity s) {
        return switch (s) {
            case HIGH -> "改为相对路径或从配置/环境变量读取，绝对路径在其他机器上必然失效";
            case MEDIUM -> "把该路径提到配置项，并提供默认值或环境变量覆盖";
            default -> "确认是否为必要路径，建议改为可配置";
        };
    }

    private static String rel(Path p) {
        return p.toString().replace('\\', '/');
    }
}
