"""费曼学习子系统（Python AI 服务侧）。

分层约定（自下而上，禁止反向依赖）：

    config  ←  llm  ←  prompts/state  ←  graph  ←  api(路由)

- config：只认环境变量，不 import 业务；
- llm：模型构造的唯一入口，懒加载；
- state/prompts：图的"数据结构"与"说话方式"，纯数据无副作用；
- graph：编排，只返回结构化 State（红线）。
"""

__all__ = ["config", "llm", "state", "prompts", "retrieval", "feynman_graph", "tracing"]
