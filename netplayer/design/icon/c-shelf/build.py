#!/usr/bin/env python3
"""NetPlayer icon, direction C "shelf": two stacked folders + play triangle.
Generates the SVGs, PNGs and the review sheet in this folder.  Run: python3 build.py
"""
import math, os, subprocess
from PIL import Image, ImageDraw

HERE = os.path.dirname(os.path.abspath(__file__))

# ---- colours ---------------------------------------------------------------
BG_TOP = "#2F5884"      # ground, top
BG_BOT = "#1E3D5E"      # ground, bottom (single subtle gradient)
BG_FLAT = "#264A70"     # one-colour fallback for the ground
FRONT = "#5CC8FF"       # app accent
BACK = "#2F8FD0"        # folder behind
TEXT = "#E6EBF0"

# ---- mark geometry (design units, 0..100) ----------------------------------
SHIFT = 11.0            # the back folder is the front one moved by (+SHIFT, -SHIFT)
GAP = 4.0               # clear ring between front and back folder
FX0, FX1 = 7.0, 83.0    # front folder left / right
TAB_Y, TOP_Y, BOT_Y = 28.0, 38.0, 90.0
R = 9.0                 # body corner radius
RT = 7.0                # tab corner radius
TAB_X = 33.0            # tab top ends here, shoulder runs to TAB_X + 13
# bbox of the whole mark: x FX0..FX1+SHIFT, y TAB_Y-SHIFT..BOT_Y
MX0, MX1, MY0, MY1 = FX0, FX1 + SHIFT, TAB_Y - SHIFT, BOT_Y
MCX, MCY = (MX0 + MX1) / 2, (MY0 + MY1) / 2


def f(v):
    return ("%.3f" % v).rstrip("0").rstrip(".")


def folder_path(dx=0.0, dy=0.0):
    x0, x1 = FX0 + dx, FX1 + dx
    ty, y0, y1 = TAB_Y + dy, TOP_Y + dy, BOT_Y + dy
    tx = TAB_X + dx
    p = [
        f"M{f(x0 + RT)} {f(ty)}",
        f"L{f(tx)} {f(ty)}",
        f"C{f(tx + 6.5)} {f(ty)} {f(tx + 6.5)} {f(y0)} {f(tx + 13)} {f(y0)}",
        f"L{f(x1 - R)} {f(y0)}",
        f"A{f(R)} {f(R)} 0 0 1 {f(x1)} {f(y0 + R)}",
        f"L{f(x1)} {f(y1 - R)}",
        f"A{f(R)} {f(R)} 0 0 1 {f(x1 - R)} {f(y1)}",
        f"L{f(x0 + R)} {f(y1)}",
        f"A{f(R)} {f(R)} 0 0 1 {f(x0)} {f(y1 - R)}",
        f"L{f(x0)} {f(ty + RT)}",
        f"A{f(RT)} {f(RT)} 0 0 1 {f(x0 + RT)} {f(ty)}",
        "Z",
    ]
    return "".join(p)


def rounded_polygon(pts, r):
    n = len(pts)
    out = []
    for i in range(n):
        ax, ay = pts[i - 1]
        px, py = pts[i]
        bx, by = pts[(i + 1) % n]
        ux, uy = ax - px, ay - py
        vx, vy = bx - px, by - py
        lu, lv = math.hypot(ux, uy), math.hypot(vx, vy)
        ux, uy, vx, vy = ux / lu, uy / lu, vx / lv, vy / lv
        ang = math.acos(max(-1, min(1, ux * vx + uy * vy)))
        d = r / math.tan(ang / 2)
        s1 = (px + ux * d, py + uy * d)
        s2 = (px + vx * d, py + vy * d)
        cross = (px - ax) * (by - py) - (py - ay) * (bx - px)
        sweep = 1 if cross > 0 else 0
        out.append(("M" if i == 0 else "L") + f"{f(s1[0])} {f(s1[1])}")
        out.append(f"A{f(r)} {f(r)} 0 0 {sweep} {f(s2[0])} {f(s2[1])}")
    out.append("Z")
    return "".join(out)


