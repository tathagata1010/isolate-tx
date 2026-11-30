#!/usr/bin/env python3
"""
Generates every Isolate diagram twice from one description:

  docs/diagrams/<name>.excalidraw   editable source: open at https://excalidraw.com (File > Open)
  docs/diagrams/<name>.svg          hand-drawn render that GitHub shows inline in the README

Run:  python tools/diagrams/generate.py
The Virgil font (SIL Open Font License, from the Excalidraw project) is embedded in each SVG.
"""
import base64
import json
import math
import random
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / "docs" / "diagrams"
FONT = Path(__file__).with_name("Virgil.woff2")

INK = "#1e1e1e"
C = {
    "blue": "#a5d8ff", "green": "#b2f2bb", "yellow": "#ffec99", "red": "#ffc9c9",
    "purple": "#d0bfff", "orange": "#ffd8a8", "gray": "#e9ecef", "teal": "#96f2d7",
    "white": "#ffffff", "none": "transparent",
}
FONT_STACK = "Virgil, 'Segoe Print', 'Comic Sans MS', 'Bradley Hand', cursive"


def esc(s):
    return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")


class Diagram:
    def __init__(self, name, width, height, seed=7):
        self.name, self.w, self.h = name, width, height
        self.rnd = random.Random(seed)
        self.els = []          # excalidraw elements
        self.svg = []          # svg fragments
        self.n = 0

    # ---------- helpers ----------
    def _id(self, prefix):
        self.n += 1
        return f"{prefix}-{self.n}"

    def _base(self, kind, x, y, w, h, stroke=INK, fill="transparent", dashed=False, rounded=False):
        return {
            "id": self._id(kind), "type": kind, "x": x, "y": y, "width": w, "height": h,
            "angle": 0, "strokeColor": stroke, "backgroundColor": fill, "fillStyle": "solid",
            "strokeWidth": 2, "strokeStyle": "dashed" if dashed else "solid", "roughness": 1,
            "opacity": 100, "groupIds": [], "frameId": None,
            "roundness": {"type": 3} if rounded else None,
            "seed": self.rnd.randint(1, 2**31), "version": 1,
            "versionNonce": self.rnd.randint(1, 2**31), "isDeleted": False,
            "boundElements": [], "updated": 1764400000000, "link": None, "locked": False,
        }

    def _j(self, amount=1.6):
        return self.rnd.uniform(-amount, amount)

    def _rough_seg(self, x1, y1, x2, y2, stroke=INK, width=1.8, dashed=False):
        if dashed:
            self.svg.append(
                f'<path d="M{x1:.1f} {y1:.1f} L{x2:.1f} {y2:.1f}" stroke="{stroke}" '
                f'stroke-width="{width}" stroke-dasharray="9 7" fill="none" stroke-linecap="round"/>')
            return
        length = math.hypot(x2 - x1, y2 - y1)
        bow = min(3.0, length / 60)
        for _ in range(2):
            mx = (x1 + x2) / 2 + self._j(bow)
            my = (y1 + y2) / 2 + self._j(bow)
            self.svg.append(
                f'<path d="M{x1 + self._j():.1f} {y1 + self._j():.1f} Q{mx:.1f} {my:.1f} '
                f'{x2 + self._j():.1f} {y2 + self._j():.1f}" stroke="{stroke}" stroke-width="{width}" '
                f'fill="none" stroke-linecap="round" opacity="0.9"/>')

    def _text_size(self, text, size):
        lines = text.split("\n")
        return max(len(l) for l in lines) * size * 0.56, len(lines) * size * 1.25

    def _svg_text(self, cx, top, text, size, color=INK, anchor="middle", weight="normal"):
        lines = text.split("\n")
        spans = "".join(
            f'<tspan x="{cx:.1f}" dy="{(0 if i == 0 else size * 1.25):.1f}">{esc(l)}</tspan>'
            for i, l in enumerate(lines))
        self.svg.append(
            f'<text x="{cx:.1f}" y="{top + size:.1f}" font-family="{FONT_STACK}" font-size="{size}" '
            f'fill="{color}" text-anchor="{anchor}" font-weight="{weight}">{spans}</text>')

    # ---------- primitives ----------
    def text(self, x, y, text, size=18, color=INK, align="left", container=None):
        w, h = self._text_size(text, size)
        left = x if align == "left" else (x - w / 2 if align == "center" else x - w)
        el = self._base("text", left, y, w, h, stroke=color)
        el.update({
            "text": text, "originalText": text, "fontSize": size, "fontFamily": 1,
            "textAlign": align, "verticalAlign": "middle" if container else "top",
            "containerId": container, "lineHeight": 1.25, "autoResize": True,
        })
        self.els.append(el)
        anchor = {"left": "start", "center": "middle", "right": "end"}[align]
        self._svg_text(x, y, text, size, color, anchor)
        return el

    def box(self, x, y, w, h, label="", fill="white", size=17, dashed=False, title=None):
        el = self._base("rectangle", x, y, w, h, fill=C[fill], dashed=dashed, rounded=True)
        self.els.append(el)
        if fill != "none":
            pts = [(x + 2 + self._j(1), y + 2 + self._j(1)), (x + w - 2 + self._j(1), y + 2 + self._j(1)),
                   (x + w - 2 + self._j(1), y + h - 2 + self._j(1)), (x + 2 + self._j(1), y + h - 2 + self._j(1))]
            d = "M" + " L".join(f"{px:.1f} {py:.1f}" for px, py in pts) + " Z"
            self.svg.append(f'<path d="{d}" fill="{C[fill]}" stroke="none"/>')
        for (ax, ay), (bx, by) in [((x, y), (x + w, y)), ((x + w, y), (x + w, y + h)),
                                   ((x + w, y + h), (x, y + h)), ((x, y + h), (x, y))]:
            self._rough_seg(ax, ay, bx, by, dashed=dashed)
        if title:
            self.text(x + 14, y + 8, title, size=size + 1, color="#495057")
        if label:
            tw, th = self._text_size(label, size)
            t = self.text(x + w / 2, y + (h - th) / 2, label, size=size, align="center", container=el["id"])
            el["boundElements"].append({"type": "text", "id": t["id"]})
        return {"x": x, "y": y, "w": w, "h": h, "cx": x + w / 2, "cy": y + h / 2,
                "top": y, "bottom": y + h, "left": x, "right": x + w}

    def ellipse(self, cx, cy, rx, ry, fill="white", label="", size=17):
        el = self._base("ellipse", cx - rx, cy - ry, 2 * rx, 2 * ry, fill=C[fill])
        self.els.append(el)
        self.svg.append(f'<ellipse cx="{cx}" cy="{cy}" rx="{rx}" ry="{ry}" fill="{C[fill]}" stroke="none"/>')
        for _ in range(2):
            self.svg.append(
                f'<ellipse cx="{cx + self._j(1.2):.1f}" cy="{cy + self._j(1.2):.1f}" rx="{rx + self._j(1.5):.1f}" '
                f'ry="{ry + self._j(1.5):.1f}" fill="none" stroke="{INK}" stroke-width="1.8" opacity="0.9"/>')
        if label:
            tw, th = self._text_size(label, size)
            self.text(cx, cy - th / 2, label, size=size, align="center")

    def arrow(self, pts, label=None, dashed=False, color=INK, size=15, label_at=0.5, label_dy=-22,
              head=True):
        x0, y0 = pts[0]
        rel = [[px - x0, py - y0] for px, py in pts]
        xs, ys = [p[0] for p in rel], [p[1] for p in rel]
        el = self._base("arrow" if head else "line", x0, y0, max(xs) - min(xs), max(ys) - min(ys),
                        stroke=color, dashed=dashed)
        el.update({"points": rel, "lastCommittedPoint": None, "startBinding": None, "endBinding": None,
                   "startArrowhead": None, "endArrowhead": "arrow" if head else None,
                   "roundness": {"type": 2}, "elbowed": False})
        self.els.append(el)
        for (ax, ay), (bx, by) in zip(pts, pts[1:]):
            self._rough_seg(ax, ay, bx, by, stroke=color, dashed=dashed)
        if head:
            (ax, ay), (bx, by) = pts[-2], pts[-1]
            ang = math.atan2(by - ay, bx - ax)
            for side in (-1, 1):
                hx = bx - 14 * math.cos(ang + side * 0.42)
                hy = by - 14 * math.sin(ang + side * 0.42)
                self._rough_seg(hx, hy, bx, by, stroke=color)
        if label:
            # place label at a fraction of the total path length
            segs = list(zip(pts, pts[1:]))
            total = sum(math.hypot(b[0] - a[0], b[1] - a[1]) for a, b in segs)
            target, acc = total * label_at, 0.0
            lx, ly = pts[0]
            for a, b in segs:
                seg = math.hypot(b[0] - a[0], b[1] - a[1])
                if acc + seg >= target and seg > 0:
                    f = (target - acc) / seg
                    lx, ly = a[0] + (b[0] - a[0]) * f, a[1] + (b[1] - a[1]) * f
                    break
                acc += seg
            tw, th = self._text_size(label, size)
            if label_dy == "right":
                self.text(lx + 10, ly - th / 2, label, size=size, color=color, align="left")
                return
            top = ly + label_dy if label_dy < 0 else ly + label_dy
            if label_dy < 0:
                top = ly - th - 4
            self.svg.append(f'<rect x="{lx - tw / 2 - 4:.1f}" y="{top - 1:.1f}" width="{tw + 8:.1f}" '
                            f'height="{th + 2:.1f}" fill="#ffffff" opacity="0.85" rx="4"/>')
            self.text(lx, top, label, size=size, color=color, align="center")

    # ---------- output ----------
    def save(self):
        OUT.mkdir(parents=True, exist_ok=True)
        doc = {"type": "excalidraw", "version": 2, "source": "https://excalidraw.com",
               "elements": self.els,
               "appState": {"gridSize": None, "viewBackgroundColor": "#ffffff"}, "files": {}}
        (OUT / f"{self.name}.excalidraw").write_text(json.dumps(doc, indent=1), encoding="utf-8")
        font_css = ""
        if FONT.exists():
            b64 = base64.b64encode(FONT.read_bytes()).decode()
            font_css = (f"@font-face{{font-family:Virgil;src:url(data:font/woff2;base64,{b64}) "
                        f"format('woff2');}}")
        svg = (f'<svg xmlns="http://www.w3.org/2000/svg" width="{self.w}" height="{self.h}" '
               f'viewBox="0 0 {self.w} {self.h}"><style>{font_css}</style>'
               f'<rect width="100%" height="100%" rx="18" fill="#ffffff"/>' + "".join(self.svg) + "</svg>")
        (OUT / f"{self.name}.svg").write_text(svg, encoding="utf-8")
        print(f"wrote {self.name}.svg + .excalidraw ({len(self.els)} elements)")


