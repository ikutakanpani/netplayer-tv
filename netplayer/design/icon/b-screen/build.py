#!/usr/bin/env python3
"""NetPlayer icon, direction B "screen".
Writes the SVGs, the PNGs and sheet.png into this folder.
Run: python3 build.py   (needs rsvg-convert and Pillow)"""
import os, subprocess
from PIL import Image, ImageDraw

HERE = os.path.dirname(os.path.abspath(__file__))
BG_TOP, BG_BOTTOM, BG_FLAT = '#22608F', '#173F62', '#1C4D76'
LIGHT, CYAN, SCREEN = '#E6EBF0', '#5CC8FF', '#0F2A42'

# Mark, drawn first in a working space and then fitted to the adaptive-icon
# space (108x108) so that every part stays inside the 66-wide safe circle.
SW = 7.0                                      # frame stroke
X0, X1, Y0, Y1 = 24.5, 72.25, 43.25, 76.0     # frame centre line
R = 8.0                                       # corner radius (centre line)
ER, ESW = 19.25, 7.0                          # echo arc radius / stroke
TRI_H, TRI_SW = 13.0, 4.0                     # play triangle height / rounding stroke
FIT_C, FIT_K = (53.34, 57.0), 0.935           # centre of the enclosing circle, scale

def n(v):
    return f'{v:.2f}'.rstrip('0').rstrip('.')

def mark(indent='  '):
    k = FIT_K
    fx = lambda x: (x - FIT_C[0]) * k + 54
    fy = lambda y: (y - FIT_C[1]) * k + 54
    x0, x1, y0, y1 = fx(X0), fx(X1), fy(Y0), fy(Y1)
    r, er = R * k, ER * k
    cx, cy = x1 - r, y0 + r                   # centre of the top-right corner
    tw = TRI_H * k * 0.86
    th = TRI_H * k
    tcx, tcy = (x0 + x1) / 2, (y0 + y1) / 2
    tx0, tx1 = tcx - tw * 0.36, tcx + tw * 0.64
    lines = [
        '<!-- screen: dark face, light frame (the top-right corner is drawn by the signal) -->',
        f'<rect x="{n(x0)}" y="{n(y0)}" width="{n(x1 - x0)}" height="{n(y1 - y0)}" rx="{n(r)}" fill="{SCREEN}"/>',
        f'<path d="M{n(x1)} {n(y0 + r)} V{n(y1 - r)} a{n(r)} {n(r)} 0 0 1 {n(-r)} {n(r)} H{n(x0 + r)} '
        f'a{n(r)} {n(r)} 0 0 1 {n(-r)} {n(-r)} V{n(y0 + r)} a{n(r)} {n(r)} 0 0 1 {n(r)} {n(-r)} H{n(x1 - r)}" '
        f'fill="none" stroke="{LIGHT}" stroke-width="{n(SW * k)}"/>',
        '<!-- signal: the corner of the frame, and one echo outside it -->',
        f'<path d="M{n(cx)} {n(y0)} a{n(r)} {n(r)} 0 0 1 {n(r)} {n(r)}" fill="none" stroke="{CYAN}" stroke-width="{n(SW * k)}"/>',
        f'<path d="M{n(cx)} {n(cy - er)} a{n(er)} {n(er)} 0 0 1 {n(er)} {n(er)}" fill="none" stroke="{CYAN}" '
        f'stroke-width="{n(ESW * k)}" stroke-linecap="round"/>',
        '<!-- play -->',
        f'<path d="M{n(tx0)} {n(tcy - th / 2)} L{n(tx1)} {n(tcy)} L{n(tx0)} {n(tcy + th / 2)} Z" fill="{CYAN}" '
        f'stroke="{CYAN}" stroke-width="{n(TRI_SW * k)}" stroke-linejoin="round"/>',
    ]
    return '\n'.join(indent + s for s in lines)

