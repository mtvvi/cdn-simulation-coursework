"""Verify the simulation outputs, calculate paired confidence intervals, and create the report's figures."""
import csv
import json
import math
from collections import defaultdict
from pathlib import Path
from statistics import mean, stdev, median

import matplotlib
matplotlib.use('Agg')
import matplotlib.pyplot as plt
from matplotlib.ticker import FuncFormatter, FixedLocator
import numpy as np

ROOT = Path(__file__).resolve().parents[1]
DATA = ROOT / 'data'
FIGURES = ROOT / 'figures'
DIRECT, CDN = '#9b470f', '#16628d'
INK, MUTED, GRID = '#182a3a', '#506577', '#dce4ea'
# Quantile t(0.975, 19) for the twenty predeclared paired repetitions.
CRITICAL_T = 2.093024054
REPS = 20

plt.rcParams.update({
    'font.family': 'DejaVu Sans', 'font.size': 10, 'axes.titlesize': 11,
    'axes.labelsize': 10, 'axes.titleweight': 'bold', 'text.color': INK,
    'axes.labelcolor': INK, 'xtick.color': MUTED, 'ytick.color': MUTED,
    'axes.edgecolor': GRID, 'legend.frameon': False, 'grid.color': GRID,
    'axes.spines.top': False, 'axes.spines.right': False, 'axes.axisbelow': True,
    'savefig.dpi': 200, 'figure.facecolor': 'white',
})


def read(name, text_keys):
    with (DATA / name).open(newline='', encoding='utf-8') as f:
        return [{k: v if k in text_keys else float(v) if v else math.nan for k, v in row.items()}
                for row in csv.DictReader(f)]


def write(name, rows):
    with (DATA / name).open('w', newline='', encoding='utf-8') as f:
        writer = csv.DictWriter(f, fieldnames=list(rows[0]))
        writer.writeheader()
        writer.writerows(rows)


def ratio(num, den):
    return num / den if den else math.nan


def save(fig, name):
    fig.savefig(FIGURES / name, bbox_inches='tight', pad_inches=0.16)
    plt.close(fig)


def human_number(value, decimals=0):
    return f'{value:,.{decimals}f}'.replace(',', '\u202f').replace('.', ',')


