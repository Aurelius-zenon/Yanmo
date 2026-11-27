package com.yanmo.app.domain;

/**
 * 废纸篓条目（资料或卡片）。
 *
 * <p>只保留废纸篓渲染需要的三列：id、标题、删除时间。
 * 30 天保留期由前端按 {@code deletedAt} 计算剩余天数，服务端不做定时清理。</p>
 */
public record TrashRow(long id, String title, String deletedAt) {
}
