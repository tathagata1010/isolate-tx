import React from "react";
import { AbsoluteFill, interpolate, useCurrentFrame } from "remotion";
import { alpha, Background } from "../components/Background";
import { LogoMark } from "../components/Logo";
import { Headline } from "../components/Text";
import { AgentCard, dollars, Panel } from "../components/UI";
import { durationOf } from "../timeline";
import { colors, ease, enter, fonts, gradients, progress, radius, sceneFade, springs, type } from "../theme";

/**
 * TheFix: the same race as TheBug, replayed with Isolate between the agents and the budget. Agent A
 * commits; its refund leaves only after the commit. Agent B's commit is caught as a conflict, the step
 * re-runs on fresh data, sees $30 and declines. $70 sent, budget preserved.
 */

const DUR = durationOf("TheFix");

// Beats (frames from scene start)
const T = {
  budgetIn: 6,
  shieldIn: 12,
  cardsIn: 18,
  trayIn: 28,
  readA: 36,
  readB: 40,
  readLen: 24,
  thinkStart: 68,
  thinkEnd: 136,
  approve: 140,
  envA: 146,
  envB: 151,
  envLen: 26,
  commitA: 180,
  commitLen: 16,
  budgetFlip: 194,
  gateOpen: 204,
  passStart: 208,
  passLen: 24,
  gateClose: 240,
  commitB: 252,
  conflict: 256,
  retry: 280,
  reread: 290,
  rereadLen: 22,
  think2Start: 314,
  think2End: 344,
  declined: 348,
  stamp: 362,
  caption: 380,
};

// Layout: identical to TheBug so the replay is recognisable.
const BUDGET = { x: 720, y: 120, w: 480, h: 220 };
const CARD_W = 560;
const CARD_A = { x: 200, y: 410 };
const CARD_B = { x: 1920 - 200 - CARD_W, y: 410 };
const TRAY = { x: 620, y: 680, w: 680, h: 170 };
const RAIL_Y = 378; // Isolate layer that every read and write crosses
const SHIELD = { x: 785, y: 362, w: 350, h: 278 };
const WAIT_A = [470, 760];
const WAIT_B = [1450, 760];
const GATE_A_X = 584;
const GATE_B_X = 1336;
const TRAY_C = [TRAY.x + TRAY.w / 2, TRAY.y + TRAY.h / 2];

type Pt = [number, number];
type Cubic = [Pt, Pt, Pt, Pt];
const cubicA: Cubic = [[BUDGET.x, BUDGET.y + 120], [BUDGET.x - 180, BUDGET.y + 120], [CARD_A.x + CARD_W / 2, BUDGET.y + 160], [CARD_A.x + CARD_W / 2, CARD_A.y - 6]];
const cubicB: Cubic = [[BUDGET.x + BUDGET.w, BUDGET.y + 120], [BUDGET.x + BUDGET.w + 180, BUDGET.y + 120], [CARD_B.x + CARD_W / 2, BUDGET.y + 160], [CARD_B.x + CARD_W / 2, CARD_B.y - 6]];
const toD = (c: Cubic) => `M ${c[0][0]} ${c[0][1]} C ${c[1][0]} ${c[1][1]}, ${c[2][0]} ${c[2][1]}, ${c[3][0]} ${c[3][1]}`;
const beamA = toD(cubicA);
const beamB = toD(cubicB);

const bez = (c: Cubic, t: number): Pt => {
  const u = 1 - t;
  return [0, 1].map((k) => u * u * u * c[0][k] + 3 * u * u * t * c[1][k] + 3 * u * t * t * c[2][k] + t * t * t * c[3][k]) as Pt;
};

/** Arc-length parameterisation, so a chip riding a beam matches the drawn stroke. */
const arcTable = (c: Cubic) => {
  const N = 120;
  const pts = Array.from({ length: N + 1 }, (_, i) => bez(c, i / N));
  const cum = [0];
  for (let i = 1; i <= N; i++) cum.push(cum[i - 1] + Math.hypot(pts[i][0] - pts[i - 1][0], pts[i][1] - pts[i - 1][1]));
  const total = cum[N];
  const at = (f: number): Pt => {
    const target = Math.max(0, Math.min(1, f)) * total;
    let i = 1;
    while (i < N && cum[i] < target) i++;
    const seg = (target - cum[i - 1]) / Math.max(1e-6, cum[i] - cum[i - 1]);
    return [pts[i - 1][0] + (pts[i][0] - pts[i - 1][0]) * seg, pts[i - 1][1] + (pts[i][1] - pts[i - 1][1]) * seg];
  };
  // fraction of length (from budget end) where the beam crosses the Isolate rail
  let cross = 1;
  for (let i = 0; i <= N; i++) if (pts[i][1] >= RAIL_Y) { cross = cum[i] / total; break; }
  return { at, cross };
};
const arcA = arcTable(cubicA);
const arcB = arcTable(cubicB);

/** Lerp two #RRGGBB colors. */
const mixHex = (a: string, b: string, t: number) => {
  const p = (h: string) => [1, 3, 5].map((i) => parseInt(h.slice(i, i + 2), 16));
  const [ca, cb] = [p(a), p(b)];
  return "#" + ca.map((v, i) => Math.round(v + (cb[i] - v) * Math.max(0, Math.min(1, t)))).map((v) => v.toString(16).padStart(2, "0")).join("");
};

