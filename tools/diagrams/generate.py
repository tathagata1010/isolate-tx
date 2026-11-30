#!/usr/bin/env python3
"""
Generates every Isolate diagram twice from one description:

  docs/diagrams/<name>.excalidraw   editable source: open at https://excalidraw.com (File > Open)
    docs/diagrams/<name>.svg          clean render that GitHub shows inline in the README

Run:  python tools/diagrams/generate.py
The SVGs use common system fonts and have no external asset dependencies.
"""
import json
import math
import random
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / "docs" / "diagrams"

INK = "#183247"
C = {
    "blue": "#dceafa", "green": "#def2e5", "yellow": "#fff1c9", "red": "#fbe3e0",
    "purple": "#e9e7f4", "orange": "#f8e6d3", "gray": "#eff2f5", "teal": "#ddf2ee",
    "white": "#ffffff", "none": "transparent",
}
FONT_STACK = "Arial, Helvetica, sans-serif"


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
            "strokeWidth": 1.5, "strokeStyle": "dashed" if dashed else "solid", "roughness": 0,
            "opacity": 100, "groupIds": [], "frameId": None,
            "roundness": {"type": 3} if rounded else None,
            "seed": self.rnd.randint(1, 2**31), "version": 1,
            "versionNonce": self.rnd.randint(1, 2**31), "isDeleted": False,
            "boundElements": [], "updated": 1764400000000, "link": None, "locked": False,
        }

    def _rough_seg(self, x1, y1, x2, y2, stroke=INK, width=1.8, dashed=False):
        if dashed:
            self.svg.append(
                f'<path d="M{x1:.1f} {y1:.1f} L{x2:.1f} {y2:.1f}" stroke="{stroke}" '
                f'stroke-width="{width}" stroke-dasharray="9 7" fill="none" stroke-linecap="round"/>')
            return
        self.svg.append(
            f'<path d="M{x1:.1f} {y1:.1f} L{x2:.1f} {y2:.1f}" stroke="{stroke}" '
            f'stroke-width="{width}" fill="none" stroke-linecap="round"/>')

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
            "text": text, "originalText": text, "fontSize": size, "fontFamily": 2,
            "textAlign": align, "verticalAlign": "middle" if container else "top",
            "containerId": container, "lineHeight": 1.25, "autoResize": True,
        })
        self.els.append(el)
        anchor = {"left": "start", "center": "middle", "right": "end"}[align]
        self._svg_text(x, y, text, size, color, anchor, "600" if size >= 24 else "normal")
        return el

    def box(self, x, y, w, h, label="", fill="white", size=17, dashed=False, title=None):
        el = self._base("rectangle", x, y, w, h, fill=C[fill], dashed=dashed, rounded=True)
        self.els.append(el)
        if fill != "none":
            self.svg.append(f'<rect x="{x}" y="{y}" width="{w}" height="{h}" rx="8" fill="{C[fill]}"/>')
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
        self.svg.append(
            f'<ellipse cx="{cx}" cy="{cy}" rx="{rx}" ry="{ry}" fill="none" '
            f'stroke="{INK}" stroke-width="1.8"/>')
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
        svg = (f'<svg xmlns="http://www.w3.org/2000/svg" width="{self.w}" height="{self.h}" '
             f'viewBox="0 0 {self.w} {self.h}">'
               f'<rect width="100%" height="100%" rx="18" fill="#ffffff"/>' + "".join(self.svg) + "</svg>")
        (OUT / f"{self.name}.svg").write_text(svg, encoding="utf-8")
        print(f"wrote {self.name}.svg + .excalidraw ({len(self.els)} elements)")


