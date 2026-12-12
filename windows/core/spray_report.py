"""Generate the same bounded, filename-free analysis for local reports and the Agent."""
import base64
from html import escape
import cv2
from .spray import scan

CELLS = ('左上','上中','右上','左中','中心','右中','左下','下中','右下')


def inspect_photo(image, cut, area):
    base = scan(image,cut,area)
    trials = []
    for t in sorted({max(1,cut-5),cut,min(100,cut+5)}):
        s = base if t == cut else scan(base.image,t,area)
        n,cover,*_ = s.summary()
        trials.append((t,n,float(cover)))
    return base,trials


def describe(s, trials, scale=0, reference=None, demo=False, excluded=0):
    n,cover,qs,cv,cells = s.summary(scale)
    h,w = s.image.shape[:2]
    area = int(s.leaf.sum())
    valid = [(i,v) for i,v in enumerate(cells) if v is not None]
    unit = 'mm' if scale else 'px'
    lines = [
        f'{"合成示例" if demo else "导入照片"} · {w}×{h} px，叶区 {area} px²（占图像 {100*area/(w*h):.1f}%）。亮度差 {s.threshold}，最小面积 {s.minimum} px²，手动排除 {excluded} 处。',
        f'保留候选 {n} 处，投影覆盖 {cover:.3f}%，每万叶区像素 {n*10000/area:.2f} 处。',
    ]
    if scale:
        lines.append(f'按输入标尺 {scale:g} px/mm，叶区投影面积 {area/scale**2:.3f} mm²，密度 {n*scale**2/area:.3f} 处/mm²。')
    else:
        lines.append('未标定，仅报告像素尺寸。')
    if qs:
        ds = [d[3]/(scale or 1) for d in s.drops]
        lines.append('投影等效直径 P10 / P50 / P90 为 '+' / '.join(f'{q:.3f}' for q in qs)+
                     f' {unit}，均值 {sum(ds)/n:.3f} {unit}，范围 {min(ds):.3f}–{max(ds):.3f} {unit}。')
    else:
        lines.append('未检出候选不表示叶面无液滴。请检查光照、阈值和分辨率。')
    lines.append('九格覆盖率（从左至右、从上至下）\n'+'\n'.join(
        '   '.join('—' if v is None else f'{v:.2f}%' for v in cells[j:j+3]) for j in (0,3,6)))
    if cv is not None:
        lo,hi = min(valid,key=lambda p:p[1]),max(valid,key=lambda p:p[1])
        lines.append(f'有效格 {len(valid)}/9，格间 CV {cv:.2f}%。'+
            (f'最高为{CELLS[hi[0]]} {hi[1]:.2f}%，最低为{CELLS[lo[0]]} {lo[1]:.2f}%。请检查高值区反光和低值区漏检。'
             if hi[1]>lo[1] else '各有效格覆盖率相同。'))
    else:
        lines.append('有效格不足或平均覆盖为零，无法判断均匀性。')
    spread = max(c for _,_,c in trials)-min(c for _,_,c in trials)
    lines.append('亮度差敏感性（自动检测，未扣手动排除）\n'+'；'.join(
        f'阈值 {t} 得 {m} 处、{c:.3f}%' for t,m,c in trials)+f'。覆盖率极差 {spread:.3f} 个百分点。')
    if reference:
        old_n,old_cov,old_cut,old_area,old_scale,old_shape,old_demo = reference
        if (s.threshold,s.minimum,scale,(w,h),demo)==(old_cut,old_area,old_scale,old_shape,old_demo):
            lines.append(f'相对对照（{old_n} 处、{old_cov:.3f}%），数量变化 {n-old_n:+d} 处，覆盖变化 {cover-old_cov:+.3f} 个百分点。仅在同一视野与光照下比较。')
        else:
            lines.append('对照来源类型、分辨率、标尺或检测参数不一致，暂不比较。')
    lines.append('以上为绿色叶区亮斑投影估算。请核对背景叶片、反光、叶脉、水印及重叠。无法据此确定接触角、滞留量、药效或配方优劣。')
    return '\n\n'.join(lines)


def report_html(s, report):
    image = base64.b64encode(cv2.imencode('.png',s.overlay())[1]).decode('ascii')
    return ('<!doctype html><html lang="zh"><meta charset="utf-8"><meta name="viewport" content="width=device-width">'
            '<title>LeafDrop AI 雾滴分析</title><style>body{font:17px/1.6 sans-serif;color:#153f37;'
            'max-width:850px;margin:auto;padding:24px}img{max-width:100%}article{white-space:pre-wrap}</style>'
            '<h1>LeafDrop AI · 叶面雾滴分析</h1><img alt="候选编号图" src="data:image/png;base64,'+
            image+'"><article>'+escape(report)+'</article></html>')
