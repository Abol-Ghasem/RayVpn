#!/usr/bin/env python3
"""Convert flag-icons 4x3 SVGs to Android VectorDrawable XML.

Bakes SVG transforms into path data (full 2D matrix math incl. arcs),
resolves <use> references and gradient fills to flat colors, supports
fill/stroke, ignores viewport-level clips and marker decorations.
Genuinely unresolvable constructs -> flag skipped (globe fallback).
Usage: svg2vd.py [src_dir] [dst_dir]
"""
import math
import os
import re
import sys
import xml.etree.ElementTree as ET

SVG = '{http://www.w3.org/2000/svg}'
XLINK = '{http://www.w3.org/1999/xlink}'
SRC = sys.argv[1] if len(sys.argv) > 1 else '/tmp/flagicons/package/flags/4x3'
DST = sys.argv[2] if len(sys.argv) > 2 else '/home/user/RayVpn/rayvpn/app/src/main/res/drawable'
MAX_PATH_CHARS = 400000

NAMED = {
    'white': '#ffffff', 'black': '#000000', 'red': '#ff0000', 'lime': '#00ff00',
    'blue': '#0000ff', 'yellow': '#ffff00', 'cyan': '#00ffff', 'magenta': '#ff00ff',
    'silver': '#c0c0c0', 'gray': '#808080', 'grey': '#808080', 'maroon': '#800000',
    'olive': '#808000', 'green': '#008000', 'purple': '#800080', 'teal': '#008080',
    'navy': '#000080', 'aqua': '#00ffff', 'fuchsia': '#ff00ff', 'orange': '#ffa500',
    'gold': '#ffd700', 'crimson': '#dc143c', 'darkgreen': '#006400',
    'lightgray': '#d3d3d3', 'lightgrey': '#d3d3d3', 'dimgray': '#696969',
    'whitesmoke': '#f5f5f5', 'gainsboro': '#dcdcdc', 'royalblue': '#4169e1',
    'skyblue': '#87ceeb', 'dodgerblue': '#1e90ff', 'steelblue': '#4682b4',
    'slategray': '#708090', 'seagreen': '#2e8b57', 'forestgreen': '#228b22',
    'darkorange': '#ff8c00', 'firebrick': '#b22222', 'indigo': '#4b0082',
    'darkslategray': '#2f4f4f', 'midnightblue': '#191970', 'saddlebrown': '#8b4513',
    'tan': '#d2b48c', 'beige': '#f5f5dc', 'ivory': '#fffff0', 'khaki': '#f0e68c',
    'lavender': '#e6e6fa', 'plum': '#dda0dd', 'orchid': '#da70d6', 'salmon': '#fa8072',
    'tomato': '#ff6347', 'coral': '#ff7f50', 'azure': '#f0ffff', 'mintcream': '#f5fffa',
    'snow': '#fffafa',
}

IDENT = (1.0, 0.0, 0.0, 1.0, 0.0, 0.0)


def parse_style(s):
    out = {}
    for part in (s or '').split(';'):
        if ':' in part:
            k, v = part.split(':', 1)
            out[k.strip()] = v.strip()
    return out


def parse_color(v):
    if v is None:
        return None
    v = v.strip().lower()
    if v in ('none', 'transparent') or v.startswith('url('):
        return None
    if v in NAMED:
        v = NAMED[v]
    if v.startswith('#'):
        if len(v) == 4:
            v = '#' + ''.join(c * 2 for c in v[1:])
        if len(v) in (7, 9):
            return v.upper()
        return None
    m = re.match(r'rgba?\(([^)]+)\)', v)
    if m:
        parts = [p.strip() for p in m.group(1).split(',')]
        try:
            r, g, b = (int(float(parts[i])) for i in range(3))
            a = float(parts[3]) if len(parts) > 3 else 1.0
        except ValueError:
            return None
        if a >= 1.0:
            return '#%02X%02X%02X' % (r, g, b)
        return '#%02X%02X%02X%02X' % (int(a * 255), r, g, b)
    return None


def apply_opacity(color, op):
    if color is None or op is None or op >= 1.0:
        return color
    if color.startswith('#') and len(color) == 7:
        a = max(0, min(255, int(op * 255)))
        return '#%02X%s' % (a, color[1:])
    return color