# =====================================================================
#  1. The problem: lost update and write skew
# =====================================================================
def anomalies():
    d = Diagram("anomalies", 1200, 640, seed=11)
    d.text(600, 22, "Two ways concurrent agents corrupt data (no Isolate)", size=28, align="center")

    for px, title, store, a, b, ra, rb, wa, wb, result in [
        (30, "1. Lost update", "approved = 7", "Agent A", "Agent B", "reads 7", "reads 7",
         "writes 8", "writes 8", "approved = 8\nexpected 9: one approval lost"),
        (615, "2. Write skew", "on call:\nAlice, Bob", "Alice's agent", "Bob's agent",
         "sees 2 on call", "sees 2 on call", "Alice off", "Bob off",
         "nobody on call\nrule 'at least one' broken"),
    ]:
        d.box(px, 70, 555, 520, fill="none", dashed=True, title=title)
        A = d.box(px + 25, 130, 140, 54, a, fill="blue")
        S = d.box(px + 205, 130, 145, 54, store, fill="yellow", size=16)
        B = d.box(px + 390, 130, 140, 54, b, fill="purple")
        for col in (A, S, B):
            d.arrow([(col["cx"], col["bottom"] + 4), (col["cx"], 470)], dashed=True, head=False,
                    color="#adb5bd")
        d.arrow([(S["cx"] - 4, 225), (A["cx"] + 4, 225)], ra, size=14)
        d.arrow([(S["cx"] + 4, 265), (B["cx"] - 4, 265)], rb, size=14)
        d.box(A["cx"] - 62, 295, 124, 44, "LLM thinks\n20 s ...", fill="gray", size=14)
        d.box(B["cx"] - 62, 295, 124, 44, "LLM thinks\n20 s ...", fill="gray", size=14)
        d.arrow([(A["cx"] + 4, 385), (S["cx"] - 4, 385)], wa, size=14)
        d.arrow([(B["cx"] - 4, 425), (S["cx"] + 4, 425)], wb, size=14)
        d.box(px + 115, 490, 325, 70, result, fill="red", size=16)

    d.box(250, 600 - 2, 700, 34, "Isolate:  SNAPSHOT stops lost updates  ·  SERIALIZABLE stops write skew",
          fill="green", size=16)
    d.save()