const quad = (p0: number[], c: number[], p1: number[], t: number) => [
  (1 - t) * (1 - t) * p0[0] + 2 * (1 - t) * t * c[0] + t * t * p1[0],
  (1 - t) * (1 - t) * p0[1] + 2 * (1 - t) * t * c[1] + t * t * p1[1],
];

const pulse = (frame: number, at: number, width = 10) => Math.max(0, 1 - Math.abs(frame - at) / width);

/** A glowing beam that draws along a path, with a bright head. `reverse` draws from the card end. */
const Beam: React.FC<{ d: string; color: string; start: number; len: number; reverse?: boolean; fadeAt: number; maxP?: number }> = ({
  d,
  color,
  start,
  len,
  reverse = false,
  fadeAt,
  maxP = 1,
}) => {
  const frame = useCurrentFrame();
  const p = progress(frame, start, start + len, ease.inOut) * maxP;
  const fade = 1 - progress(frame, fadeAt, fadeAt + 20);
  if (frame < start || fade <= 0) return null;
  const L = 1000;
  const dashOffset = reverse ? -L * (1 - p) : L * (1 - p);
  const headVisible = p > 0 && p < maxP;
  return (
    <g opacity={fade}>
      <path d={d} pathLength={L} fill="none" stroke={color} strokeOpacity={0.18} strokeWidth={14} strokeLinecap="round"
        strokeDasharray={L} strokeDashoffset={dashOffset} style={{ filter: "blur(6px)" }} />
      <path d={d} pathLength={L} fill="none" stroke={color} strokeWidth={3} strokeLinecap="round" strokeDasharray={L} strokeDashoffset={dashOffset} />
      {headVisible ? (
        <path d={d} pathLength={L} fill="none" stroke="#FFFFFF" strokeWidth={6} strokeLinecap="round"
          strokeDasharray={`18 ${L}`} strokeDashoffset={reverse ? -(L * (1 - p)) + 18 : -(L * p) + 18}
          style={{ filter: `drop-shadow(0 0 10px ${color})` }} />
      ) : null}
    </g>
  );
};

/** A small value chip ("$100") riding a read beam from the budget to a card. */
const RideChip: React.FC<{ arc: ReturnType<typeof arcTable>; start: number; len: number; label: string; color: string; fadeAt: number }> = ({
  arc,
  start,
  len,
  label,
  color,
  fadeAt,
}) => {
  const frame = useCurrentFrame();
  const p = progress(frame, start, start + len, ease.inOut);
  const s = enter(frame, start, springs.bouncy);
  const out = 1 - progress(frame, fadeAt, fadeAt + 10);
  if (frame < start || out <= 0) return null;
  const [x, y] = arc.at(interpolate(p, [0, 1], [0.12, 0.8]));
  return (
    <div style={{
      position: "absolute", left: x, top: y, transform: `translate(-50%, -50%) scale(${interpolate(s, [0, 1], [0.5, 1])})`,
      opacity: Math.min(1, s * 1.5) * out, padding: "6px 16px", borderRadius: 999, whiteSpace: "nowrap",
      background: `${colors.bg}${alpha(0.85)}`, border: `1px solid ${color}${alpha(0.7)}`, color, fontFamily: fonts.mono,
      fontWeight: 700, fontSize: 28, boxShadow: `0 0 24px ${color}${alpha(0.45)}`,
    }}>
      {label}
    </div>
  );
};

/** Ripple where a beam crosses the Isolate rail. */
const Ripple: React.FC<{ x: number; at: number; color: string; big?: boolean }> = ({ x, at, color, big = false }) => {
  const frame = useCurrentFrame();
  const t = progress(frame, at, at + (big ? 26 : 18));
  if (frame < at || t >= 1) return null;
  const r = interpolate(t, [0, 1], [8, big ? 120 : 60]);
  return (
    <div style={{
      position: "absolute", left: x - r, top: RAIL_Y - r * 0.45, width: r * 2, height: r * 0.9, borderRadius: "50%",
      border: `${big ? 4 : 2}px solid ${color}`, opacity: (1 - t) * (big ? 1 : 0.8),
      boxShadow: `0 0 30px ${color}${alpha(0.6)}, inset 0 0 20px ${color}${alpha(0.4)}`,
    }} />
  );
};

/** Thinking area that opens smoothly (same treatment as TheBug). */
const Thinking: React.FC<{ color: string; open: number; active: boolean }> = ({ color, open, active }) => {
  const frame = useCurrentFrame();
  const shimmer = ((frame * 3) % 220) - 10;
  return (
    <div style={{ height: open * 70, opacity: open, overflow: "hidden" }}>
      <div style={{ paddingTop: 26, display: "flex", flexDirection: "column", gap: 10 }}>
        {[0.92, 0.74, 0.52].map((w, i) => (
          <div key={i} style={{
            height: 10, width: `${w * 100}%`, borderRadius: 6,
            background: active
              ? `linear-gradient(90deg, ${color}${alpha(0.14)} ${shimmer - 60 - i * 12}%, ${color}${alpha(0.7)} ${shimmer - 20 - i * 12}%, ${color}${alpha(0.14)} ${shimmer + 20 - i * 12}%)`
              : `${color}${alpha(0.22)}`,
          }} />
        ))}
      </div>
    </div>
  );
};