def fnum(v, default=0.0):
    try:
        return float(str(v).strip().replace('px', '').replace('pt', ''))
    except (TypeError, ValueError):
        return default


def fmt(v):
    if abs(v) < 1e-9:
        v = 0.0
    s = ('%.4f' % v).rstrip('0').rstrip('.')
    return s if s not in ('', '-0') else '0'

# ---------------------------------------------------------------- matrices


def mmul(m1, m2):
    a1, b1, c1, d1, e1, f1 = m1
    a2, b2, c2, d2, e2, f2 = m2
    return (a1 * a2 + c1 * b2,
            b1 * a2 + d1 * b2,
            a1 * c2 + c1 * d2,
            b1 * c2 + d1 * d2,
            a1 * e2 + c1 * f2 + e1,
            b1 * e2 + d1 * f2 + f1)


def mapply(m, x, y):
    a, b, c, d, e, f = m
    return (a * x + c * y + e, b * x + d * y + f)


def parse_transform(text):
    m = IDENT
    if not text:
        return m
    for name, args in re.findall(r'(matrix|translate|scale|rotate|skewX|skewY)\s*\(([^)]*)\)',
                                 text):
        nums = [float(n) for n in re.findall(r'[-+]?(?:\d*\.\d+|\d+\.?)(?:[eE][-+]?\d+)?', args)]
        if name == 'matrix' and len(nums) == 6:
            op = tuple(nums)
        elif name == 'translate':
            op = (1, 0, 0, 1, nums[0], nums[1] if len(nums) > 1 else 0)
        elif name == 'scale':
            sx = nums[0]
            sy = nums[1] if len(nums) > 1 else sx
            op = (sx, 0, 0, sy, 0, 0)
        elif name == 'rotate':
            ang = math.radians(nums[0])
            cos, sin = math.cos(ang), math.sin(ang)
            r = (cos, sin, -sin, cos, 0, 0)
            if len(nums) >= 3:
                cx, cy = nums[1], nums[2]
                op = mmul(mmul((1, 0, 0, 1, cx, cy), r), (1, 0, 0, 1, -cx, -cy))
            else:
                op = r
        elif name == 'skewX':
            op = (1, 0, math.tan(math.radians(nums[0])), 1, 0, 0)
        elif name == 'skewY':
            op = (1, math.tan(math.radians(nums[0])), 0, 1, 0, 0)
        else:
            continue
        m = mmul(m, op)
    return m

# ---------------------------------------------------------------- arcs


def arc_to_center(x1, y1, rx, ry, phi_deg, faw, fsf, x2, y2):
    if rx == 0 or ry == 0 or (x1 == x2 and y1 == y2):
        return None
    phi = math.radians(phi_deg)
    cos_phi, sin_phi = math.cos(phi), math.sin(phi)
    dx2, dy2 = (x1 - x2) / 2.0, (y1 - y2) / 2.0
    x1p = cos_phi * dx2 + sin_phi * dy2
    y1p = -sin_phi * dx2 + cos_phi * dy2
    rx, ry = abs(rx), abs(ry)
    lam = (x1p ** 2) / (rx ** 2) + (y1p ** 2) / (ry ** 2)
    if lam > 1:
        s = math.sqrt(lam)
        rx *= s
        ry *= s
    num = rx ** 2 * ry ** 2 - rx ** 2 * y1p ** 2 - ry ** 2 * x1p ** 2
    den = rx ** 2 * y1p ** 2 + ry ** 2 * x1p ** 2
    co = math.sqrt(max(0.0, num / den)) if den else 0.0
    if faw == fsf:
        co = -co
    cxp = co * rx * y1p / ry
    cyp = -co * ry * x1p / rx
    cx = cos_phi * cxp - sin_phi * cyp + (x1 + x2) / 2.0
    cy = sin_phi * cxp + cos_phi * cyp + (y1 + y2) / 2.0
    theta1 = math.atan2((y1p - cyp) / ry, (x1p - cxp) / rx)
    theta2 = math.atan2((-y1p - cyp) / ry, (-x1p - cxp) / rx)
    dth = theta2 - theta1
    if not fsf and dth > 0:
        dth -= 2 * math.pi
    elif fsf and dth < 0:
        dth += 2 * math.pi
    return cx, cy, rx, ry, phi, theta1, dth