# =====================================================================
#  2. Architecture
# =====================================================================
def architecture():
    d = Diagram("architecture", 1240, 900, seed=21)
    d.text(620, 20, "Isolate architecture (phase 1)", size=30, align="center")

    agents = [d.box(x, 80, 190, 56, n, fill="blue") for x, n in
              [(250, "Triage agent"), (525, "Billing agent"), (800, "Ops agent")]]
    sdk = d.box(140, 190, 960, 56,
                "Agent SDK:  begin · read · write · eager · afterCommit · commit · run(retry)", fill="blue")
    for a in agents:
        d.arrow([(a["cx"], a["bottom"] + 2), (a["cx"], sdk["top"] - 4)])

    d.box(50, 290, 1140, 290, fill="none", dashed=True, title="Transaction coordinator")
    clock = d.box(80, 345, 220, 90, "Hybrid logical clock\n+ safe watermark", fill="purple")
    cc = d.box(330, 345, 260, 90, "Concurrency control\nvalidator · commit stripes\nlazy wound-wait · contention",
               fill="yellow", size=16)
    pipe = d.box(620, 345, 270, 90, "Commit pipeline\nvalidate > log > apply > deliver", fill="green")
    rec = d.box(920, 345, 240, 90, "Recovery\nreplay the log", fill="orange")
    lease = d.box(80, 470, 220, 80, "Lease manager\nepochs = fencing", fill="gray")
    saga = d.box(330, 470, 260, 80, "Saga engine\nintent > run > compensate", fill="teal")
    outbox = d.box(620, 470, 270, 80, "Outbox\nirreversible effects", fill="red")
    metrics = d.box(920, 470, 240, 80, "Metrics\ntokens useful vs wasted", fill="gray")
    d.arrow([(sdk["cx"], sdk["bottom"] + 2), (sdk["cx"], 340)])
    d.arrow([(clock["right"] + 2, clock["cy"]), (cc["left"] - 4, cc["cy"])])
    d.arrow([(cc["right"] + 2, cc["cy"]), (pipe["left"] - 4, pipe["cy"])])
    d.arrow([(pipe["cx"], pipe["bottom"] + 2), (outbox["cx"], outbox["top"] - 4)])

    log = d.box(120, 640, 320, 86, "Transaction log\nappend-only · CRC32C · fsync\nfenced by epoch",
                fill="orange", size=16)
    adapters = d.box(500, 640, 330, 86, "Resource adapters\nversioned readAt(ts)\nidempotent, fenced apply",
                     fill="green", size=16)
    effects = d.box(890, 640, 290, 86, "Effect handlers\nidempotency key txId:seq", fill="red", size=16)
    d.arrow([(log["cx"], 583), (log["cx"], log["top"] - 4)], "1. commit record", label_dy="right")
    d.arrow([(adapters["cx"], 583), (adapters["cx"], adapters["top"] - 4)], "2. apply writes",
            label_dy="right")
    d.arrow([(effects["cx"], 583), (effects["cx"], effects["top"] - 4)], "3. deliver effects",
            label_dy="right")

    for x, w, n in [(470, 120, "Ticketing"), (605, 90, "CRM"), (710, 150, "Config store"),
                    (900, 270, "Email · Payments · Slack")]:
        e = d.box(x, 790, w, 50, n, fill="gray", size=16)
    d.arrow([(adapters["cx"], adapters["bottom"] + 2), (adapters["cx"], 785)])
    d.arrow([(effects["cx"], effects["bottom"] + 2), (effects["cx"], 785)])
    d.text(280, 800, "external systems with\nno transactions of their own", size=16, color="#495057",
           align="center")
    d.save()


