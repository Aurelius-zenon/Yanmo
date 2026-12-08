package com.yanmo.app.domain;

import com.yanmo.app.common.ApiException;
import com.yanmo.app.common.ErrorCode;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 费曼会话：校验 + 落轮 + 查询。
 *
 * <p>为什么把校验集中在 Service？
 * 落轮接口的调用方是 AI 服务（后台重试、冷启动回填都会打它），
 * 入参可能来自不值得信任的模型输出与重试队列。把「threadId 是否自洽」
 * 「seq 是否越界」「正文是否超长」收在一处，Controller 只做协议映射，
 * 才不会出现「写接口校验了、读接口没校验」的半吊子状态。</p>
 */
@Service
public class FeynmanSessionService {

    /** threadId 规则：feynman:{sourceId}:{page}，与 Python 侧一致。 */
    private static final Pattern THREAD_PATTERN = Pattern.compile("^feynman:(\\d+):(\\d+)$");

    /** 单字段上限：问题/回答都按不可信文本处理，超长截断而不是拒绝。 */
    private static final int MAX_TEXT_CHARS = 20_000;

    /** 轮次上限：超过这个值基本可判定是调用方算错了 seq。 */
    private static final int MAX_SEQ = 10_000;

    /** 列表标题长度：右栏一行放得下，超出截断。 */
    private static final int TITLE_CHARS = 24;

    private final FeynmanSessionRepository sessions;

    public FeynmanSessionService(FeynmanSessionRepository sessions) {
        this.sessions = sessions;
    }

    /**
     * 落一轮问答并返回该会话最新轮数。
     *
     * <p>为什么写轮与更新会话要放在同一事务？
     * 若只写进轮次表、会话摘要更新失败，右栏会出现「会话永不出现」的孤儿轮次；
     * 反过来先更新会话再写轮次，则可能出现「显示 N 轮但只点得开 N-1 轮」。</p>
     */
    @Transactional
    public int appendTurn(String threadId, Long sourceId, Integer page, Integer seq,
                          String question, String answer) {
        if (threadId == null || threadId.isBlank()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "threadId 不能为空");
        }
        Matcher matcher = THREAD_PATTERN.matcher(threadId);
        if (!matcher.matches()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED,
                    "threadId 格式应为 feynman:{sourceId}:{page}");
        }
        long threadSource = Long.parseLong(matcher.group(1));
        int threadPage = Integer.parseInt(matcher.group(2));
        if (sourceId == null || page == null) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "sourceId 与 page 不能为空");
        }
        // 一致性校验：threadId 是唯一可信的「归属」，body 里的 sourceId/page
        // 只用来交叉验证。两者不一致说明调用方拼错了 thread，放行会污染另一篇的资料。
        if (sourceId != threadSource || page != threadPage) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED,
                    "threadId 与 sourceId/page 不一致");
        }
        if (seq == null || seq < 1 || seq > MAX_SEQ) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "seq 应在 1~" + MAX_SEQ + " 之间");
        }

        String questionText = truncate(question);
        if (questionText.isBlank()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "question 不能为空");
        }
        String answerText = truncate(answer);

        String now = Times.nowLocalIso();
        sessions.appendTurn(threadId, seq, questionText, answerText, now);
        // 回算而不是 +1：重复 seq 是空操作，计数器不能跟着涨。
        int turnCount = sessions.countTurns(threadId);
        sessions.upsertSession(new FeynmanSessionRow(
                threadId, threadSource, threadPage, titleOf(questionText), turnCount, now, now));
        return turnCount;
    }

    /** 某会话全部轮次；threadId 非法直接 422，不查库。 */
    public List<FeynmanTurnRow> turns(String threadId) {
        if (threadId == null || !THREAD_PATTERN.matcher(threadId).matches()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED,
                    "threadId 格式应为 feynman:{sourceId}:{page}");
        }
        return sessions.listTurns(threadId);
    }

    /**
     * 某资料的旧谈列表（按最近聊天倒序）。
     *
     * <p>limit 在服务端夹紧到 1~50：前端传错或恶意传大值都不至于把整表拉出来；
     * 默认 20 与契约一致。</p>
     */
    public List<FeynmanSessionRow> listBySource(long sourceId, int limit) {
        if (sourceId <= 0) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "sourceId 必须大于 0");
        }
        int safeLimit = Math.min(Math.max(limit, 1), 50);
        return sessions.listBySource(sourceId, safeLimit);
    }

    /**
     * 按 threadId 取会话；不存在抛 404。
     *
     * <p>先校验格式再查库：非法 threadId 属于调用方写错（422），
     * 与「格式对但这段对话没了」（404）是两种不同的前端处理分支。</p>
     */
    public FeynmanSessionRow requireSession(String threadId) {
        if (threadId == null || !THREAD_PATTERN.matcher(threadId).matches()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED,
                    "threadId 格式应为 feynman:{sourceId}:{page}");
        }
        return sessions.findSession(threadId)
                .orElseThrow(() -> new ApiException(ErrorCode.FEYNMAN_SESSION_NOT_FOUND));
    }

    /** 归一化：null 变空串；空白折叠成单空格，避免标题里混入换行把列表撑高。 */
    private static String truncate(String text) {
        if (text == null) {
            return "";
        }
        String normalized = text.strip();
        return normalized.length() <= MAX_TEXT_CHARS
                ? normalized
                : normalized.substring(0, MAX_TEXT_CHARS);
    }

    /** 首问摘要：去掉换行与多余空白，最多 24 字；不做省略号，交给前端排版。 */
    private static String titleOf(String question) {
        String oneLine = question.replaceAll("\\s+", " ").strip();
        return oneLine.length() <= TITLE_CHARS ? oneLine : oneLine.substring(0, TITLE_CHARS);
    }
}
