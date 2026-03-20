# Study Tool — 算法调研报告

> 基于 30+ 篇论文的全面调研，覆盖间隔重复、中文搜索、知识追踪三大算法领域。
> 每个结论附具体文献支撑。

---

## 一、间隔重复算法 (SRS)

### 1.1 当前实现

| 组件 | 实现 | 问题 |
|---|---|---|
| 主算法 | py-fsrs (FSRS) | 存在状态持久化 bug |
| 回退算法 | 固定间隔 1/3/7/14 天 | 无记忆模型，理论上不成立 |
| 交错策略 | `random.shuffle()` | 随机打乱，非最优 |
| 冲刺模式 | stability > 10 跳过 | 阈值静态，不考虑距考试天数 |

### 1.2 FSRS 算法核心

**来源：** Ye, Su & Cao, "A Stochastic Shortest Path Algorithm for Optimizing Spaced Repetition Scheduling", KDD 2022

FSRS 用三个变量建模记忆：

**可提取性 (Retrievability)**：时刻 t 成功回忆的概率
```
R(t, S) = (1 + FACTOR × t / S) ^ DECAY
```
其中 `DECAY = -0.5`, `FACTOR = 19/81`（使得 t = S 时 R = 0.9）。
采用幂律遗忘曲线，优于指数曲线 — 与 Wixted (2004) 和 Averell & Heathcote (2011, J. Math. Psychology) 的实证结果一致。

**稳定性 (Stability)**：R 降至 90% 所需天数。成功回忆和遗忘后有不同的更新公式。

**难度 (Difficulty)**：[1, 10] 范围，含均值回归防止漂移到极端。

FSRS 共 19 个可训练参数 (w[0]-w[18])，默认值从约 20,000 个 Anki 用户集合中推导。

**基准测试 (SRS Benchmark, 10,000+ 用户集合)：**

| 算法 | 优于 SM-2 的比例 |
|---|---|
| FSRS-6 | 99.6% |
| FSRS-5 | ~99% |
| NN-17 (SM-17 代理) | < FSRS-4.5 |
| SM-2 | 基线 |

### 1.3 CRITICAL BUG：FSRS 状态未持久化

`scheduler.py:59` 每次调用都创建新的 `FSRSCard()`：
```python
fsrs_card = FSRSCard()  # ← 丢弃所有历史状态
```
FSRS 需要卡片当前的 stability/difficulty/reps/lapses 才能正确计算下一间隔。当前实现等于每次都当首次复习处理，**完全失去了 FSRS 的自适应能力**。

**修复方案：** 从 reviews 表加载卡片最近的 stability/difficulty，恢复 FSRSCard 状态后再调用 `review_card()`。

### 1.4 SM-2 回退的理论缺陷

SM-2 (Wozniak, 1987) 的已知问题：
- 单一 ease factor 混淆了难度和记忆稳定性
- 无遗忘曲线模型，无法预测回忆概率
- "ease factor 死亡螺旋"：反复按"困难"导致 EF 永久降低

**固定间隔 1/3/7/14 天更差：**

Cepeda et al. (2008, Psychological Science) 发现最优间隔取决于保留期：
- 7 天保留期 → 最优间隔 ≈ 1 天
- 35 天保留期 → 最优间隔 ≈ 11 天
- 350 天保留期 → 最优间隔 ≈ 21 天
- 最优间隔/保留期比 ≈ 10-20%

固定间隔不随成功回忆次数增长、不考虑个体难度、不考虑距考试时间。

**优化建议：** 用纯 Python 实现 FSRS 核心公式（约 50 行），使用默认参数。即使未优化的 FSRS 默认参数也优于 94% 用户的 SM-2。

### 1.5 交错练习 (Interleaving)

**核心文献：**

| 论文 | 发现 |
|---|---|
| Kornell & Bjork (2008, Psychological Science) | 交错学习显著优于分块学习，即使学习者自认为分块更好 |
| Taylor & Rohrer (2010, Applied Cognitive Psychology) | 控制间距后交错仍有独立收益 |
| Birnbaum et al. (2013, Memory & Cognition) | **辨别对比假说**：交错通过并置不同类别突出差异 |
| Brunmair & Richter (2019, Psychological Bulletin) | 元分析 (59 研究)：效应量 **d = 0.67**；**相似类别间交错效果最强** |

