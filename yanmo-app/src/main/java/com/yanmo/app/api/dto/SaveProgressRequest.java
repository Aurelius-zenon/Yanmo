package com.yanmo.app.api.dto;

/**
 * 保存阅读进度的请求体。
 *
 * <p>为什么全部用包装类型而不是 {@code int}/{@code double}？
 * 前端「页面隐藏」时可能只来得及发出部分字段（例如滚动比例还没算完），
 * 包装类型让缺省值（null）可被识别并归零，而不是反序列化直接 400，
 * 导致最后一次位置写入失败。</p>
 */
public record SaveProgressRequest(
        Integer pageNumber,
        Integer blockAnchor,
        Double scrollRatio,
        String mode
) {
}
