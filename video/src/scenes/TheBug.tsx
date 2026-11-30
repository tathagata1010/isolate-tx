import React from "react";
import { AbsoluteFill, interpolate, useCurrentFrame } from "remotion";
import { alpha, Background } from "../components/Background";
import { Headline } from "../components/Text";
import { AgentCard, dollars, Panel } from "../components/UI";
import { durationOf } from "../timeline";
import { colors, ease, enter, fonts, progress, radius, sceneFade, springs, type } from "../theme";

/**
 * TheBug: two agents read the same $100 budget, both think, both approve a $70 refund. $140 leaves a
 * $100 budget. The lost update, shown rather than told.
 */

const DUR = durationOf("TheBug");

// Beats (frames from scene start)
const T = {
  budgetIn: 6,
  cardsIn: 16,
  trayIn: 26,
  readA: 34,
  readB: 42,
  readLen: 26,
  thinkStart: 74,
  thinkEnd: 148,
  approve: 152,
  flyA: 160,
  flyB: 170,
  flyLen: 28,
  writeStart: 206,
  writeLen: 18,
  budgetFlip: 222,
  overBudget: 216,
  stamp: 262,
  caption: 282,
};

// Layout (1920x1080)
const BUDGET = { x: 720, y: 120, w: 480, h: 220 };
const CARD_W = 560;
const CARD_A = { x: 200, y: 420 };
const CARD_B = { x: 1920 - 200 - CARD_W, y: 420 };
const CARD_H = 216; // with thinking area open
const TRAY = { x: 620, y: 692, w: 680, h: 170 };

const beamA = `M ${BUDGET.x} ${BUDGET.y + 120} C ${BUDGET.x - 180} ${BUDGET.y + 120}, ${CARD_A.x + CARD_W / 2} ${BUDGET.y + 160}, ${CARD_A.x + CARD_W / 2} ${CARD_A.y - 6}`;
const beamB = `M ${BUDGET.x + BUDGET.w} ${BUDGET.y + 120} C ${BUDGET.x + BUDGET.w + 180} ${BUDGET.y + 120}, ${CARD_B.x + CARD_W / 2} ${BUDGET.y + 160}, ${CARD_B.x + CARD_W / 2} ${CARD_B.y - 6}`;

/** Lerp two #RRGGBB colors, returning #RRGGBB (Background appends a hex alpha). */
const mixHex = (a: string, b: string, t: number) => {
  const p = (h: string) => [1, 3, 5].map((i) => parseInt(h.slice(i, i + 2), 16));
  const [ca, cb] = [p(a), p(b)];
  return (
    "#" +
    ca
      .map((v, i) => Math.round(v + (cb[i] - v) * Math.max(0, Math.min(1, t))))
      .map((v) => v.toString(16).padStart(2, "0"))
      .join("")
  );
};

/** Point on a quadratic bezier. */
const quad = (p0: number[], c: number[], p1: number[], t: number) => [
  (1 - t) * (1 - t) * p0[0] + 2 * (1 - t) * t * c[0] + t * t * p1[0],
  (1 - t) * (1 - t) * p0[1] + 2 * (1 - t) * t * c[1] + t * t * p1[1],
];

/** A glowing beam that draws along a path, with a bright head travelling along it. */
const Beam: React.FC<{ d: string; color: string; start: number; len: number; reverse?: boolean; fadeAt: number }> = ({
  d,
  color,
  start,
  len,
  reverse = false,
  fadeAt,
}) => {
  const frame = useCurrentFrame();
  const p = progress(frame, start, start + len, ease.inOut);
  const fade = 1 - progress(frame, fadeAt, fadeAt + 24);
  if (frame < start) return null;
  const L = 1000;
  const dashOffset = reverse ? -L * (1 - p) : L * (1 - p);
  const headVisible = p > 0 && p < 1;
  return (
    <g opacity={fade}>
      <path d={d} pathLength={L} fill="none" stroke={color} strokeOpacity={0.18} strokeWidth={14} strokeLinecap="round"
        strokeDasharray={L} strokeDashoffset={dashOffset} style={{ filter: "blur(6px)" }} />
      <path d={d} pathLength={L} fill="none" stroke={color} strokeWidth={3} strokeLinecap="round"
        strokeDasharray={L} strokeDashoffset={dashOffset} />
      {headVisible ? (
        <path d={d} pathLength={L} fill="none" stroke="#FFFFFF" strokeWidth={6} strokeLinecap="round"
          strokeDasharray={`18 ${L}`} strokeDashoffset={reverse ? -(L * (1 - p)) + 18 : -(L * p) + 18}
          style={{ filter: `drop-shadow(0 0 10px ${color})` }} />
      ) : null}
    </g>
  );
};

