#!/usr/bin/env python3
"""汇总 benchmarks/agent 的 k6、Docker stats 与 recovery JSONL 结果。"""
import json
import math
from datetime import datetime
from collections import Counter, defaultdict
from pathlib import Path


def rows(path):
    return [json.loads(line) for line in path.read_text().splitlines() if line.strip()]


def percentile(values, p):
    if not values:
        return 0
    ordered = sorted(values)
    return ordered[max(0, math.ceil(p * len(ordered)) - 1)]


def esc(value):
    return str(value).replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")


def chart(path, title, labels, series, ylabel):
    width, height, left, top, plotw, ploth = 900, 420, 80, 65, 770, 290
    vals = [v for _, data in series for v in data if v is not None]
    ymax = max(vals, default=1) or 1
    ymax *= 1.12
    colors = ['#2563eb','#dc2626','#059669','#9333ea','#a16207']
    parts = [f'<svg xmlns="http://www.w3.org/2000/svg" width="{width}" height="{height}" viewBox="0 0 {width} {height}">',
             '<rect width="100%" height="100%" fill="white"/>',
             f'<text x="{width/2}" y="30" text-anchor="middle" font-family="sans-serif" font-size="20">{esc(title)}</text>']
    for i in range(5):
        y = top + ploth * i / 4
        val = ymax * (1 - i / 4)
        parts.append(f'<path d="M{left} {y:.1f}H{left+plotw}" stroke="#ddd"/><text x="{left-8}" y="{y+4:.1f}" text-anchor="end" font-family="sans-serif" font-size="11">{val:.1f}</text>')
    n = max(1, len(labels))
    for ix, (name, data) in enumerate(series):
        points = []
        for i, value in enumerate(data):
            x = left + (plotw * i / max(1, n - 1))
            y = top + ploth * (1 - (value or 0) / ymax)
            points.append(f"{x:.1f},{y:.1f}")
        if points:
            parts.append(f'<polyline fill="none" stroke="{colors[ix%len(colors)]}" stroke-width="2" points="{" ".join(points)}"/>')
            parts.append(f'<text x="{left+ix*155}" y="{height-15}" fill="{colors[ix%len(colors)]}" font-family="sans-serif" font-size="12">{esc(name)}</text>')
    for i, label in enumerate(labels):
        if len(labels) <= 12 or i % max(1, len(labels)//10) == 0:
            x = left + plotw * i / max(1, n - 1)
            parts.append(f'<text x="{x:.1f}" y="{top+ploth+18}" text-anchor="middle" font-family="sans-serif" font-size="10">{esc(label)}</text>')
    parts.extend([f'<text x="18" y="{top+ploth/2}" transform="rotate(-90 18 {top+ploth/2})" text-anchor="middle" font-family="sans-serif" font-size="12">{esc(ylabel)}</text>', '</svg>'])
    Path(path).write_text("\n".join(parts), encoding="utf-8")


root = Path('/results')
def instant(s):
    return datetime.fromisoformat(s).timestamp()

def valid(e):
    return e['business_status']=='completed' and e['answer_valid'] and not e['error']

def p(items, field, q=.95):
    values=[x[field] for x in items if x.get(field) is not None]
    return round(percentile(values,q),1) if values else None

def series(grouped,field):
    return [(g,[p(items,field) for items in data]) for g,data in grouped.items()]

def main():
    lines=['# Agent 混合负载与宕机恢复实验','','单机 Docker，每实例 2 CPU、2 GiB。A 为旧版同步，B 为新版普通同步、报告异步，C 为新版全异步。模型延迟由 Mock 控制。异步端到端计入 500 ms 轮询。','','## 负载结果','',
           '延迟单位为毫秒，取成功样本的最近秩分位数。完成速率按发压窗口内完成的业务任务计算，排空阶段单列。低样本 P99 仅供参考。','',
           '|组别|成功/提交|普通 P50 / P95 / P99|报告提交 P95 / P99|报告完成 P95|完成/分|排空期完成|峰值待领 Task|',
           '|---|---:|---:|---:|---:|---:|---:|---:|']
    metrics={}
    bursts=defaultdict(lambda:[[] for _ in range(15)])
    queues={}
    rates={}
    for marker in sorted(root.glob('*.ok')):
        name=marker.stem
        group,mode,rate=name.split('-')
        if mode not in ('steady','burst'):
            continue
        items=[e for e in rows(root/(name+'.log')) if e['event']=='business_result']
        quality=json.loads((root/(name+'.quality.json')).read_text())
        for event in items:
            if quality.get(event['run_id']) == 'degraded':
                event['answer_valid']=False
        start=min(instant(e['submitted_at']) for e in items)
        duration=600 if mode=='steady' else 150
        good=[e for e in items if valid(e)]
        short=[e for e in good if e['kind']=='ordinary']
        reports=[e for e in good if e['kind']=='report']
        submissions=[e for e in items if e['kind']=='report' and e['http_status'] in (200,202)]
        stats=rows(root/(name+'.stats.jsonl'))
        finish=[instant(e['timestamp'])-start for e in good]
        inside=sum(t<duration for t in finish)
        if mode=='burst':
            for e in short:
                bursts[group][min(14,int((instant(e['submitted_at'])-start)//10))].append(e)
        db=json.loads((root/(name+'.db.json')).read_text())
        data=dict(total=len(items),success=len(good),ordinary=len(short),reports=len(reports),
            status=Counter(e['error'] or e['business_status'] for e in items),
            degraded=sum(q=='degraded' for q in quality.values()),
            timeout=sum('超时' in e.get('failure_reason','') or e['error']=='poll_timeout' for e in items),
            accepted=sum(e['http_status']==202 for e in items),
            invalid=sum(e['business_status']=='completed' and not e['answer_valid'] for e in items),
            db_duration_ms_p95=p([{'ms':(float(end)-float(begin))*1000} for _,s,begin,end in db if s=='COMPLETED'],'ms'),
            throughput=round(inside*60/duration,2),drained=len(good)-inside,
            peak_task=max(s['task'].get('PENDING',0) for s in stats),
            peak_run=max(s['run'].get('QUEUED',0)+s['run'].get('RESUME_PENDING',0) for s in stats),
            cpu_p95=p(stats[1:],'cpu'),rss_max=round(max(s['mem_mb'] for s in stats),1),
            threads={k:max(s['threads'][k] for s in stats) for k in ('http','run','task','total')})
        for label,subset,field in [('ordinary',short,'end_to_end_ms'),('submit',submissions,'submit_ms'),('report',reports,'end_to_end_ms')]:
            for q in (50,95,99):
                data[f'{label}_{q}']=p(subset,field,q/100)
        if mode=='steady' and rate=='30':
            queues[group]=[max((s['task'].get('PENDING',0) for s in stats if i*60<=s['ts']-start<(i+1)*60),default=0) for i in range(10)]
            rates[group]=[sum(i*60<=t<(i+1)*60 for t in finish) for i in range(10)]
        metrics[name]=data
        lines.append(('|'+name+'|{success}/{total}|{ordinary_50} / {ordinary_95} / {ordinary_99}|{submit_95} / {submit_99}|{report_95}|{throughput}|{drained}|{peak_task}|').format(**data))
    lines+=['','## 普通对话 P95 相对 A 组降幅','','负数表示延迟增加。稳态三档保留默认线程配置，突发场景限制为 8 个 Tomcat 请求线程。','']
    for suffix in ['steady-5','steady-15','steady-30','burst-1','burst-2','burst-3']:
        base=metrics.get('A-'+suffix,{}).get('ordinary_95')
        if not base:
            continue
        diff=[]
        for g in 'BC':
            val=metrics.get(g+'-'+suffix,{}).get('ordinary_95')
            if val:
                diff.append(f'{g} {(1-val/base)*100:.1f}%')
        if diff:
            lines.append(f"- {suffix}　"+'，'.join(diff))
    if metrics:
        chart(root/'普通请求P95.svg','普通对话 P95 · 每分钟请求数',[5,15,30],
              [(g,[metrics[f'{g}-steady-{r}']['ordinary_95'] for r in (5,15,30)]) for g in 'ABC'
               if all(f'{g}-steady-{r}' in metrics for r in (5,15,30))],'毫秒')
        chart(root/'突发时序.svg','突发场景 · 每 10 秒普通对话 P95，30 秒时提交 8 份报告',
              list(range(0,150,10)),series(bursts,'end_to_end_ms'),'毫秒')
        chart(root/'积压与完成.svg','每分钟 30 次请求 · 分钟内峰值待领报告与业务完成数',
              list(range(1,11)),[(f'{g} 完成',v) for g,v in rates.items()]+[(f'{g} 积压',v) for g,v in queues.items() if g!='A'],'个')
        lines+=['','![稳态](普通请求P95.svg)','![突发](突发时序.svg)','![积压](积压与完成.svg)']
    (root/'metrics.json').write_text(json.dumps(metrics,indent=2,ensure_ascii=False))
    recovery=root/'recovery.jsonl'
    if recovery.exists():
        all_rows=rows(recovery)
        lines+=['','## 故障注入','','接管从容器退出至数据库或新实例模型请求首次证明重新领取，数据库每 100 ms 轮询。两个交付窗口只核对结果复用，不计入租约接管分位数。','',
                '|位置|成功/命中|未命中|接管 P95 ms|过期后调度 P95 ms|最终恢复 P95 ms|',
                '|---|---:|---:|---:|---:|---:|']
        plot=[]
        for key in ('run','task','backfill','resume'):
            subset=[r for r in all_rows if r['scenario']==key]
            hits=[r for r in subset if not r.get('missed')]
            if not hits:
                continue
            ok=[r for r in hits if r['success']]
            times=[p(hits,'takeover_ms'),p(hits,'scheduling_ms'),p(ok,'recovery_ms')]
            lines.append(f'|{key}|{len(ok)}/{len(hits)}|{len(subset)-len(hits)}|'+
                         '|'.join('—' if x is None else str(x) for x in times)+'|')
            if key in ('run','task'):
                plot.append((f'{key} 成功 {len(ok)}/{len(hits)}',sorted(r['takeover_ms']/1000 for r in hits if 'takeover_ms' in r)))
        chart(root/'恢复耗时成功率.svg','租约接管耗时 · 按耗时升序排列',list(range(1,31)),plot,'秒')
        lines+=['','![恢复](恢复耗时成功率.svg)']
    (root/'实验结果报告.md').write_text('\n'.join(lines)+'\n')

if __name__=='__main__':
    main()
