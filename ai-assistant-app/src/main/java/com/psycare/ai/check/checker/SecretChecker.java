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
 *
 * <p><b>私钥必须成块才算泄露</b>，判定逻辑见 {@link #detectPrivateKeyLine(String)}。
 * 这一条不是可选的精度调优：只看单行 {@code -----BEGIN PRIVATE KEY-----} 时，
 * 本工具扫描自己的源码会命中 {@code SecretChecker} 里的规则字符串，
 * 把自己判成一票否决、总分 0。规则必须能通过自身的体检。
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
            Pattern.compile("\\bxox[baprs]-[A-Za-z0-9-]{10,}\\b"),
            Pattern.compile("\\bAIza[0-9A-Za-z_-]{35}\\b"),
            Pattern.compile("\\bLTAI[A-Za-z0-9]{12,}\\b"),
    };

    /**
     * 私钥块的首尾标记。
     *
     * <p>刻意不写成一个「BEGIN…PRIVATE KEY-----」的整行正则 —— 那样只能证明
     * 「文本里出现过这四个词」，证明不了「这里有一份私钥」。真实的私钥一定是
     * BEGIN 行 + 若干行 base64 + END 行，缺一不可。
     */
    private static final Pattern PK_BEGIN = Pattern.compile(
            "-----BEGIN (?:RSA |EC |OPENSSH |DSA |PGP )?PRIVATE KEY-----");
    private static final Pattern PK_END = Pattern.compile(
            "-----END (?:RSA |EC |OPENSSH |DSA |PGP )?PRIVATE KEY-----");

    /** base64 正文的最小行长：真实私钥每行 64/76 字符，32 是足够安全的门槛。 */
    private static final int PK_BODY_MIN = 32;

    /** 私钥正文只可能是 base64 字符集（含换行外的等号填充）。 */
    private static final Pattern BASE64_BODY = Pattern.compile("[A-Za-z0-9+/=]+");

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
            int perFile = 0;

            /*
             * 私钥先走独立的「成块」判定，放在按行循环之前：
             * 一个文件里同时有私钥和别的问题时，私钥才是最该被看到的那条。
             */
            int pkLine = detectPrivateKeyLine(text);
            if (pkLine > 0) {
                out.add(new Finding(
                        "SEC-KEY-" + String.format("%02d", ++total),
                        CheckCategory.SECRET,
                        Severity.HIGH,
                        rel(file),
                        pkLine,
                        "-----BEGIN PRIVATE KEY-----",
                        "文件中存在完整的私钥块",
                        "立即作废该密钥对，从代码与提交历史中彻底清除（git filter-repo），改用密钥管理服务"));
                perFile++;
            }

            String[] lines = text.split("\n", -1);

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
                            fatal ? "文件中存在疑似真实密钥" : "文件中存在硬编码的 Bearer 令牌",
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

    /**
     * 找「完整的私钥块」，返回其起始行号（1-based）；没有则返回 0。
     *
     * <h3>为什么不能只看 BEGIN 那一行</h3>
     * 单行出现 {@code -----BEGIN PRIVATE KEY-----} 的场合，绝大多数<b>不是</b>泄露：
     * 安全规则的正则文本、文档里的格式说明、测试夹具，以及扫描器<b>自己的源码</b>。
     * 早期版本只匹配这一行，结果是本工具扫描自身仓库时命中了
     * {@code SecretChecker} 里的规则字符串，把自己判成一票否决、总分 0 ——
     * 一份不能通过自身体检的规则表，没有资格给别人打分。
     *
     * <h3>为什么成块判定反而更准</h3>
     * 真实私钥的结构是固定的：BEGIN 行 → 若干行 base64 → END 行。
     * 要求「END 存在，且中间至少有一行 ≥32 字符的 base64」，对真泄露的召回没有损失，
     * 同时消掉全部单行字面量误报。这比维护一张「哪些文件不算」的白名单更可靠 ——
     * 白名单永远追不上新出现的文档和示例。
     *
     * @param text 整个文件内容
     * @return 私钥块首行行号；不成块则 0
     */
    private static int detectPrivateKeyLine(String text) {
        Matcher begin = PK_BEGIN.matcher(text);
        if (!begin.find()) {
            return 0;
        }
        Matcher end = PK_END.matcher(text);
        // 从 BEGIN 之后开始找 END：杂乱文本里可能出现孤立的 END，必须先有 BEGIN
        if (!end.find(begin.end())) {
            return 0;
        }
        String body = text.substring(begin.end(), end.start());
        boolean hasBody = false;
        for (String line : body.split("\n")) {
            String t = line.trim();
            if (t.length() >= PK_BODY_MIN && BASE64_BODY.matcher(t).matches()) {
                hasBody = true;
                break;
            }
        }
        if (!hasBody) {
            // 形如 "-----BEGIN PRIVATE KEY-----" 单独一行、后面没有密文 → 是说明文字
            return 0;
        }
        int line = 1;
        for (int i = 0; i < begin.start(); i++) {
            if (text.charAt(i) == '\n') {
                line++;
            }
        }
        return line;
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
