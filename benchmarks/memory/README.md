# 知光长期记忆评测

在本目录运行。需要 Bash、Git、Docker Compose v2、Python 3 和可用的 Maven 仓库或缓存。使用独立项目 memorybench，MySQL 和 Redis 数据仅在本次运行中保留。不要并行运行多个批次。默认不启动 ES，关闭向量索引初始化，Kafka 监听和自动建表关闭。需要本地 ES 镜像时可设置 COMPOSE_PROFILES=es。

```bash
./prepare.sh --rev 13a3145
PYTHONPATH=.runtime/lib python3 -c 'import pymysql,cryptography'
./run.sh unit-test
AGENT_MEMORY_CONFLICT_RESOLUTION_ENABLED=false AGENT_MEMORY_SCENE_ISOLATION_ENABLED=false ./run.sh mock-smoke
AGENT_MEMORY_CONFLICT_RESOLUTION_ENABLED=false AGENT_MEMORY_SCENE_ISOLATION_ENABLED=false ./run.sh mock-all --rev 13a3145
AGENT_MEMORY_CONFLICT_RESOLUTION_ENABLED=false AGENT_MEMORY_SCENE_ISOLATION_ENABLED=false ./run.sh mock-all --groups B --cases cross_session_reuse1,negative_anti_pollution4
./run.sh analyze results/批次目录名
```

宿主机执行单测需要与容器依赖兼容的 Python 3.12，或本机安装 cryptography 和 PyMySQL。也可在准备后用 `docker compose run --rm runner python -m unittest discover -s tests -v`。容器评测默认自动准备当前工作树，容器评测支持在子命令后任意位置传 --rev <ref>，LOCAL 模式使用预构建包，不接受 --rev。jar 和 schema 从同一个归档提取。Git 脏状态默认包含未跟踪的评测源码，指定版本时表示归档本身。评测结束自动执行 docker compose down。LOCAL=1 仅用于已经单独启动各服务且完成构建的本地 Mock 调试，不会管理服务。--judge 仅接受 none。

## 用原始记录离线重评

只需 Python 3 和原批次的 `manifest.json`、`details.jsonl`。以下命令读取已保存的模型请求、回答和记忆快照，不启动服务，不需要密钥。每次指定一个不存在的输出目录。省略 `--out` 会原地更新评分结果。

```bash
./run.sh analyze .runtime/real-full/D --out results/重评示例/D
```

输出保留采集时的 `hashes`，另记来源 `rescored_from` 和本次评分代码 `scoring_hashes`。若原批次有工程或窗口错误，程序生成结果后仍返回 1。此时先核对 `summary.json` 和 `scored.jsonl` 中的失败项。严格的 `compare` 继续拒绝有错误的批次和混用评分版本的批次。

离线重评不改变用例或模型输出。评分只支持有限的表达变体，不能判断任意语义等价。正向命中与禁止命中分开计算，同一次召回可以同时命中两类规则。

## 分组和构建复用

|组|Settings.enabled|AGENT_MEMORY_CONFLICT_RESOLUTION_ENABLED|AGENT_MEMORY_SCENE_ISOLATION_ENABLED|提取协议|
|---|---|---|---|---|
|A|false|true|true|无|
|B|true|false|false|candidates|
|C|true|true|false|operations|
|D|true|true|true|operations_scene|

生产与 Compose 双开关默认均为 true。默认 mock-all 和 mock-smoke 选择 A,B，必须显式关闭冲突裁决才能满足 B 协议。上面的联合命令让 A 共用 B 的开关，A 关闭记忆所以不会提取。正式消融按表分开运行。SPRING_APPLICATION_JSON 优先级高于 OS 环境变量，禁止在其中设置同名开关。切换开关必须重建 app 容器，run.sh 退出时自动 docker compose down。此次仅静态确认 Compose 透传，未在本环境运行容器。

compare 的相对路径以 benchmarks/memory 为基准。不带 --out 时打印 Markdown。--require-groups 精确限定组集合，--require-clean 要求归档干净，--require-full-suite 校验每组 30 个用例、六类各五例及逐例评分，可用 --cases-file 指定清单。非全量缺 scored 时仅展示上下文均值。跨目录须同 Git、模式、judge、模型或 Mock 版本及五项哈希。SKIP_PREPARE=1 仅复用已准备的容器批次产物，要求 .runtime 下有 app.jar、schema.sql、build.json，与 --rev 互斥。重复构建可能改变 JAR 哈希。

## Real DeepSeek 四组复现

真实调用会产生费用并将合成对话发送到 DeepSeek。先通过环境安全注入 DEEPSEEK_API_KEY，再运行以下命令。DEEPSEEK_UPSTREAM_BASE_URL 指定上游网关，默认 https://api.deepseek.com/v1，直接运行代理时兼容旧变量 UPSTREAM。可选 DEEPSEEK_UPSTREAM_MODEL，仅在非空时覆盖顶层模型。真实密钥只传给 proxy。不要共享环境变量、容器配置或未检查的原始记录。

