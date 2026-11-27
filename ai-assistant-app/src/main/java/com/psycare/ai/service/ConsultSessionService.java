package com.psycare.ai.service;

import com.psycare.ai.model.AiConsultVo;
import com.psycare.ai.model.ConsultMessage;
import com.psycare.ai.model.ConsultSession;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

/**
 * 内存态会话仓储 + 阶段机。
 *
 * <p>对应原系统的 {@code AiConsultService} / {@code consult_session} / {@code consult_message}
 * 与 Redis {@code ai:stage:{sessionId}}，但零外部依赖：
 * 数据只在进程内存里，重启即清空 —— 这是「拖进 IDEA 就能跑」的代价，也是刻意的边界。
 *
 * <p>保留下来的语义（都是前端依赖的契约，别顺手简化掉）：
 * <ul>
 *   <li>{@code open()} 幂等：一个 owner 只有一条 OPEN 会话，有就复用并更新关联 id；</li>
 *   <li>{@code clearMessages()} 只删消息，保留阶段；</li>
 *   <li>列表按 id 倒序、最多 5 条（截断在服务端，前端不做二次截断）；</li>
 *   <li>阶段由服务端推进，前端只展示 —— stage 存字段，不交给客户端自增。</li>
 * </ul>
 *
 * <p>⚠️ 生产环境请换成数据库 + Redis：进程内 Map 不跨实例、不持久、重启丢数据。
 */
@Service
public class ConsultSessionService {

    /** 与前端 STAGE_FLOW 一一对应：改枚举名或顺序必须两端同步 */
    public static final String[] STAGE_NAMES = {"LOCATE", "EVIDENCE", "ADVICE"};
    public static final String[] STAGE_LABELS = {"确认要测什么", "解读检测结果", "给出接入建议"};
    public static final String[] STAGE_GOALS = {
            "说清能测什么、边界在哪，把用户引到输入框开始检测",
            "引用分数与具体问题项（编号 + 文件 + 行号），不臆造数据",
            "按「先改哪条」的优先级给可执行动作，并询问是否要逐条展开",
    };
    public static final int STAGE_TOTAL = STAGE_NAMES.length;

    /** 命中即视为「换话题」：唯一允许阶段倒退的路径（给完建议 → 回到解读） */
    private static final List<String> TOPIC_WORDS =
            List.of("换个仓库", "另外那个", "还有一个仓库", "再说一个", "别的仓库", "重新测");

    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final AtomicLong sessionSeq = new AtomicLong(9000);
    private final AtomicLong messageSeq = new AtomicLong(100);
    private final Map<Long, ConsultSession> sessions = new ConcurrentHashMap<>();
    /** owner -> 当前 OPEN 会话 id，实现幂等 open */
    private final Map<String, Long> openByOwner = new ConcurrentHashMap<>();

    /**
     * 幂等开启会话：已有 OPEN 会话就复用，并把传进来的 assessmentId / alertId 更新上去。
     * 前端 enter() 只认这一个来源判断「该接着哪段对话聊」。
     */
    public synchronized ConsultSession open(String owner, Long assessmentId, Long alertId) {
        Long existingId = openByOwner.get(owner);
        if (existingId != null) {
            ConsultSession existing = sessions.get(existingId);
            if (existing != null && "OPEN".equals(existing.getStatus())) {
                if (assessmentId != null) {
                    existing.setAssessmentId(assessmentId);
                }
                if (alertId != null) {
                    existing.setAlertId(alertId);
                }
                return existing;
            }
        }
        ConsultSession created = new ConsultSession();
        created.setId(sessionSeq.incrementAndGet());
        created.setOwner(owner);
        created.setStatus("OPEN");
        created.setAssessmentId(assessmentId);
        created.setAlertId(alertId);
        created.setStage(STAGE_NAMES[0]);
        created.setStageStep(1);
        created.setCreatedAt(now());
        sessions.put(created.getId(), created);
        openByOwner.put(owner, created.getId());
        return created;
    }

    public ConsultSession get(long id) {
        return sessions.get(id);
    }

    public void close(String owner, long id) {
        ConsultSession s = sessions.get(id);
        if (s == null || !s.getOwner().equals(owner)) {
            return;
        }
        synchronized (s) {
            s.setStatus("CLOSED");
        }
        openByOwner.remove(owner, id);
    }