/** Full-width outcome line inside a card, opening smoothly. */
const Outcome: React.FC<{ open: number; text: string; color: string; icon: React.ReactNode }> = ({ open, text, color, icon }) => (
  <div style={{ height: open * 84, opacity: open, overflow: "hidden" }}>
    <div style={{
      marginTop: 22, display: "flex", alignItems: "center", gap: 12, padding: icon ? "10px 16px" : "10px 14px", borderRadius: radius.sm,
      background: `${color}${alpha(0.1)}`, border: `1px solid ${color}${alpha(0.45)}`,
      fontFamily: fonts.mono, fontSize: 26, fontWeight: 500, color, whiteSpace: "nowrap", lineHeight: "32px",
    }}>
      {icon}
      <span key={text}>{text}</span>
    </div>
  </div>
);

// --- Icons (SVG, so no font fallback surprises) -------------------------------------------------
const Check: React.FC<{ size?: number; color?: string; draw?: number }> = ({ size = 24, color = colors.success, draw = 1 }) => (
  <svg width={size} height={size} viewBox="0 0 24 24">
    <path d="M4 12.5 L9.5 18 L20 6.5" fill="none" stroke={color} strokeWidth={3.2} strokeLinecap="round" strokeLinejoin="round"
      pathLength={1} strokeDasharray={1} strokeDashoffset={1 - draw} />
  </svg>
);
const Bang: React.FC<{ size?: number; color?: string }> = ({ size = 24, color = colors.danger }) => (
  <svg width={size} height={size} viewBox="0 0 24 24">
    <path d="M12 4 L12 14" stroke={color} strokeWidth={3.4} strokeLinecap="round" />
    <circle cx={12} cy={19.5} r={2} fill={color} />
  </svg>
);
const Retry: React.FC<{ size?: number; color?: string; spin?: number }> = ({ size = 24, color = colors.warn, spin = 0 }) => (
  <svg width={size} height={size} viewBox="0 0 24 24" style={{ transform: `rotate(${spin}deg)` }}>
    <path d="M12 4.5 A7.5 7.5 0 1 1 5.2 9" fill="none" stroke={color} strokeWidth={2.8} strokeLinecap="round" />
    <path d="M12 1 L16.5 4.5 L12 8 Z" fill={color} />
  </svg>
);
const EnvelopeIcon: React.FC<{ size?: number; color?: string }> = ({ size = 30, color = colors.bg }) => (
  <svg width={size} height={size * 0.75} viewBox="0 0 32 24">
    <rect x={2} y={2} width={28} height={20} rx={3.5} fill="none" stroke={color} strokeWidth={2.6} />
    <path d="M3.5 4 L16 13.5 L28.5 4" fill="none" stroke={color} strokeWidth={2.6} strokeLinejoin="round" />
  </svg>
);

// --- Agents ------------------------------------------------------------------------------------
type Who = "A" | "B";

const statusOf = (frame: number, who: Who): { text: string; color: string } => {
  const read = (who === "A" ? T.readA : T.readB) + T.readLen - 4;
  if (frame < read) return { text: "new refund request", color: colors.textDim };
  if (frame < T.thinkStart) return { text: "read budget → $100", color: colors.text };
  if (frame < T.approve + (who === "A" ? 0 : 5)) return { text: "thinking…", color: who === "A" ? colors.agentA : colors.agentB };
  if (who === "A") {
    if (frame < T.commitA) return { text: "approve $70 refund", color: colors.money };
    if (frame < T.commitA + 6) return { text: "commit…", color: colors.text };
    return { text: "committed", color: colors.success };
  }
  if (frame < T.commitB) return { text: frame < T.commitA ? "approve $70 refund" : "approve $70 refund", color: colors.money };
  if (frame < T.conflict) return { text: "commit…", color: colors.text };
  if (frame < T.retry) return { text: "conflict", color: colors.danger };
  if (frame < T.reread + T.rereadLen - 4) return { text: "retrying…", color: colors.warn };
  if (frame < T.think2Start) return { text: "read budget → $30", color: colors.text };
  if (frame < T.declined) return { text: "thinking…", color: colors.agentB };
  return { text: "declined", color: colors.warn };
};