/** Gold "$70" chip flying on a curve from a card into the tray. */
const FlyingChip: React.FC<{ from: number[]; ctrl: number[]; to: number[]; start: number }> = ({ from, ctrl, to, start }) => {
  const frame = useCurrentFrame();
  const launch = enter(frame, start, springs.bouncy);
  const t = progress(frame, start + 4, start + 4 + T.flyLen, ease.inOut);
  if (frame < start || t >= 1) return null;
  const [x, y] = quad(from, ctrl, to, t);
  const scale = interpolate(launch, [0, 1], [0.4, 1]) * interpolate(t, [0.75, 1], [1, 0.55], { extrapolateLeft: "clamp" });
  const opacity = Math.min(1, launch * 1.6) * interpolate(t, [0.85, 1], [1, 0], { extrapolateLeft: "clamp" });
  // trail
  const trail = [0.06, 0.12, 0.18].map((dt) => quad(from, ctrl, to, Math.max(0, t - dt)));
  return (
    <>
      {trail.map(([tx, ty], i) => (
        <div key={i} style={{
          position: "absolute", left: tx - 10, top: ty - 10, width: 20, height: 20, borderRadius: 999,
          background: colors.money, opacity: opacity * (0.35 - i * 0.1), filter: "blur(6px)",
        }} />
      ))}
      <div style={{
        position: "absolute", left: x, top: y, transform: `translate(-50%, -50%) scale(${scale})`, opacity,
        padding: "12px 26px", borderRadius: 999, background: `linear-gradient(135deg, ${colors.money}, #F4A93B)`,
        color: colors.bg, fontFamily: fonts.mono, fontWeight: 700, fontSize: 38,
        boxShadow: `0 0 40px ${colors.money}${alpha(0.6)}, 0 10px 30px rgba(0,0,0,0.5)`, whiteSpace: "nowrap",
      }}>
        $70
      </div>
    </>
  );
};

/**
 * Thinking footer: shimmer bars on the left, the token meter on its own on the right, well apart from
 * the status line so "$70" and "4,210" can never read as one figure. Stays open after thinking so the
 * cost remains visible.
 */
const Thinking: React.FC<{ color: string; open: number; active: boolean; bars: number; tokens: number }> = ({
  color,
  open,
  active,
  bars,
  tokens,
}) => {
  const frame = useCurrentFrame();
  const shimmer = (frame * 4) % 220 - 10;
  return (
    <div style={{ height: open * 84, opacity: open, overflow: "hidden" }}>
      <div style={{ paddingTop: 24, display: "flex", alignItems: "flex-end", gap: 40 }}>
        <div style={{ flex: 1, display: "flex", flexDirection: "column", gap: 10, opacity: bars }}>
          {[0.92, 0.74, 0.52].map((w, i) => (
            <div key={i} style={{
              height: 10, width: `${w * 100}%`, borderRadius: 6,
              background: active
                ? `linear-gradient(90deg, ${color}${alpha(0.22)} ${shimmer - 60 - i * 12}%, ${color}${alpha(0.95)} ${shimmer - 20 - i * 12}%, ${color}${alpha(0.22)} ${shimmer + 20 - i * 12}%)`
                : `${color}${alpha(0.22)}`,
            }} />
          ))}
        </div>
        <div style={{ display: "flex", alignItems: "baseline", gap: 12, whiteSpace: "nowrap" }}>
          <span style={{ fontFamily: fonts.mono, fontSize: type.micro, letterSpacing: "0.12em", color: colors.textDim }}>TOKENS</span>
          <span style={{ fontFamily: fonts.mono, fontSize: 34, fontWeight: 700, color: colors.money, fontVariantNumeric: "tabular-nums", minWidth: 104, textAlign: "right" }}>
            {Math.round(tokens).toLocaleString("en-US")}
          </span>
        </div>
      </div>
    </div>
  );
};

type Who = "A" | "B";