def build_metrics():
    rows = read('runs.csv', {'scenario', 'fingerprint', 'cdn', 'burst'})
    minutes = read('minutes.csv', {'scenario'})
    groups, minute_groups, paired = defaultdict(list), defaultdict(list), []
    for r in rows:
        assert r['arrived'] == r['ok'] + r['origin_rejected'] + r['edge_rejected']
        assert r['origin_calls'] == r['origin_served'] + r['origin_rejected']
        assert 0 <= r['hits'] <= r['checks'] <= r['arrived']
        assert r['stale'] <= r['static_ok'] <= r['ok']
        assert r['origin_q_peak'] <= 500 and r['edge_q_peak'] <= 200
        assert 0 <= r['origin_util'] <= 1.00000000001 and 0 <= r['edge_util'] <= 1.00000000001
        if r['cdn'] == 'false':
            assert r['hits'] == r['checks'] == r['edge_rejected'] == 0
            assert r['origin_calls'] == r['arrived']
        if r['cache_mib'] == 0:
            assert r['hits'] == 0
        r['reject_pct'] = 100 * ratio(r['origin_rejected'] + r['edge_rejected'], r['arrived'])
        r['stale_pct'] = 100 * ratio(r['stale'], r['static_ok'])
        r['hit_pct'] = 100 * ratio(r['hits'], r['checks'])
        r['origin_calls_pct'] = 100 * ratio(r['origin_calls'], r['arrived'])
        r['origin_util_pct'] = 100 * r['origin_util']
        groups[r['scenario']].append(r)
    for v in groups.values():
        v.sort(key=lambda r: r['rep'])
        assert [r['rep'] for r in v] == list(range(1, REPS+1))
        assert len({r['seed'] for r in v}) == REPS
    for m in minutes:
        minute_groups[m['scenario'], m['rep']].append(m)
    for key, v in minute_groups.items():
        name, rep = key
        r = groups[name][int(rep)-1]
        assert [x['minute'] for x in v] == list(range(int(r['horizon_s']//60)))
        assert sum(x['arrived'] for x in v) == r['arrived']
        assert sum(x['ok'] for x in v) == r['ok']
        assert sum(x['rejected'] for x in v) == r['origin_rejected'] + r['edge_rejected']
        assert math.isclose(sum(x['origin_q_mean'] for x in v) * 60, r['origin_q_mean'] *
                            (r['horizon_s']-r['warmup_s']), rel_tol=1e-8, abs_tol=1e-8)
    paired_measures = ('mean_ms','p95_ms','origin_calls','origin_mib','reject_pct','origin_util_pct','stale_pct')
    direct_scenarios = [k.removeprefix('direct_') for k in groups if k.startswith('direct_')]
    for suffix in direct_scenarios:
        arr = list(zip(groups['direct_'+suffix], groups['cdn_'+suffix]))
        assert all(b['fingerprint']==c['fingerprint'] and b['arrived']==c['arrived'] for b,c in arr)
        for key in paired_measures:
            diffs = [c[key]-b[key] for b,c in arr]
            center, width = mean(diffs), CRITICAL_T * stdev(diffs) / math.sqrt(REPS)
            paired.append({'case':suffix,'metric':key,'n':REPS,'cdn_minus_direct':center,
                           'ci95_low':center-width,'ci95_high':center+width})
    for key, v in groups.items():
        if key.startswith('cdn_cache'):
            assert all(a['fingerprint'] == b['fingerprint'] for a,b in zip(v, groups['cdn_30']))
    totals = ['arrived','ok','origin_calls','origin_mib','mean_ms','p95_ms','p95_a_ms','p95_b_ms','p95_c_ms',
              'reject_pct','stale_pct','hit_pct','origin_calls_pct','origin_util_pct','origin_q_mean',
              'origin_q_peak','edge_q_peak','hit_mean_ms','miss_mean_ms']
    summary = {}
    for key,v in groups.items():
        agg = {'scenario':key,'n':len(v)}
        for metric in totals:
            values = [r[metric] for r in v if math.isfinite(r[metric])]
            agg[metric] = mean(values) if values else None
        summary[key]=agg
    write('summary.csv',list(summary.values()))
    write('paired.csv',paired)
    checks = {'scenario_count':len(groups),'runs':len(rows),'repetitions':REPS,
              'paired_scenarios':len(direct_scenarios),'minute_rows':len(minutes),
              'sample_requests_over_all_runs':int(sum(r['arrived'] for r in rows)),
              'checks':['conservation of all request outcomes','origin calls = served + rejected',
                        'cache and queue limits','identical request trace for matched scenarios',
                        'minute totals and integrated queue consistency']}
    (DATA/'checks.json').write_text(json.dumps(checks,indent=2)+'\n',encoding='utf-8')
    return summary, minutes, paired


def two_bars(ax, labels, direct, cdn, unit, decimals=0):
    x = np.arange(len(labels))
    for offset, values, color, name in ((-.18,direct,DIRECT,'Без CDN'),(.18,cdn,CDN,'С CDN')):
        bars = ax.bar(x+offset, values, width=.33, color=color, label=name)
        ax.bar_label(bars, [human_number(v,decimals) for v in values], padding=3, fontsize=9)
    ax.set_xticks(x, labels)
    ax.set_ylabel(unit)
    ax.set_ylim(0, max(direct+cdn)*1.25)
    ax.grid(axis='y')


def baseline(g):
    b,c = g['direct_30'],g['cdn_30']
    fig,ax = plt.subplots(1,2,figsize=(8.6,3.05),layout='constrained')
    two_bars(ax[0],['Среднее','p95'],[b['mean_ms'],b['p95_ms']],[c['mean_ms'],c['p95_ms']],'Миллисекунды',1)
    two_bars(ax[1],['Обращения к origin'],[b['origin_calls']/1000],[c['origin_calls']/1000],'Тысяч запросов за час',1)
    ax[0].set_title('Задержка успешных ответов',loc='left')
    ax[1].set_title('Нагрузка исходного сервера',loc='left')
    fig.legend(*ax[0].get_legend_handles_labels(),loc='outside lower center',ncols=2)
    save(fig,'baseline.png')
    fig,ax=plt.subplots(figsize=(7.8,2.7),layout='constrained')
    keys=['p95_a_ms','p95_b_ms','p95_c_ms']
    two_bars(ax,['A','B','C'],[b[k] for k in keys],[c[k] for k in keys],'p95, мс',1)
    ax.set_xlabel('Регион')
    fig.legend(*ax.get_legend_handles_labels(),loc='outside lower center',ncols=2)
    save(fig,'regions.png')


def load(g):
    rates=np.array([10,30,60,120])
    fig,ax=plt.subplots(1,3,figsize=(9.0,2.9),layout='constrained')
    for axis,met,label in zip(ax,['p95_ms','reject_pct','origin_util_pct'],
                              ['p95, мс (лог. шкала)','Отказы, %','Загрузка origin, %']):
        for p,col,txt,m in [('direct',DIRECT,'Без CDN','s'),('cdn',CDN,'С CDN','o')]:
            axis.plot(rates,[g[f'{p}_{i}'][met] for i in rates],color=col,marker=m,lw=2,label=txt)
        axis.set(xlabel='Запросов/с',ylabel=label,xticks=rates)
        axis.grid(axis='y')
    ax[0].set_yscale('log')
    ax[0].yaxis.set_major_locator(FixedLocator([300,1000,3000,10000]))
    ax[0].yaxis.set_major_formatter(FuncFormatter(lambda x, _:human_number(x)))
    ax[1].axhline(1,color=MUTED,linestyle='--',linewidth=.9)
    ax[1].annotate('Порог 1%',(15,1),xytext=(0,5),textcoords='offset points',color=MUTED,fontsize=8)
    ax[2].set_ylim(-3,107)
    fig.legend(*ax[0].get_legend_handles_labels(),loc='outside lower center',ncols=2)
    save(fig,'load.png')


def timeline(minutes):
    groups=defaultdict(list)
    for row in minutes:
        groups[row['scenario'],int(row['minute'])].append(row)
    fig,ax=plt.subplots(2,1,figsize=(8.55,4.0),sharex=True,layout='constrained')
    xx=np.arange(34,56)+0.5
    for case,color,label in [('direct_burst',DIRECT,'Без CDN'),('cdn_burst',CDN,'С CDN')]:
        for i,k in enumerate(['origin_q_mean','rejected']):
            yy=[]
            for minute in xx.astype(int):
                rr=groups[case,minute]
                vals=[r[k] if i==0 else 100*r[k]/r['arrived'] for r in rr]
                yy.append(mean(vals))
            ax[i].plot(xx,yy,color=color,label=label,lw=2)
    for a,title in zip(ax,['Средняя очередь origin, запросов','Отказы за минуту, %']):
        a.axvspan(40,45,color='#e7e0d5',zorder=0)
        a.set_ylabel(title)
        a.grid(axis='y')
    ax[0].text(42.5,ax[0].get_ylim()[1]*.83,'Всплеск',ha='center',color=MUTED,weight='bold')
    ax[-1].set_xlabel('Минуты модельного времени')
    fig.legend(*ax[0].get_legend_handles_labels(),loc='outside lower center',ncols=2)
    save(fig,'burst.png')
    fig,ax=plt.subplots(figsize=(7.8,2.75),layout='constrained')
    for case,color,label in [('direct_cold',DIRECT,'Без CDN'),('cdn_cold',CDN,'С CDN')]:
        yy=[mean(r['mean_ms'] for r in groups[case,m]) for m in range(10)]
        ax.plot(np.arange(1,11),yy,color=color,marker='o',label=label,lw=2)
    ax.set(xlabel='Минута с момента запуска',ylabel='Среднее время ответа, мс',xticks=np.arange(1,11))
    ax.grid(axis='y')
    fig.legend(loc='outside lower center',ncols=2)
    save(fig,'cold.png')


def configuration(g):
    fig,ax=plt.subplots(1,3,figsize=(8.8,3.0),layout='constrained')
    for axis,(key,title,cmap) in zip(ax,[('hit_pct','Попадания, %','Blues'),
                                        ('stale_pct','Устаревшие, %','Oranges'),('p95_ms','p95, мс','Blues')]):
        matrix=np.array([[g['cdn_30' if c==100 and t==60 else f'cdn_cache{c}_ttl{t}'][key]
                          for t in (10,60,300)] for c in (20,100,300)])
        axis.imshow(matrix,cmap=cmap,aspect='auto',alpha=.83,interpolation='nearest')
        for (i,j),v in np.ndenumerate(matrix):
            close=(v-matrix.min())/(matrix.max()-matrix.min())>.7
            axis.text(j,i,human_number(v,1),va='center',ha='center',
                      color='white' if close else INK,weight='bold')
            if key=='stale_pct' and v>5:
                axis.add_patch(plt.Rectangle((j-.48,i-.48),.96,.96,
                               fill=False,edgecolor='#911c24',linewidth=2))
        axis.set(title=title,xlabel='TTL, с',xticks=[0,1,2],xticklabels=[10,60,300],
                 yticks=[0,1,2],yticklabels=[20,100,300] if axis==ax[0] else [])
    ax[0].set_ylabel('Кэш узла, МиБ')
    save(fig,'cache.png')


if __name__ == '__main__':
    from argparse import ArgumentParser

    parser = ArgumentParser(description=__doc__)
    parser.add_argument('--data', type=Path, default=DATA)
    parser.add_argument('--figures', type=Path, default=FIGURES)
    args = parser.parse_args()
    DATA, FIGURES = args.data, args.figures
    FIGURES.mkdir(parents=True, exist_ok=True)
    stats, minutes, paired=build_metrics()
    baseline(stats)
    load(stats)
    timeline(minutes)
    configuration(stats)
    print(f'{len(stats)} scenario summaries and {len(paired)} paired intervals written.')