const Agent: React.FC<{ who: Who }> = ({ who }) => {
  const frame = useCurrentFrame();
  const pos = who === "A" ? CARD_A : CARD_B;
  const color = who === "A" ? colors.agentA : colors.agentB;
  const name = who === "A" ? "Support Agent A" : "Support Agent B";
  const st = statusOf(frame, who);
  const target = who === "A" ? 4210 : 4180;
  const curve = (t: number) => t * (0.6 + 0.4 * t);
  let tokens = interpolate(frame, [T.thinkStart, T.thinkEnd], [0, target], { extrapolateLeft: "clamp", extrapolateRight: "clamp", easing: curve });
  if (who === "B") tokens += interpolate(frame, [T.think2Start, T.think2End], [0, 610], { extrapolateLeft: "clamp", extrapolateRight: "clamp", easing: curve });

  let open = enter(frame, T.thinkStart - 6, springs.soft) - enter(frame, T.thinkEnd + 4, springs.soft);
  let active = frame >= T.thinkStart && frame < T.thinkEnd;
  if (who === "B") {
    open += enter(frame, T.think2Start - 6, springs.soft) - enter(frame, T.think2End + 2, springs.soft);
    active = active || (frame >= T.think2Start && frame < T.think2End);
  }

  // Outcome line
  let outOpen = 0;
  let out: { text: string; color: string; icon: React.ReactNode } = { text: "", color: colors.text, icon: null };
  if (who === "A") {
    outOpen = enter(frame, T.commitA + 4, springs.soft);
    out = { text: "wrote budget → $30", color: colors.success, icon: <Check size={26} draw={progress(frame, T.commitA + 6, T.commitA + 18)} /> };
  } else {
    const firstOpen = enter(frame, T.conflict, springs.soft) - enter(frame, T.think2Start - 10, springs.soft);
    const lastOpen = enter(frame, T.declined, springs.soft);
    outOpen = Math.max(0, firstOpen) + lastOpen;
    if (frame < T.retry) out = { text: "conflict at commit", color: colors.danger, icon: <Bang size={26} /> };
    else if (frame < T.declined) out = { text: "retry with fresh data", color: colors.warn, icon: <Retry size={26} spin={(frame - T.retry) * 6} /> };
    else out = { text: "declined: insufficient budget", color: colors.warn, icon: null };
  }

  // Glow
  let glow: string | undefined = active ? color : undefined;
  if (frame >= T.approve && !active) glow = colors.money;
  if (who === "A" && frame >= T.commitA + 4) glow = colors.success;
  if (who === "B" && frame >= T.conflict && frame < T.retry) glow = colors.danger;
  if (who === "B" && frame >= T.retry && !active) glow = frame >= T.declined ? undefined : colors.warn;

  const readFrame = (who === "A" ? T.readA : T.readB) + T.readLen;
  const hit = pulse(frame, readFrame) + (who === "B" ? pulse(frame, T.reread + T.rereadLen) : 0);
  const sf = frame - T.conflict;
  const shake = who === "B" && sf >= 0 ? Math.sin(sf * 2.3) * 8 * Math.exp(-sf / 6) : 0;

  return (
    <div style={{ position: "absolute", left: pos.x, top: pos.y, transform: `translateX(${shake}px) scale(${1 + hit * 0.02})` }}>
      <AgentCard
        name={name}
        color={color}
        width={CARD_W}
        delay={T.cardsIn + (who === "A" ? 0 : 5)}
        glow={glow}
        tokens={tokens}
        status={
          <span key={st.text} style={{ fontSize: 27, color: st.color, display: "inline-block", whiteSpace: "nowrap" }}>
            {st.text}
          </span>
        }
      >
        <Thinking color={color} open={Math.max(0, open)} active={active} />
        <Outcome open={Math.max(0, Math.min(1, outOpen))} text={out.text} color={out.color} icon={out.icon} />
      </AgentCard>
    </div>
  );
};

// --- Envelope + gate ---------------------------------------------------------------------------
const Envelope: React.FC<{ who: Who }> = ({ who }) => {
  const frame = useCurrentFrame();
  const pos = who === "A" ? CARD_A : CARD_B;
  const from = [pos.x + CARD_W / 2, pos.y + 150];
  const wait = who === "A" ? WAIT_A : WAIT_B;
  const start = who === "A" ? T.envA : T.envB;
  const launch = enter(frame, start, springs.bouncy);
  const t1 = progress(frame, start + 2, start + 2 + T.envLen, ease.inOut);
  if (frame < start) return null;

  let [x, y] = quad(from, [from[0] + (who === "A" ? -30 : 30), wait[1] - 40], wait, t1);
  let scale = interpolate(launch, [0, 1], [0.4, 1]);
  let opacity = Math.min(1, launch * 1.6);
  let tint = 0;
  let blur = 0;

  // waiting: gentle bob
  const bob = Math.sin((frame - start) / 7) * 3 * progress(frame, start + T.envLen, start + T.envLen + 10);
  y += bob;

  if (who === "A") {
    const t2 = progress(frame, T.passStart, T.passStart + T.passLen, ease.inOut);
    if (t2 >= 1) return null;
    if (t2 > 0) {
      [x, y] = quad(wait, [(wait[0] + TRAY_C[0]) / 2, wait[1] + 30], TRAY_C, t2);
      scale *= interpolate(t2, [0.7, 1], [1, 0.55], { extrapolateLeft: "clamp" });
      opacity *= interpolate(t2, [0.82, 1], [1, 0], { extrapolateLeft: "clamp" });
    }
  } else {
    const sf = frame - (T.conflict + 2);
    if (sf >= 0) x += Math.sin(sf * 2.4) * 10 * Math.exp(-sf / 6);
    tint = progress(frame, T.conflict, T.conflict + 8);
    const gone = progress(frame, T.conflict + 12, T.conflict + 30);
    if (gone >= 1) return null;
    opacity *= 1 - gone;
    scale *= 1 - gone * 0.25;
    blur = gone * 10;
    y += gone * 20;
  }

  const bg = tint > 0 ? `linear-gradient(135deg, ${mixHex(colors.money, colors.danger, tint)}, ${mixHex("#F4A93B", colors.danger, tint)})` : `linear-gradient(135deg, ${colors.money}, #F4A93B)`;
  return (
    <div style={{
      position: "absolute", left: x, top: y, transform: `translate(-50%, -50%) scale(${scale})`, opacity, filter: `blur(${blur}px)`,
      display: "flex", alignItems: "center", gap: 12, padding: "12px 24px", borderRadius: 999, background: bg,
      color: colors.bg, fontFamily: fonts.mono, fontWeight: 700, fontSize: 36, whiteSpace: "nowrap",
      boxShadow: `0 0 40px ${mixHex(colors.money, colors.danger, tint)}${alpha(0.55)}, 0 10px 30px rgba(0,0,0,0.5)`,
    }}>
      <EnvelopeIcon size={32} />
      $70
      {who === "B" && tint > 0 ? (
        <div style={{ position: "absolute", left: 16, right: 16, top: "50%", height: 4, borderRadius: 2, background: colors.bg,
          transform: `scaleX(${tint})`, transformOrigin: "left" }} />
      ) : null}
    </div>
  );
};

