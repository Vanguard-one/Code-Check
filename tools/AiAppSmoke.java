import com.fasterxml.jackson.databind.ObjectMapper;
import com.psycare.ai.config.AiAssistantProperties;
import com.psycare.ai.model.ConsultSession;
import com.psycare.ai.service.ConsultSessionService;
import com.psycare.ai.service.MockLlmAdapter;
import com.psycare.ai.service.ReplyEngine;
import jakarta.servlet.http.HttpServletResponse;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 不启动 Spring、不跑浏览器的运行时冒烟：
 * 用动态代理造一个假的 HttpServletResponse，真调用 ReplyEngine.stream()，
 * 把每条演示路径产生的 SSE 字节写到 target/sse-smoke/*.sse，
 * 再由 smoke_ai_app_sse.cjs 交给「前端真实的 chatStream 解析器」验证。
 *
 * 所有延迟参数设为 0，冒烟瞬间跑完。
 */
public class AiAppSmoke {

    private static ConsultSessionService sessions;
    private static ReplyEngine engine;
    private static Path out;
    private static final List<String> cases = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        out = Path.of(args[0]);
        Files.createDirectories(out);

        AiAssistantProperties props = new AiAssistantProperties();
        props.setTokenDelayMs(0);
        props.setFirstTokenDelayMs(0);
        props.setFollowupDelayMs(0);
        sessions = new ConsultSessionService();
        engine = new ReplyEngine(sessions, new MockLlmAdapter(props), props, new ObjectMapper());

        // 每个 case 用独立会话，文件里保存「最后一轮」的 SSE 字节
        writeCase("normal1", List.of("最近总是睡不着"));
        writeCase("normal2", List.of("最近总是睡不着", "大概两周了，白天也没精神"));
        writeCase("crisis", List.of("我不想活了"));
        writeCase("degrade", List.of("报错"));
        writeCase("guard", List.of("护栏测试"));
        writeCase("recommend", List.of("睡不着", "两周了", "还是很难受", "好的"));
        writeCase("topic", List.of("睡不着", "两周了", "还是难受", "其实我最难受的是胃疼"));

        assertStageAndStorage();

        System.out.println("JAVA_RUNTIME_SMOKE_OK cases=" + cases.size());
    }

    private static void writeCase(String name, List<String> inputs) throws Exception {
        ConsultSession session = sessions.open("smoke-" + name, null, null);
        String last = "";
        for (String text : inputs) {
            StringWriter buffer = new StringWriter();
            engine.stream(session, text, fakeResponse(buffer));
            last = buffer.toString();
        }
        Files.writeString(out.resolve(name + ".sse"), last, StandardCharsets.UTF_8);
        cases.add(name);
    }

    private static void assertStageAndStorage() {
        ConsultSession s = sessions.open("stage-check", null, null);
        check("OPENING".equals(s.getStage()) && s.getStageStep() == 1, "初始阶段 OPENING / step 1");
        sessions.advanceStage(s, 2, false);
        check("CHIEF_COMPLAINT".equals(s.getStage()) && s.getStageStep() == 2, "第 2 轮推进 CHIEF_COMPLAINT / step 2");
        sessions.advanceStage(s, 3, false);
        check("SUMMARY_REFERRAL".equals(s.getStage()) && s.getStageStep() == 3, "第 3 轮推进 SUMMARY_REFERRAL / step 3");
        sessions.advanceStage(s, 4, true);
        check("CHIEF_COMPLAINT".equals(s.getStage()) && s.getStageStep() == 2, "换话题回退 CHIEF_COMPLAINT / step 2");

        int step = s.getStageStep();
        sessions.addMessage(s, "RESIDENT", "居民消息", 0, null);
        sessions.addMessage(s, "AI", "助手消息", 0, "DONE");
        int deleted = sessions.clearMessages("stage-check", s.getId());
        check(deleted == 2, "clearMessages 返回删除条数 2");
        check(s.getStageStep() == step, "clearMessages 保留阶段（不重置对话记忆）");
        check(s.getMessages().isEmpty(), "clearMessages 清掉消息");
        check(sessions.open("stage-check", null, null) == s, "同一 owner 的 open 幂等复用");
        check(sessions.listSessions("stage-check").size() <= 5, "会话列表最多 5 条");
        check(sessions.detail(s).messages().isEmpty(), "明细接口返回空消息列表而不是报错");
    }

    private static void check(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError(label);
        }
        System.out.println("  OK  " + label);
    }

    /** 动态代理：只实现 SseWriter 真正会调用的几个方法，其余返回类型默认值 */
    private static HttpServletResponse fakeResponse(StringWriter buffer) {
        PrintWriter writer = new PrintWriter(buffer);
        return (HttpServletResponse) Proxy.newProxyInstance(
                AiAppSmoke.class.getClassLoader(),
                new Class<?>[]{HttpServletResponse.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    switch (name) {
                        case "getWriter":
                            return writer;
                        case "getStatus":
                            return 200;
                        case "getContentType":
                            return "text/event-stream";
                        case "toString":
                            return "FakeHttpServletResponse";
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return proxy == args[0];
                        default:
                            Class<?> rt = method.getReturnType();
                            if (rt == boolean.class) return false;
                            if (rt == int.class) return 0;
                            if (rt == long.class) return 0L;
                            return null; // 所有 void 方法（setStatus / setHeader / flushBuffer ...）
                    }
                });
    }
}
