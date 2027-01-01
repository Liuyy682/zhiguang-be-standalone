# 知光（ZhiGuang）— 知识获取与分享社区后端

![Java 21](https://img.shields.io/badge/Java-21%20LTS-orange?logo=openjdk&logoColor=white)
![Spring Boot 3.2.4](https://img.shields.io/badge/Spring%20Boot-3.2.4-6DB33F?logo=springboot&logoColor=white)
![Spring AI 1.0.3](https://img.shields.io/badge/Spring%20AI-1.0.3-6DB33F?logo=spring&logoColor=white)
![MySQL 8.0](https://img.shields.io/badge/MySQL-8.0-4479A1?logo=mysql&logoColor=white)
![Redis](https://img.shields.io/badge/Redis-7+-DC382D?logo=redis&logoColor=white)
![Kafka](https://img.shields.io/badge/Kafka-Event%20Driven-231F20?logo=apachekafka&logoColor=white)
![Elasticsearch 8.18](https://img.shields.io/badge/Elasticsearch-8.18.1-005571?logo=elasticsearch&logoColor=white)

面向高并发与高可用场景设计的知识社区平台，支持知文渐进式发布与对象存储直传、点赞/收藏与关注关系、多级缓存 Feed 流、全文检索与前缀联想、基于 RAG 的单篇知识问答，以及具备多轮会话、人工审批（HITL）与跨会话长期记忆的智能体（Agent）平台。

- **后端仓库**：[G-Pegasus/zhiguang_be](https://github.com/G-Pegasus/zhiguang_be)
- **前端仓库**：[G-Pegasus/zhiguang_fe](https://github.com/G-Pegasus/zhiguang_fe)（React 18 + TypeScript + Vite，AI 辅助开发）

---

## 系统架构

```mermaid
flowchart TB
    Client["Web / 前端客户端"] --> Gateway["Spring Security JWT 认证网关 (RS256)"]

    subgraph Modules["核心业务模块"]
        Auth["认证与用户资料 (auth / profile / user)"]
        KnowPost["知文发布与 Feed (knowpost / storage)"]
        Counter["点赞收藏与计数 (counter)"]
        Relation["关注关系与 Outbox (relation)"]
        Search["搜索与前缀联想 (search)"]
        AI["AI 摘要 & RAG 问答 (llm)"]
        Agent["Agent 智能体与长期记忆 (agent)"]
    end

    Gateway --> Auth
    Gateway --> KnowPost
    Gateway --> Counter
    Gateway --> Relation
    Gateway --> Search
    Gateway --> AI
    Gateway --> Agent

    subgraph Infra["数据与基础设施"]
        MySQL["MySQL 8.0"]
        Canal["Canal (Binlog 订阅)"]
        Cache["Redis + Caffeine 多级缓存"]
        Kafka["Kafka 异步消息"]
        ES["Elasticsearch 8.18 (全文 + 向量库)"]
        OSS["阿里云 OSS"]
        LLM["DeepSeek / DashScope"]
    end

    Auth --> MySQL
    Auth --> Cache
    KnowPost --> MySQL
    KnowPost --> Cache
    KnowPost --> OSS
    Counter --> Cache
    Counter --> Kafka
    Relation --> MySQL
    MySQL --> Canal
    Canal --> Kafka
    Kafka --> Cache
    Search --> ES
    AI --> ES
    AI --> LLM
    Agent --> MySQL
    Agent --> Cache
    Agent --> LLM
    Agent --> ES
```

### 技术栈

| 类别 | 组件与版本 |
|---|---|
| 后端核心 | Java 21 (LTS)、Spring Boot 3.2.4、Spring Security / OAuth2 Resource Server、Spring Validation、Spring Actuator |
| 数据存储与缓存 | MySQL 8.0（MyBatis 3.0.3）、Redis（Redisson 3.52.0）、Caffeine 3.1.8 |
| 消息与同步 | Apache Kafka（`spring-kafka`）、Alibaba Canal Client 1.1.8 |
| 搜索与 AI | Elasticsearch 8.18.1（Java API Client）、Spring AI 1.0.3、DeepSeek Chat、阿里云百炼 DashScope Embedding（`text-embedding-v4`） |
| 对象存储与工程化 | 阿里云 OSS SDK 3.17.3、Maven Wrapper、Docker、k6 压测与 Python 评测套件 |

---

## 核心模块与技术亮点

### 认证与安全（`auth`、`profile`、`user`）
- 基于 Spring Security 与 OAuth2 Resource Server 实现无状态 **JWT 双令牌**认证（RS256 非对称签名）。
- 采用 **15 分钟 Access Token + 7 天 Refresh Token + Redis 刷新令牌白名单**，支持即时令牌撤销与会话失效控制。
- 密码使用 BCrypt（strength 12）哈希；验证码发送内置有效期、尝试次数、发送间隔与日上限校验。

### 渐进式发布与对象存储（`knowpost`、`storage`）
- 支持草稿创建 → 后端签发 **OSS 预签名 URL** → 前端直传图片 / 视频 / Markdown → 元数据完善与发布的渐进式流程，避免大文件经由应用服务器中转。
- 接入 **DeepSeek** 一键生成文章摘要，降低创作与发布门槛。

### 高性能计数与点赞系统（`counter`）
- **紧凑计数存储**：以 Redis SDS 二进制结构存储 5 × 4 字节计数槽位，配合 Lua 脚本 [`flush-counter-field.lua`](src/main/resources/redis/flush-counter-field.lua) 实现聚合桶原子刷写，并支持采样一致性校验与自愈重建。
- **异步写与写聚合**：点赞/收藏采用**分片位图**实现高并发幂等判重，写入经 **Kafka**（`counter-events` / `counter-agg`）异步消费聚合。
- **防静默丢数设计**：读路径检测到总计数键缺失或长度异常时按位图重建；刷写脚本在总计数键缺失时直接退出、不写零值快照，避免覆盖历史位图数据（详见 [counter-atomic-flush.md](docs/counter-atomic-flush.md)）。

### 用户关系系统（`relation`）
- 采用**一主多从 + 事件驱动**模型，关注表作为事实主库，粉丝表、计数系统与列表缓存作为异步衍生的“伪从”。
- 关注变更在同一事务内写入关注表与 `outbox` 表，由 **Canal** 订阅 `zhiguang.outbox` binlog 并投递至 Kafka，异步更新下游存储与缓存。

### Feed 流多级缓存（`knowpost`、`cache`）
- 构建 **本地 Caffeine + Redis 页面缓存 + Redis 片段缓存** 三级缓存架构。
- 实现基于滑动窗口的自定义 **Hotkey 探测**，按热度档位（low / medium / high）动态延长缓存 TTL，并叠加随机抖动防雪崩。
- 引入 **Single-Flight 单飞锁** 合并同页并发回源请求，抑制热点页穿透风暴。

### 搜索与联想建议（`search`）
- 基于 **Elasticsearch 8 + IK 分词** 构建全文检索与标签过滤能力。
- 使用 `function_score` 融合 BM25 相关性与点赞等业务权重优化排序；采用 `search_after` 游标分页保证深分页稳定性。
- 通过 ES **Completion Suggester** 实现低延迟前缀联想。

### RAG 单篇知识问答（`llm`、`knowpost`）
- 实现完整的单篇知文问答链路：**索引检查 → 文档分块与单版本幂等替换 → 向量检索 → Prompt 构造 → 大模型流式生成**。
- 使用 DashScope `text-embedding-v4`（1536 维）结合 ES VectorStore（`zhiguang-ai-index`），支持预索引以降低首次提问等待时间。

### Agent 智能体与长期记忆系统（`agent`）
- **Skill 渐进式加载与原生工具调用**：内置 5 个领域 Skill（`post-understanding`、`creator-insights`、`content-discovery`、`content-creation`、`audience-analysis`），按需加载指令并动态暴露工具；采用结构化上下文协议（`ContextEnvelope` / `ContextProjector`）优化前缀缓存布局，支持上下文预算控制、历史裁剪与证据回查。
- **同步/异步执行与故障恢复**：同时提供 `/api/v1/agent/chat` 同步接口与 `/api/v1/agent/runs` 异步运行接口；基于 Checkpoint 持久化、运行/任务租约续租实现跨实例故障接管与恢复，并内置主动 Agent 运行来源与只读安全隔离底座。
- **多轮会话与 HITL 人工审批**：支持多轮会话管理、历史自动摘要压缩与权限失效防护；创作类写工具（`create_post_draft`、`update_post_metadata`）默认暂停运行并生成变更预览，经用户审批通过后才真正落库。
- **跨会话用户长期记忆**：设计受控单值/多值记忆槽位、**提取前检索 + 单次冲突裁决提取**与确定性 `SUPERSEDE` 状态机（MySQL 生成列唯一索引防并发重复），支持**受控场景隔离**、局部覆盖全局召回与模糊追问回退。

---

## 基准测试与工程验证

> 以下数据均采自仓库内独立隔离的实验环境，仅用于模块验证与架构对照，不代表生产环境容量承诺。

### 1. 核心接口单机并发 QPS 压测
详见 [benchmarks/qps/压测报告.md](benchmarks/qps/压测报告.md)。规格：**单实例 2 CPU / 2 GiB**、MySQL 10 万篇公开帖子 + ES 10 万文档、k6 `constant-arrival-rate` 开环稳态压测（错误率 0%、漏发 = 0、严格档 P99 < 100ms）：

| 接口 | 严格档 QPS | P50 / P95 / P99 (ms) | 说明 |
|---|---:|---:|---|
| `GET /api/v1/knowposts/detail/{id}` | **1400** | 1.4 / 2.6 / 8.2 | JWT，80/20 热点分布 |
| `GET /api/v1/auth/me` | **1400** | 1.0 / 1.6 / 4.0 | JWT RS256 验签 + 主键查询 |
| `GET /api/v1/relation/following` | **1400** | 1.9 / 3.1 / 6.3 | ZSet + 批量资料查询 |
| `POST /api/v1/action/like` | **1600** | 1.3 / 3.2 / 26.8 | Redis Lua 位图 + Kafka 端到端，收尾 Lag = 0 |
| `GET /api/v1/search` | **500** | 10.5 / 24.5 / 50.6 | IK 分词 + `function_score` + 高亮 |
| `GET /api/v1/knowposts/feed` | **350** | 1.9 / 4.9 / 30.9 | 匿名，L1 + L2 + DB 三级缓存 |
| `POST /api/v1/relation/follow` | **350** | 25.4 / 48.6 / 77.2 | 令牌桶 + MySQL 事务 + Outbox |

### 2. Feed 热点页缓存与 Single-Flight 对照
详见 [benchmarks/feed/压测报告.md](benchmarks/feed/压测报告.md)。在 50–1000 并发热点负载下，对比仅多级缓存（B 组）与多级缓存 + Single-Flight（C 组）：C 组单轮 DB 回源均值稳定为 **1.0 次**，相对 B 组回源降幅达 **98.0%–99.5%**。

### 3. Agent 长期记忆跨会话四组消融与盲审
详见 [docs/长期记忆评测与演进报告.md](docs/长期记忆评测与演进报告.md) 与 [benchmarks/memory/README.md](benchmarks/memory/README.md)。在 A（无记忆）/ B（候选直写）/ C（冲突裁决）/ D（冲突裁决 + 场景隔离）四组 × 30 例跨会话评测中：
- **Real `deepseek-flash`**：D 组记忆层提取、持久化、存储、最终召回均达 **100%**，`storage_forbidden` 为 `0/15`、`recall_final_forbidden` 为 `0/20`、`false_rejection` 为 `0/50`、`query_pollution` 为 `0/30`；`scene_isolation_override` 硬规则与 `deepseek-v4-pro` 盲审遵循率均为 **5/5 (100%)**。
- **离线 Mock 回归**：120/120 全有效，业务失败从 A 组 **27** 例降至 D 组 **0** 例；Agent 模块 Maven 全量回归 **42 类 430 例**全通过。

### 4. Agent 异步执行与故障接管实验
详见 [benchmarks/agent/实验说明.md](benchmarks/agent/实验说明.md)。覆盖同步 / 混合 / 全异步三组吞吐对比，以及 `run`、`task`、`backfill`、`resume` 四类容器强制终止后的租约接管与状态复用验证。

---

## 目录结构

```text
zhiguang_be/
├── src/main/java/com/tongji/
│   ├── agent/          # 智能体主循环、异步运行/租约、审批、多轮会话、长期记忆、Skill 与工具
│   ├── auth/           # JWT 双令牌、验证码、登录审计与安全配置
│   ├── cache/          # 热键探测与缓存配置
│   ├── common/         # 统一异常、Web 响应与通用工具
│   ├── config/         # 公共基础设施配置
│   ├── counter/        # Redis SDS 计数、位图点赞收藏与 Kafka 聚合消费
│   ├── knowpost/       # 知文发布、评论、Feed 流、AI 摘要与 RAG 接口
│   ├── llm/            # 大模型调用与 RAG 向量检索
│   ├── profile/        # 用户资料
│   ├── relation/       # 关注/粉丝关系、Outbox 与 Canal 监听
│   ├── search/         # Elasticsearch 全文搜索、联想建议与索引同步
│   ├── storage/        # 阿里云 OSS 预签名直传
│   └── user/           # 用户域模型与 Mapper
├── src/main/resources/
│   ├── agent/skills/   # 5 个内置 Agent Skill 定义
│   ├── mapper/         # MyBatis XML 映射文件
│   ├── redis/          # Lua 脚本（flush-counter-field.lua）
│   └── application*.yml
├── db/                 # schema.sql 全量建表与历次增量迁移脚本
├── docs/               # API 文档、设计方案与评测报告
├── benchmarks/         # qps / feed / agent / memory 独立压测与评测套件
└── Dockerfile          # 多阶段镜像构建文件
```

---

## 快速开始

### 环境要求

- **JDK**：Java 21 (LTS)
- **Maven**：3.9.x 或更高（推荐使用仓库内置 `./mvnw`）
- **基础中间件**：MySQL 8.0、Redis 7+（按需准备 Kafka、Elasticsearch 8.x + IK 分词、Canal）
- **外部服务（按需）**：阿里云 OSS、DeepSeek API Key、阿里云百炼 DashScope API Key

### 1. 初始化数据库

创建默认数据库 `zhiguang` 并导入全量表结构（已包含 `know_post_comments` 与全部 `agent_*` 表）：

```bash
mysql -u root -p -e "CREATE DATABASE IF NOT EXISTS zhiguang DEFAULT CHARACTER SET utf8mb4;"
mysql -u root -p zhiguang < db/schema.sql
```

> 存量旧数据库请按需执行 `db/` 目录下对应的增量迁移 SQL。

### 2. 准备本地配置

`application.yml` 中的数据库口令、API Key、OSS 密钥均为 `${VAR:}` 占位符，**仓库不包含任何真实凭据**。请先复制本地配置模板（已加入 `.gitignore`，并默认设置 `canal.enabled: false`）：

```bash
cp src/main/resources/application-local.yml.example src/main/resources/application-local.yml
```

按需填入以下环境变量或直接在 `application-local.yml` 中配置：

| 变量 | 说明 |
|---|---|
| `MYSQL_PASSWORD` | 本地 MySQL root 口令；库名默认 `zhiguang`，建表语句见 `db/schema.sql` |
| `REDIS_PASSWORD` | 本地 Redis 口令，未设置密码可留空 |
| `DEEPSEEK_API_KEY` | AI 摘要与 Agent 对话使用；留空仅影响相关 AI 功能 |
| `OPENAI_API_KEY` | RAG 向量检索使用（阿里云百炼 DashScope 兼容接口），同上 |
| `OSS_ACCESS_KEY_ID` / `OSS_ACCESS_KEY_SECRET` / `OSS_BUCKET` / `OSS_PUBLIC_DOMAIN` | 图片、视频与 Markdown 直传使用；留空则发布带媒体知文会失败 |

### 3. 生成 JWT RSA 密钥对

JWT 签名密钥（`src/main/resources/keys/`）不在仓库中，本地请自行生成：

```bash
mkdir -p src/main/resources/keys \
  && openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out src/main/resources/keys/private.pem \
  && openssl rsa -pubout -in src/main/resources/keys/private.pem -out src/main/resources/keys/public.pem
```

### 4. 启动服务

```bash
./mvnw spring-boot:run -Dspring-boot.run.profiles=local
```

### 5. Docker 构建与运行

仓库提供多阶段构建的 [Dockerfile](Dockerfile) 与容器配置模板 [application-docker.yml](src/main/resources/application-docker.yml)：

```bash
docker build -t zhiguang-be:local .
docker run --rm -p 8080:8080 \
  -e SPRING_PROFILES_ACTIVE=docker \
  -e MYSQL_PASSWORD=<your_mysql_password> \
  -e REDIS_PASSWORD=<your_redis_password> \
  -e DEEPSEEK_API_KEY=<your_deepseek_key> \
  -e JWT_PRIVATE_KEY=file:/run/secrets/private.pem \
  -e JWT_PUBLIC_KEY=file:/run/secrets/public.pem \
  -v /path/to/keys/private.pem:/run/secrets/private.pem:ro \
  -v /path/to/keys/public.pem:/run/secrets/public.pem:ro \
  zhiguang-be:local
```

> 生产环境请务必使用服务器独立生成的 RSA 密钥挂载覆盖，并按实际网络地址注入 MySQL、Redis、Kafka、Elasticsearch 与 OSS 配置。

### 6. 运行测试

```bash
./mvnw test
```

若需运行计数器 Lua 原子刷写的真实 Redis 集成测试，请先启动一个**独立、空闲**的测试 Redis 实例（切勿指向业务实例），详见 [docs/counter-atomic-flush.md](docs/counter-atomic-flush.md)：

```bash
mvn "-Dcounter.test.redis.port=16379" test
```

---

## 相关文档

| 分类 | 文档 |
|---|---|
| API 文档 | [API 接口总览](docs/API接口.md) · [认证与验证码](docs/API接口文档.md) · [知文模块](docs/API接口文档_knowpost.md) · [用户关系](docs/API接口文档_用户关系.md) · [计数模块](docs/API接口文档_计数.md) |
| 设计方案 | [计数系统设计方案](docs/计数系统设计方案.md) · [计数聚合桶原子刷写](docs/counter-atomic-flush.md) · [用户关系设计方案](docs/用户关系设计方案.md) |
| 压测与评测 | [核心接口单机 QPS 压测报告](benchmarks/qps/压测报告.md) · [Feed 热点页压测报告](benchmarks/feed/压测报告.md) · [Agent 异步执行实验说明](benchmarks/agent/实验说明.md) · [长期记忆评测说明](benchmarks/memory/README.md) · [长期记忆评测与演进报告](docs/长期记忆评测与演进报告.md) · [长期记忆离线重评](docs/长期记忆离线重评.md) |

---

## 界面与架构展示

### 前端页面预览

| | |
| :---: | :---: |
| <img src="https://free.picui.cn/free/2026/03/29/69c8db2c32d74.png" width="420" alt="前端页面 1" /> | <img src="https://free.picui.cn/free/2026/03/29/69c8db2ead009.png" width="420" alt="前端页面 2" /> |
| <img src="https://free.picui.cn/free/2026/03/29/69c8db2b93e32.png" width="420" alt="前端页面 3" /> | <img src="https://free.picui.cn/free/2026/03/29/69c8db2b89818.png" width="420" alt="前端页面 4" /> |
| <img src="https://free.picui.cn/free/2026/03/29/69c8db2bd181e.png" width="420" alt="前端页面 5" /> | <img src="https://free.picui.cn/free/2026/03/29/69c8db2c30a4b.png" width="420" alt="前端页面 6" /> |

### 移动端界面预览

| | | |
| :---: | :---: | :---: |
| <img src="http://zhiguangapp.oss-cn-beijing.aliyuncs.com/posts/262804640385601536/images/20251226/11a8438f.png" width="240" alt="移动端截图 1" /> | <img src="http://zhiguangapp.oss-cn-beijing.aliyuncs.com/posts/262804640385601536/images/20251226/4035ca79.png" width="240" alt="移动端截图 2" /> | <img src="http://zhiguangapp.oss-cn-beijing.aliyuncs.com/posts/262804640385601536/images/20251226/40b80f25.png" width="240" alt="移动端截图 3" /> |

<details>
<summary>展开查看历史设计文档截图</summary>

![文档 1](http://zhiguangapp.oss-cn-beijing.aliyuncs.com/posts/262804640385601536/images/20251226/43eb8fe1.png)

![文档 2](http://zhiguangapp.oss-cn-beijing.aliyuncs.com/posts/262804640385601536/images/20251226/42b24575.png)

</details>