    /** 返回删除条数：前端用它区分「清掉了 N 条」与「本来就没记录」 */
    public int clearMessages(String owner, long id) {
        ConsultSession s = sessions.get(id);
        if (s == null || !s.getOwner().equals(owner)) {
            return 0;
        }
        synchronized (s) {
            int count = s.getMessages().size();
            // 只清消息：summary 与 stage 都保留，AI 依然记得之前聊过什么
            s.getMessages().clear();
            return count;
        }
    }

    public List<AiConsultVo.SessionItem> listSessions(String owner) {
        return sessions.values().stream()
                .filter(s -> s.getOwner().equals(owner))
                .sorted(Comparator.comparingLong(ConsultSession::getId).reversed())
                .limit(5)
                .map(this::toItem)
                .collect(Collectors.toList());
    }

    public AiConsultVo.SessionDetail detail(ConsultSession s) {
        synchronized (s) {
            List<AiConsultVo.MessageItem> items = s.getMessages().stream()
                    .map(m -> new AiConsultVo.MessageItem(m.getId(), m.getSender(), m.getContent(),
                            m.getCrisisFlag(), m.getFinishReason(), m.getCreatedAt()))
                    .collect(Collectors.toList());
            return new AiConsultVo.SessionDetail(s.getId(), s.getStatus(), s.getStage(),
                    stageLabel(s.getStageStep()), s.getStageStep(), s.getSummary(), items);
        }
    }

    public long addMessage(ConsultSession s, String sender, String content,
                           int crisisFlag, String finishReason) {
        long id = messageSeq.incrementAndGet();
        synchronized (s) {
            s.getMessages().add(new ConsultMessage(id, sender, content, crisisFlag, finishReason, now()));
        }
        return id;
    }

    /** 居民已发言轮数（不含本轮）；本轮由调用方 +1 */
    public int residentTurns(ConsultSession s) {
        synchronized (s) {
            return (int) s.getMessages().stream()
                    .filter(m -> "RESIDENT".equals(m.getSender()))
                    .count();
        }
    }

    public int historySize(ConsultSession s) {
        synchronized (s) {
            return s.getMessages().size();
        }
    }

    /** 上一轮 AI 回复原文：服务端判定 recommend 的唯一依据 */
    public String lastAiContent(ConsultSession s) {
        synchronized (s) {
            List<ConsultMessage> msgs = s.getMessages();
            for (int i = msgs.size() - 1; i >= 0; i--) {
                if ("AI".equals(msgs.get(i).getSender())) {
                    return msgs.get(i).getContent();
                }
            }
            return null;
        }
    }

    /**
     * 在请求开始前推进阶段（meta 第一帧就带当前阶段，指示条不会闪）。
     * 每轮最多进一级；已在「建议转介」又抛新主诉时退回「主诉澄清」。
     */
    public void advanceStage(ConsultSession s, int userTurns, boolean topicChanged) {
        int step = Math.min(userTurns, STAGE_TOTAL);
        if (step == STAGE_TOTAL && topicChanged) {
            step = STAGE_TOTAL - 1;
        }
        synchronized (s) {
            s.setStage(STAGE_NAMES[step - 1]);
            s.setStageStep(step);
        }
    }

    public static boolean topicChanged(String text) {
        if (text == null) {
            return false;
        }
        return TOPIC_WORDS.stream().anyMatch(text::contains);
    }

    public static String stageLabel(int step) {
        return STAGE_LABELS[Math.max(1, Math.min(step, STAGE_TOTAL)) - 1];
    }

    public static String stageGoal(int step) {
        return STAGE_GOALS[Math.max(1, Math.min(step, STAGE_TOTAL)) - 1];
    }

    private AiConsultVo.SessionItem toItem(ConsultSession s) {
        synchronized (s) {
            List<ConsultMessage> msgs = s.getMessages();
            ConsultMessage last = msgs.isEmpty() ? null : msgs.get(msgs.size() - 1);
            return new AiConsultVo.SessionItem(
                    s.getId(), s.getStatus(), s.getAssessmentId(), msgs.size(),
                    last == null ? null : last.getContent(),
                    last == null ? null : last.getCreatedAt(),
                    s.getCreatedAt());
        }
    }

    private static String now() {
        return LocalDateTime.now().format(TIME);
    }
}
