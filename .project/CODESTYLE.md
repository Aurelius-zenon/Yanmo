# Study Tool — 代码基准 (Code Baseline Spec)

> 基于全量代码审查（49 项发现）提炼的可执行规范。
> 所有新代码必须遵守，存量代码逐步迁移。

---

## 1. 架构约束

### 1.1 依赖方向（单向，不可逆）

```
ui/app.py
  → planner / tracker / cards / search / reader
    → scheduler
      → core/models
plugins → scheduler（注入，不继承）
```

**禁止：**
- UI 层直接调用 `core.db` 的底层函数（insert/update/delete）
- 跨层反向依赖（scheduler 不可 import planner）
- 循环 import

**当前违规（待修复）：**
`ui/app.py` 直接调用 `db.list_sources()`, `db.insert_card()`, `db.list_annotations()` 等 18 处。
应通过对应模块的 service 函数中转。

### 1.2 模块职责

| 模块 | 职责 | 禁止 |
|---|---|---|
| `core/db.py` | 唯一的数据库操作入口 | 不含业务逻辑 |
| `core/models.py` | 纯数据类定义 | 不 import 其他模块 |
| `ui/app.py` | 路由 + 请求/响应转换 | 不含业务逻辑、不直接操作 DB |
| `reader/renderer.py` | PDF 渲染纯函数 | 不碰数据库 |
| `ingest/*.py` | 文件解析 + 入库 | 不碰 UI |
| `planner/` | 计划编排 | 不持有全局可变状态 |

### 1.3 全局状态

**禁止模块级可变全局变量。** 当前违规：
- `planner/planner.py:_exam_date` — 应持久化到 DB
- `scheduler/scheduler.py:_scheduler` — 可保留为惰性单例，但需加注释说明线程安全性

---

## 2. 数据库操作规范

### 2.1 连接管理

**所有读操作必须用 try/finally 保证连接关闭：**

```python
# ✗ 错误 — 异常时连接泄漏
def get_source(source_id: int) -> Source | None:
    conn = get_connection()
    row = conn.execute("SELECT ...").fetchone()
    conn.close()  # 如果上一行抛异常，这行不执行
    return Source(**dict(row)) if row else None

# ✓ 正确
def get_source(source_id: int) -> Source | None:
    conn = get_connection()
    try:
        row = conn.execute("SELECT ...").fetchone()
        return Source(**dict(row)) if row else None
    finally:
        conn.close()
```

**所有写操作必须用 `transaction()` 上下文管理器。**

### 2.2 查询规范

- 禁止 `SELECT *`，显式列出字段（防止 schema 变更导致隐式破坏）
- 所有查询必须参数化（`?` 占位符），禁止字符串拼接
- N+1 查询必须用 JOIN 替代循环查询

**当前违规：**
`tracker/tracker.py:_refresh_weak_chapters()` 对每张卡片调用 `db.get_source()`，是 N+1 问题。

### 2.3 迁移

- 新表/索引只在 `migrate()` 中用 `CREATE TABLE IF NOT EXISTS` 添加
- 不删除已有列（SQLite 不支持 DROP COLUMN < 3.35）
- FTS 重建用 `rebuild_fts_index()`，不在 migrate 中

---

## 3. 类型标注规范

### 3.1 统一风格

项目要求 Python 3.12+，统一使用新语法：

```python
# ✓ 正确
def foo(x: int | None = None) -> list[dict]:
    ...

# ✗ 禁止
from typing import Optional, List, Dict
def foo(x: Optional[int] = None) -> List[Dict]:
    ...
```

### 3.2 函数签名

- 所有公开函数的参数和返回值必须有类型标注
- 私有函数（`_` 前缀）建议标注，不强制
- 默认值类型必须与标注一致

**当前违规：**
`core/db.py:319` — `reviewed_at: datetime | None = "NOW"` 标注是 `datetime | None` 但默认值是字符串。

---

## 4. 错误处理规范

### 4.1 异常粒度

```python
# ✗ 错误 — 吞掉所有异常
except Exception as e:
    msg = f"失败：{e}"

# ✓ 正确 — 捕获具体异常
except (FileNotFoundError, ValueError) as e:
    msg = f"导入失败：{e}"
except Exception:
    logger.exception("unexpected error")
    raise
```

### 4.2 资源清理

打开文件/PDF/数据库连接后，必须用 `try/finally` 或 `with` 保证清理：

```python
# ✓ 正确
doc = fitz.open(path)
try:
    # ... 操作 ...
finally:
    doc.close()
```

### 4.3 Null 检查

从 DB 查询返回的对象，使用前必须检查 None：

```python
source = db.get_source(source_id)
if not source:
    return HTMLResponse("资料不存在", status_code=404)
```

**统一 404 响应模式，禁止返回空列表代替错误。**

---

## 5. 输入验证规范

### 5.1 UI 层验证清单

所有 POST 端点必须验证：

| 字段类型 | 验证项 |
|---|---|
| `str` | 非空、最大长度、无危险字符 |
| `int` | 范围检查（如 rating 1-4） |
| `float` | 范围检查（如坐标 0.0-1.0） |
| 文件名 | 路径遍历防护（禁止 `..`） |
| 枚举值 | 白名单校验（如 ann_type, card_type, error_type） |

### 5.2 文件上传

