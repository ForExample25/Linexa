#!/usr/bin/env python3
"""
Generator for the Apps launcher's line marks (res/drawable/ic_app_*.xml).

Source of truth for the 40 application / category glyphs. Each mark lives on a
48-unit grid, drawn with ONE stroke weight (3.0), round caps and round joins,
inside a 7..41 safe box so the badge can scale every glyph to the same optical
size. Colour is white on purpose: the badge tints the glyph at draw time.

Usage:
    python3 scripts/launcher-icons/gen_app_icons.py            # write XML into app/src/main/res/drawable
    python3 scripts/launcher-icons/gen_app_icons.py --preview out.png   # also render a contact sheet
"""
import math, os, re, sys

STROKE = 3.0

def fmt(v):
    s = ("%.2f" % v).rstrip("0").rstrip(".")
    return "0" if s in ("-0", "") else s

# ---- path helpers (absolute commands only: M L H V C Q A Z) -------------------------
def circle(cx, cy, r):
    return (f"M{fmt(cx-r)} {fmt(cy)} A{fmt(r)} {fmt(r)} 0 1 0 {fmt(cx+r)} {fmt(cy)} "
            f"A{fmt(r)} {fmt(r)} 0 1 0 {fmt(cx-r)} {fmt(cy)} Z")

def ellipse(cx, cy, rx, ry):
    return (f"M{fmt(cx-rx)} {fmt(cy)} A{fmt(rx)} {fmt(ry)} 0 1 0 {fmt(cx+rx)} {fmt(cy)} "
            f"A{fmt(rx)} {fmt(ry)} 0 1 0 {fmt(cx-rx)} {fmt(cy)} Z")

def rrect(x, y, w, h, r):
    return (f"M{fmt(x+r)} {fmt(y)} L{fmt(x+w-r)} {fmt(y)} Q{fmt(x+w)} {fmt(y)} {fmt(x+w)} {fmt(y+r)} "
            f"L{fmt(x+w)} {fmt(y+h-r)} Q{fmt(x+w)} {fmt(y+h)} {fmt(x+w-r)} {fmt(y+h)} "
            f"L{fmt(x+r)} {fmt(y+h)} Q{fmt(x)} {fmt(y+h)} {fmt(x)} {fmt(y+h-r)} "
            f"L{fmt(x)} {fmt(y+r)} Q{fmt(x)} {fmt(y)} {fmt(x+r)} {fmt(y)} Z")

def line(*pts):
    return "M" + " L".join(f"{fmt(x)} {fmt(y)}" for x, y in pts)

def poly(*pts):
    return line(*pts) + " Z"

def polar(cx, cy, r, deg):
    a = math.radians(deg)
    return cx + r * math.cos(a), cy + r * math.sin(a)

def spokes(cx, cy, r0, r1, degs):
    out = []
    for d in degs:
        out.append(line(polar(cx, cy, r0, d), polar(cx, cy, r1, d)))
    return " ".join(out)

def hexagon(cx, cy, r, rot=-90):
    return poly(*[polar(cx, cy, r, rot + 60 * i) for i in range(6)])

S, F = "s", "f"   # stroke element / filled element

# ---- the marks ------------------------------------------------------------------------
ICONS = {}

# Browsers
ICONS["firefox"] = [(S, circle(24, 24, 16)), (S, ellipse(24, 24, 7, 16)), (S, line((8, 24), (40, 24)))]
ICONS["chromium"] = [(S, circle(24, 24, 16)), (S, circle(24, 24, 6)),
                     (S, spokes(24, 24, 6, 16, (30, 150, 270)))]

# Editors / IDEs
ICONS["vscode"] = [(S, poly((31, 7), (41, 12), (41, 36), (31, 41), (17, 28), (10, 33), (7, 31.5),
                            (7, 16.5), (10, 15), (17, 20))),
                   (S, line((17, 20), (17, 28)))]
ICONS["pycharm"] = [(S, rrect(8, 8, 32, 32, 5)),
                    (S, "M16 26 V14 H22 Q27 14 27 18.5 Q27 23 22 23 H16"),
                    (S, line((16, 33), (26, 33)))]