**当前 `random.shuffle()` 的问题：**
随机打乱是粗糙近似。研究表明相似但易混淆的类别间交错效果最好，而非随机混合。

**优化建议：** 轮转式交错 — 按 subject/chapter 分组，确保相邻卡片来自不同章节，优先交错相似主题。

### 1.6 冲刺模式

**核心文献：**

| 论文 | 发现 |
|---|---|
| Roediger & Karpicke (2006, Psychological Science) | 检索练习优于重复阅读（1 周后 56% vs 42%） |
| Son & Sethi (2006, Cognitive Science) | 时间压力下应聚焦"近端学习区"，非最难也非最易 |
| Rawson & Dunlosky (2011, J. Exp. Psych: General) | 最优策略：达到 3 次正确提取后间隔复习 |
| Bjork (1994) | "合意困难"：有挑战但可达成的提取增强学习 |

**当前 `stability > 10.0` 跳过的问题：**
S=10 在距考试 60 天时，R_exam = (1 + 60/90)^(-0.5) ≈ 0.77 — 这张卡片考试时很可能忘记，不应跳过。

**优化建议：** 改为基于考试日可提取性的动态阈值：
```python
R_exam = (1 + days_remaining / (9 * stability)) ** (-0.5)
if sprint and R_exam > 0.85:
    continue  # 考试当天仍能记住，可跳过
```

---

## 二、中文全文搜索

### 2.1 当前实现

应用层 jieba 分词 → 空格分隔存入 FTS5 → 查询时同样分词后 MATCH。

### 2.2 Jieba 的局限性

**pkuseg 基准对比 (Luo et al., "PKUSEG: A Toolkit for Multi-Domain Chinese Word Segmentation", ACL 2019 Demo)：**

| 工具 | MSR F1 | PKU F1 | CTB8 F1 | 速度 |
|---|---|---|---|---|
| jieba | ~81-83% | ~82-85% | ~78-80% | ~400KB/s |
| pkuseg | ~87-96% | ~92-95% | ~86-88% | ~50KB/s |
| THULAC | ~85-87% | ~87-92% | ~82-84% | ~200KB/s |
| HanLP | ~90-96% | ~93-96% | ~87-90% | 变化大 |

**jieba 在所有标准基准上准确率最低**，比 pkuseg 低 10-15 个 F1 点。

**学术文本特有问题：**
- OOV（词典外词）：学术术语如"马尔可夫链"、"拉格朗日乘数"频繁被错误切分
- 无领域适配：不像 pkuseg 支持领域特定模型
- 词典陈旧：最后一次重大更新已是多年前

### 2.3 FTS5 对 CJK 的限制

FTS5 内置 tokenizer (unicode61) 将每个 CJK 字符视为独立 token，破坏词级语义。当前应用层分词方案是标准变通方法，但存在：
- 查询-索引不匹配风险（jieba 概率性分词可能不一致）
- 无短语匹配（"机器学习"分为"机器 学习"后丢失邻接关系）
- 重建成本 O(n)

**BM25 参数不可调：** FTS5 固定 k1=1.2, b=0.75，对中文学术文本（文档长度差异大）不够优化。

### 2.4 优化建议

**短期（保持 FTS5）：**
1. jieba → pkuseg（+10 F1，速度对小数据量无影响）
2. 混合索引：词级 + 字符 bigram 双表，合并结果
3. 列权重：`bm25(cards_fts, 2.0, 1.0, 1.5)` 提升 front 匹配权重

