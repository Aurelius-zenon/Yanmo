package com.yanmo.app.domain;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 资料硬删：同事务内物理删除 sources + cards + 级联表 + KG 五表。
 *
 * <p>与 {@code DocumentController.remove}（软删，保留数据）形成对照——
 * 这里是真删，数据不可恢复。</p>
 */
@Service
public class SourcePurgeService {

    private final SourceRepository sources;
    private final KnowledgeGraphService kg;

    public SourcePurgeService(SourceRepository sources, KnowledgeGraphService kg) {
        this.sources = sources;
        this.kg = kg;
    }

    /**
     * 彻底销毁一份资料及其全部关联数据。
     *
     * <p>顺序很关键：先查存在 → 清 KG 五表（purgeBySource 用 cards 做子查询，
     * 此时 cards 必须还在）→ 再删 cards / FTS / reviews / sources 本体。
     * 反过来 KG 就清不动了——cards 一删，子查询返回空集。</p>
     *
     * @return 删除的卡片数；资料不存在时返回 -1
     */
    @Transactional
    public int hardDelete(long sourceId) {
        if (!sources.exists(sourceId)) return -1;
        // 先清 KG（需要 cards 表还在做子查询）
        kg.purgeSourceImpact(sourceId);
        // 再删实体层
        return sources.hardDelete(sourceId);
    }
}