ICONS["vim"] = [(S, "M24 7 L41 24 L24 41 L7 24 Z"), (S, line((17, 19), (24, 31), (31, 19)))]

# Office / mail
ICONS["libreoffice"] = [(S, "M13 7 H28 L36 15 V41 H13 Z"), (S, line((28, 7), (28, 15), (36, 15))),
                        (S, line((19, 24), (30, 24))), (S, line((19, 30), (30, 30))), (S, line((19, 36), (25, 36)))]
ICONS["onlyoffice"] = [(S, hexagon(24, 24, 17)), (S, circle(24, 24, 6))]
ICONS["thunderbird"] = [(S, rrect(7, 11, 34, 26, 5)), (S, line((9, 14), (24, 26), (39, 14)))]

# Graphics / media
ICONS["gimp"] = [(S, line((36, 8), (23, 21))),
                 (S, "M20 22 L26 28 C26 34 21 39 14 39 C10 39 8 38 8 38 C11 36 11 33 12 30 C13 26 16 22 20 22 Z")]
ICONS["krita"] = [(S, "M10 38 L12 30 L31 11 L37 17 L18 36 Z"), (S, line((27, 15), (33, 21))),
                  (S, line((12, 30), (18, 36))), (S, line((38, 28), (38, 36))), (S, line((34, 32), (42, 32)))]
ICONS["vlc"] = [(S, poly((20, 9), (28, 9), (37, 37), (11, 37))), (S, line((15.5, 22), (32.5, 22))),
                (S, line((13, 30), (35, 30))), (S, line((8, 41), (40, 41)))]
ICONS["kdenlive"] = [(S, rrect(7, 11, 34, 26, 5)), (S, line((17, 11), (17, 37))), (S, line((31, 11), (31, 37))),
                     (S, line((7, 19), (17, 19))), (S, line((7, 29), (17, 29))),
                     (S, line((31, 19), (41, 19))), (S, line((31, 29), (41, 29)))]
ICONS["claude"] = [(S, spokes(24, 24, 5, 17, (-90, 0, 90, 180))),
                   (S, spokes(24, 24, 5, 13.5, (-45, 45, 135, 225)))]

# Science / languages
ICONS["octave"] = [(S, line((10, 8), (10, 38), (40, 38))),
                   (S, "M14 30 C18 12 24 12 27 24 C30 35 35 33 39 17")]
ICONS["python"] = [(S, line((18, 14), (8, 24), (18, 34))), (S, line((30, 14), (40, 24), (30, 34))),
                   (S, line((27, 10), (21, 38)))]
ICONS["node"] = [(S, hexagon(24, 24, 17)), (S, line((18, 31), (18, 17), (30, 31), (30, 17)))]
ICONS["java"] = [(S, "M11 20 H33 V28 Q33 36 25 36 H19 Q11 36 11 28 Z"),
                 (S, "M33 22 H36 Q40 22 40 26 Q40 30 36 30 H33"),
                 (S, line((9, 41), (35, 41))),
                 (S, "M18 8 Q21 11 18 14"), (S, "M26 8 Q29 11 26 14")]
ICONS["go"] = [(S, "M34 17 A11 11 0 1 0 34 31 V25 H26"),
               (S, line((5, 19), (13, 19))), (S, line((3, 25), (11, 25))), (S, line((7, 31), (13, 31)))]
def _gear(cx, cy, teeth=8, r_in=12, r_out=16.5, tip=8.5, base=13.5):
    pts = []
    for i in range(teeth):
        a = 360.0 / teeth * i - 90
        pts += [polar(cx, cy, r_in, a - base), polar(cx, cy, r_out, a - tip),
                polar(cx, cy, r_out, a + tip), polar(cx, cy, r_in, a + base)]
    return poly(*pts)

ICONS["rust"] = [(S, _gear(24, 24)), (S, circle(24, 24, 4.5))]
ICONS["git"] = [(S, circle(14, 12, 4)), (S, circle(14, 36, 4)), (S, circle(34, 14, 4)),
                (S, line((14, 16), (14, 32))), (S, "M34 18 V20 Q34 28 26 28 H14")]