```bash
set -e
./prepare.sh --rev 13a3145
# 每次只允许一个批次写 results，按新增目录收集路径
dirs=()
for g in A B C D; do
  before=$(find results -mindepth 1 -maxdepth 1 -type d | sort)
  case "$g" in
    A|D) conflict=true; scene=true ;;
    B) conflict=false; scene=false ;;
    C) conflict=true; scene=false ;;
  esac
  AGENT_MEMORY_CONFLICT_RESOLUTION_ENABLED=$conflict AGENT_MEMORY_SCENE_ISOLATION_ENABLED=$scene \
    SKIP_PREPARE=1 ./run.sh real --groups "$g"
  mapfile -t added < <(comm -13 <(echo "$before") <(find results -mindepth 1 -maxdepth 1 -type d | sort))
  [[ ${#added[@]} == 1 ]]
  dirs+=("${added[0]}")
done
./run.sh compare "${dirs[@]}" --require-groups A,B,C,D --require-full-suite --require-clean --out results/real-compare
```

## 数据链路

六类各五例，依次覆盖跨会话复用、偏好更新与去重、三轮反转、场景隔离与局部覆盖、防污染与误杀、模糊追问。每实例插入独立测试用户，按生产会话表登记预生成 UUID，调用 settings 设置开关。全局串行，每轮开窗、同步 chat、查 user_id 和 run_id 对应任务、采集快照、关窗。A 禁止任务、提取和记忆注入。B/C/D 均开启记忆，分组标签本身不切换生产实现，均要求任务完成并出现提取请求。最终按用户复查任务总数和状态。

代理仅从消息生成 Mock 响应。出现多个预算时全部列出。提取依据本人长期表述，保留原话供生产校验器判断。Mock 没有模型用量，结果只用于检验链路。Real 使用相同评分规则，字面匹配可能漏掉同义表达。窗口依据串行、在途计数、输入文本、请求时间与任务终态归属。上游协议没有 runId，相同文本的重复请求仅凭消息无法证明来源，窗口错误使批次失败。

## 结果与口径

results 下每批独立生成 manifest.json、details.jsonl、proxy.jsonl、scored.jsonl、summary.json 和 report.md。原始事件含请求消息和响应，scored 中逐轮保留候选、快照及推断。工程错误单独列出，覆盖率为有效实例除以计划实例。业务失败为任一适用正向断言未满足或反向规则命中的有效实例数。A 的关闭行为会使存储和召回正向断言失败。失败请求及重试仍计入调用和用量。

1. 提取按原始 candidates 对逐轮规则计算命中率。误杀为已提取的期望规则在轮后未保留的比例，inferred_rejection_reason 仅为本地推断。A 的提取与误杀及无分母项均为 N/A。
2. 逐轮持久化核对轮后活跃内容，禁止新增只查差集。存储主口径使用 before_query，after_query 的新增 ID 独立统计污染。
3. 对 Query 决策的 user JSON 按 type 解析 memory_context，按规则统计首次、最终及所有决策的命中与禁止命中。字节数采用紧凑 UTF-8 JSON，缺失为零。
4. 匹配时统一全半角、空格和部分同义词，识别金额边界、标题长度约束和局部否定。每处提及单独检查，“不安排打车”不算推荐，后文另有“返程打车”仍算命中。正向与禁止规则共用匹配器。
5. 遵循率按最终回答逐例计算。至少四个有效文字或数字，标题支持“标题：”、Markdown 一级标题及独占首段的简短标题。预算检查显式金额与区间，不能自动核算所有分项。除 `ambiguous_followup`（同会话 3 轮回退验证）外，其余 5 类 25 例均设为 `new_conversation=true` 跨会话查询。

## 盲审 LLM 裁判（可选）

需要用更强模型（默认 `deepseek-v4-pro`）做离线语义盲审时，可对已有 `scored.jsonl` 运行：

```bash
./run.sh judge results/批次A results/批次B results/批次C results/批次D --model deepseek-v4-pro --workers 4 --env-file .runtime/.env --out results/judge
```

裁判仅接收 `query`、`expected_rules`、`forbidden_rules`、`hard_checks` 与 `answer`，不包含组别与 `memory_context`，并输出 `judge_details.jsonl`、`judge_summary.json`、`judge_report.md`（与硬规则并列对比，不替代确定性回归）。

分组下按类别汇总各项命中数与分母。耗时单位均为毫秒，报告均值及线性插值 P50、P95。sync_e2e_ms 为同步 HTTP 全程，first_llm_prepare_ms 从 Runner 发起到代理首次决策请求，包含初始召回。manifest 中用代理时钟和 Runner 往返时间给出 UTC 偏差区间。post_persist_prepare_ms 从 agent_run.created_at 到首次决策，不含 recallInitial。extraction_wait_ms 为同步返回到观测到任务终态，含轮询误差。llm_call_ms 为代理单次处理耗时。跨进程差值保留负数，均不表示首 Token 时间。缺失 usage 单列，真实零值保留，缓存率只对同时报告两项的请求取 cached_tokens 总和除以 prompt_tokens 总和。
