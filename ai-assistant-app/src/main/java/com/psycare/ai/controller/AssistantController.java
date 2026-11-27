package com.psycare.ai.controller;

import com.psycare.ai.model.Result;
import com.psycare.ai.service.RepoAssistantPrompt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 助手设定（系统提示词）只读接口。
 *
 * <p>为什么值得开一个端点：提示词是这一版最容易被质疑「真的接进去了吗」的东西 ——
 * Mock 模式下没人能证明那几百行人设真的在生效。开成接口之后，
 * {@code curl /api/assistant/prompt} 就能看到运行时**实际加载**的正文与版本号，
 * 和 {@code meta.promptVersion} 对得上，说明它是活的而不是摆设。
 *
 * <p>只读、无副作用、不含任何密钥，所以不做归属校验。
 */
@RestController
public class AssistantController {

    private final RepoAssistantPrompt prompt;

    public AssistantController(RepoAssistantPrompt prompt) {
        this.prompt = prompt;
    }

    @GetMapping("/assistant/prompt")
    public Result<Map<String, Object>> prompt() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", "RepoCheck · 仓库接入体检助手");
        body.put("version", prompt.version());
        body.put("chars", prompt.text().length());
        body.put("text", prompt.text());
        return Result.ok(body);
    }
}
