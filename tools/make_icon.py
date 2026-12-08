#!/usr/bin/env python3
"""Generates the SI Bridge launcher icon: an orienteering control kite (flag) with a
Bluetooth rune below it.

Everything is drawn as flat, bold shapes so the mark still reads at 48 px.

Run:  python3 tools/make_icon.py
Output (all committed, so a plain `gradle assembleRelease` needs no Python):
  app/src/main/res/mipmap-*/ic_launcher.png             legacy launcher icon
  app/src/main/res/mipmap-*/ic_launcher_foreground.png  adaptive foreground (safe zone padded)
  app/src/main/res/drawable/ic_logo.png                 in-app header logo
  docs/icon-512.png                                     store/README artwork
  docs/preview-icon.png                                 size preview strip (README)
"""
import os

from PIL import Image, ImageDraw

HERE = os.path.dirname(os.path.abspath(__file__))
RES = os.path.join(HERE, "..", "app", "src", "main", "res")
DOCS = os.path.join(HERE, "..", "docs")

BG_TOP = (15, 26, 44)
BG_BOTTOM = (26, 45, 72)
KITE_WHITE = (250, 250, 250)
KITE_ORANGE = (232, 84, 32)   # IOF control-flag orange
BT = (86, 170, 255)


def _draw_art(px):
    """The mark itself on a transparent canvas of px x px (drawn in a 1024-box)."""
    u = px / 1024.0
    img = Image.new("RGBA", (px, px), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)

    def p(x, y):
        return (x * u, y * u)

    # Orienteering control kite (flag) on its pole: square split by both diagonals —
    # top/bottom white, left/right orange — the flag every orienteer reads as a control.
    kl, kt, kr, kb = 268, 30, 748, 510
    cx0, cy0 = (kl + kr) / 2.0, (kt + kb) / 2.0

    # pole first, its right edge touching the flag's left edge
    d.line([p(kl - 16, -10), p(kl - 16, 630)], fill=KITE_WHITE + (255,), width=int(32 * u))

    d.polygon([p(kl, kt), p(kr, kt), p(cx0, cy0)], fill=KITE_WHITE + (255,))
    d.polygon([p(kl, kb), p(kr, kb), p(cx0, cy0)], fill=KITE_WHITE + (255,))
    d.polygon([p(kl, kt), p(kl, kb), p(cx0, cy0)], fill=KITE_ORANGE + (255,))
    d.polygon([p(kr, kt), p(kr, kb), p(cx0, cy0)], fill=KITE_ORANGE + (255,))
    # thin outline keeps the flag crisp against the dark background at small sizes
    d.line([p(kl, kt), p(kr, kt), p(kr, kb), p(kl, kb), p(kl, kt)],
           fill=KITE_WHITE + (255,), width=int(16 * u), joint="curve")

    # Bluetooth rune under the flag
    cx, top, bot, w = cx0, 636, 1014, 112
    mid = top + (bot - top) * 0.5
    sw = int(62 * u)
    d.line([p(cx, top), p(cx, bot)], fill=BT + (255,), width=sw)
    d.line([p(cx, top), p(cx + w, top + (bot - top) * 0.25), p(cx - w, mid)],
           fill=BT + (255,), width=sw, joint="curve")
    d.line([p(cx, bot), p(cx + w, bot - (bot - top) * 0.25), p(cx - w, mid)],
           fill=BT + (255,), width=sw, joint="curve")
    return img


_ART = None


def art():
    global _ART
    if _ART is None:
        _ART = _draw_art(2048)
        bbox = _ART.getbbox()
        _ART = _ART.crop(bbox)
        # max radius of an opaque pixel from the mark's centre
        a = _ART.getchannel("A").point(lambda v: 255 if v > 24 else 0)
        b = a.getbbox()
        cx, cy = (b[0] + b[2]) / 2.0, (b[1] + b[3]) / 2.0
        w, h = _ART.size
        mx = 0
        px = a.load()
        step = 4
        for y in range(0, h, step):
            for x in range(0, w, step):
                if px[x, y]:
                    r = ((x - cx) ** 2 + (y - cy) ** 2) ** 0.5
                    if r > mx:
                        mx = r
        _ART.info["maxr"] = mx
        _ART.info["c"] = (cx, cy)
    return _ART


def mark(size, background=True, max_radius=0.46):
    """Icon at `size` px. `max_radius` = furthest painted pixel as a fraction of the
    canvas width (0.5 = touching the edges). Adaptive icons need <= 0.305 (66dp safe zone)."""
    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    if background:
        bg = Image.new("RGBA", (size, size), BG_BOTTOM + (255,))
        d = ImageDraw.Draw(bg)
        for y in range(size):
            k = y / max(size - 1, 1)
            d.line([(0, y), (size, y)], fill=(int(BG_TOP[0] + (BG_BOTTOM[0] - BG_TOP[0]) * k),
                                             int(BG_TOP[1] + (BG_BOTTOM[1] - BG_TOP[1]) * k),
                                             int(BG_TOP[2] + (BG_BOTTOM[2] - BG_TOP[2]) * k), 255))
        mask = Image.new("L", (size, size), 0)
        ImageDraw.Draw(mask).rounded_rectangle([0, 0, size - 1, size - 1],
                                               radius=int(size * 0.215), fill=255)
        img.alpha_composite(bg)
        img.putalpha(mask)

    a = art()
    target = max_radius * size
    scale = target / max(a.info["maxr"], 1)
    w = max(1, int(a.size[0] * scale))
    h = max(1, int(a.size[1] * scale))
    piece = a.resize((w, h), Image.LANCZOS)
    cx, cy = a.info["c"]
    ox = int(size / 2 - cx * scale)
    oy = int(size / 2 - cy * scale)
    layer = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    layer.alpha_composite(piece, (ox, oy))
    if background:
        layer.putalpha(Image.composite(layer.getchannel("A"), Image.new("L", (size, size), 0),
                                       img.getchannel("A")))
    img.alpha_composite(layer)
    return img


def main():
    legacy = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}
    adaptive = {"mdpi": 108, "hdpi": 162, "xhdpi": 216, "xxhdpi": 324, "xxxhdpi": 432}

    for dpi, px in legacy.items():
        out = os.path.join(RES, "mipmap-" + dpi)
        os.makedirs(out, exist_ok=True)
        mark(px, background=True, max_radius=0.44).save(os.path.join(out, "ic_launcher.png"))

    # Adaptive foreground: 108dp canvas, artwork kept inside the central 66dp safe zone.
    for dpi, px in adaptive.items():
        out = os.path.join(RES, "mipmap-" + dpi)
        os.makedirs(out, exist_ok=True)
        mark(px, background=False, max_radius=0.30).save(
            os.path.join(out, "ic_launcher_foreground.png"))

    os.makedirs(os.path.join(RES, "drawable"), exist_ok=True)
    mark(168, background=False, max_radius=0.47).save(os.path.join(RES, "drawable", "ic_logo.png"))

    os.makedirs(DOCS, exist_ok=True)
    mark(512, background=True, max_radius=0.44).save(os.path.join(DOCS, "icon-512.png"))

    strip = Image.new("RGBA", (48 + 72 + 96 + 192 + 70, 220), (110, 110, 110, 255))
    x = 8
    for n in (48, 72, 96, 192):
        im = mark(n, background=True, max_radius=0.44)
        strip.alpha_composite(im, (x, (220 - n) // 2))
        x += n + 10
    strip.save(os.path.join(DOCS, "preview-icon.png"))
    print("icon written")


if __name__ == "__main__":
    main()
