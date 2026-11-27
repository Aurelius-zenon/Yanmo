package com.yanmo.app.api.dto;

/**
 * 废纸篓条目。
 *
 * @param id        资料 / 卡片 id
 * @param title     展示用标题（资料用书名，卡片用正面文字）
 * @param deletedAt 删除时间（前端据此算 30 天剩余）
 */
public record TrashItem(long id, String title, String deletedAt) {
}
