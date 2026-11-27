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

/**
 * 文档与工程规范完整度：README、依赖清单、启动脚本。
 *
 * <p>三项判断的都是「接入方能不能自己把项目跑起来」，所以只看仓库根目录 ——
 * 子目录里的 README 是给模块维护者看的，对第一天要跑项目的人没有意义。
 */
@Component
public class DocChecker implements Checker {

    /** 根目录出现任意一个即认为有依赖清单。 */
    private static final Set<String> MANIFESTS = Set.of(
            "pom.xml", "build.gradle", "build.gradle.kts", "package.json",
            "requirements.txt", "pyproject.toml", "pipfile", "setup.py",
            "go.mod", "cargo.toml", "composer.json", "gemfile", "mix.exs", "build.sbt"
    );

    /** 锁定文件，决定依赖是否可复现。 */
    private static final Set<String> LOCKFILES = Set.of(
            "package-lock.json", "yarn.lock", "pnpm-lock.yaml", "go.sum",
            "cargo.lock", "gemfile.lock", "poetry.lock", "composer.lock", "pipfile.lock"
    );

    /** 根目录出现任意一个即认为有启动方式。 */
    private static final Set<String> START_SCRIPTS = Set.of(
            "dockerfile", "docker-compose.yml", "docker-compose.yaml", "makefile", "justfile"
    );

    /** README 至少要有这些章节之一，否则新人拿到手不知道从哪开始。 */
    private static final String[] USAGE_HINTS = {
            "install", "安装", "运行", "启动", "usage", "使用", "quick start", "快速开始", "getting started"
    };

    private static final int README_MIN_CHARS = 500;

    @Override
    public CheckCategory category() {
        return CheckCategory.DOC;
    }

    @Override
    public void check(ScanContext ctx, List<Finding> out) {
        checkReadme(ctx, out);
        checkManifest(ctx, out);
        checkLockfile(ctx, out);
        checkStartScript(ctx, out);
    }

    private void checkReadme(ScanContext ctx, List<Finding> out) {
        Path readme = ctx.findAtRootStartingWith("readme");
        if (readme == null) {
            out.add(new Finding("DOC-01", CheckCategory.DOC, Severity.HIGH, "/", null, null,
                    "仓库根目录没有 README",
                    "补一份 README.md，至少写清项目用途、环境要求、安装命令和启动方式"));
            return;
        }

        String text = ctx.read(readme);
        if (text == null || text.isBlank()) {
            out.add(new Finding("DOC-02", CheckCategory.DOC, Severity.HIGH, rel(readme), null, null,
                    "README 是空文件",
                    "补上项目说明，空 README 和没有 README 对使用者来说等价"));
            return;
        }

        int chars = text.replaceAll("\\s", "").length();
        if (chars < README_MIN_CHARS) {
            out.add(new Finding("DOC-03", CheckCategory.DOC, Severity.MEDIUM, rel(readme), null,
                    firstLine(text),
                    "README 内容偏少（约 " + chars + " 字，建议不少于 " + README_MIN_CHARS + " 字）",
                    "补充环境要求、依赖安装、启动命令、常见问题"));
        }

        String lower = text.toLowerCase(Locale.ROOT);
        boolean hasUsage = false;
        for (String hint : USAGE_HINTS) {
            if (lower.contains(hint)) {
                hasUsage = true;
                break;
            }
        }
        if (!hasUsage) {
            out.add(new Finding("DOC-04", CheckCategory.DOC, Severity.MEDIUM, rel(readme), null, null,
                    "README 里找不到安装或运行说明",
                    "加一节「快速开始」：装什么、跑什么命令、起来后怎么验证"));
        }
    }

    private void checkManifest(ScanContext ctx, List<Finding> out) {
        Path found = null;
        for (Path p : ctx.files()) {
            if (p.getNameCount() != 1) {
                continue;
            }
            if (MANIFESTS.contains(p.getFileName().toString().toLowerCase(Locale.ROOT))) {
                found = p;
                break;
            }
        }
        if (found == null) {
            out.add(new Finding("DEP-01", CheckCategory.DEPS, Severity.HIGH, "/", null, null,
                    "根目录没有找到任何依赖清单",
                    "补 pom.xml / package.json / requirements.txt 等，否则接入方无法还原依赖"));
        }
    }

    private void checkLockfile(ScanContext ctx, List<Finding> out) {
        boolean hasManifest = ctx.files().stream()
                .anyMatch(p -> p.getNameCount() == 1
                        && MANIFESTS.contains(p.getFileName().toString().toLowerCase(Locale.ROOT)));
        if (!hasManifest) {
            return;
        }
        // pom.xml / go.mod 这类本身带版本约束的格式不强制再要锁定文件
        boolean selfLocking = ctx.files().stream()
                .anyMatch(p -> p.getNameCount() == 1
                        && (p.getFileName().toString().equalsIgnoreCase("pom.xml")
                        || p.getFileName().toString().equalsIgnoreCase("go.mod")
                        || p.getFileName().toString().equalsIgnoreCase("cargo.toml")));
        if (selfLocking) {
            return;
        }
        boolean hasLock = ctx.files().stream()
                .anyMatch(p -> LOCKFILES.contains(p.getFileName().toString().toLowerCase(Locale.ROOT)));
        if (!hasLock) {
            out.add(new Finding("DEP-02", CheckCategory.DEPS, Severity.LOW, "/", null, null,
                    "有依赖清单但没有锁定文件",
                    "提交 package-lock.json / yarn.lock / poetry.lock，保证依赖版本可复现"));
        }
    }

    private void checkStartScript(ScanContext ctx, List<Finding> out) {
        boolean hasScript = ctx.files().stream()
                .anyMatch(p -> START_SCRIPTS.contains(p.getFileName().toString().toLowerCase(Locale.ROOT)));
        if (hasScript) {
            return;
        }
        // package.json 的 scripts 里带 start/dev 也算有启动方式
        Path pkg = ctx.findAtRoot("package.json");
        if (pkg != null) {
            String json = ctx.read(pkg);
            if (json != null && (json.contains("\"start\"") || json.contains("\"dev\""))) {
                return;
            }
        }
        out.add(new Finding("DEP-03", CheckCategory.DEPS, Severity.MEDIUM, "/", null, null,
                "没有 Dockerfile / compose / Makefile，package.json 里也没有启动脚本",
                "提供一个明确的启动入口，别让接入方去猜该跑哪条命令"));
    }

    private static String rel(Path p) {
        return p.toString().replace('\\', '/');
    }

    private static String firstLine(String text) {
        return text.lines().filter(l -> !l.isBlank()).findFirst().orElse("");
    }
}