def transform_arc(m, rx, ry, phi_deg, faw, fsf, x2, y2, x1, y1):
    res = arc_to_center(x1, y1, rx, ry, phi_deg, faw, fsf, x2, y2)
    if res is None:
        return abs(rx), abs(ry), phi_deg, x2, y2
    cx, cy, rx0, ry0, phi, t1, dth = res
    a, b, c, d, e, f = m
    cos_p, sin_p = math.cos(phi), math.sin(phi)
    e1 = (rx0 * cos_p, rx0 * sin_p)
    e2 = (-ry0 * sin_p, ry0 * cos_p)
    u = (a * e1[0] + c * e1[1], b * e1[0] + d * e1[1])
    v = (a * e2[0] + c * e2[1], b * e2[0] + d * e2[1])
    f00 = u[0] * u[0] + v[0] * v[0]
    f01 = u[0] * u[1] + v[0] * v[1]
    f11 = u[1] * u[1] + v[1] * v[1]
    tr = f00 + f11
    det = f00 * f11 - f01 * f01
    disc = math.sqrt(max(0.0, tr * tr / 4.0 - det))
    l1 = tr / 2.0 + disc
    s1 = math.sqrt(max(0.0, l1))
    s2 = math.sqrt(max(0.0, tr / 2.0 - disc))
    if abs(f01) > 1e-12:
        vx, vy = l1 - f11, f01
    elif f00 >= f11:
        vx, vy = 1.0, 0.0
    else:
        vx, vy = 0.0, 1.0
    n = math.hypot(vx, vy) or 1.0
    v1 = (vx / n, vy / n)
    if s1 > 1e-12:
        w = (u[0] * v1[0] + v[0] * v1[1], u[1] * v1[0] + v[1] * v1[1])
        u1 = (w[0] / s1, w[1] / s1)
    else:
        w = (u[0], u[1])
        n2 = math.hypot(*w) or 1.0
        u1 = (w[0] / n2, w[1] / n2)
    phi_new = math.degrees(math.atan2(u1[1], u1[0]))
    ex2, ey2 = mapply(m, x2, y2)
    rx_new, ry_new = s1, s2
    if rx_new < 1e-9 or ry_new < 1e-9:
        rx_new = ry_new = max(rx_new, ry_new, 1e-9)
    return rx_new, ry_new, phi_new, ex2, ey2

# ---------------------------------------------------------------- paths

NUM_RE = re.compile(r'[-+]?(?:\d*\.\d+|\d+\.?)(?:[eE][-+]?\d+)?')


def tokenize(d):
    tokens = []
    i = 0
    while i < len(d):
        ch = d[i]
        if ch in 'MmZzLlHhVvCcSsQqTtAa':
            tokens.append(ch)
            i += 1
        elif ch in ' ,\t\r\n':
            i += 1
        else:
            m = NUM_RE.match(d, i)
            if not m:
                i += 1
                continue
            tokens.append(float(m.group(0)))
            i = m.end()
    return tokens