# =====================================================================
#  1. The problem: lost update and write skew
# =====================================================================
def anomalies():
    d = Diagram("anomalies", 1280, 720, seed=11)
    d.text(640, 20, "ISOLATE | Two agents, one refund budget", size=30, align="center")
    d.text(640, 62, "Both agents see $100. Each tries to approve a $70 refund.", size=18,
           color="#526473", align="center")

    d.box(30, 110, 600, 555, fill="white", title="WITHOUT CONFLICT CHECK")
    d.box(650, 110, 600, 555, fill="white", title="WITH ISOLATE SERIALIZABLE")

    for x, agent in [(65, "Agent A"), (355, "Agent B")]:
        d.box(x, 180, 220, 62, f"{agent} reads $100", fill="blue", size=18)
        d.arrow([(x + 110, 246), (x + 110, 278)])
        d.box(x, 282, 220, 62, "approves $70", fill="yellow", size=18)
        d.arrow([(x + 110, 348), (x + 110, 380)])
        d.box(x, 384, 220, 62, "records $30 left", fill="orange", size=18)

    d.box(65, 495, 510, 112, "$140 sent from a $100 budget\nRecorded balance: $30\n$40 overspent",
          fill="red", size=18)

    flow = [
        (180, "Both agents read $100", "blue"),
        (270, "Agent A commits: balance is $30", "green"),
        (360, "Agent B's write conflicts", "yellow"),
        (450, "Retry reads $30; refund is declined", "orange"),
    ]
    for y, label, fill in flow:
        d.box(710, y, 480, 58, label, fill=fill, size=18)
    for y in (242, 332, 422):
        d.arrow([(950, y), (950, y + 24)])
    d.box(710, 540, 480, 76, "One $70 refund sent\n$30 remains; budget respected", fill="green", size=18)
    d.save()


# =====================================================================
#  2. Architecture
# =====================================================================
def architecture():
    d = Diagram("architecture", 1240, 800, seed=21)
    d.text(620, 20, "ISOLATE | Where it fits", size=30, align="center")
    d.text(620, 62, "One coordinator keeps changes across agent tools from contradicting each other.",
           size=18, color="#526473", align="center")

    agents = [d.box(x, 115, 230, 58, name, fill="blue", size=18) for x, name in
              [(135, "Support agent A"), (505, "Support agent B"), (875, "Billing agent")]]
    api = d.box(170, 205, 900, 58, "Your Java code calls isolate.run(...)", fill="teal", size=19)
    for agent in agents:
        d.arrow([(agent["cx"], agent["bottom"] + 2), (agent["cx"], api["top"] - 4)])

    d.box(55, 300, 1130, 260, fill="white", title="ISOLATE COORDINATOR")
    steps = [
        (95, "1. Read a\nconsistent view", "blue"),
        (370, "2. Buffer proposed\nchanges", "yellow"),
        (645, "3. Check for\nconflicts", "orange"),
        (920, "4. Commit, then\napply changes", "green"),
    ]
    boxes = [d.box(x, 380, 225, 100, label, fill=fill, size=18) for x, label, fill in steps]
    for first, second in zip(boxes, boxes[1:]):
        d.arrow([(first["right"] + 3, first["cy"]), (second["left"] - 4, second["cy"])])
    d.text(620, 505, "Conflicts retry from fresh data. Queued payments run only after commit.",
           size=17, color="#526473", align="center")

    systems = [
        (115, "Ticket / CRM data", "gray", [(960, 562), (960, 590), (240, 590), (240, 646)], None),
        (495, "Account budget", "yellow", [(1030, 562), (1030, 615), (620, 615), (620, 646)], None),
        (875, "Payment service", "red", [(1100, 562), (1100, 646)], "after commit"),
    ]
    for x, label, fill, route, effect_label in systems:
        d.box(x, 650, 250, 62, label, fill=fill, size=18)
        d.arrow(route, effect_label, size=14, label_dy="right")
    d.text(620, 740, "Isolate coordinates systems that do not share a database transaction.",
           size=17, color="#526473", align="center")
    d.save()


