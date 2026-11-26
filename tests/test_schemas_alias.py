"""请求模型的 CamelCase 契约。

背景：FastAPI 生成 OpenAPI 时会打印 `UnsupportedFieldAttributeWarning`，
说 alias "no effect in the context it was used"。这是上游 schema 生成路径的噪音，
**不代表校验失效**。本文件用真实校验把这条契约钉死：只要这些用例绿，
就说明 camelCase 入参没有被静默丢弃。
"""

from __future__ import annotations

import pytest

from agents.schemas import ChatRequest, IndexRequest, QueryRequest, SaveCardRequest


def test_chat_request_maps_camel_case():
    request = ChatRequest.model_validate(
        {"message": "你好", "sourceIds": [7, 8], "threadId": "feynman:7:1"}
    )

    assert request.source_ids == [7, 8]
    assert request.thread_id == "feynman:7:1"


def test_chat_request_accepts_snake_case_too():
    request = ChatRequest.model_validate({"message": "你好", "source_ids": [3]})

    assert request.source_ids == [3]


def test_save_card_maps_camel_case_round_indices():
    request = SaveCardRequest.model_validate(
        {
            "threadId": "feynman:7:1",
            "sourceId": 7,
            "roundIndices": [1, 2],
            "roundIds": ["a", "b"],
            "confirm": True,
        }
    )

    assert request.round_indices == [1, 2]
    assert request.round_ids == ["a", "b"]
    assert request.confirm is True


def test_save_card_rejects_bad_thread_pattern():
    with pytest.raises(Exception) as excinfo:
        SaveCardRequest.model_validate({"threadId": "feynman:7", "sourceId": 7})

    assert "feynman" in str(excinfo.value)


def test_index_and_query_map_camel_case():
    index_request = IndexRequest.model_validate({"sourceId": 5, "force": True})
    query_request = QueryRequest.model_validate({"query": "矩阵", "sourceIds": [5], "topK": 3})

    assert index_request.source_id == 5
    assert index_request.force is True
    assert query_request.source_ids == [5]
    assert query_request.top_k == 3