ICONS["wine"] = [(S, "M13 8 H35 Q35 26 24 28 Q13 26 13 8 Z"), (S, line((24, 28), (24, 39))),
                 (S, line((16, 41), (32, 41))), (S, line((14.5, 17), (33.5, 17)))]

# Toolchain / system
ICONS["gcc"] = [(S, rrect(13, 13, 22, 22, 4)), (S, circle(24, 24, 4)),
                (S, line((19, 7), (19, 13))), (S, line((24, 7), (24, 13))), (S, line((29, 7), (29, 13))),
                (S, line((19, 35), (19, 41))), (S, line((24, 35), (24, 41))), (S, line((29, 35), (29, 41))),
                (S, line((7, 19), (13, 19))), (S, line((7, 24), (13, 24))), (S, line((7, 29), (13, 29))),
                (S, line((35, 19), (41, 19))), (S, line((35, 24), (41, 24))), (S, line((35, 29), (41, 29)))]
ICONS["cmake"] = [(S, poly((24, 8), (41, 38), (7, 38))), (S, line((24, 8), (29, 38)))]
ICONS["htop"] = [(S, line((17, 30), (17, 23))), (S, line((24, 30), (24, 13))), (S, line((31, 30), (31, 19))),
                 (S, line((12, 37), (36, 37)))]
ICONS["btop"] = [(S, rrect(7, 9, 34, 25, 5)), (S, line((24, 34), (24, 40))), (S, line((16, 40), (32, 40))),
                 (S, line((12, 22), (18, 22), (21, 15), (26, 28), (29, 22), (36, 22)))]
ICONS["ssh"] = [(S, rrect(11, 21, 26, 19, 5)), (S, "M16 21 V15 Q16 8 24 8 Q32 8 32 15 V21"),
                (F, circle(24, 29.5, 2.4)), (S, line((24, 31), (24, 35)))]
ICONS["curl"] = [(S, line((17, 10), (17, 36))), (S, line((10, 29), (17, 36), (24, 29))),
                 (S, line((31, 38), (31, 12))), (S, line((24, 19), (31, 12), (38, 19)))]
ICONS["network"] = [(S, circle(24, 12, 4)), (S, circle(11, 36, 4)), (S, circle(37, 36, 4)),
                    (S, line((24, 16), (24, 26))), (S, line((24, 26), (13, 33))), (S, line((24, 26), (35, 33)))]
ICONS["tools"] = [(S, "M36 8 A9 9 0 0 0 28 20 L9 39 A3.5 3.5 0 0 0 14 44 L33 25 A9 9 0 0 0 40 12 L34 18 L30 17 L29 13 Z")]
ICONS["generic"] = [(S, rrect(8, 8, 14, 14, 4)), (S, rrect(26, 8, 14, 14, 4)),
                    (S, rrect(8, 26, 14, 14, 4)), (S, rrect(26, 26, 14, 14, 4))]

# Category fallbacks
ICONS["cat_browser"] = [(S, rrect(7, 10, 34, 28, 6)), (S, line((7, 19), (41, 19))),
                        (F, circle(13, 14.5, 1.6)), (F, circle(19, 14.5, 1.6))]
ICONS["cat_dev"] = [(S, "M19 9 Q14 9 14 14 V19 Q14 24 9 24 Q14 24 14 29 V34 Q14 39 19 39"),
                    (S, "M29 9 Q34 9 34 14 V19 Q34 24 39 24 Q34 24 34 29 V34 Q34 39 29 39")]
ICONS["cat_software"] = [(S, "M24 7 L39 15 V33 L24 41 L9 33 V15 Z"), (S, line((9, 15), (24, 23), (39, 15))),
                         (S, line((24, 23), (24, 41)))]
ICONS["cat_media"] = [(S, circle(24, 24, 16)), (S, poly((21, 17), (32, 24), (21, 31)))]
ICONS["cat_graphics"] = [(S, rrect(8, 9, 32, 30, 6)), (S, line((8, 33), (18, 23), (26, 30), (32, 25), (40, 32))),
                         (S, circle(32.5, 17, 3))]