const agentStatus = (frame: number, who: Who) => {
  const read = who === "A" ? T.readA : T.readB;
  if (frame < read + T.readLen - 4) return { text: "new refund request", color: colors.textDim };
  if (frame < T.thinkStart) return { text: "read budget → $100", color: colors.text };
  if (frame < T.approve + (who === "A" ? 0 : 6)) return { text: "thinking…", color: who === "A" ? colors.agentA : colors.agentB };
  if (frame < T.writeStart + (who === "A" ? 0 : 4)) return { text: "approve $70 refund", color: colors.money };
  return { text: "write budget → $30", color: colors.text };
};

const Agent: React.FC<{ who: Who }> = ({ who }) => {
  const frame = useCurrentFrame();
  const pos = who === "A" ? CARD_A : CARD_B;
  const color = who === "A" ? colors.agentA : colors.agentB;
  const name = who === "A" ? "Support Agent A" : "Support Agent B";
  const st = agentStatus(frame, who);
  const target = who === "A" ? 4210 : 4180;
  const tokens = interpolate(frame, [T.thinkStart, T.thinkEnd], [0, target], {
    extrapolateLeft: "clamp", extrapolateRight: "clamp", easing: ease.out,
  });
  const open = enter(frame, T.thinkStart - 6, springs.soft);
  const bars = 1 - progress(frame, T.thinkEnd, T.thinkEnd + 14) * 0.55;
  const active = frame >= T.thinkStart && frame < T.thinkEnd;
  // status swap pulse
  const readFrame = (who === "A" ? T.readA : T.readB) + T.readLen;
  const hit = Math.max(0, 1 - Math.abs(frame - readFrame) / 10);
  const glow = active ? color : frame >= T.approve && frame < T.stamp ? colors.money : undefined;
  return (
    <div style={{ position: "absolute", left: pos.x, top: pos.y, transform: `scale(${1 + hit * 0.02})` }}>
      <AgentCard
        name={name}
        color={color}
        width={CARD_W}
        delay={T.cardsIn + (who === "A" ? 0 : 5)}
        glow={glow}
        status={
          <span key={st.text} style={{ fontSize: 27, color: st.color, display: "inline-block", whiteSpace: "nowrap" }}>
            {st.text}
          </span>
        }
      >
        <Thinking color={color} open={Math.max(0, open)} active={active} bars={bars} tokens={tokens} />
      </AgentCard>
    </div>
  );
};

