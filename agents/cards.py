"""卡片生成（S5）：把一轮对话压成 front/back。

两种模式，必须都可用：
    1. 有模型：with_structured_output 让模型输出结构化字段（front/back/chapter）；
    2. 无模型 / 结构化失败：确定性降级（取问题首句 + 回答要点）。
        为什么必须有降级？保存卡片是"用户已经点了按钮"的动作，
        模型不可用时也应该能存下原始对话，而不是直接失败。

为什么 front 不直接等于用户原话？
    原话往往带口语（"那个…就是…对吧"），做成卡片后复习效率低。
    模型负责提炼；降级时才退回原话截断。
"""

from __future__ import annotations

import re

from pydantic import BaseModel, Field


class CardDraft(BaseModel):
    """卡片的可落库形态。

    字段与 Java 侧 cards 表对齐（contracts/openapi-app.yaml）。
    chapter 允许为空：freechat 模式没有章节概念。
    """

    front: str = Field(description="问题面：一个可自测的短问句，不超过 60 字")
    back: str = Field(description="答案面：要点式回答，不超过 500 字")
    chapter: str = Field(default="", description="所属章节/主题，可为空")


def extract_rounds(messages: list) -> list[dict]:
    """把消息流切成"一问一答"的轮次。

    规则：
        - 只认 HumanMessage 后面紧跟的第一个 AIMessage；
        - 工具消息（ToolMessage）夹在中间时跳过，不计入正文；
        - index 从 1 开始，与前端展示一致。
    这样即使模型调用了工具，用户看到的"第 2 轮"仍然是第 2 问第 2 答。
    """
    from langchain_core.messages import AIMessage, HumanMessage

    rounds: list[dict] = []
    pending_question: str | None = None

    for msg in messages:
        if isinstance(msg, HumanMessage):
            pending_question = msg.content if isinstance(msg.content, str) else str(msg.content)
        elif isinstance(msg, AIMessage) and pending_question is not None:
            answer = msg.content if isinstance(msg.content, str) else str(msg.content)
            # 纯 tool_calls 的 AIMessage 正文为空：它只是"决定去查"，不是回答
            if answer.strip():
                rounds.append(
                    {
                        "index": len(rounds) + 1,
                        "question": pending_question,
                        "answer": answer,
                    }
                )
                pending_question = None

    return rounds


def _fallback_draft(question: str, answer: str) -> CardDraft:
    """无模型时的确定性降级。

    只做"可复习的最小加工"：问题取首句、答案去空白截断。
    不编造章节，不润色措辞——降级态就该朴素。
    """
    q = re.split(r"[。？！\n]", question.strip())[0][:60] or "费曼对话"
    a = re.sub(r"\s+", " ", answer).strip()[:500]
    return CardDraft(front=q, back=a, chapter="费曼对话")


def build_draft(question: str, answer: str, model=None) -> CardDraft:
    """优先用模型提炼，失败则降级。

    model 允许为空或为测试替身：测试不该为了"生成一张卡片"而联网。
    任何异常都吞掉并降级——保存卡片是用户主动动作，不能因为模型抽风而失败。
    """
    if model is not None:
        try:
            structured = model.with_structured_output(CardDraft)
            prompt = (
                "把下面一轮费曼对话整理成一张复习卡片，只需要 front 与 chapter。"
                "front 是可自测的短问句（不超过 60 字），chapter 是主题。\n"
                f"问：{question}\n答：{answer}"
            )
            draft = structured.invoke(prompt)
            if isinstance(draft, CardDraft) and draft.front:
                return draft
        except Exception:  # noqa: BLE001 — 结构化失败一律降级
            pass
    return _fallback_draft(question, answer)


def valid_front(front: str, first_question: str) -> str:
    """校验模型给出的正面。

    为什么需要这一步：
        实测模型偶尔会输出 "1"、"—" 或空白，复习时等于一张废卡。
        规则很朴素：去空白后不足 6 字，或全是数字/符号，就退回首问原文。
    """
    candidate = (front or "").strip()
    if len(candidate) >= 6 and not re.fullmatch(r"[\d\W_]+", candidate):
        return candidate[:60]
    fallback = re.split(r"[。？！\n]", (first_question or "").strip())[0].strip()
    return (fallback or "费曼对话")[:60]


def build_dialogue_back(rounds: list[dict]) -> str:
    """把选中的轮次拼成"问/答"对话记录。

    不压成要点：用户明确要的是"存整段对话"，复习时能看到自己当时怎么答的。
    格式与前端 markdown 渲染约定一致（**问 1** / **答 1**）。
    """
    parts: list[str] = []
    for r in rounds:
        idx = r.get("index")
        parts.append(f"**问 {idx}**：{str(r.get('question', '')).strip()}")
        parts.append(f"**答 {idx}**：{str(r.get('answer', '')).strip()}")
    return "\n\n".join(parts)


def build_dialogue_draft(rounds: list[dict], front: str, chapter: str = "") -> CardDraft:
    """组装对话卡：正面用校验后的问句，背面是整段对话。"""
    first_question = str(rounds[0].get("question", "")) if rounds else ""
    return CardDraft(
        front=valid_front(front, first_question),
        back=build_dialogue_back(rounds),
        chapter=chapter or "费曼对话",
    )