# =====================================================================
#  3. Commit flow (sequence)
# =====================================================================
def commit_flow():
    d = Diagram("commit-flow", 1200, 900, seed=31)
    d.text(600, 18, "Life of a commit", size=30, align="center")
    cols = {"agent": 140, "coord": 385, "log": 625, "adapt": 860, "out": 1080}
    names = {"agent": ("Agent", "blue"), "coord": ("Coordinator", "green"), "log": ("Transaction log", "orange"),
             "adapt": ("Resource adapters", "yellow"), "out": ("Outbox / effects", "red")}
    for k, x in cols.items():
        n, f = names[k]
        d.box(x - 90, 70, 180, 52, n, fill=f, size=16)
        d.arrow([(x, 126), (x, 860)], dashed=True, head=False, color="#adb5bd")

    def msg(y, a, b, label, dashed=False, color=INK):
        xa, xb = cols[a], cols[b]
        s = 1 if xb > xa else -1
        d.arrow([(xa + 4 * s, y), (xb - 4 * s, y)], label, dashed=dashed, color=color, size=15)

    def note(y, col, text, fill="gray", w=230, h=48):
        d.box(cols[col] - w / 2, y, w, h, text, fill=fill, size=14)

    msg(170, "agent", "coord", "begin()")
    msg(215, "coord", "agent", "snapshot = safe watermark", dashed=True)
    msg(265, "agent", "adapt", "read(key) as of snapshot")
    msg(310, "adapt", "agent", "newest version <= snapshot", dashed=True)
    note(335, "agent", "LLM thinks ...\nwrites stay in a buffer", w=210)
    msg(420, "agent", "coord", "commit()")
    note(440, "coord", "lock stripes (sorted)\nvalidate vs version index", fill="yellow", w=240)
    msg(530, "coord", "log", "append Committed(writes, effects)")
    d.box(cols["log"] - 85, 545, 170, 36, "COMMIT POINT", fill="red", size=15)
    msg(625, "coord", "adapt", "apply(txId, epoch)")
    msg(675, "coord", "log", "append Applied")
    msg(725, "coord", "out", "deliver(key = txId:seq)")
    msg(775, "coord", "agent", "CommitResult(commitTs)", dashed=True)
    d.box(700, 790, 470, 70, "Crash after the commit point?\nRecovery replays the log and finishes the job.",
          fill="green", size=15)
    d.box(30, 790, 300, 70, "Conflict at validation?\nabort · compensate sagas · retry", fill="red", size=15)
    d.save()