export const TheBug: React.FC = () => {
  const frame = useCurrentFrame();

  // Background drifts toward danger as things go wrong
  const wrong = progress(frame, T.approve, T.stamp + 10, ease.inOut);
  const tint = mixHex(colors.accent, colors.danger, wrong);
  const intensity = 1 + wrong * 0.5 + Math.max(0, 1 - Math.abs(frame - (T.stamp + 4)) / 14) * 0.8;

  // Impact shake when the stamp lands
  const sf = frame - (T.stamp + 5);
  const shake = sf >= 0 ? Math.sin(sf * 2.1) * 9 * Math.exp(-sf / 5) : 0;
  const push = 1 + progress(frame, T.stamp, DUR, ease.inOut) * 0.025;

  // Budget value: $100 → $30 (both agents write the same $30)
  const flip = progress(frame, T.budgetFlip - 4, T.budgetFlip + 6);
  const budgetRed = progress(frame, T.stamp + 4, T.stamp + 16);
  
  // Tray counter
  const landA = T.flyA + 4 + T.flyLen;
  const landB = T.flyB + 4 + T.flyLen;
  const sent =
    70 * progress(frame, landA - 2, landA + 12) + 70 * progress(frame, landB - 2, landB + 12);
  const trayPulse = Math.max(0, 1 - Math.abs(frame - landA) / 8) + Math.max(0, 1 - Math.abs(frame - landB) / 8);
  const overRed = progress(frame, T.overBudget, T.overBudget + 18);
  const sentColor = mixHex(colors.money, colors.danger, overRed);

  // Stamp
  const stampS = enter(frame, T.stamp, { damping: 11, stiffness: 220, mass: 0.8 });
  const stampOpacity = progress(frame, T.stamp, T.stamp + 4, ease.out);
  const stampScale = interpolate(stampS, [0, 1], [2.4, 1]);

  const trayIn = enter(frame, T.trayIn);
  const cardBottomA = [CARD_A.x + CARD_W / 2, CARD_A.y + CARD_H - 30];
  const cardBottomB = [CARD_B.x + CARD_W / 2, CARD_B.y + CARD_H - 30];
  const trayCenter = [TRAY.x + TRAY.w / 2, TRAY.y + TRAY.h / 2];

  return (
    <Background tint={tint} intensity={intensity}>
      <AbsoluteFill style={{ opacity: sceneFade(frame, DUR, 10, 12), transform: `translateX(${shake}px) scale(${push})` }}>
        {/* Read beams (budget → cards) and write beams (cards → budget) */}
        <svg width={1920} height={1080} style={{ position: "absolute", inset: 0 }}>
          <Beam d={beamA} color={colors.agentA} start={T.readA} len={T.readLen} fadeAt={T.thinkStart + 10} />
          <Beam d={beamB} color={colors.agentB} start={T.readB} len={T.readLen} fadeAt={T.thinkStart + 10} />
          <Beam d={beamA} color={colors.agentA} start={T.writeStart} len={T.writeLen} reverse fadeAt={T.budgetFlip + 14} />
          <Beam d={beamB} color={colors.agentB} start={T.writeStart + 4} len={T.writeLen} reverse fadeAt={T.budgetFlip + 14} />
        </svg>

        {/* Shared budget */}
        <div style={{ position: "absolute", left: BUDGET.x, top: BUDGET.y, width: BUDGET.w }}>
          <Panel
            delay={T.budgetIn}
            glow={budgetRed > 0.01 ? colors.danger : colors.money}
            style={{
              height: BUDGET.h, padding: "30px 40px", boxSizing: "border-box", textAlign: "center",
              outline: `${budgetRed * 4}px solid ${colors.danger}${alpha(budgetRed)}`, outlineOffset: 6,
            }}
          >
            <div style={{ fontFamily: fonts.mono, fontSize: type.small, letterSpacing: "0.2em", color: colors.textDim }}>
              REFUND BUDGET
            </div>
            <div style={{ position: "relative", height: 112, marginTop: 4 }}>
              {[
                { v: 100, o: 1 - flip, y: -30 * flip },
                { v: 30, o: flip, y: 30 * (1 - flip) },
              ].map(({ v, o, y }) => (
                <div key={v} style={{
                  position: "absolute", inset: 0, opacity: o, transform: `translateY(${y}px)`, filter: `blur(${(1 - o) * 8}px)`,
                  fontFamily: fonts.display, fontWeight: 800, fontSize: 104, letterSpacing: "-0.04em", lineHeight: "112px",
                  color: budgetRed > 0 ? mixHex(colors.money, colors.danger, budgetRed) : colors.money,
                  textShadow: `0 0 40px ${colors.money}${alpha(0.35)}`,
                }}>
                  {dollars(v)}
                </div>
              ))}
            </div>
            <div style={{ position: "relative", height: 34, marginTop: -6, overflow: "hidden" }}>
              {[
                { text: "shared by both agents", color: colors.textFaint, o: 1 - progress(frame, T.budgetFlip - 8, T.budgetFlip - 2), dir: -1 },
                {
                  text: "✓ balance looks fine",
                  color: colors.success,
                  o: progress(frame, T.budgetFlip, T.budgetFlip + 8) * (1 - progress(frame, T.stamp, T.stamp + 5)),
                  dir: frame < T.stamp ? 1 : -1,
                },
                { text: "but $140 already left", color: colors.danger, o: progress(frame, T.stamp + 6, T.stamp + 14), dir: 1 },
              ].map(({ text, color, o, dir }) =>
                o <= 0.001 ? null : (
                  <div key={text} style={{
                    position: "absolute", inset: 0, fontFamily: fonts.mono, fontSize: type.small, lineHeight: "34px", color,
                    opacity: o, transform: `translateY(${dir * (1 - o) * 22}px)`,
                  }}>
                    {text}
                  </div>
                ),
              )}
            </div>
          </Panel>
        </div>

        <Agent who="A" />
        <Agent who="B" />

        {/* Refunds tray */}
        <div style={{
          position: "absolute", left: TRAY.x, top: TRAY.y, width: TRAY.w, height: TRAY.h,
          opacity: trayIn * (1 - progress(frame, T.stamp, T.stamp + 12) * 0.6), transform: `translateY(${interpolate(trayIn, [0, 1], [40, 0])}px) scale(${1 + trayPulse * 0.03})`,
        }}>
          <div style={{
            width: "100%", height: "100%", boxSizing: "border-box", borderRadius: radius.lg, background: colors.panel,
            border: `1px solid ${overRed > 0 ? colors.danger + alpha(0.3 + overRed * 0.4) : colors.panelBorder}`,
            boxShadow: `0 30px 80px -30px rgba(0,0,0,0.8), 0 0 ${60 * trayPulse + 50 * overRed}px ${sentColor}${alpha(0.25 * trayPulse + 0.25 * overRed)}`,
            backdropFilter: "blur(14px)", padding: "26px 40px", display: "flex", filter: `blur(${progress(frame, T.stamp, T.stamp + 10) * 3}px) brightness(${1 - progress(frame, T.stamp, T.stamp + 10) * 0.45})`, alignItems: "center", justifyContent: "space-between",
          }}>
            <div>
              <div style={{ fontFamily: fonts.mono, fontSize: type.small, letterSpacing: "0.2em", color: colors.textDim }}>REFUNDS SENT</div>
              <div style={{
                fontFamily: fonts.display, fontWeight: 800, fontSize: 84, letterSpacing: "-0.04em", lineHeight: 1.05,
                color: sentColor, fontVariantNumeric: "tabular-nums",
              }}>
                {dollars(sent)}
              </div>
            </div>
            <div style={{ display: "flex", flexDirection: "column", gap: 12 }}>
              {(["A", "B"] as Who[]).map((w) => {
                const s = enter(frame, w === "A" ? landA - 2 : landB - 2, springs.bouncy);
                const c = w === "A" ? colors.agentA : colors.agentB;
                return (
                  <div key={w} style={{
                    display: "flex", alignItems: "center", gap: 14, padding: "8px 18px", borderRadius: 999,
                    background: `${colors.money}${alpha(0.1)}`, border: `1px solid ${colors.money}${alpha(0.4)}`,
                    opacity: Math.min(1, s * 1.5), transform: `translateX(${interpolate(s, [0, 1], [-30, 0])}px) scale(${interpolate(s, [0, 1], [0.7, 1])})`,
                    fontFamily: fonts.mono, fontSize: 26, color: colors.text, whiteSpace: "nowrap",
                  }}>
                    <span style={{ width: 14, height: 14, borderRadius: 4, background: c, boxShadow: `0 0 12px ${c}` }} />
                    <span style={{ color: colors.money, fontWeight: 700 }}>$70</span>
                    <span style={{ color: colors.textDim }}>Agent {w}</span>
                  </div>
                );
              })}
            </div>
          </div>
        </div>

        {/* Flying refund chips */}
        <FlyingChip from={cardBottomA} ctrl={[CARD_A.x + CARD_W / 2 + 40, TRAY.y + 140]} to={trayCenter} start={T.flyA} />
        <FlyingChip from={cardBottomB} ctrl={[CARD_B.x + CARD_W / 2 - 40, TRAY.y + 140]} to={trayCenter} start={T.flyB} />

        {/* Stamp */}
        {frame >= T.stamp ? (
          <div style={{
            position: "absolute", left: trayCenter[0], top: trayCenter[1],
            transform: `translate(-50%, -50%) rotate(-5deg) scale(${stampScale})`, opacity: stampOpacity,
          }}>
            <div style={{
              padding: "18px 44px", borderRadius: radius.md, border: `5px solid ${colors.danger}`,
              background: `linear-gradient(100deg, ${colors.danger}${alpha(0.3)}, #FF9F43${alpha(0.22)}), ${colors.bg}`,
              boxShadow: `0 0 80px ${colors.danger}${alpha(0.55)}, inset 0 0 30px ${colors.danger}${alpha(0.3)}`,
              fontFamily: fonts.display, fontWeight: 800, fontSize: 58, letterSpacing: "-0.02em", color: colors.text,
              whiteSpace: "nowrap", textTransform: "none",
            }}>
              <span style={{ color: colors.danger }}>$140</span> out of a <span style={{ color: colors.money }}>$100</span> budget
            </div>
          </div>
        ) : null}

        {/* Caption */}
        <div style={{ position: "absolute", left: 120, right: 120, top: 896, display: "flex", justifyContent: "center" }}>
          <Headline text="Both agents read before either wrote. !Lost! !update!." delay={T.caption} size={type.h3} stagger={3} weight={700} />
        </div>
      </AbsoluteFill>
    </Background>
  );
};
