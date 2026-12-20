#!/usr/bin/env python3
"""汇总 Feed 压测标记文件，输出中文报告与 SVG 图表。"""

import json
import math
import statistics
import sys
from collections import defaultdict
from pathlib import Path


HOT_RATES = (50, 100, 200, 500, 1000)
MIXED_RATES = (50, 100, 200)
EXPECTED = {"hot": (HOT_RATES, 10), "mixed": (MIXED_RATES, 3)}
FIELDS = ("rate", "round", "requests", "db", "local", "redis", "p95", "p99", "rps")
COLORS = {"A": "#2563eb", "B": "#dc2626", "C": "#059669"}


def read_records(results):
    records = []
    errors = []
    for path in sorted(results.glob("*.ok")):
        try:
            row = json.loads(path.read_text(encoding="utf-8"))
            if row.get("group") not in COLORS or row.get("mode") not in EXPECTED:
                raise ValueError("group/mode 不在约定范围")
            for field in FIELDS:
                if field not in row or not isinstance(row[field], (int, float)):
                    raise ValueError(f"缺少数值字段 {field}")
            records.append(row)
        except (OSError, json.JSONDecodeError, ValueError) as exc:
            errors.append(f"{path.name}: 读取失败（{exc}）")
    return records, errors


def summarize(records):
    grouped = defaultdict(list)
    for row in records:
        grouped[(row["group"], row["mode"], row["rate"])].append(row)
    return grouped


def percentile(values, fraction):
    ordered = sorted(values)
    if not ordered:
        return 0
    pos = (len(ordered) - 1) * fraction
    low = math.floor(pos)
    high = math.ceil(pos)
    return ordered[low] + (ordered[high] - ordered[low]) * (pos - low)


def fmt(value, digits=1):
    return f"{value:.{digits}f}"


def svg_start(title, width=900, height=480):
    return [f'<svg xmlns="http://www.w3.org/2000/svg" width="{width}" height="{height}" viewBox="0 0 {width} {height}">',
            '<rect width="100%" height="100%" fill="white"/>',
            f'<text x="{width / 2}" y="30" text-anchor="middle" font-size="20" font-family="sans-serif">{title}</text>']


def draw_latency(path, grouped):
    width, height = 900, 480
    left, right, top, bottom = 70, 25, 55, 70
    values = [r[key] for (group, mode, _), rows in grouped.items() if mode == "mixed" for r in rows for key in ("p95", "p99")]
    ymax = max(values, default=1) * 1.12 or 1
    lines = svg_start("Feed 混合负载延迟（各轮中位数，毫秒）", width, height)
    plot_h, plot_w = height - top - bottom, width - left - right
    for i in range(6):
        y = top + plot_h * i / 5
        val = ymax * (5 - i) / 5
        lines.append(f'<line x1="{left}" y1="{y:.1f}" x2="{width-right}" y2="{y:.1f}" stroke="#ddd"/>')
        lines.append(f'<text x="{left-8}" y="{y+4:.1f}" text-anchor="end" font-size="11">{val:.0f}</text>')
    categories = [("mixed", rate) for rate in MIXED_RATES]
    xpos = {item: left + plot_w * (i + .5) / len(categories) for i, item in enumerate(categories)}
    for i, (mode, rate) in enumerate(categories):
        x = xpos[(mode, rate)]
        lines.append(f'<text x="{x:.1f}" y="{height-bottom+22}" text-anchor="middle" font-size="11">{rate} RPS</text>')
    for group in COLORS:
        for metric, dash in (("p95", ""), ("p99", ' stroke-dasharray="5 4"')):
            points = []
            for mode, rate in categories:
                rows = grouped.get((group, mode, rate), [])
                if rows:
                    x = xpos[(mode, rate)]
                    y = top + plot_h * (1 - statistics.median(r[metric] for r in rows) / ymax)
                    points.append(f"{x:.1f},{y:.1f}")
            if points:
                lines.append(f'<polyline points="{" ".join(points)}" fill="none" stroke="{COLORS[group]}" stroke-width="2"{dash}/>')
    visible = [g for g in COLORS if any(grouped.get((g, "mixed", r)) for r in MIXED_RATES)]
    legend = [(f"{g} p95", COLORS[g], "") for g in visible] + [(f"{g} p99", COLORS[g], ' stroke-dasharray="5 4"') for g in visible]
    for i, (label, color, dash) in enumerate(legend):
        x = left + i * 125
        lines.append(f'<line x1="{x}" y1="{height-22}" x2="{x+24}" y2="{height-22}" stroke="{color}" stroke-width="2"{dash}/>')
        lines.append(f'<text x="{x+29}" y="{height-18}" font-size="12">{label}</text>')
    lines.append("</svg>")
    path.write_text("\n".join(lines), encoding="utf-8")