# =====================================================================
#  3. Commit flow (sequence)
# =====================================================================
def commit_flow():
    d = Diagram("commit-flow", 1240, 790, seed=31)
    d.text(620, 18, "ISOLATE | One refund, from request to payment", size=30, align="center")
    d.text(620, 58, "The payment is not released until the budget change is committed.",
           size=18, color="#526473", align="center")
    cols = {"agent": 140, "coord": 385, "log": 625, "adapt": 860, "out": 1090}
    names = {"agent": ("Support agent", "blue"), "coord": ("Isolate", "teal"), "log": ("Commit log", "orange"),
             "adapt": ("Budget store", "yellow"), "out": ("Refund handler", "red")}
    for key, x in cols.items():
        name, fill = names[key]
        d.box(x - 90, 92, 180, 52, name, fill=fill, size=16)
        d.arrow([(x, 148), (x, 675)], dashed=True, head=False, color="#aab7c2")

    def msg(y, sender, receiver, label, dashed=False):
        start, end = cols[sender], cols[receiver]
        direction = 1 if end > start else -1
        d.arrow([(start + 4 * direction, y), (end - 4 * direction, y)], label,
                dashed=dashed, size=15)

    def note(y, column, text, fill="gray", width=230, height=48):
        d.box(cols[column] - width / 2, y, width, height, text, fill=fill, size=14)

    msg(185, "agent", "coord", "request $70 refund")
    msg(230, "coord", "adapt", "read available balance")
    msg(275, "adapt", "coord", "$100 available", dashed=True)
    note(300, "agent", "Agent decides to approve\nchanges stay buffered", width=210)
    msg(385, "agent", "coord", "commit approval")
    note(405, "coord", "Check: did another agent\nchange this balance?", fill="yellow", width=240)
    msg(480, "coord", "log", "record $30 balance + refund")
    d.box(cols["log"] - 88, 495, 176, 38, "DURABLE COMMIT", fill="green", size=15)
    msg(555, "coord", "adapt", "apply $30 balance")
    msg(600, "coord", "out", "send $70 after commit")
    msg(645, "coord", "agent", "approved", dashed=True)
    d.box(30, 690, 565, 70, "Second agent: conflict → retry → sees $30 → decline", fill="yellow", size=16)
    d.box(645, 690, 565, 70, "Crash after commit? Recovery finishes the recorded work.",
          fill="gray", size=16)
    d.save()


# =====================================================================
#  4. Token-priced concurrency policy
# =====================================================================
def concurrency_policy():
    d = Diagram("concurrency-policy", 1200, 600, seed=41)
    d.text(600, 18, "ISOLATE | How agents share busy data", size=30, align="center")
    d.text(600, 55, "Each policy protects correctness; they trade waiting against repeated work.",
           size=18, color="#526473", align="center")
    cards = [
        ("OPTIMISTIC", "blue", "Try the change;\ncheck before commit", "Rare conflicts", "May repeat paid\nagent work"),
        ("PESSIMISTIC", "purple", "Wait for a lock\nbefore changing data", "Busy shared keys", "Other agents\nmay wait"),
        ("ADAPTIVE", "green", "Lock hot keys when\nwork is expensive", "Mixed workloads", "Adjusts from\nrecent conflicts"),
    ]
    for i, (name, fill, how, wins, loses) in enumerate(cards):
        x = 40 + i * 385
        d.box(x, 80, 350, 270, fill=fill)
        d.text(x + 175, 95, name, size=24, align="center")
        d.text(x + 24, 140, "HOW IT WORKS", size=14, color="#526473")
        d.text(x + 24, 160, how, size=17)
        d.text(x + 24, 215, "GOOD FIT", size=14, color="#287a52")
        d.text(x + 24, 235, wins, size=17)
        d.text(x + 24, 268, "TRADE-OFF", size=14, color="#a23a36")
        d.text(x + 24, 288, loses, size=17)
    d.box(130, 390, 940, 90,
          "Every policy checks for conflicts before commit.\nThe policy changes cost and waiting, not the safety rule.",
          fill="teal", size=18)
    d.text(600, 515, "Use optimistic for quiet data; consider locks when agents repeatedly collide.",
           size=17, color="#526473", align="center")
    d.save()