const Gate: React.FC<{ who: Who }> = ({ who }) => {
  const frame = useCurrentFrame();
  const x = who === "A" ? GATE_A_X : GATE_B_X;
  const appear = enter(frame, T.approve + (who === "A" ? 0 : 4), springs.snappy);
  const openS = who === "A" ? enter(frame, T.gateOpen, springs.snappy) - enter(frame, T.gateClose, springs.snappy) : 0;
  const flash = who === "A" ? pulse(frame, T.gateOpen + 2, 12) : pulse(frame, T.conflict + 2, 14);
  const barColor = who === "A" ? mixHex(colors.accent, colors.success, flash) : mixHex(colors.accent, colors.danger, flash);
  const h = 104;
  const top = WAIT_A[1] - h / 2 - 4;
  // label
  const labelIn = enter(frame, T.approve + 6 + (who === "A" ? 0 : 4), springs.soft);
  const swap = who === "B" ? progress(frame, T.conflict + 10, T.conflict + 20) : progress(frame, T.gateOpen, T.gateOpen + 8);
  // Labels hug the outside of the gates and never reach the tray (A right-aligned, B left-aligned).
  const LABEL_W = 360;
  const labelLeft = who === "A" ? TRAY.x - 28 - LABEL_W : TRAY.x + TRAY.w + 28;
  const retire = 1 - progress(frame, T.stamp - 6, T.stamp + 8);
  const altText = who === "A" ? "committed: sent once" : "aborted: never sent";
  const altColor = who === "A" ? colors.success : colors.textDim;
  return (
    <>
      <div style={{ position: "absolute", left: x - 7, top, width: 14, height: h, opacity: appear * retire, transform: `scaleY(${interpolate(appear, [0, 1], [0.3, 1])})` }}>
        {/* posts */}
        <div style={{ position: "absolute", left: -6, right: -6, top: -6, height: 6, borderRadius: 3, background: colors.panelBorder }} />
        <div style={{ position: "absolute", left: -6, right: -6, bottom: -6, height: 6, borderRadius: 3, background: colors.panelBorder }} />
        {/* bar that retracts upward when the commit lands */}
        <div style={{
          position: "absolute", inset: 0, borderRadius: 7, background: `linear-gradient(180deg, ${barColor}, ${who === "A" ? mixHex(colors.accent2, colors.success, flash) : mixHex(colors.accent2, colors.danger, flash)})`,
          boxShadow: `0 0 ${18 + flash * 30}px ${barColor}${alpha(0.7)}`, transformOrigin: "top",
          transform: `scaleY(${1 - Math.max(0, openS) * 0.96})`,
        }} />
      </div>
      <div style={{
        position: "absolute", left: labelLeft, top: TRAY.y + 128, transform: `translateY(${interpolate(labelIn, [0, 1], [12, 0])}px)`,
        opacity: labelIn * retire, fontFamily: fonts.mono, fontSize: 26, whiteSpace: "nowrap", height: 34, width: LABEL_W, textAlign: who === "A" ? "right" : "left",
      }}>
        <div style={{ position: "absolute", inset: 0, color: colors.textDim, opacity: 1 - swap }}>held until commit</div>
        <div style={{ position: "absolute", inset: 0, color: altColor, opacity: swap }}>{altText}</div>
      </div>
    </>
  );
};

// --- Isolate shield ----------------------------------------------------------------------------
const shieldState = (frame: number) => {
  if (frame < T.readA + 8) return { key: "idle", label: "WATCHING", main: "budget", sub: "reads & writes", color: colors.textDim };
  if (frame < T.commitA + 6) return { key: "snap", label: "ONE SNAPSHOT", main: "v1 · $100", sub: "read by A and B", color: colors.accent2 };
  if (frame < T.conflict) return { key: "commitA", label: "A COMMITS", main: "v1 → v2", sub: "check passed", color: colors.success };
  if (frame < T.retry + 4) return { key: "conflict", label: "CONFLICT:", main: "", sub: "budget changed since you read it", color: colors.danger };
  if (frame >= T.declined) return { key: "done", label: "B DECLINES", main: "$30 < $70", sub: "budget intact", color: colors.success };
  return { key: "retry", label: "B RE-RUNS", main: "fresh read v2", sub: "$30 left", color: colors.warn };
};