ICONS["cat_science"] = [(S, "M20 8 H28"), (S, "M22 8 V19 L10.5 37.5 Q9 41 13 41 H35 Q39 41 37.5 37.5 L26 19 V8"),
                        (S, line((15, 31), (33, 31)))]
ICONS["cat_network"] = [(S, "M7 19 Q24 4 41 19"), (S, "M13.5 26 Q24 16 34.5 26"), (S, "M20 32.5 Q24 29 28 32.5"),
                        (F, circle(24, 38.5, 2.2))]
ICONS["cat_system"] = [(S, line((9, 14), (14, 14))), (S, line((22, 14), (39, 14))), (S, circle(18, 14, 3.4)),
                       (S, line((9, 24), (25, 24))), (S, line((34, 24), (39, 24))), (S, circle(29.5, 24, 3.4)),
                       (S, line((9, 34), (11, 34))), (S, line((19, 34), (39, 34))), (S, circle(15, 34, 3.4))]
ICONS["cat_windows"] = [(S, "M9 11 L21 9 V22 H9 Z"), (S, "M26 8.5 L39 6.5 V22 H26 Z"),
                        (S, "M9 26 H21 V39 L9 37 Z"), (S, "M26 26 H39 V41.5 L26 39.5 Z")]
ICONS["cat_tools"] = [(S, rrect(7, 10, 34, 28, 6)), (S, line((15, 19), (21, 24), (15, 29))),
                      (S, line((26, 30), (33, 30)))]

HEADER = """<?xml version="1.0" encoding="utf-8"?>
<!-- Launcher line mark (generated by scripts/launcher-icons/gen_app_icons.py).
     48-unit grid, one {w} stroke weight, round caps and joins, art inside a
     7..41 safe box. White on purpose: the badge tints the glyph at draw time,
     so the plate colour is the only identity colour. -->
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="48dp"
    android:height="48dp"
    android:viewportWidth="48"
    android:viewportHeight="48">
""".replace("{w}", fmt(STROKE))

def to_xml(elements):
    out = [HEADER]
    for kind, d in elements:
        if kind == S:
            out.append(f'    <path\n        android:pathData="{d}"\n        android:fillColor="#00000000"\n'
                       f'        android:strokeColor="#FFFFFFFF"\n        android:strokeWidth="{fmt(STROKE)}"\n'
                       f'        android:strokeLineCap="round"\n        android:strokeLineJoin="round" />\n')
        else:
            out.append(f'    <path\n        android:pathData="{d}"\n        android:fillColor="#FFFFFFFF" />\n')
    out.append("</vector>\n")
    return "".join(out)

def write_all(res_dir):
    for name, elements in ICONS.items():
        with open(os.path.join(res_dir, f"ic_app_{name}.xml"), "w", encoding="utf-8") as fh:
            fh.write(to_xml(elements))

# ---- preview rendering (matplotlib) ----------------------------------------------------
def parse(d):
    toks = re.findall(r"[MLHVCQAZ]|-?\d*\.?\d+", d)
    i, cur, start, segs = 0, (0, 0), (0, 0), []
    def num():
        nonlocal i
        v = float(toks[i]); i += 1; return v
    cmd = None
    while i < len(toks):
        if re.match(r"[A-Z]", toks[i]):
            cmd = toks[i]; i += 1
            if cmd == "Z":
                segs.append(("Z",)); cur = start; continue
        if cmd == "M":
            cur = (num(), num()); start = cur; segs.append(("M", cur)); cmd = "L"
        elif cmd == "L":
            cur = (num(), num()); segs.append(("L", cur))
        elif cmd == "H":
            cur = (num(), cur[1]); segs.append(("L", cur))
        elif cmd == "V":
            cur = (cur[0], num()); segs.append(("L", cur))
        elif cmd == "Q":
            c = (num(), num()); e = (num(), num()); segs.append(("Q", c, e)); cur = e
        elif cmd == "C":
            c1 = (num(), num()); c2 = (num(), num()); e = (num(), num()); segs.append(("C", c1, c2, e)); cur = e
        elif cmd == "A":
            rx, ry, rot, la, sw = num(), num(), num(), int(num()), int(num())
            e = (num(), num())
            segs.extend(arc_to_cubics(cur, rx, ry, rot, la, sw, e)); cur = e
    return segs

