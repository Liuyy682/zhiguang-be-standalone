"""Generate 压测报告.md from completed *.done.json files in results/."""
from datetime import datetime, timezone
from pathlib import Path
import json
import os

os.chdir(Path(__file__).resolve().parent)
RESULTS = Path("results")

LABELS = {
    "feed": ("GET /api/v1/knowposts/feed", "匿名，80% 前 5 页 + 20% 第 6~100 页，L1+L2+DB 三级缓存"),
    "detail": ("GET /api/v1/knowposts/detail/{id}", "JWT，80% 热点 500 篇 + 20% 次热 4,500 篇"),
    "counter": ("GET /api/v1/counter/knowpost/{id}", "JWT，80/20 分布于 5,000 篇活跃帖 SDS"),
    "me": ("GET /api/v1/auth/me", "JWT，轮询 2,000 用户，RS256 验签 + DB 主键查"),
    "following": ("GET /api/v1/relation/following", "JWT，500 用户各 40 条关注，ZSet + DB 批量资料"),
    "suggest": ("GET /api/v1/search/suggest", "JWT，16 个技术前缀，ES Completion Suggester"),
    "search": ("GET /api/v1/search", "JWT，16 个关键词，IK + function_score + 高亮"),
    "like": ("POST /api/v1/action/like", "JWT，2,000×500 不重复组合，Redis Lua 位图 + Kafka"),
    "follow": ("POST /api/v1/relation/follow", "JWT，分散 2,000 用户，令牌桶 + MySQL 事务 + Outbox"),
    "mixed": ("全站核心接口综合混合", "90% 读 / 10% 写（feed 30%、detail 20%、search 15%、suggest 10%、counter 8%、following 5%、me 2%、like 7%、follow 3%）"),
}


def fmt(val, digits=1):
    return f"{val:.{digits}f}" if isinstance(val, (int, float)) else "-"