const Shield: React.FC = () => {
  const frame = useCurrentFrame();
  const st = shieldState(frame);
  const flash = pulse(frame, T.conflict + 2, 16);
  const okFlash = pulse(frame, T.commitA + 6, 14);
  const sf = frame - T.conflict;
  const shake = sf >= 0 ? Math.sin(sf * 2.2) * 10 * Math.exp(-sf / 6) : 0;
  const swapAt = [T.readA + 8, T.commitA + 6, T.conflict, T.retry + 4, T.declined].filter((f) => f <= frame).pop() ?? 0;
  const sw = enter(frame, swapAt, springs.snappy);
  // Calm success state once B has declined and the budget is safe.
  const settle = progress(frame, T.declined, T.declined + 16, ease.inOut);
  const borderGrad = flash > 0.01
    ? `linear-gradient(135deg, ${mixHex(colors.accent, colors.danger, flash)}, ${mixHex(colors.accent2, colors.danger, flash)})`
    : settle > 0
      ? `linear-gradient(135deg, ${mixHex(colors.accent, colors.success, settle)}, ${mixHex(colors.accent2, colors.success, settle * 0.6)})`
      : gradients.brand;
  const glowC = flash > 0 ? mixHex(colors.accent, colors.danger, flash) : okFlash > 0 ? mixHex(colors.accent, colors.success, okFlash) : mixHex(colors.accent, colors.success, settle);
  return (
    <div style={{ position: "absolute", left: SHIELD.x, top: SHIELD.y, width: SHIELD.w, height: SHIELD.h, transform: `translateX(${shake}px)` }}>
      <Panel delay={T.shieldIn} style={{ position: "absolute", inset: 0, padding: 0, background: "transparent", border: "none", boxShadow: "none" }}>
        {/* gradient border */}
        <div style={{
          position: "absolute", inset: 0, borderRadius: radius.lg, padding: 2 + flash * 2, background: borderGrad,
          boxShadow: `0 0 ${40 + flash * 60 + okFlash * 30}px ${glowC}${alpha(0.35 + flash * 0.4 + okFlash * 0.2)}`,
        }}>
          <div style={{ width: "100%", height: "100%", borderRadius: radius.lg - 2, background: `linear-gradient(180deg, ${colors.bgRaised}F2, ${colors.bg}F2)` }} />
        </div>
        <div style={{ position: "absolute", inset: 0, padding: "22px 28px", display: "flex", flexDirection: "column" }}>
          <div style={{ display: "flex", alignItems: "center", gap: 14 }}>
            <LogoMark size={44} />
            <div style={{ fontFamily: fonts.display, fontWeight: 800, fontSize: 34, letterSpacing: "-0.03em", color: colors.text }}>Isolate</div>
          </div>
          <div style={{ height: 1, background: colors.panelBorder, margin: "18px 0 16px" }} />
          <div key={st.key} style={{ opacity: sw, transform: `translateY(${interpolate(sw, [0, 1], [14, 0])}px)`, filter: `blur(${(1 - sw) * 6}px)` }}>
            <div style={{ fontFamily: fonts.mono, fontSize: 26, fontWeight: 700, letterSpacing: "0.12em", color: st.color }}>{st.label}</div>
            {st.main ? (
              <div style={{ fontFamily: fonts.display, fontWeight: 800, fontSize: 44, letterSpacing: "-0.03em", color: colors.text, marginTop: 6, whiteSpace: "nowrap" }}>
                {st.main}
              </div>
            ) : null}
            <div style={{
              fontFamily: st.main ? fonts.mono : fonts.display, fontSize: st.main ? 26 : 34, fontWeight: st.main ? 400 : 700,
              lineHeight: 1.2, color: st.main ? colors.textDim : colors.text, marginTop: st.main ? 6 : 8, letterSpacing: st.main ? 0 : "-0.02em",
            }}>
              {st.sub}
            </div>
          </div>
        </div>
      </Panel>
    </div>
  );
};

/** The Isolate layer: a thin brand rail that every read and write crosses. */
const Rail: React.FC = () => {
  const frame = useCurrentFrame();
  const s = enter(frame, T.shieldIn + 4, springs.soft);
  const flash = pulse(frame, T.conflict + 2, 16);
  return (
    <div style={{
      position: "absolute", left: 200, width: 1520, top: RAIL_Y - 1.5, height: 3, borderRadius: 2,
      background: flash > 0.01 ? `linear-gradient(90deg, transparent, ${mixHex(colors.accent, colors.danger, flash)} 15%, ${mixHex(colors.accent2, colors.danger, flash)} 85%, transparent)` : `linear-gradient(90deg, transparent, ${colors.accent} 15%, ${colors.accent2} 85%, transparent)`,
      opacity: s * (0.55 + flash * 0.45), transform: `scaleX(${s})`,
      boxShadow: `0 0 18px ${colors.accent}${alpha(0.6)}`,
    }} />
  );
};