# =====================================================================
#  5. Failover and fencing
# =====================================================================
def failover_fencing():
    d = Diagram("failover-fencing", 1240, 680, seed=51)
    d.text(620, 18, "ISOLATE | A paused coordinator cannot write stale data", size=28, align="center")
    d.text(620, 55, "A new coordinator takes over; the log and stores reject the old epoch.",
           size=18, color="#526473", align="center")
    lanes = [("Coordinator A\nepoch 1", 140, "blue"), ("Coordinator B\nepoch 2", 270, "purple"),
             ("Commit log", 400, "orange"), ("Data store", 520, "yellow")]
    for name, y, fill in lanes:
        d.box(30, y - 30, 200, 60, name, fill=fill, size=16)
        d.arrow([(240, y), (1210, y)], dashed=True, head=False, color="#ced4da")
    d.text(1210, 590, "time >", size=16, color="#526473", align="right")

    d.box(270, 115, 150, 50, "commit tx 7", fill="green", size=16)
    d.box(290, 380, 110, 40, "append ok", fill="green", size=14)
    d.arrow([(345, 167), (345, 375)], "epoch 1", size=14, label_at=0.6)

    d.box(450, 112, 330, 56, "Coordinator A pauses", fill="gray", size=16, dashed=True)

    d.box(470, 242, 170, 56, "B takes over\nepoch 2", fill="purple", size=15)
    d.box(470, 375, 170, 50, "Log accepts\nepoch 2", fill="purple", size=14)
    d.arrow([(555, 300), (555, 370)])
    d.box(680, 242, 160, 56, "B recovers\ncommitted work", fill="purple", size=15)
    d.box(680, 495, 160, 50, "Apply with\nepoch 2", fill="purple", size=14)
    d.arrow([(760, 300), (760, 490)])

    d.box(870, 112, 170, 56, "A wakes and\ntries an old write", fill="blue", size=15)
    d.box(900, 375, 150, 50, "REJECTED\nstale epoch", fill="red", size=14)
    d.box(1060, 495, 140, 50, "REJECTED\nstale epoch", fill="red", size=14)
    d.arrow([(955, 170), (955, 370)], color="#c92a2a")
    d.arrow([(1010, 170), (1010, 330), (1130, 330), (1130, 490)], color="#c92a2a")

    d.box(170, 600, 900, 50,
          "Safety is enforced by the log and data store, not by the old coordinator behaving correctly.",
          fill="green", size=16)
    d.save()


# =====================================================================
#  6. Transaction state machine
# =====================================================================
def state_machine():
        d = Diagram("tx-state-machine", 1240, 560, seed=61)
        d.text(620, 18, "ISOLATE | A transaction's lifecycle", size=30, align="center")
        d.text(620, 55, "Before commit, a conflict can retry. After commit, recovery finishes the work.",
           size=18, color="#526473", align="center")
        d.ellipse(55, 175, 14, 14, fill="none")
        d.svg.append('<circle cx="55" cy="175" r="9" fill="#183247"/>')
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
        d.arrow([(abing["right"] + 2, 405), (abed["left"] - 4, 405)], "undo reversible work", size=14)
        d.box(720, 245, 270, 66, "Commit point: no longer aborts.\nA crash is recovered from the log.",
          fill="gray", size=14)
        d.box(110, 470, 1100, 50,
          "The commit record decides the outcome: retry before it, recover after it.",
          fill="gray", size=16)
        d.save()


if __name__ == "__main__":
    for fn in (anomalies, architecture, commit_flow, concurrency_policy, failover_fencing, state_machine):
        fn()