def draw_sources(path, grouped):
    width, height = 900, 480
    left, right, top, bottom = 70, 25, 55, 70
    categories = HOT_RATES
    chart_values = []
    for group in COLORS:
        for rate in categories:
            rows = grouped.get((group, "hot", rate), [])
            if rows:
                chart_values.append((group, rate, statistics.mean(r["db"] for r in rows)))
    ymax = max((x[2] for x in chart_values), default=1) * 1.12 or 1
    lines = svg_start("Feed 热点负载数据库回源次数（每轮均值）", width, height)
    plot_h = height - top - bottom
    for i in range(6):
        y = top + plot_h * i / 5
        lines.append(f'<line x1="{left}" y1="{y:.1f}" x2="{width-right}" y2="{y:.1f}" stroke="#ddd"/>')
        lines.append(f'<text x="{left-8}" y="{y+4:.1f}" text-anchor="end" font-size="11">{ymax*(5-i)/5:.0f}</text>')
    bar_w = 24
    category_count = len(categories)
    group_width = (width-left-right) / category_count
    for gi, group in enumerate(COLORS):
        for ci, rate in enumerate(categories):
            match = next((x for x in chart_values if x[:2] == (group, rate)), None)
            if not match:
                continue
            xbase = left + ci * group_width + (group_width - 76) / 2 + gi * 26
            h = plot_h * match[2] / ymax
            lines.append(f'<text x="{xbase+12}" y="{top+plot_h-h-6:.1f}" font-size="12" text-anchor="middle">{match[2]:.1f}</text>')
            lines.append(f'<rect x="{xbase}" y="{top+plot_h-h:.1f}" width="{bar_w}" height="{h:.1f}" fill="{COLORS[group]}"/>')
    for ci, rate in enumerate(categories):
        x = left + (ci + .5) * group_width
        lines.append(f'<text x="{x:.1f}" y="{height-bottom+22}" text-anchor="middle" font-size="11">{rate}</text>')
    for i, (label, color) in enumerate(COLORS.items()):
        x = left + i * 110
        lines.append(f'<rect x="{x}" y="{height-27}" width="12" height="12" fill="{color}"/><text x="{x+18}" y="{height-17}" font-size="12">分组 {label}</text>')
    lines.append("</svg>")
    path.write_text("\n".join(lines), encoding="utf-8")