export const TheFix: React.FC = () => {
  const frame = useCurrentFrame();

  // Budget: $100 → $30 exactly once (A's commit)
  const flip = progress(frame, T.budgetFlip - 4, T.budgetFlip + 6);
  const budgetOk = enter(frame, T.budgetFlip + 4);
  const budgetPulse = pulse(frame, T.budgetFlip, 12);

  // Tray
  const land = T.passStart + T.passLen;
  const sent = 70 * progress(frame, land - 4, land + 12);
  const trayPulse = pulse(frame, land, 8);
  const preserved = progress(frame, T.stamp, T.stamp + 16);
  const trayIn = enter(frame, T.trayIn);

  // Stamp
  const stampS = enter(frame, T.stamp, { damping: 12, stiffness: 220, mass: 0.8 });
  const stampOpacity = progress(frame, T.stamp, T.stamp + 4, ease.out);
  const stampScale = interpolate(stampS, [0, 1], [2.2, 1]);
  const sf = frame - (T.stamp + 5);
  const thud = sf >= 0 ? Math.sin(sf * 2.1) * 4 * Math.exp(-sf / 5) : 0;

  const intensity = 1 + pulse(frame, T.stamp + 4, 16) * 0.5;
  const crossA = arcA.at(arcA.cross);
  const crossB = arcB.at(arcB.cross);
  const readCrossDelay = (f: number) => Math.round(T.readLen * 0.8 * f);

  return (
    <Background tint={colors.accent} intensity={intensity}>
      <AbsoluteFill style={{ opacity: sceneFade(frame, DUR, 10, 12), transform: `translateY(${thud}px)` }}>
        {/* Beams: reads flow budget → cards; commits flow back. B's commit is stopped at the Isolate rail. */}
        <svg width={1920} height={1080} style={{ position: "absolute", inset: 0 }}>
          <Beam d={beamA} color={colors.agentA} start={T.readA} len={T.readLen} fadeAt={T.thinkStart + 6} />
          <Beam d={beamB} color={colors.agentB} start={T.readB} len={T.readLen} fadeAt={T.thinkStart + 6} />
          <Beam d={beamA} color={colors.success} start={T.commitA} len={T.commitLen} reverse fadeAt={T.budgetFlip + 12} />
          <Beam d={beamB} color={colors.danger} start={T.commitB} len={5} reverse maxP={1 - arcB.cross + 0.02} fadeAt={T.conflict + 8} />
          <Beam d={beamB} color={colors.agentB} start={T.reread} len={T.rereadLen} fadeAt={T.think2Start + 6} />
        </svg>

        <Rail />
        <Ripple x={crossA[0]} at={T.readA + readCrossDelay(arcA.cross)} color={colors.accent2} />
        <Ripple x={crossB[0]} at={T.readB + readCrossDelay(arcB.cross)} color={colors.accent2} />
        <Ripple x={crossA[0]} at={T.commitA + 2} color={colors.success} />
        <Ripple x={crossB[0]} at={T.conflict} color={colors.danger} big />
        <Ripple x={crossB[0]} at={T.reread + readCrossDelay(arcB.cross)} color={colors.accent2} />

        <RideChip arc={arcA} start={T.readA} len={T.readLen} label="$100" color={colors.money} fadeAt={T.readA + T.readLen + 4} />
        <RideChip arc={arcB} start={T.readB} len={T.readLen} label="$100" color={colors.money} fadeAt={T.readB + T.readLen + 4} />
        <RideChip arc={arcB} start={T.reread} len={T.rereadLen} label="$30" color={colors.money} fadeAt={T.reread + T.rereadLen + 4} />

        {/* Shared budget (same panel as TheBug) */}
        <div style={{ position: "absolute", left: BUDGET.x, top: BUDGET.y, width: BUDGET.w, transform: `scale(${1 + budgetPulse * 0.025})` }}>
          <Panel
            delay={T.budgetIn}
            glow={budgetOk > 0.5 ? colors.success : colors.money}
            style={{ height: BUDGET.h, padding: "30px 40px", boxSizing: "border-box", textAlign: "center" }}
          >
            <div style={{ fontFamily: fonts.mono, fontSize: type.small, letterSpacing: "0.2em", color: colors.textDim }}>REFUND BUDGET</div>
            <div style={{ position: "relative", height: 112, marginTop: 4 }}>
              {[
                { v: 100, o: 1 - flip, y: -30 * flip },
                { v: 30, o: flip, y: 30 * (1 - flip) },
              ].map(({ v, o, y }) => (
                <div key={v} style={{
                  position: "absolute", inset: 0, opacity: o, transform: `translateY(${y}px)`, filter: `blur(${(1 - o) * 8}px)`,
                  fontFamily: fonts.display, fontWeight: 800, fontSize: 104, letterSpacing: "-0.04em", lineHeight: "112px",
                  color: colors.money, textShadow: `0 0 40px ${colors.money}${alpha(0.35)}`,
                }}>
                  {dollars(v)}
                </div>
              ))}
            </div>
            <div style={{ position: "relative", height: 34 }}>
              <div style={{ position: "absolute", inset: 0, fontFamily: fonts.mono, fontSize: type.small, color: colors.textFaint, opacity: 1 - budgetOk }}>
                version v1
              </div>
              <div style={{ position: "absolute", inset: 0, fontFamily: fonts.mono, fontSize: type.small, color: colors.success, opacity: budgetOk }}>
                v2 · written once, by A
              </div>
            </div>
          </Panel>
        </div>

        <Shield />

        <Agent who="A" />
        <Agent who="B" />

        {/* Refunds tray */}
        <div style={{
          position: "absolute", left: TRAY.x, top: TRAY.y, width: TRAY.w, height: TRAY.h,
          opacity: trayIn, transform: `translateY(${interpolate(trayIn, [0, 1], [40, 0])}px) scale(${1 + trayPulse * 0.03})`,
        }}>
          <div style={{
            width: "100%", height: "100%", boxSizing: "border-box", borderRadius: radius.lg, background: colors.panel,
            border: `1px solid ${preserved > 0 ? colors.success + alpha(0.3 + preserved * 0.4) : colors.panelBorder}`,
            boxShadow: `0 30px 80px -30px rgba(0,0,0,0.8), 0 0 ${60 * trayPulse + 50 * preserved}px ${preserved > 0 ? colors.success : colors.money}${alpha(0.25 * trayPulse + 0.25 * preserved)}`,
            backdropFilter: "blur(14px)", padding: "26px 40px", display: "flex", alignItems: "center", justifyContent: "space-between",
          }}>
            <div>
              <div style={{ fontFamily: fonts.mono, fontSize: type.small, letterSpacing: "0.2em", color: colors.textDim }}>REFUNDS SENT</div>
              <div style={{ fontFamily: fonts.display, fontWeight: 800, fontSize: 84, letterSpacing: "-0.04em", lineHeight: 1.05, color: colors.money, fontVariantNumeric: "tabular-nums" }}>
                {dollars(sent)}
              </div>
            </div>
            <div style={{ display: "flex", flexDirection: "column", gap: 12 }}>
              {(["A", "B"] as Who[]).map((w) => {
                const s = enter(frame, w === "A" ? land - 2 : T.declined + 4, springs.bouncy);
                const c = w === "A" ? colors.agentA : colors.agentB;
                return (
                  <div key={w} style={{
                    display: "flex", alignItems: "center", gap: 14, padding: "8px 18px", borderRadius: 999,
                    background: w === "A" ? `${colors.money}${alpha(0.1)}` : "rgba(255,255,255,0.03)",
                    border: `1px solid ${w === "A" ? colors.money + alpha(0.4) : colors.panelBorder}`,
                    opacity: Math.min(1, s * 1.5) * (1 - preserved), transform: `translateX(${interpolate(s, [0, 1], [-30, 0])}px) scale(${interpolate(s, [0, 1], [0.7, 1])})`,
                    fontFamily: fonts.mono, fontSize: 26, color: colors.text, whiteSpace: "nowrap",
                  }}>
                    <span style={{ width: 14, height: 14, borderRadius: 4, background: c, boxShadow: `0 0 12px ${c}` }} />
                    <span style={{ color: w === "A" ? colors.money : colors.textDim, fontWeight: 700 }}>{w === "A" ? "$70" : "$0"}</span>
                    <span style={{ color: colors.textDim }}>Agent {w}</span>
                  </div>
                );
              })}
            </div>
          </div>
        </div>

        <Gate who="A" />
        <Gate who="B" />
        <Envelope who="A" />
        <Envelope who="B" />

        {/* Stamp */}
        {frame >= T.stamp ? (
          <div style={{ position: "absolute", left: TRAY_C[0] + 205, top: TRAY_C[1] + 6, transform: `translate(-50%, -50%) rotate(-5deg) scale(${stampScale})`, opacity: stampOpacity }}>
            <div style={{
              display: "flex", alignItems: "center", gap: 18, padding: "16px 36px", borderRadius: radius.md, border: `5px solid ${colors.success}`,
              background: `linear-gradient(100deg, ${colors.success}${alpha(0.26)}, ${colors.accent2}${alpha(0.2)}), ${colors.bg}${alpha(0.88)}`,
              boxShadow: `0 0 80px ${colors.success}${alpha(0.5)}, inset 0 0 30px ${colors.success}${alpha(0.3)}`,
              fontFamily: fonts.display, fontWeight: 800, fontSize: 50, letterSpacing: "-0.02em", color: colors.text, whiteSpace: "nowrap",
            }}>
              <Check size={46} draw={progress(frame, T.stamp + 4, T.stamp + 16)} />
              Budget preserved.
            </div>
          </div>
        ) : null}

        {/* Caption */}
        <div style={{ position: "absolute", left: 120, right: 120, top: 884, display: "flex", justifyContent: "center" }}>
          <Headline text="Conflicts are caught at *commit.* The step re-runs on *fresh* *data.*" delay={T.caption} size={type.h3} stagger={2} weight={700} />
        </div>
      </AbsoluteFill>
    </Background>
  );
};