def transform_path(d, m):
    toks = tokenize(d)
    out = []
    i = 0
    cmd = None
    x = y = 0.0
    sx = sy = 0.0
    cx = cy = 0.0
    qx = qy = 0.0
    prev = None

    def P(px, py):
        return mapply(m, px, py)

    def num():
        nonlocal i
        v = toks[i]
        i += 1
        return v

    while i < len(toks):
        t = toks[i]
        if isinstance(t, str):
            cmd = t
            i += 1
            if cmd in 'Zz':
                out.append('Z')
                x, y = sx, sy
                prev = 'Z'
                continue
        if cmd is None:
            break
        rel = cmd.islower()
        c = cmd.upper()
        if c == 'M':
            px, py = num(), num()
            if rel:
                px, py = px + x, py + y
            nx, ny = P(px, py)
            out.append('M%s %s' % (fmt(nx), fmt(ny)))
            x, y = px, py
            sx, sy = px, py
            cmd = 'l' if rel else 'L'
            prev = 'M'
        elif c == 'L':
            px, py = num(), num()
            if rel:
                px, py = px + x, py + y
            nx, ny = P(px, py)
            out.append('L%s %s' % (fmt(nx), fmt(ny)))
            x, y = px, py
            prev = 'L'
        elif c == 'H':
            px = num()
            if rel:
                px = px + x
            nx, ny = P(px, y)
            out.append('L%s %s' % (fmt(nx), fmt(ny)))
            x = px
            prev = 'L'
        elif c == 'V':
            py = num()
            if rel:
                py = py + y
            nx, ny = P(x, py)
            out.append('L%s %s' % (fmt(nx), fmt(ny)))
            y = py
            prev = 'L'
        elif c in ('C', 'S'):
            if c == 'C':
                x1, y1 = num(), num()
                x2, y2 = num(), num()
                px, py = num(), num()
                if rel:
                    x1, y1 = x1 + x, y1 + y
                    x2, y2 = x2 + x, y2 + y
                    px, py = px + x, py + y
            else:
                if prev in ('C', 'S'):
                    x1, y1 = 2 * x - cx, 2 * y - cy
                else:
                    x1, y1 = x, y
                x2, y2 = num(), num()
                px, py = num(), num()
                if rel:
                    x2, y2 = x2 + x, y2 + y
                    px, py = px + x, py + y
            n1, n2, np = P(x1, y1), P(x2, y2), P(px, py)
            out.append('C%s %s %s %s %s %s' % (fmt(n1[0]), fmt(n1[1]), fmt(n2[0]),
                                               fmt(n2[1]), fmt(np[0]), fmt(np[1])))
            cx, cy = x2, y2
            x, y = px, py
            prev = 'C'
        elif c in ('Q', 'T'):
            if c == 'Q':
                x1, y1 = num(), num()
                px, py = num(), num()
                if rel:
                    x1, y1 = x1 + x, y1 + y
                    px, py = px + x, py + y
            else:
                if prev in ('Q', 'T'):
                    x1, y1 = 2 * x - qx, 2 * y - qy
                else:
                    x1, y1 = x, y
                px, py = num(), num()
                if rel:
                    px, py = px + x, py + y
            n1, np = P(x1, y1), P(px, py)
            out.append('Q%s %s %s %s' % (fmt(n1[0]), fmt(n1[1]), fmt(np[0]), fmt(np[1])))
            qx, qy = x1, y1
            x, y = px, py
            prev = 'Q'
        elif c == 'A':
            rx, ry = num(), num()
            phi = num()
            faw = int(num())
            fsf = int(num())
            px, py = num(), num()
            if rel:
                px, py = px + x, py + y
            rxn, ryn, phin, nx, ny = transform_arc(m, rx, ry, phi, faw, fsf, px, py, x, y)
            out.append('A%s %s %s %d %d %s %s' % (fmt(rxn), fmt(ryn), fmt(phin),
                                                  faw, fsf, fmt(nx), fmt(ny)))
            x, y = px, py
            prev = 'A'
        else:
            break
    return ''.join(out)

# ---------------------------------------------------------------- convert