# play triangle, a hole in the front folder (optically centred: a bit right of centre)
BODY_CX, BODY_CY = (FX0 + FX1) / 2, (TOP_Y + BOT_Y) / 2
TRI_H, TRI_W = 32.0, 28.0
TRI_X = BODY_CX - TRI_W / 2 + 2.2
TRI = rounded_polygon(
    [(TRI_X, BODY_CY - TRI_H / 2), (TRI_X + TRI_W, BODY_CY), (TRI_X, BODY_CY + TRI_H / 2)], 3.2)


def mark(cx, cy, width, uid="m", optical=False):
    """The mark, centred on (cx, cy), `width` wide. Returns (defs, body).
    optical=True nudges it right/up a little: the front folder carries the weight."""
    s = width / (MX1 - MX0)
    ox, oy = (0.28 * SHIFT * s, -0.12 * SHIFT * s) if optical else (0.0, 0.0)
    tr = f"translate({f(cx - MCX * s + ox)} {f(cy - MCY * s + oy)}) scale({f(s)})"
    front = folder_path()
    back = folder_path(SHIFT, -SHIFT)
    defs = (
        f'<mask id="{uid}-cut" maskUnits="userSpaceOnUse" x="0" y="0" width="110" height="100">'
        f'<rect x="0" y="0" width="110" height="100" fill="#fff"/>'
        f'<path d="{front}" fill="#000" stroke="#000" stroke-width="{f(GAP * 2)}" stroke-linejoin="round"/>'
        f'</mask>'
    )
    body = (
        f'<g transform="{tr}">'
        f'<path d="{back}" fill="{BACK}" mask="url(#{uid}-cut)"/>'
        f'<path d="{front}{TRI}" fill="{FRONT}" fill-rule="evenodd"/>'
        f'</g>'
    )
    return defs, body


def ground(w, h, uid="g"):
    defs = (f'<linearGradient id="{uid}" x1="0" y1="0" x2="0" y2="1">'
            f'<stop offset="0" stop-color="{BG_TOP}"/><stop offset="1" stop-color="{BG_BOT}"/>'
            f'</linearGradient>')
    return defs, f'<rect width="{w}" height="{h}" fill="url(#{uid})"/>'


def svg(w, h, defs, body):
    return (f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {w} {h}" width="{w}" height="{h}">\n'
            f'<defs>{defs}</defs>\n{body}\n</svg>\n')


def write(name, text):
    with open(os.path.join(HERE, name), "w") as fh:
        fh.write(text)


def render(src, dst, w, h):
    subprocess.run(["rsvg-convert", "-w", str(w), "-h", str(h),
                    os.path.join(HERE, src), "-o", os.path.join(HERE, dst)], check=True)


# ---- banner layout -----------------------------------------------------------
BANNER_MARK_W = 80.0
BANNER_MARK_CX = 67.0
BANNER_MARK_CY = 90.0
BANNER_TEXT_X = 118.0
BANNER_TEXT_BASE = 104.0
BANNER_FONT = 38.0
# legacy square: the mark may be bigger than in the adaptive foreground
ICON_MARK_W = 356.0
# adaptive foreground: the whole mark stays inside the 66dp safe circle
FG_MARK_W = 53.0


def build():
    # banner
    gd, gb = ground(320, 180)
    md, mb = mark(BANNER_MARK_CX, BANNER_MARK_CY, BANNER_MARK_W)
    text = (f'<text x="{f(BANNER_TEXT_X)}" y="{f(BANNER_TEXT_BASE)}" font-family="Adwaita Sans" '
            f'font-weight="800" font-size="{f(BANNER_FONT)}" letter-spacing="-0.3" fill="{TEXT}">NetPlayer</text>')
    write("banner.svg", svg(320, 180, gd + md, gb + "\n" + mb + "\n" + text))

    # adaptive layers
    md, mb = mark(54, 54, FG_MARK_W)
    write("icon-fg.svg", svg(108, 108, md, mb))
    gd, gb = ground(108, 108)
    write("icon-bg.svg", svg(108, 108, gd, gb))

    # legacy square
    gd, gb = ground(512, 512)
    md, mb = mark(256, 256, ICON_MARK_W, optical=True)
    write("icon.svg", svg(512, 512, gd + md, gb + "\n" + mb))

    render("banner.svg", "banner-320.png", 320, 180)
    render("banner.svg", "banner-640.png", 640, 360)
    render("icon.svg", "icon-512.png", 512, 512)
    render("icon-fg.svg", "icon-fg-432.png", 432, 432)


