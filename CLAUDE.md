# Study Tool - CLAUDE.md (研墨 YanMo 开发约束)

## 1. 核心定位 (Core Identity)
本地深度学习管理工具，Python 3.12+，完全离线可用（LLM 调用除外）。
研墨不是一个"B2B 效率数据仪表盘"，也不是一个"笔记仓库"。它是一个专为处于高压备战状态下的**深度学习者**打造的**"私人伴读书斋"与"赛博记忆宫殿"**。

**典型用户画像**：
- 备考学子（考研、考博、考公、司法考试等）
- 技术面试备战者（算法刷题、系统设计、八股文攻坚）
- 跨领域自学者（金融、法律、医学、语言学等任意知识体系）
- 核心共性：凡是需要"深度理解 → 主动输出 → 暴露盲区 → 间隔重复"的学习场景均适用。

在进行任何 UI/UX 设计、后端 API 开发或 LLM Prompt 编写时，**绝对禁止**使用常见 To-B 软件的"全景平铺 (Bento Box)"、"无限画板"或"高频弹窗干扰"设计。必须克制、留白，以"抚慰情绪"、"破除阻抗"和"强迫输出"为最高准则。

## 2. 跨学科方法论约束 (Interdisciplinary Methodologies)

### A. 费曼技巧的对抗式变体 (Adversarial Feynman & Socratic Prompting)
- **交互约束**：在【论道】模式下，LLM 扮演的不是"解答者"，而是"挑刺的苏格拉底/非专业旁听者"。
- **后端 LLM 约束**：禁止 AI 直接输出长篇大论或公式推导。AI 的回复必须是简短的反问、装傻、逻辑跳跃质疑（例："如果条件变了，还成立吗？"），逼迫用户用大白话填补思维盲区。最终聊天记录即作为 FSRS 卡片的背面。
- **LLM 接入方式**：不使用本地模型，调用远程 LLM API（国内: DeepSeek/Qwen/Kimi；国外: OpenAI/Claude）。后端通过 config/.env 配置 `LLM_API_URL` 和 `LLM_API_KEY`。

### B. 记忆宫殿与古典园林空间布局 (Method of Loci & Classical Garden Spatial Design)
- **交互约束**：放弃扁平跳转。系统隐喻为一座书斋："案头（中，当前唯一任务）"、"书阁（下，隐匿的 PDF 库）"、"印迹（右，学情回顾）"。切换页面是"推门"、"展卷"、"抽屉拉开"的空间位移（Translate 动画），让组件随"步"才显"景"。

### C. 波利亚解题法 (Polya's Problem Solving)
- **交互约束**：在【剥茧】模式下，强行提供思维脚手架：
  1. 【理解局】：已知什么？欲证什么？
  2. 【寻桥局】：已知与未知之间，能联想什么过往定理或母题？
  3. 【陷阱防线】：出题者/面试官设的死局在哪？必须跨越什么坎？

### D. 心流理论与阻抗消解 (Flow State & Anxiety Management)
- **交互约束**：
  - **开局阻抗 (破冰/入定)**：用"心流起子（Flow Starter）"展示哲思缓冲焦虑。
  - **沉浸期 (结绳计时)**：学习时屏蔽干扰通知，只展示香篆计时。
  - **凯旋期 (今日结课)**：完成后不可显示冷冰冰的"0 个待办"，必须切换呈现"温故已毕，宜修身"的正向情绪安抚体验。

### E. FSRS & 主动召回 (Active Recall Spaced Repetition)
- **交互约束**：阅读区的"糊名"动作模拟古卷的"贴黄"遮盖。通过制造阅读障碍（Occlusion）逼迫大脑进行"主动提取"。

## 3. 交互与 UI/UX 铁律 (UI/UX Engineering Rules)
1. **渐进式披露 (Progressive Disclosure)**：屏幕中央永远只有**当前最紧要的唯一核心任务**。重度数据只在使用快捷键指令 (`Cmd+K`) 或划过边缘时才由浅入深浮现。
2. **物理避让与光晕反馈 (Spatial Dodging & Aura Feedback)**：不允许弹出菜单无脑盖住工作区。必须监听容器边界（`getBoundingClientRect`），出现溢出时 DOM 必须像有物理体积一样智能弹开或反向生长。
3. **极简暗喻视效 (Zen/Ink Wash Typography)**：主色调限制在：`纸 (Paper)`、`墨 (Ink)`、`朱批 (Seal/Red)`、`青玉 (Jade)` 四套体系内。利用 Opacity 和极细边框传达层级，摒弃高彩度底色和厚重投影。

## 4. 后端架构与技术栈约束 (Architecture Rules)

### 架构约束 & 禁止事项
- **保持 `SQLite + FTS5` 的离线单体架构，禁止过度微服务化。**
- 数据库操作只在 `core/db.py`。
- 新学科 = 新 TOML 文件，不是新 Python 类。
- UI 层不包含业务逻辑。
- **不用 ORM**（直接 sqlite3，保持简单）。
- **不用 async**（除非 IO 密集型必须）。
- **不创建抽象基类**（使用 Protocol）。
- 核心功能保持离线可用；LLM 对话为可选增强功能，断网时降级为本地 Mock。

### 依赖方向（严格单向）
- ui → planner/tracker/cards/search → scheduler → core/models
- plugins → scheduler（注入，不继承）

### 技术栈
- PDF: pymupdf
- OCR: pytesseract (paddleocr备选)
- 搜索: sqlite3 FTS5
- 卡片: genanki
- SRS: py-fsrs
- LLM: 远程 API 调用（DeepSeek/Qwen/OpenAI/Claude，通过 config 配置）
- UI: FastAPI + HTMX

## 5. MVP开发范围 (MVP Scope)
1. PDF导入 + 全文检索
2. 错题/薄弱点手动记录 + 章节统计
3. 基于 FSRS 的每日复习调度
- (注意: FSRS 复习调度逻辑永远处于核心优先级，前端所有【论道】、【剥茧】的最终产物卡片，必须无缝流入 `core.db` 中的 `cards` 体系，闭环流转。)