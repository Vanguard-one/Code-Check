package com.psycare.ai.check.checker;

import com.psycare.ai.check.CheckCategory;
import com.psycare.ai.check.Finding;
import com.psycare.ai.check.ScanContext;
import com.psycare.ai.check.Severity;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Windows 专用脚本检测。
 *
 * <p>分级依据是<b>位置</b>而不是后缀：根目录放一个 {@code start.bat}，
 * 说明这项目的启动方式就是双击它，接入方在 Linux 上直接卡住，这是 HIGH；
 * 而 {@code tools/win/build.bat} 只是个别平台的辅助脚本，最多算 LOW。
 *
 * <p>所以判定的是「这个脚本离项目的使用路径有多近」，不是「它是什么格式」。
 */
@Component
public class WindowsScriptChecker implements Checker {

    private static final Set<String> EXTENSIONS = Set.of("bat", "cmd", "ps1", "vbs");

    /** 单个脚本最多单独列出的条数，超出部分合并成一条汇总，避免报告被刷屏。 */
    private static final int DETAIL_LIMIT = 8;

    @Override
    public CheckCategory category() {
        return CheckCategory.WINDOWS;
    }

    @Override
    public void check(ScanContext ctx, List<Finding> out) {
        List<Path> hits = new ArrayList<>();
        for (Path p : ctx.files()) {
            if (EXTENSIONS.contains(ScanContext.extOf(p))) {
                hits.add(p);
            }
        }
        if (hits.isEmpty()) {
            return;
        }

        int shown = 0;
        for (Path p : hits) {
            if (shown >= DETAIL_LIMIT) {
                break;
            }
            Severity severity = severityOf(p);
            String location = depth(p) == 1 ? "仓库根目录" : "子目录";
            out.add(new Finding(
                    "WIN-" + String.format("%02d", shown + 1),
                    CheckCategory.WINDOWS,
                    severity,
                    rel(p),
                    null,
                    p.getFileName().toString(),
                    location + "存在 Windows 专用脚本（." + ScanContext.extOf(p) + "）",
                    suggestionFor(severity)
            ));
            shown++;
        }

        if (hits.size() > DETAIL_LIMIT) {
            out.add(new Finding("WIN-99", CheckCategory.WINDOWS, Severity.LOW, "/", null, null,
                    "另有 " + (hits.size() - DETAIL_LIMIT) + " 个 Windows 脚本未逐条列出",
                    "统一收进 scripts/win/ 并在 README 里注明仅支持 Windows"));
        }
    }

    /** 越靠根目录越可能参与主流程，风险越高。 */
    private static Severity severityOf(Path p) {
        int depth = depth(p);
        if (depth == 1) {
            return Severity.HIGH;
        }
        if (depth == 2) {
            String parent = p.getParent().getFileName().toString().toLowerCase();
            if (parent.equals("scripts") || parent.equals("bin") || parent.equals("tools")) {
                return Severity.MEDIUM;
            }
            return Severity.MEDIUM;
        }
        return Severity.LOW;
    }

    private static String suggestionFor(Severity s) {
        return switch (s) {
            case HIGH -> "提供跨平台启动方式（如 Makefile / Dockerfile / sh 脚本），或明确声明仅支持 Windows";
            case MEDIUM -> "补充对应的 Linux / macOS 脚本，或在 README 标注该脚本仅限 Windows";
            default -> "建议保留但在 README 中说明用途，避免接入方误用";
        };
    }

    private static int depth(Path p) {
        return p.getNameCount();
    }

    private static String rel(Path p) {
        return p.toString().replace('\\', '/');
    }
}