def arc_to_cubics(p0, rx, ry, phi, la, sw, p1):
    x1, y1 = p0; x2, y2 = p1
    if rx == 0 or ry == 0 or p0 == p1:
        return [("L", p1)]
    phi = math.radians(phi); cp, sp = math.cos(phi), math.sin(phi)
    dx, dy = (x1 - x2) / 2, (y1 - y2) / 2
    x1p, y1p = cp * dx + sp * dy, -sp * dx + cp * dy
    rx, ry = abs(rx), abs(ry)
    lam = x1p ** 2 / rx ** 2 + y1p ** 2 / ry ** 2
    if lam > 1:
        rx *= math.sqrt(lam); ry *= math.sqrt(lam)
    num = rx ** 2 * ry ** 2 - rx ** 2 * y1p ** 2 - ry ** 2 * x1p ** 2
    den = rx ** 2 * y1p ** 2 + ry ** 2 * x1p ** 2
    co = math.sqrt(max(0, num / den)) * (-1 if la == sw else 1)
    cxp, cyp = co * rx * y1p / ry, -co * ry * x1p / rx
    cx = cp * cxp - sp * cyp + (x1 + x2) / 2
    cy = sp * cxp + cp * cyp + (y1 + y2) / 2
    def ang(ux, uy, vx, vy):
        a = math.atan2(ux * vy - uy * vx, ux * vx + uy * vy); return a
    th1 = ang(1, 0, (x1p - cxp) / rx, (y1p - cyp) / ry)
    dth = ang((x1p - cxp) / rx, (y1p - cyp) / ry, (-x1p - cxp) / rx, (-y1p - cyp) / ry)
    if not sw and dth > 0: dth -= 2 * math.pi
    if sw and dth < 0: dth += 2 * math.pi
    n = max(1, int(math.ceil(abs(dth) / (math.pi / 2))))
    seg = dth / n; out = []
    t = 4 / 3 * math.tan(seg / 4)
    for k in range(n):
        a1 = th1 + k * seg; a2 = a1 + seg
        def pt(a, d=0):
            ex, ey = rx * math.cos(a), ry * math.sin(a)
            return ex, ey
        e1 = (rx * math.cos(a1), ry * math.sin(a1)); e2 = (rx * math.cos(a2), ry * math.sin(a2))
        d1 = (-rx * math.sin(a1), ry * math.cos(a1)); d2 = (-rx * math.sin(a2), ry * math.cos(a2))
        c1 = (e1[0] + t * d1[0], e1[1] + t * d1[1]); c2 = (e2[0] - t * d2[0], e2[1] - t * d2[1])
        def tr(p): return (cp * p[0] - sp * p[1] + cx, sp * p[0] + cp * p[1] + cy)
        out.append(("C", tr(c1), tr(c2), tr(e2)))
    return out

def mpl_path(d):
    from matplotlib.path import Path
    verts, codes = [], []
    for s in parse(d):
        k = s[0]
        if k == "M": verts.append(s[1]); codes.append(Path.MOVETO)
        elif k == "L": verts.append(s[1]); codes.append(Path.LINETO)
        elif k == "Q": verts += [s[1], s[2]]; codes += [Path.CURVE3] * 2
        elif k == "C": verts += [s[1], s[2], s[3]]; codes += [Path.CURVE4] * 3
        elif k == "Z": verts.append((0, 0)); codes.append(Path.CLOSEPOLY)
    return Path(verts, codes)

if __name__ == "__main__":
    here = os.path.dirname(os.path.abspath(__file__))
    res = os.path.normpath(os.path.join(here, "..", "..", "app", "src", "main", "res", "drawable"))
    if "--no-write" not in sys.argv:
        write_all(res)
        print(f"wrote {len(ICONS)} drawables to {res}")