```python
# ✓ 正确 — 安全文件名
from pathlib import PurePosixPath
safe_name = PurePosixPath(file.filename).name  # 去掉路径分隔符
if not safe_name or safe_name.startswith('.'):
    raise ValueError("无效文件名")
dest = UPLOAD_DIR / safe_name
```

---

## 6. 命名规范

### 6.1 Python

| 元素 | 风格 | 示例 |
|---|---|---|
| 模块 | snake_case | `pdf_renderer.py` |
| 函数/方法 | snake_case | `get_word_boxes()` |
| 私有函数 | `_` 前缀 | `_cache_path()` |
| 类 | PascalCase | `Annotation` |
| 常量 | UPPER_SNAKE | `MAX_DAILY_CARDS` |
| dataclass 字段 | snake_case | `page_number` |

### 6.2 数据库

| 元素 | 风格 | 示例 |
|---|---|---|
| 表名 | 复数 snake_case | `annotations` |
| 列名 | snake_case | `source_id` |
| 索引 | `idx_{表}_{列}` | `idx_ann_source_page` |

### 6.3 前端

| 元素 | 风格 | 示例 |
|---|---|---|
| CSS class | kebab-case | `reader-toolbar` |
| JS 变量 | camelCase | `activeColor` |
| HTML id | kebab-case | `page-container` |
| data 属性 | kebab-case | `data-source-id` |

---

## 7. 魔法数字规范

**禁止裸数字出现在业务逻辑中。** 必须提取为命名常量或配置项。

```python
# ✗ 错误
if rev.stability > 10.0:
    continue
for chunk in _chunk_text(text, size=500):

# ✓ 正确
MASTERED_STABILITY_THRESHOLD = 10.0
DEFAULT_CHUNK_SIZE = 500

if rev.stability > MASTERED_STABILITY_THRESHOLD:
    continue
for chunk in _chunk_text(text, size=DEFAULT_CHUNK_SIZE):
```

**当前需提取的魔法数字：**

| 位置 | 值 | 建议常量名 |
|---|---|---|
| `planner.py:36` | `60` | `SPRINT_THRESHOLD_DAYS` |
| `planner.py:89` | `10.0` | `MASTERED_STABILITY` |
| `planner.py:128` | `2` | `MINUTES_PER_CARD` |
| `planner.py:49` | `5` | `MAX_WEAK_CHAPTERS` |
| `scheduler.py:87` | `{1:1,2:3,3:7,4:14}` | `SM2_INTERVALS` |
| `ingest/pdf.py:29` | `500` | `DEFAULT_CHUNK_SIZE` |
| `renderer.py:11` | `150` | `DEFAULT_RENDER_DPI` |

---

## 8. 测试规范

### 8.1 覆盖要求

- 每个 `core/db.py` 新增函数必须有对应测试
- 每个 service 函数（planner/tracker/scheduler）必须有单元测试
- UI 路由用 `httpx.AsyncClient` 做集成测试
- renderer 纯函数用 mock PDF 测试

### 8.2 测试命名

```python
def test_{模块}_{场景}_{预期}():
    """例：test_insert_annotation_returns_id"""
```

### 8.3 测试隔离

- 每个测试函数使用独立的内存数据库（`:memory:`）
- 不依赖文件系统状态（用 tmp_path fixture）
- 不依赖网络

---

## 9. 前端规范

### 9.1 HTMX 约定

- 所有动态更新用 HTMX，不写 fetch 调用（reader.js 是唯一例外，因为需要 SVG 操作）
- `hx-target` 指向明确的 DOM id
- partial 模板放 `templates/partials/`

### 9.2 JS 约定

- 无框架，原生 JS
- 每个页面最多一个 JS 文件
- 用 IIFE 包裹避免全局污染
- 魔法数字提取为文件顶部常量

---

## 10. 安全规范

| 风险 | 防护 |
|---|---|
| SQL 注入 | 参数化查询（已做到） |
| 路径遍历 | 文件名清洗（待修复） |
| XSS | Jinja2 自动转义（已做到），`| safe` 仅用于已清洗内容 |
| CSRF | 本地工具，风险低，暂不加 |
| 文件大小 | 上传限制（待添加） |

---

## 附录：审查问题清单（按严重度）

### CRITICAL（必须立即修复）
1. `db.py:319` — 类型标注与默认值不匹配
2. `db.py` 18 个读函数 — 连接泄漏风险（无 try/finally）
3. `ui/app.py:122` — 路径遍历风险（文件名未清洗）
4. `tracker.py:14-37` — N+1 查询 + 全表扫描

### HIGH（本迭代修复）
5. `planner.py:13` — 全局可变状态（考试日期丢失）
6. `ui/app.py` — UI 层直接操作 DB（18 处违规）
7. `ui/app.py:133` — get_source 返回值未做 null 检查
8. `renderer.py` 5 个函数 — PDF 文档未用 try/finally 关闭
9. `ingest/pdf.py` — PDF 文档未用 try/finally 关闭

### MEDIUM（下迭代修复）
10. 输入验证缺失（rating 范围、坐标范围、文件大小等）
11. 魔法数字（7 处）
12. 类型标注风格不统一（Optional vs |）
13. 异常处理粒度不足（bare Exception）

### LOW（持续改进）
14. 缺少 docstring（10 个私有函数）
15. 未使用的 import（3 处）
16. 函数内 import（1 处）