# =====================================================================
#  4. Token-priced concurrency policy
# =====================================================================
def concurrency_policy():
    d = Diagram("concurrency-policy", 1200, 600, seed=41)
    d.text(600, 18, "Choosing a concurrency policy when aborts cost tokens", size=28, align="center")
    cards = [
        ("OPTIMISTIC", "blue", "work freely,\nvalidate at commit", "low contention", "hot keys: many aborts,\ntokens burned"),
        ("PESSIMISTIC", "purple", "lock each key on first\naccess, read the latest", "high contention",
         "cold keys: agents\nwait for nothing"),
        ("ADAPTIVE", "green", "lock only keys that are\nhot AND expensive", "mixed workloads",
         "contention shifts faster\nthan the estimate"),
    ]
    for i, (name, fill, how, wins, loses) in enumerate(cards):
        x = 40 + i * 385
        d.box(x, 80, 350, 270, fill=fill)
        d.text(x + 175, 95, name, size=24, align="center")
        d.text(x + 24, 140, "how", size=15, color="#495057")
        d.text(x + 24, 160, how, size=17)
        d.text(x + 24, 215, "wins", size=15, color="#2b8a3e")
        d.text(x + 24, 235, wins, size=17)
        d.text(x + 24, 268, "loses", size=15, color="#c92a2a")
        d.text(x + 24, 288, loses, size=17)
    d.box(130, 385, 940, 70,
          "ADAPTIVE locks a key  if  contention(key) x tokens at stake  >=  threshold\n"
          "contention = moving average of recent conflicts on that key", fill="yellow", size=18)
    d.box(130, 480, 940, 80,
          "Lazy wound-wait: wait for a busy holder; wound a younger holder only if it is blocked.\n"
          "Only blocked agents can deadlock, so paid LLM work is not thrown away. Age survives retries.",
          fill="gray", size=17)
    d.save()


