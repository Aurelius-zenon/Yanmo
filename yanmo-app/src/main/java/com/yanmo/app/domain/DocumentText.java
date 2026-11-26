package com.yanmo.app.domain;

/**
 * 文档文本（对应 {@code contracts/openapi-app.yaml · DocumentText}）。
 *
 * @param sourceId  资料 id
 * @param page      页码；null 表示“全文”
 * @param pageCount 总页数；null 表示未知
 * @param text      正文
 */
public record DocumentText(long sourceId, Integer page, Integer pageCount, String text) {
}