def rounded(im, r):
    im = im.convert("RGBA")
    m = Image.new("L", (im.width * 4, im.height * 4), 0)
    ImageDraw.Draw(m).rounded_rectangle([0, 0, m.width - 1, m.height - 1], r * 4, fill=255)
    im.putalpha(m.resize(im.size, Image.LANCZOS))
    return im


def sheet():
    S = Image.new("RGBA", (960, 540), "#0F1318")
    b640 = Image.open(os.path.join(HERE, "banner-640.png")).convert("RGBA")
    b320 = Image.open(os.path.join(HERE, "banner-320.png")).convert("RGBA")
    icon = Image.open(os.path.join(HERE, "icon-512.png")).convert("RGBA")
    S.alpha_composite(b640, (20, 16))
    # square icons
    S.alpha_composite(icon.resize((256, 256), Image.LANCZOS), (684, 16))
    S.alpha_composite(icon.resize((96, 96), Image.LANCZOS), (684, 288))
    S.alpha_composite(icon.resize((48, 48), Image.LANCZOS), (796, 288))
    # adaptive preview: bg + fg, the middle 72/108, round mask, 96 px
    bgp = os.path.join(HERE, "_bg.png")
    subprocess.run(["rsvg-convert", "-w", "432", "-h", "432", os.path.join(HERE, "icon-bg.svg"), "-o", bgp], check=True)
    ad = Image.open(bgp).convert("RGBA")
    os.remove(bgp)
    ad.alpha_composite(Image.open(os.path.join(HERE, "icon-fg-432.png")).convert("RGBA"))
    ad = ad.crop((72, 72, 360, 360)).resize((96, 96), Image.LANCZOS)
    S.alpha_composite(rounded(ad, 48), (860, 288))
    # tile row, 190x107 each
    TW, TH, y, x, gap = 190, 107, 412, 20, 12
    d = ImageDraw.Draw(S)

    def tile(im):
        nonlocal x
        S.alpha_composite(rounded(im, 8), (x, y))
        x += TW + gap

    tile(Image.new("RGBA", (TW, TH), "#B3261E"))
    tile(b320.resize((TW, TH), Image.LANCZOS))
    tile(Image.new("RGBA", (TW, TH), "#F2F2F2"))
    # Fire TV sideload look: square icon in the middle, grey bands left and right
    t = Image.new("RGBA", (TW, TH), "#5A5A5A")
    t.alpha_composite(icon.resize((TH, TH), Image.LANCZOS), ((TW - TH) // 2, 0))
    tile(t)
    tile(Image.new("RGBA", (TW, TH), "#3A3F47"))
    S.convert("RGB").save(os.path.join(HERE, "sheet.png"))


def check_fg():
    im = Image.open(os.path.join(HERE, "icon-fg-432.png")).convert("RGBA")
    a = im.split()[3]
    bb = a.getbbox()
    px = a.load()
    far = 0.0
    for yy in range(bb[1], bb[3]):
        for xx in range(bb[0], bb[2]):
            if px[xx, yy] > 8:
                far = max(far, math.hypot(xx + 0.5 - 216, yy + 0.5 - 216))
    print("fg bbox (dp):", [round(v / 4, 2) for v in bb], " farthest from centre (dp): %.2f (limit 33)" % (far / 4))
    b = Image.open(os.path.join(HERE, "banner-320.png")).convert("RGB")
    # extent of the light text pixels
    xs = [xx for xx in range(320) for yy in range(180) if min(b.getpixel((xx, yy))) > 200]
    ys = [yy for xx in range(320) for yy in range(180) if min(b.getpixel((xx, yy))) > 200]
    print("banner text extent x %d..%d  y %d..%d" % (min(xs), max(xs), min(ys), max(ys)))


if __name__ == "__main__":
    build()
    sheet()
    check_fg()