# =====================================================================
#  5. Failover and fencing
# =====================================================================
def failover_fencing():
    d = Diagram("failover-fencing", 1240, 680, seed=51)
    d.text(620, 18, "Failover: why a zombie coordinator can't corrupt anything", size=28, align="center")
    lanes = [("Coordinator A\n(epoch 1)", 140, "blue"), ("Coordinator B\n(epoch 2)", 270, "purple"),
             ("Transaction log", 400, "orange"), ("Resource adapter", 520, "yellow")]
    for name, y, fill in lanes:
        d.box(30, y - 30, 200, 60, name, fill=fill, size=16)
        d.arrow([(240, y), (1210, y)], dashed=True, head=False, color="#ced4da")
    d.text(1210, 590, "time >", size=16, color="#868e96", align="right")

    d.box(270, 115, 150, 50, "commit tx 7", fill="green", size=16)
    d.box(290, 380, 110, 40, "append ok", fill="green", size=14)
    d.arrow([(345, 167), (345, 375)], "epoch 1", size=14, label_at=0.6)

    d.box(450, 112, 330, 56, "GC pause: 40 s frozen", fill="gray", size=16, dashed=True)

    d.box(470, 242, 170, 56, "lease expired:\nacquire epoch 2", fill="purple", size=15)
    d.box(470, 375, 170, 50, "EpochStarted(2)\nlog now fenced", fill="purple", size=14)
    d.arrow([(555, 300), (555, 370)])
    d.box(680, 242, 160, 56, "recover():\nreplay log", fill="purple", size=15)
    d.box(680, 495, 160, 50, "re-apply\n(epoch 2)", fill="purple", size=14)
    d.arrow([(760, 300), (760, 490)])

    d.box(870, 112, 170, 56, "wakes up,\ntries to commit", fill="blue", size=15)
    d.box(900, 375, 150, 50, "REJECTED\nepoch 1 < 2", fill="red", size=14)
    d.box(1060, 495, 140, 50, "REJECTED\nepoch 1 < 2", fill="red", size=14)
    d.arrow([(955, 170), (955, 370)], color="#c92a2a")
    d.arrow([(1010, 170), (1010, 330), (1130, 330), (1130, 490)], color="#c92a2a")

    d.box(170, 600, 900, 50,
          "Safety never depends on the zombie noticing. The log and adapters check the epoch themselves.",
          fill="green", size=16)
    d.save()


# =====================================================================
#  6. Transaction state machine
# =====================================================================
def state_machine():
    d = Diagram("tx-state-machine", 1240, 560, seed=61)
    d.text(620, 18, "Agent transaction states", size=28, align="center")
    d.ellipse(55, 175, 14, 14, fill="none")
    d.svg.append('<circle cx="55" cy="175" r="9" fill="#1e1e1e"/>')
    active = d.box(110, 145, 170, 60, "ACTIVE", fill="blue", size=20)
    val = d.box(420, 145, 190, 60, "VALIDATING", fill="yellow", size=20)
    com = d.box(760, 145, 190, 60, "COMMITTED", fill="green", size=20)
    done = d.box(1040, 140, 170, 70, "APPLIED +\nDELIVERED", fill="green", size=17)
    abing = d.box(420, 375, 190, 60, "ABORTING", fill="orange", size=20)
    abed = d.box(760, 375, 190, 60, "ABORTED", fill="red", size=20)

    d.arrow([(72, 175), (active["left"] - 4, 175)])
    d.arrow([(active["right"] + 2, 175), (val["left"] - 4, 175)], "commit()")
    d.arrow([(val["right"] + 2, 175), (com["left"] - 4, 175)], "log append")
    d.arrow([(com["right"] + 2, 175), (done["left"] - 4, 175)], "apply")
    d.arrow([(active["cx"], active["bottom"] + 2), (active["cx"], 405), (abing["left"] - 4, 405)],
            "abort() / wounded /\nlock timeout", label_at=0.72, size=14)
    d.arrow([(val["cx"], val["bottom"] + 2), (val["cx"], abing["top"] - 4)], "conflict / fenced",
            label_dy=10, size=14)
    d.arrow([(abing["right"] + 2, 405), (abed["left"] - 4, 405)], "compensate\nsagas in reverse", size=14)
    d.box(720, 245, 270, 66, "commit point: can no longer abort.\ncrash here => recovery finishes it",
          fill="gray", size=14)
    d.box(110, 470, 1100, 50,
          "Transactions without saga steps write nothing to the log until commit: read-only work is free.",
          fill="gray", size=16)
    d.save()


if __name__ == "__main__":
    for fn in (anomalies, architecture, commit_flow, concurrency_policy, failover_fencing, state_machine):
        fn()