def main():
    order = ["feed", "detail", "counter", "me", "following", "suggest", "search", "like", "follow", "mixed"]
    records = {}
    for mode in order:
        p = RESULTS / f"{mode}.done.json"
        if p.exists():
            records[mode] = json.loads(p.read_text(encoding="utf-8"))

    lines = [
        "# 知光核心接口单机并发 QPS 压测报告",
        "",
        f"生成时间：{datetime.now(timezone(offset=__import__('datetime').timedelta(hours=8))).strftime('%Y-%m-%d %H:%M:%S +08:00')}",
        "",
        "## 1. 实验环境与压测口径",
        "",
        "| 项目 | 配置 |",
        "|---|---|",
        "| 项目隔离 | 独立 Docker Compose 项目 `qpsbench`（不触碰日常 `zhiguang_*` 与 `feedbench_*` 卷） |",
        "| 应用规格 | **单实例 2 CPU / 2 GiB**（`java -Xms512m -Xmx1280m -XX:+UseG1GC`） |",
        "| 日志级别 | `LOGGING_LEVEL_COM_TONGJI=WARN`（避免每请求 INFO 日志锁竞争失真） |",
        "| 数据量级 | MySQL：2,000 用户、**100,000 篇**已发布公开帖子、20,000 条关注/粉丝关系；ES：100,000 篇文档（IK 分词）；Redis：预置 5,000 个活跃帖 SDS |",
        "| 中间件配置 | MySQL 8.0（InnoDB 512M, max_connections=200, Hikari=10）、Redis 7.4（内存模式）、Kafka 3.9.2 KRaft（4 分区）、ES 8.18.1（单节点 512M 堆） |",
        "| 压测模型 | k6 `constant-arrival-rate` 开环压测 + 严格业务响应校验 + 自适应倍增与二分寻顶 |",
        "| 稳态 SLA 判定 | **错误率 0%**（HTTP 失败=0 且业务校验失败=0）、**漏发=0**、达成 RPS ≥ 98% 目标；严格档 **P99 < 100ms**，宽松档 **P99 < 200ms** |",
        "",
        "## 2. 单接口单机并发 QPS 汇总（稳态确认）",
        "",
        "| 接口 | 严格档 QPS (P99<100ms) | 严格档实测 RPS | P50 / P95 / P99 (ms) | 应用 CPU 均值/峰值 | 宽松档 QPS (P99<200ms) | Kafka 消费 Lag | 场景说明 |",
        "|---|---:|---:|---:|---:|---:|---:|---|",
    ]

    for mode in order[:-1]:
        rec = records.get(mode)
        label, desc = LABELS[mode]
        if not rec:
            lines.append(f"| `{label}` | 未测 | - | - | - | - | - | {desc} |")
            continue
        sc = rec.get("strict_confirm")
        rc = rec.get("relaxed_confirm")
        s_qps = f"{rec['strict_max_rps']}" + ("" if (sc and sc.get("confirmed_ok")) else " (待复核)") if rec["strict_max_rps"] > 0 else "0"
        if sc:
            s_rps = fmt(sc["achieved_rps"], 1)
            lat = sc["latency_ms"]
            lat_s = f"{fmt(lat['p50'])} / {fmt(lat['p95'])} / {fmt(lat['p99'])}"
            st = sc.get("app_stats", {})
            cpu_s = f"{fmt(st.get('cpu_avg_pct'))}% / {fmt(st.get('cpu_max_pct'))}%"
            lag = sc.get("kafka_lag", {})
            lag_s = str(lag.get("total_lag")) if lag else "-"
        else:
            s_rps, lat_s, cpu_s, lag_s = "-", "-", "-", "-"
        r_qps = str(rec["relaxed_max_rps"]) if rec["relaxed_max_rps"] > rec["strict_max_rps"] else f"{s_qps}（同严格档）"
        if rc and not rc.get("confirmed_ok"):
            r_qps = f"{rec['relaxed_max_rps']} (待复核)"
        lines.append(f"| `{label}` | **{s_qps}** | {s_rps} | {lat_s} | {cpu_s} | {r_qps} | {lag_s} | {desc} |")

    lines.extend(["", "## 3. 全站核心接口综合混合压测（120s 稳态）", ""])
    mix = records.get("mixed")
    if mix and mix.get("strict_confirm"):
        sc = mix["strict_confirm"]
        lat = sc["latency_ms"]
        st = sc.get("app_stats", {})
        lag = sc.get("kafka_lag", {})
        lines.extend([
            f"- **严格档最大稳态 QPS (P99 < 100ms)**：**{mix['strict_max_rps']} RPS**（实测达成 {fmt(sc['achieved_rps'])} RPS，持续 {fmt(sc['actual_duration_s'])}s，错误率 0%，漏发 {sc['dropped_iterations']}，稳态确认 `{'通过' if sc.get('confirmed_ok') else '未通过'}`）",
            f"- **宽松档最大稳态 QPS (P99 < 200ms)**：**{mix['relaxed_max_rps']} RPS**",
            f"- **整体延迟**：P50 = {fmt(lat['p50'])} ms，P95 = {fmt(lat['p95'])} ms，P99 = {fmt(lat['p99'])} ms，Max = {fmt(lat['max'])} ms",
            f"- **应用容器资源**：CPU 均值 {fmt(st.get('cpu_avg_pct'))}% / 峰值 {fmt(st.get('cpu_max_pct'))}%，内存 {st.get('mem_last', '-')}",
            f"- **Kafka `counter-agg` 消费组收尾 Lag**：{lag.get('total_lag', '-')}",
            "",
            "### 混合流量各子接口延迟拆分",
            "",
            "| 子接口 | 实测 RPS | 成功数 | 失败数 | P50 (ms) | P95 (ms) | P99 (ms) | Max (ms) |",
            "|---|---:|---:|---:|---:|---:|---:|---:|",
        ])
        for ep, info in sc.get("endpoints", {}).items():
            lines.append(
                f"| `{ep}` | {fmt(info['rps'])} | {info['ok']} | {info['fail']} | "
                f"{fmt(info['p50'])} | {fmt(info['p95'])} | {fmt(info['p99'])} | {fmt(info['max'])} |"
            )
    else:
        lines.append("尚未产生混合压测结果。")

    lines.extend(["", "## 4. 各接口阶梯寻顶明细", ""])
    for mode in order:
        rec = records.get(mode)
        if not rec:
            continue
        lines.extend([
            f"### {mode}（`{LABELS[mode][0]}`）",
            "",
            "| 目标 RPS | 达成 RPS | P50 (ms) | P95 (ms) | P99 (ms) | Max (ms) | 漏发 | HTTP/业务失败 | <100ms | <200ms |",
            "|---:|---:|---:|---:|---:|---:|---:|---:|:---:|:---:|",
        ])
        for t in rec["trials"]:
            lines.append(
                f"| {t['target_rate']} | {fmt(t['achieved_rps'])} | {fmt(t['p50'])} | {fmt(t['p95'])} | {fmt(t['p99'])} | {fmt(t['max'])} | "
                f"{t['dropped']} | {t['http_fail']}/{t['biz_fail']} | {'PASS' if t['strict_ok'] else 'FAIL'} | {'PASS' if t['relaxed_ok'] else 'FAIL'} |"
            )
        lines.append("")

    lines.extend([
        "## 5. 口径与范围说明",
        "",
        "- **未纳入本套高频 QPS 的接口**：AI 摘要、RAG 问答、Agent、对象存储直传、注册/登录验证码（受外部大模型/OSS/短信依赖或 BCrypt 刻意慢哈希约束，不适合作为常规在线 API 单机吞吐口径）。",
        "- **Canal 异步链路**：本实验设置 `CANAL_ENABLED=false`，`POST /api/v1/relation/follow` 测得的是同步事务写入 `following` + `outbox` 的真实入口 QPS；`POST /api/v1/action/like` 则是完整经过 **Redis Lua 位图 → Kafka `counter-events` → `CounterAggregationConsumer` → Redis SDS** 端到端异步链路并校验消费 Lag。",
        "- **日志配置**：生产外环境关闭了 `com.tongji` 的逐请求 `INFO` 日志（设为 `WARN`），与真实线上日志级别保持一致。",
        "",
    ])

    report = Path("压测报告.md")
    report.write_text("\n".join(lines), encoding="utf-8")
    print(f"Wrote {report.resolve()}")


if __name__ == "__main__":
    main()