GRAD = (f'<linearGradient id="bg" x1="0" y1="0" x2="0" y2="1">'
        f'<stop offset="0" stop-color="{BG_TOP}"/><stop offset="1" stop-color="{BG_BOTTOM}"/></linearGradient>')

def write(name, text):
    with open(os.path.join(HERE, name), 'w') as f:
        f.write(text)

def render(svg, png, w, h):
    subprocess.run(['rsvg-convert', '-w', str(w), '-h', str(h), os.path.join(HERE, svg),
                    '-o', os.path.join(HERE, png)], check=True)

def main():
    write('icon-fg.svg', f'''<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 108 108">
{mark()}
</svg>
''')
    write('icon-bg.svg', f'''<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 108 108">
  <!-- one flat colour instead of the gradient: {BG_FLAT} -->
  <defs>{GRAD}</defs>
  <rect width="108" height="108" fill="url(#bg)"/>
</svg>
''')
    # square icon: the mark takes about 72% of the width
    s = 512 * 0.72 / (66 * FIT_K)
    write('icon.svg', f'''<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 512 512">
  <defs>{GRAD}</defs>
  <rect width="512" height="512" fill="url(#bg)"/>
  <g transform="translate(256 256) scale({s:.4f}) translate(-54 -54)">
{mark('    ')}
  </g>
</svg>
''')
    # banner: mark on the left, name on the right
    ms, mx, my = 1.45, 71.0, 92.0
    fs, tx, tcy = 36, 131, 93.0
    write('banner.svg', f'''<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 320 180">
  <defs>{GRAD}</defs>
  <rect width="320" height="180" fill="url(#bg)"/>
  <g transform="translate({mx} {my}) scale({ms}) translate(-54 -54)">
{mark('    ')}
  </g>
  <text x="{tx}" y="{tcy + fs * 0.3635:.1f}" font-family="Adwaita Sans, Inter, FreeSans, sans-serif" font-weight="800" font-size="{fs}" letter-spacing="-0.6" fill="{LIGHT}">NetPlayer</text>
</svg>
''')
    render('banner.svg', 'banner-320.png', 320, 180)
    render('banner.svg', 'banner-640.png', 640, 360)
    render('icon.svg', 'icon-512.png', 512, 512)
    render('icon-fg.svg', 'icon-fg-432.png', 432, 432)
    sheet()

def rounded(im, r):
    m = Image.new('L', im.size, 0)
    ImageDraw.Draw(m).rounded_rectangle([0, 0, im.size[0] - 1, im.size[1] - 1], r, fill=255)
    return m

def sheet():
    S = Image.new('RGB', (960, 540), '#0F1318')
    d = ImageDraw.Draw(S)
    b640 = Image.open(os.path.join(HERE, 'banner-640.png')).convert('RGB')
    S.paste(b640, (20, 20), rounded(b640, 12))
    ic = Image.open(os.path.join(HERE, 'icon-512.png')).convert('RGB')
    # row of home-screen sized tiles (190x107)
    y = 410
    tile = b640.resize((190, 107), Image.LANCZOS)
    # last tile: how Fire OS is reported to draw a sideloaded app (square icon between grey bars)
    side = Image.new('RGB', (190, 107), '#5A5A5A')
    side.paste(ic.resize((107, 107), Image.LANCZOS), (41, 0))
    for i, t in enumerate(['#8E2A2A', tile, '#D9DDE2', '#2E6B4A', side]):
        x = 2 + i * 192
        if isinstance(t, str):
            d.rounded_rectangle([x, y, x + 189, y + 106], 8, fill=t)
        else:
            S.paste(t, (x, y), rounded(t, 8))
    # square icon at 256 / 96 / 48
    for size, (x, yy) in ((256, (684, 20)), (96, (684, 292)), (48, (796, 292))):
        im = ic.resize((size, size), Image.LANCZOS)
        S.paste(im, (x, yy), rounded(im, max(4, size // 10)))
    S.save(os.path.join(HERE, 'sheet.png'))

if __name__ == '__main__':
    main()