def convert(path_in, path_out):
    try:
        tree = ET.parse(path_in)
    except ET.ParseError as e:
        return 'parse:%s' % e
    root = tree.getroot()
    vb = root.get('viewBox')
    if not vb:
        return 'no-viewbox'
    parts = vb.split()
    if len(parts) != 4:
        return 'bad-viewbox'
    try:
        vw, vh = float(parts[2]), float(parts[3])
    except ValueError:
        return 'bad-viewbox'

    # pre-pass: id -> element, gradient id -> flat color
    ids = {}
    grads = {}

    def prep(el):
        eid = el.get('id')
        if eid:
            ids[eid] = el
        tag = el.tag.replace(SVG, '')
        if tag in ('linearGradient', 'radialGradient'):
            stops = [parse_color(s.get('stop-color', parse_style(s.get('style')).get('stop-color')))
                     for s in el if s.tag.replace(SVG, '') == 'stop']
            stops = [s for s in stops if s]
            if stops:
                rs = [int(s[1:3], 16) for s in stops]
                gs = [int(s[3:5], 16) for s in stops]
                bs = [int(s[5:7], 16) for s in stops]
                grads[eid] = '#%02X%02X%02X' % (sum(rs) // len(rs),
                                                sum(gs) // len(gs), sum(bs) // len(bs))
        for child in el:
            prep(child)

    prep(root)

    entries = []
    problems = []

    def resolve(url):
        m = re.match(r'url\(#([^)]+)\)', url or '')
        if not m:
            return None
        gid = m.group(1)
        if gid in grads:
            return grads[gid]
        # referenced plain element used as paint (rare) -> no color
        return None

    def walk(el, ctx, depth=0):
        tag = el.tag.replace(SVG, '')
        style = parse_style(el.get('style'))
        fill, stroke, sw, op, m = (ctx['fill'], ctx['stroke'], ctx['sw'],
                                   ctx['op'], ctx['m'])

        el_fill = el.get('fill', style.get('fill'))
        if el_fill is not None:
            fill = resolve(el_fill) if el_fill.startswith('url(') else parse_color(el_fill)
        el_stroke = el.get('stroke', style.get('stroke'))
        if el_stroke is not None:
            stroke = resolve(el_stroke) if el_stroke.startswith('url(') else parse_color(el_stroke)
        el_sw = el.get('stroke-width', style.get('stroke-width'))
        if el_sw is not None:
            sw = fnum(el_sw, sw)
        el_op = el.get('opacity', style.get('opacity'))
        if el_op is not None:
            try:
                op = op * float(el_op)
            except ValueError:
                pass
        f_op = s_op = op
        fo = el.get('fill-opacity', style.get('fill-opacity'))
        so = el.get('stroke-opacity', style.get('stroke-opacity'))
        if fo is not None:
            try:
                f_op = op * float(fo)
            except ValueError:
                pass
        if so is not None:
            try:
                s_op = op * float(so)
            except ValueError:
                pass

        tr = el.get('transform')
        if tr:
            m = mmul(m, parse_transform(tr))

        if tag in ('defs', 'title', 'desc', 'metadata', 'marker', 'style',
                   'clipPath', 'linearGradient', 'radialGradient', 'stop'):
            return
        if tag in ('mask', 'filter', 'pattern', 'symbol'):
            problems.append(tag)
            return
        if tag in ('image', 'text'):
            problems.append(tag)
            return

        child_ctx = {'fill': fill, 'stroke': stroke, 'sw': sw, 'op': op, 'm': m}

        if tag == 'use':
            if depth > 6:
                problems.append('use-cycle')
                return
            href = el.get('href') or el.get(XLINK + 'href') or ''
            ref_id = href.lstrip('#')
            ref = ids.get(ref_id)
            if ref is None:
                problems.append('use-dangling')
                return
            ux = fnum(el.get('x'))
            uy = fnum(el.get('y'))
            um = mmul(m, (1, 0, 0, 1, ux, uy))
            ref_tag = ref.tag.replace(SVG, '')
            if ref_tag in ('symbol', 'svg') and ref.get('viewBox'):
                rp = ref.get('viewBox').split()
                try:
                    rvw, rvh = float(rp[2]), float(rp[3])
                    w_raw, h_raw = el.get('width', '100%'), el.get('height', '100%')
                    w = fnum(w_raw[:-1]) / 100.0 * vw if w_raw.endswith('%') else fnum(w_raw)
                    h = fnum(h_raw[:-1]) / 100.0 * vh if h_raw.endswith('%') else fnum(h_raw)
                    sx = (w / rvw) if rvw else 1.0
                    sy = (h / rvh) if rvh else 1.0
                    um = mmul(um, (sx, 0, 0, sy, -float(rp[0]) * sx, -float(rp[1]) * sy))
                except (ValueError, IndexError):
                    pass
            sub = dict(child_ctx)
            sub['m'] = um
            if ref_tag in ('symbol', 'svg'):
                for c in ref:
                    walk(c, sub, depth + 1)
            else:
                walk(ref, sub, depth + 1)
            return

        if tag == 'path':
            d = el.get('d')
            if not d:
                return
            if fill is None and stroke is None:
                return
            dt = transform_path(d, m)
            if not dt:
                return
            e = {'d': dt}
            if fill:
                e['fill'] = apply_opacity(fill, f_op)
            if stroke:
                scale = math.sqrt(abs(m[0] * m[3] - m[1] * m[2])) or 1.0
                e['stroke'] = apply_opacity(stroke, s_op)
                e['sw'] = sw * scale
            entries.append(e)
        elif tag == 'rect':
            x, y = fnum(el.get('x')), fnum(el.get('y'))
            w, h = fnum(el.get('width')), fnum(el.get('height'))
            if w <= 0 or h <= 0:
                return
            d = 'M%s %s h%s v%s h%s z' % (fmt(x), fmt(y), fmt(w), fmt(h), fmt(-w))
            if fill:
                entries.append({'d': transform_path(d, m), 'fill': apply_opacity(fill, f_op)})
            if stroke:
                scale = math.sqrt(abs(m[0] * m[3] - m[1] * m[2])) or 1.0
                entries.append({'d': transform_path(d, m), 'stroke': apply_opacity(stroke, s_op),
                                'sw': sw * scale})
        elif tag in ('circle', 'ellipse'):
            if tag == 'circle':
                r1 = r2 = fnum(el.get('r'))
            else:
                r1, r2 = fnum(el.get('rx')), fnum(el.get('ry'))
            if r1 <= 0 or r2 <= 0:
                return
            cx0, cy0 = fnum(el.get('cx')), fnum(el.get('cy'))
            d = ('M%s %s a%s %s 0 1 0 %s 0 a%s %s 0 1 0 %s 0 z'
                 % (fmt(cx0 - r1), fmt(cy0), fmt(r1), fmt(r2), fmt(2 * r1),
                    fmt(r1), fmt(r2), fmt(-2 * r1)))
            if fill:
                entries.append({'d': transform_path(d, m), 'fill': apply_opacity(fill, f_op)})
            if stroke:
                scale = math.sqrt(abs(m[0] * m[3] - m[1] * m[2])) or 1.0
                entries.append({'d': transform_path(d, m), 'stroke': apply_opacity(stroke, s_op),
                                'sw': sw * scale})
        elif tag in ('polygon', 'polyline'):
            nums = [float(n) for n in NUM_RE.findall(el.get('points') or '')]
            if len(nums) < 6:
                return
            d = 'M%s %s' % (fmt(nums[0]), fmt(nums[1]))
            for k in range(2, len(nums) - 1, 2):
                d += ' L%s %s' % (fmt(nums[k]), fmt(nums[k + 1]))
            if tag == 'polygon':
                d += ' z'
            if fill:
                entries.append({'d': transform_path(d, m), 'fill': apply_opacity(fill, f_op)})
        elif tag in ('g', 'svg'):
            for child in el:
                walk(child, child_ctx, depth)
        else:
            problems.append(tag)

    walk(root, {'fill': '#000000', 'stroke': None, 'sw': 1.0, 'op': 1.0, 'm': IDENT})

    if problems:
        return 'unsupported:' + ','.join(sorted(set(problems)))
    if not entries:
        return 'no-paths'
    total = sum(len(e['d']) for e in entries)
    if total > MAX_PATH_CHARS:
        return 'too-big:%d' % total

    out = ['<vector xmlns:android="http://schemas.android.com/apk/res/android"',
           '    android:width="24dp" android:height="18dp"',
           '    android:viewportWidth="%s" android:viewportHeight="%s">' % (fmt(vw), fmt(vh))]
    for e in entries:
        attrs = ['android:fillColor="%s"' % (e.get('fill') or '#00000000')]
        if e.get('stroke'):
            attrs.append('android:strokeColor="%s"' % e['stroke'])
            attrs.append('android:strokeWidth="%s"' % fmt(e['sw']))
        attrs.append('android:pathData="%s"' % e['d'].replace('"', "'"))
        out.append('    <path %s/>' % ' '.join(attrs))
    out.append('</vector>')
    with open(path_out, 'w') as f:
        f.write('\n'.join(out) + '\n')
    return None


def main():
    os.makedirs(DST, exist_ok=True)
    for old in os.listdir(DST):
        if old.startswith('flag_') and old.endswith('.xml'):
            os.remove(os.path.join(DST, old))
    ok = skipped = 0
    reasons = {}
    for name in sorted(os.listdir(SRC)):
        if not name.endswith('.svg'):
            continue
        cc = name[:-4]
        res = 'flag_' + cc.replace('-', '_')
        err = convert(os.path.join(SRC, name), os.path.join(DST, res + '.xml'))
        if err is None:
            ok += 1
        else:
            skipped += 1
            key = err.split(':')[0]
            reasons.setdefault(key, []).append(cc)
            dst = os.path.join(DST, res + '.xml')
            if os.path.exists(dst):
                os.remove(dst)
    print('converted:', ok, ' skipped:', skipped)
    for k, v in sorted(reasons.items()):
        print(' ', k, len(v), ':', ' '.join(v[:40]))


if __name__ == '__main__':
    main()
