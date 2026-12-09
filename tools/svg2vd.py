# SVG (простые фигуры: path, circle, ellipse, g с transform translate/scale) → Android VectorDrawable.
# Наследуемые атрибуты (fill, stroke, stroke-width, stroke-linecap, stroke-linejoin, opacity) переносятся на каждый путь.
import re, sys, xml.etree.ElementTree as ET
NS = '{http://www.w3.org/2000/svg}'
INH = ('fill', 'stroke', 'stroke-width', 'stroke-linecap', 'stroke-linejoin')

def col(c):
    c = c.strip().lower()
    named = {'white': '#ffffff', 'black': '#000000'}
    c = named.get(c, c)
    if re.fullmatch(r'#[0-9a-f]{3}', c): c = '#' + ''.join(ch * 2 for ch in c[1:])
    if not re.fullmatch(r'#[0-9a-f]{6}', c): raise ValueError('цвет ' + c)
    return '#FF' + c[1:].upper()

def num(v): return float(v)
def f(v): s = ('%.4f' % v).rstrip('0').rstrip('.'); return s if s not in ('-0', '') else '0'

def shape_d(el):
    tag = el.tag.replace(NS, '')
    if tag == 'path': return el.get('d')
    if tag == 'circle':
        cx, cy, r = num(el.get('cx', 0)), num(el.get('cy', 0)), num(el.get('r'))
        rx = ry = r
    elif tag == 'ellipse':
        cx, cy, rx, ry = num(el.get('cx', 0)), num(el.get('cy', 0)), num(el.get('rx')), num(el.get('ry'))
    else:
        return None
    return 'M%s,%s a%s,%s 0 1,0 %s,0 a%s,%s 0 1,0 %s,0 Z' % (f(cx - rx), f(cy), f(rx), f(ry), f(2 * rx), f(rx), f(ry), f(-2 * rx))

def transforms(t):
    out = []
    for name, args in re.findall(r'(translate|scale)\s*\(([^)]*)\)', t or ''):
        a = [float(x) for x in re.split(r'[\s,]+', args.strip()) if x]
        if name == 'translate': out.append(('t', a[0], a[1] if len(a) > 1 else 0.0))
        else: out.append(('s', a[0], a[1] if len(a) > 1 else a[0]))
    if t and not out: raise ValueError('transform ' + t)
    return out

def walk(el, st, ind, lines):
    tag = el.tag.replace(NS, '')
    st = dict(st)
    for k in INH:
        if el.get(k) is not None: st[k] = el.get(k)
    op = float(el.get('opacity', 1)) * st.get('opacity', 1.0)
    st['opacity'] = op
    if tag in ('svg', 'g'):
        tr = transforms(el.get('transform'))
        for kind, a, b in tr:
            if kind == 't': lines.append(ind + '<group android:translateX="%s" android:translateY="%s">' % (f(a), f(b)))
            else: lines.append(ind + '<group android:scaleX="%s" android:scaleY="%s">' % (f(a), f(b)))
            ind += '    '
        for ch in el:
            walk(ch, st, ind, lines)
        for _ in tr:
            ind = ind[:-4]
            lines.append(ind + '</group>')
        return
    d = shape_d(el)
    if d is None: return
    if el.get('transform'): raise ValueError('transform у фигуры')
    attrs = ['android:pathData="%s"' % d]
    fill = st.get('fill', '#000000')
    if fill != 'none':
        attrs.append('android:fillColor="%s"' % col(fill))
        if op < 1: attrs.append('android:fillAlpha="%s"' % f(op))
    stroke = st.get('stroke', 'none')
    if stroke != 'none':
        attrs.append('android:strokeColor="%s"' % col(stroke))
        attrs.append('android:strokeWidth="%s"' % f(float(st.get('stroke-width', 1))))
        if st.get('stroke-linecap'): attrs.append('android:strokeLineCap="%s"' % st['stroke-linecap'])
        if st.get('stroke-linejoin'): attrs.append('android:strokeLineJoin="%s"' % st['stroke-linejoin'])
        if op < 1: attrs.append('android:strokeAlpha="%s"' % f(op))
    lines.append(ind + '<path ' + ('\n' + ind + '    ').join(attrs) + ' />')

src, w, comment = sys.argv[1], sys.argv[2], sys.argv[3]
root = ET.parse(src).getroot()
vb = [float(x) for x in root.get('viewBox').split()]
lines = ['<?xml version="1.0" encoding="utf-8"?>', '<!-- ' + comment + ' -->',
         '<vector xmlns:android="http://schemas.android.com/apk/res/android"',
         '    android:width="%sdp"' % w, '    android:height="%sdp"' % w,
         '    android:viewportWidth="%s"' % f(vb[2]), '    android:viewportHeight="%s">' % f(vb[3])]
for ch in root: walk(ch, {}, '    ', lines)
lines.append('</vector>')
print('\n'.join(lines))