def main():
    results = Path(sys.argv[1]) if len(sys.argv) > 1 else Path(__file__).with_name("results")
    output = Path(sys.argv[2]) if len(sys.argv) > 2 else results
    output.mkdir(parents=True, exist_ok=True)
    records, parse_errors = read_records(results)
    grouped = summarize(records)
    failed = sorted(results.glob("*.failed"))
    lines = ["# Feed 热点页压测汇总", "", "A 无缓存，B 仅多级缓存，C 多级缓存与 Single-Flight。本报告仅汇总当前 `.ok` 标记，不代表生产容量，也不应直接作为简历性能数字。", "",
             "## 轮次完整性", "", "| 分组 | 模式 | 负载 | 已完成 | 预期 | 状态 |", "|---|---|---:|---:|---:|---|"]
    for group in COLORS:
        for mode, (rates, rounds) in EXPECTED.items():
            for rate in rates:
                count = len(grouped.get((group, mode, rate), []))
                status = "完整" if count == rounds else f"缺 {max(0, rounds-count)} 轮" if count < rounds else f"多 {count-rounds} 轮"
                lines.append(f"| {group} | {mode} | {rate} | {count} | {rounds} | {status} |")
    lines += ["", "## 指标摘要", "", "| 分组 | 模式 | 负载 | RPS 均值 | p95 中位数 ms | p99 中位数 ms | DB/本地/Redis 请求均值 | 每千次回源 | 命中率 |", "|---|---|---:|---:|---:|---:|---:|---:|---:|"]
    for group in COLORS:
        for mode, (rates, _) in EXPECTED.items():
            for rate in rates:
                rows = grouped.get((group, mode, rate), [])
                if not rows:
                    continue
                means = [statistics.mean(r[key] for r in rows) for key in ("db", "local", "redis")]
                lines.append(f"| {group} | {mode} | {rate} | {fmt(statistics.mean(r['rps'] for r in rows))} | {fmt(statistics.median(r['p95'] for r in rows))} | {fmt(statistics.median(r['p99'] for r in rows))} | {fmt(means[0])}/{fmt(means[1])}/{fmt(means[2])} | {fmt(1000*means[0]/sum(means))} | {fmt(100*(1-means[0]/sum(means)))}% |")
    lines += ["", "## B-C 热点回源降幅", "", "按各热点负载下每轮 `db` 均值计算：降幅 = (B - C) / B。B 为 0 或缺少任一侧数据时标记为不可计算。", "", "| 热点负载 | B 回源均值 | C 回源均值 | C 相对 B 降幅 |", "|---:|---:|---:|---:|"]
    for rate in HOT_RATES:
        b = grouped.get(("B", "hot", rate), [])
        c = grouped.get(("C", "hot", rate), [])
        if len(b) == len(c) == 10 and statistics.mean(r["db"] for r in b) != 0:
            bmean = statistics.mean(r["db"] for r in b)
            cmean = statistics.mean(r["db"] for r in c)
            reduction = (bmean - cmean) / bmean * 100
            lines.append(f"| {rate} | {fmt(bmean)} | {fmt(cmean)} | {fmt(reduction)}% |")
        else:
            lines.append(f"| {rate} | - | - | 不可计算（数据缺失或 B 均值为 0） |")
    lines += ["", "## 无缓存混合负载采样", "", "仅统计正式阶段。漏发按目标次数减实际发出计算。预热或正式阶段过载的轮次不参与延迟对照。", "",
              "| 目标 RPS | 样本轮数 | 目标请求 | 发出 | 校验通过 | 请求失败 | 漏发 |", "|---|---|---|---|---|---|---|"]
    for rate in MIXED_RATES:
        files = sorted(results.glob(f"A-mixed-{rate}-*-[0-9]*.jsonl"))
        files = [p for p in files if not p.stem.endswith("-warm")]
        sent = valid = 0
        for path in files:
            with path.open() as stream:
                for row in map(json.loads, stream):
                    if row["event"] == "feed_request":
                        sent += 1
                        valid += row["valid"]
        target = rate * 180 * len(files)
        if files:
            lines.append(f"| {rate} | {len(files)} | {target} | {sent} | {valid} | {sent-valid} | {target-sent} |")
    lines += ["", "## 错误轮次", ""]
    if failed:
        for path in failed:
            try:
                detail = path.read_text(encoding="utf-8").strip().replace("\n", "；")
            except OSError as exc:
                detail = f"无法读取提示（{exc}）"
            lines.append(f"- `{path.name}`：{detail or '存在失败标记，文件无详情'}")
    else:
        lines.append("未发现 `results/*.failed` 文件。")
    if parse_errors:
        lines += ["", "解析问题："] + [f"- {error}" for error in parse_errors]
    lines += ["", "## 图表", "", "- [热点回源次数](热点回源次数.svg)", "- [混合延迟](混合延迟.svg)", ""]
    (output / "压测报告.md").write_text("\n".join(lines), encoding="utf-8")
    draw_sources(output / "热点回源次数.svg", grouped)
    draw_latency(output / "混合延迟.svg", grouped)


if __name__ == "__main__":
    main()