**中期（如需更好体验）：**
- [simple tokenizer](https://github.com/wangfenjin/simple)：FTS5 C 扩展，内置 jieba + 拼音支持
- MeiliSearch：Rust 实现，内置中文支持，但需额外进程

---

## 三、文本分块策略

### 3.1 当前实现

`_chunk_text()` 按行边界切分，固定 500 字符。

### 3.2 研究发现

**"A Systematic Investigation of Document Chunking Strategies"** (arXiv 2603.06976, 2026)：
- 递归字符切分 **512 tokens + 50-100 tokens 重叠** 是基准验证的默认方案
- 在最大真实文档测试中达到 69% 准确率
- 多数场景下优于更昂贵的语义分块

**QChunker** (arXiv 2603.11650, 2026)：
- "问题感知"分块：块边界对齐可回答的信息单元
- 直接适用于闪卡场景：每个块应是一个"可回答单元"

### 3.3 当前方案的问题

1. 500 字符是任意值，不对齐语义边界
2. 行边界 ≠ 语义边界（PDF 含页眉页脚、图注等）
3. 无重叠，跨块定义被截断

### 3.4 优化建议

1. 段落级切分（双换行/缩进变化检测）
2. 章节感知（检测"第X章"、"X.Y.Z"等标题模式）
3. 中文句子边界切分（。！？；）
4. 10-15% 重叠
5. 目标 300-500 字符，但卡片正面从块内首句/定义生成

---

## 四、薄弱章节检测

### 4.1 当前实现

```python
rate = errors / total if total else 0.0
```

### 4.2 问题分析

1. **无时间衰减**：3 个月前的错误与今天的权重相同
2. **无置信区间**：1/1 = 100% 错误率无统计意义
3. **N+1 查询**：每张卡片调用 `db.get_source()`
4. **无量级权重**：2/3 (66%) 看起来比 20/100 (20%) 严重，但后者可能是系统性问题

### 4.3 知识追踪模型调研

**Song et al., "Knowledge Tracing: A Survey", ACM Computing Surveys, 2023**

| 模型 | 原理 | 数据需求 | 适用性 |
|---|---|---|---|
| **BKT** (Corbett & Anderson, 1994) | HMM，4 参数/技能 | 低（单用户可用） | **高 — 推荐** |
| DKT (Piech et al., 2015) | LSTM/RNN | 高（数千交互） | 低 — 单用户不适用 |
| SAKT (Pandey & Karypis, 2019) | Transformer 注意力 | 高 | 低 |
| AKT (Ghosh et al., 2020) | 上下文感知注意力 | 极高 | 低 |

**BKT 更新公式：**
```
P(Lₙ|correct) = P(Lₙ)·(1-P(S)) / [P(Lₙ)·(1-P(S)) + (1-P(Lₙ))·P(G)]
P(Lₙ|incorrect) = P(Lₙ)·P(S) / [P(Lₙ)·P(S) + (1-P(Lₙ))·(1-P(G))]
P(Lₙ₊₁) = P(Lₙ|obs) + (1-P(Lₙ|obs))·P(T)
```
默认参数：P(L₀)=0.5, P(T)=0.1, P(G)=0.2, P(S)=0.1

### 4.4 IRT (项目反应理论)

**Lalor et al., "py-irt: A Scalable Item Response Theory Library for Python", 2022**

2PL 模型：`P(correct|θ,a,b) = 1/(1+exp(-a(θ-b)))`

单用户数据不足以估计完整 IRT 参数（通常需 30+ 响应/项目），但可用简化版追踪每卡难度。

### 4.5 优化建议

**方案 A（推荐，零依赖）：** 聚合已有 FSRS 数据
```python
chapter_weakness = mean(card.difficulty) × (1 - mean(card.stability))
```
直接利用 reviews 表中已有的 stability/difficulty，无需额外模型。

**方案 B（更精确）：** 简化 BKT，约 20 行 Python
- 时间感知（顺序更新，近期错误自然权重更高）
- 概率性（考虑猜测和失误）
- 纯数学，无外部依赖

---

## 五、优化优先级矩阵

| 优化项 | 收益 | 成本 | 优先级 |
|---|---|---|---|
| 修复 FSRS 状态持久化 bug | 极高 — 当前 FSRS 形同虚设 | 低（~30 行） | **P0** |
| SM-2 回退 → 纯 Python FSRS | 高 — 消除无记忆模型的回退 | 低（~50 行） | **P0** |
| 冲刺模式动态阈值 | 中 — 避免跳过考试前会忘的卡片 | 低（~5 行） | **P1** |
| 交错策略 → 轮转式 | 中 — d=0.67 效应量 | 低（~20 行） | **P1** |
| 薄弱检测 → FSRS 聚合 | 中 — 消除 N+1 查询 + 时间感知 | 低（~15 行） | **P1** |
| jieba → pkuseg | 中 — +10 F1 | 低（换依赖） | **P2** |
| 文本分块改进 | 中 — 更好的卡片质量 | 中（~40 行） | **P2** |
| 混合搜索索引 | 低 — 改善 OOV 召回 | 中 | **P3** |

---

## 六、参考文献

### 间隔重复
1. Ye, Su & Cao. "A Stochastic Shortest Path Algorithm for Optimizing Spaced Repetition Scheduling." KDD 2022.
2. Settles & Meeder. "A Trainable Spaced Repetition Model for Language Learning." ACL 2016.
3. Cepeda, Pashler, Vul, Wixted & Rohrer. "Distributed Practice in Verbal Recall Tasks." Psychological Bulletin, 2006.
4. Cepeda, Vul, Rohrer, Wixted & Pashler. "Spacing Effects in Learning: A Temporal Ridgeline." Psychological Science, 2008.
5. Murre & Dros. "Replication and Analysis of Ebbinghaus' Forgetting Curve." PLOS ONE, 2015.
6. Averell & Heathcote. "The Form of the Forgetting Curve and the Fate of Memories." J. Mathematical Psychology, 2011.
7. Lindsey, Shroyer, Pashler & Mozer. "Improving Students' Long-Term Knowledge Retention." Psychological Science, 2014.

### 交错练习
8. Kornell & Bjork. "Learning Concepts and Categories: Is Spacing the 'Enemy of Induction'?" Psychological Science, 2008.
9. Taylor & Rohrer. "The Effects of Interleaved Practice." Applied Cognitive Psychology, 2010.
10. Birnbaum, Kornell, Bjork & Bjork. "Why Interleaving Enhances Inductive Learning." Memory & Cognition, 2013.
11. Brunmair & Richter. "Similarity Matters: A Meta-Analysis of Interleaved Learning." Psychological Bulletin, 2019.
12. Firth, Drinkwater & Sheridan. "Spacing and Interleaving Effects Require Distinct Theoretical Bases." Educational Psychology Review, 2021.

### 考试冲刺
13. Roediger & Karpicke. "Test-Enhanced Learning." Psychological Science, 2006.
14. Son & Sethi. "Metacognitive Control and Optimal Learning." Cognitive Science, 2006.
15. Rawson & Dunlosky. "Optimizing Schedules of Retrieval Practice." J. Exp. Psychology: General, 2011.
16. Dunlosky. "Strengthening the Student Toolbox." American Educator, 2013.
17. Bjork. "Memory and Metamemory Considerations in the Training of Human Beings." 1994.

### 中文搜索
18. Luo et al. "PKUSEG: A Toolkit for Multi-Domain Chinese Word Segmentation." ACL 2019 Demo.
19. Xu et al. "Advancing Multi-Criteria Chinese Word Segmentation." ACL 2023.
20. Wang et al. "Two Knives Cut Better Than One: Chinese Word Segmentation with Dual Decomposition." ACL 2014.
21. "Survey on Chinese Word Segmentation." ACM ICAIIS, 2023.

### 文本分块
22. "A Systematic Investigation of Document Chunking Strategies." arXiv 2603.06976, 2026.
23. "QChunker: Question-Aware Text Chunking." arXiv 2603.11650, 2026.
24. "Improving Question Generation with Multi-level Content Planning." EMNLP Findings, 2023.

### 知识追踪
25. Song et al. "Knowledge Tracing: A Survey." ACM Computing Surveys, 2023.
26. Corbett & Anderson. "Knowledge Tracing: Modeling the Acquisition of Procedural Knowledge." User Modeling, 1994.
27. Lalor et al. "py-irt: A Scalable Item Response Theory Library for Python." arXiv, 2022.
28. "Analyzing Students' Academic Performance Using Educational Data Mining." Computers and Education: AI, 2024.
