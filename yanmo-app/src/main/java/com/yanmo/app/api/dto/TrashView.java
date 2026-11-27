package com.yanmo.app.api.dto;

import java.util.List;

/** 废纸篓视图：书籍与卡片分两组返回，前端一次渲染抽屉。 */
public record TrashView(List<TrashItem> documents, List<TrashItem> cards) {
}
