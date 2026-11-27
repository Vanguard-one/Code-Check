package com.psycare.ai.check.checker;

import com.psycare.ai.check.CheckCategory;
import com.psycare.ai.check.Finding;
import com.psycare.ai.check.ScanContext;
import com.psycare.ai.check.Severity;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 密钥与敏感信息检测。
 *
 * <p><b>报告本身绝不能成为第二个泄露源。</b>所有命中片段在进入 {@link Finding} 之前
 * 都会经 {@link #mask(String)} 脱敏，只保留可辨识的前缀。这一点比检出率更优先 ——
 * 一份把所有 key 完整抄进去的体检报告，被谁看到就等于泄露给谁。
 *
 * <p>id 前缀有语义，{@code ScoreCalculator} 靠它区分致命与非致命：
 * <ul>
 *   <li>{@code SEC-KEY-*} —— 真密钥 / 私钥，<b>直接判定 0 分</b></li>
 *   <li>{@code SEC-ENV-*} —— {@code .env} 已入库，扣重分但不归零</li>
 *   <li>{@code SEC-TOK-*} —— Bearer 令牌</li>
 *   <li>{@code SEC-*} 其余 —— 硬编码口令等</li>
 * </ul>
 */
@Component
public class SecretChecker implements Checker {

    /** 高置信度密钥特征。宁可漏一个边缘格式，也不要制造一堆"疑似密钥"的噪声。 */
    private static final Pattern[] KEY_PATTERNS = {
            Pattern.compile("\\bsk-[A-Za-z0-9_-]{20,}\\b"),
            Pattern.compile("\\bAKIA[0-9A-Z]{16}\\b"),
            Pattern.compile("\\bAKID[A-Za-z0-9]{13,}\\b"),
            Pattern.compile("\\bghp_[A-Za-z0-9]{36}\\b"),
            Pattern.compile("\\bgithub_pat_[A-Za-z0-9_]{22,}\\b"),
            Pattern.compile("-----BEGIN (?:RSA |EC |OPENSSH |DSA |PGP )?PRIVATE KEY-----"),
            Pattern.compile("\\bxox[baprs]-[A-Za-z0-9-]{10,}\\b"),
            Pattern.compile("\\bAIza[0-9A-Za-z_-]{35}\\b"),
            Pattern.compile("\\bLTAI[A-Za-z0-9]{12,}\\b"),
    };

    private static final Pattern BEARER = Pattern.compile("Bearer\\s+[A-Za-z0-9\\-._~+/]{20,}");

    /** 弱口令赋值，只报 MEDIUM：这类多半是示例配置，需要人判断。 */
    private static final Pattern PASSWORD = Pattern.compile(
            "(?i)\\b(password|passwd|pwd|secret|api[_-]?key|access[_-]?key)\\b\\s*[:=]\\s*[\"']([^\"']{6,64})[\"']");

    /** .env 家族里属于「模板」的文件，提交它们是正确做法，不能报。 */
    private static final Set<String> ENV_ALLOWED = Set.of(
            ".env.example", ".env.sample", ".env.template", ".env.dist", ".env.example.local"
    );

    /** 明显的占位符特征，命中即跳过 —— 这是压误报的关键一环。 */
    private static final String[] PLACEHOLDERS = {
            "xxx", "your", "example", "placeholder", "changeme", "dummy",
            "fake", "sample", "todo", "****", "0000", "aaaa"
    };

    private static final int PER_FILE_LIMIT = 2;
    private static final int TOTAL_LIMIT = 15;

    @Override
    public CheckCategory category() {
        return CheckCategory.SECRET;
    }

    @Override
    public void check(ScanContext ctx, List<Finding> out) {
        checkEnvFiles(ctx, out);
        int total = 0;

        for (Path file : ctx.files()) {
            if (total >= TOTAL_LIMIT) {
                break;
            }
            if (!ctx.isText(file)) {
                continue;
            }
            String text = ctx.read(file);
            if (text == null || text.isEmpty()) {
                continue;
            }
            String[] lines = text.split("\n", -1);
            int perFile = 0;

            for (int i = 0; i < lines.length && perFile < PER_FILE_LIMIT; i++) {
                String line = lines[i];
                String hit = matchKey(line);
                if (hit != null) {
                    boolean fatal = !hit.startsWith("Bearer");
                    out.add(new Finding(
                            (fatal ? "SEC-KEY-" : "SEC-TOK-") + String.format("%02d", ++total),
                            CheckCategory.SECRET,
                            Severity.HIGH,
                            rel(file),
                            i + 1,
                            mask(hit),
                            fatal ? "文件中存在疑似真实密钥或私钥" : "文件中存在硬编码的 Bearer 令牌",
                            "立即从代码中移除并作废该凭据，改用环境变量注入；已提交过则必须轮换"
                    ));
                    perFile++;
                    continue;
                }
                Matcher pw = PASSWORD.matcher(line);
                if (pw.find() && !isPlaceholder(pw.group(2))) {
                    out.add(new Finding("SEC-PWD-" + String.format("%02d", ++total),
                            CheckCategory.SECRET, Severity.MEDIUM, rel(file), i + 1,
                            pw.group(1) + " = " + mask(pw.group(2)),
                            "硬编码口令或密钥字段",
                            "移到环境变量或配置中心，代码里只留占位引用"));
                    perFile++;
                }
            }
        }
    }

    /**
     * .env 是否已入库。
     *
     * <p>克隆只拿已提交的文件，所以临时目录里出现 {@code .env}
     * 就等于「它确实被提交进了仓库」，不需要再查 .gitignore。
     */
    private void checkEnvFiles(ScanContext ctx, List<Finding> out) {
        int idx = 0;
        for (Path p : ctx.files()) {
            if (p.getNameCount() != 1) {
                continue;
            }
            String name = p.getFileName().toString().toLowerCase(Locale.ROOT);
            if (!name.startsWith(".env")) {
                continue;
            }
            if (ENV_ALLOWED.contains(name)) {
                continue;
            }
            out.add(new Finding("SEC-ENV-" + String.format("%02d", ++idx),
                    CheckCategory.SECRET, Severity.HIGH, rel(p), null, name,
                    ".env 配置文件已提交进仓库",
                    "把它加入 .gitignore 并从历史中清除（git filter-repo），仓库只保留 .env.example"));
        }
    }

    private static String matchKey(String line) {
        for (Pattern p : KEY_PATTERNS) {
            Matcher m = p.matcher(line);
            if (m.find()) {
                String hit = m.group();
                if (!isPlaceholder(hit)) {
                    return hit;
                }
            }
        }
        Matcher b = BEARER.matcher(line);
        if (b.find() && !isPlaceholder(b.group())) {
            return b.group();
        }
        return null;
    }

    private static boolean isPlaceholder(String value) {
        if (value == null) {
            return true;
        }
        String lower = value.toLowerCase(Locale.ROOT);
        for (String p : PLACEHOLDERS) {
            if (lower.contains(p)) {
                return true;
            }
        }
        // 模板变量：${KEY}、<your-key>、%s
        return value.contains("${") || value.contains("<") || value.contains("%s");
    }

    /**
     * 脱敏：短串全遮，长串留 6 位前缀。
     *
     * <p>留 6 位是为了让人能判断"这是我们项目的 key 还是别人的测试 key"，
     * 又不足以还原完整凭据。
     */
    static String mask(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim();
        if (s.startsWith("-----BEGIN")) {
            return "-----BEGIN PRIVATE KEY-----";
        }
        if (s.startsWith("Bearer")) {
            return "Bearer ***";
        }
        if (s.length() <= 10) {
            return "***";
        }
        return s.substring(0, 6) + "***（共 " + s.length() + " 字符）";
    }

    private static String rel(Path p) {
        return p.toString().replace('\\', '/');
    }
}
