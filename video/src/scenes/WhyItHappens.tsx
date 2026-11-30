import React from "react";
import { AbsoluteFill, Easing, interpolate, useCurrentFrame } from "remotion";
import { alpha, Background } from "../components/Background";
import { Headline } from "../components/Text";
import { durationOf } from "../timeline";
import { colors, enter, fonts, progress, radius, sceneFade, springs, type } from "../theme";

/**
 * Scene 3: why the lost update happens. A two-lane timeline (agent A, agent B) draws left to right under
 * a playhead: read -> long thinking -> write. The thinking bars overlap, a red bracket marks the window
 * where both agents decided on stale data, and a shared budget lane shows the second write landing on
 * top of the first. Kinetic headlines swap one idea at a time above the diagram.
 */

const DURATION = durationOf("WhyItHappens");

// Diagram geometry (1920x1080 frame coordinates).
const PANEL = { x: 200, y: 404, w: 1520, h: 500 };
const TRACK_X0 = 520;
const TRACK_X1 = 1640;
const TRACK_W = TRACK_X1 - TRACK_X0;
const BAR_H = 58;
const LANE_A_Y = 500; // lane centers
const LANE_B_Y = 592;
const BUDGET_Y = 800;
const BUDGET_H = 54;

type Seg = { label: string; from: number; to: number; kind: "read" | "think" | "write" };

// Normalized time (0..1 along the track).
const laneA: Seg[] = [
  { label: "read", from: 0.0, to: 0.09, kind: "read" },
  { label: "thinking (seconds, $$$)", from: 0.105, to: 0.69, kind: "think" },
  { label: "write", from: 0.705, to: 0.795, kind: "write" },
];
const laneB: Seg[] = [
  { label: "read", from: 0.06, to: 0.15, kind: "read" },
  { label: "thinking (seconds, $$$)", from: 0.165, to: 0.79, kind: "think" },
  { label: "write", from: 0.805, to: 0.895, kind: "write" },
];
const OVERLAP = { from: laneB[1].from, to: laneA[1].to };
const A_WRITE_END = laneA[2].to;
const B_WRITE_END = laneB[2].to;

const xAt = (t: number) => TRACK_X0 + t * TRACK_W;

// Playhead: frame -> normalized time. One smooth ease across the whole sweep.
const PLAY_START = 12;
const PLAY_END = 142;
const CAPTION_IN = 134;
const CAPTION_OUT = 170;
const playT = (frame: number) =>
  interpolate(frame, [PLAY_START, PLAY_END], [0, 1.0], {
    extrapolateLeft: "clamp",
    extrapolateRight: "clamp",
    easing: Easing.bezier(0.35, 0, 0.6, 1),
  });

// Headline beats: [in, out]. The last line holds to the scene fade.
const BEATS: { text: string; at: number; out?: number; size?: number }[] = [
  { text: "Agents read.", at: 4, out: 38 },
  { text: "Think for seconds.", at: 47, out: 90 },
  { text: "Then write.", at: 99, out: 136 },
  { text: "Frameworks decide *who* *runs* *when.*", at: 145, out: 184, size: 80 },
  { text: "Nothing protects !what! !they! !share!.", at: 192, size: 80 },
];

const HeadlineBeat: React.FC<{ text: string; at: number; out?: number; size?: number }> = ({ text, at, out, size = 88 }) => {
  const frame = useCurrentFrame();
  if (frame < at - 1) return null;
  if (out !== undefined && frame > out + 9) return null;
  const leave = out === undefined ? 0 : progress(frame, out, out + 8, Easing.bezier(0.5, 0, 0.75, 0));
  return (
    <AbsoluteFill
      style={{
        top: 150,
        height: 200,
        justifyContent: "center",
        alignItems: "center",
        opacity: 1 - leave,
        transform: `translateY(${-28 * leave}px)`,
        filter: `blur(${8 * leave}px)`,
      }}
    >
      <Headline text={text} delay={at} size={size} stagger={4} />
    </AbsoluteFill>
  );
};

/** One bar in a lane, drawn from its left edge as the playhead passes. */
const Bar: React.FC<{ seg: Seg; y: number; color: string; t: number; frame: number }> = ({ seg, y, color, t, frame }) => {
  const span = seg.to - seg.from;
  const raw = Math.max(0, Math.min(1, (t - seg.from) / span));
  if (raw <= 0) return null;
  const fullW = span * TRACK_W;
  const w = Math.max(BAR_H * 0.4, raw * fullW);
  const think = seg.kind === "think";
  // Label settles in once there is room for it.
  const labelOn = think
    ? interpolate(w, [400, 520], [0, 1], { extrapolateLeft: "clamp", extrapolateRight: "clamp" })
    : interpolate(raw, [0.55, 1], [0, 1], { extrapolateLeft: "clamp", extrapolateRight: "clamp" });
  const drawing = raw < 1;
  const shimmerX = (frame * 9) % 600;
  return (
    <div
      style={{
        position: "absolute",
        left: xAt(seg.from),
        top: y - BAR_H / 2,
        width: w,
        height: BAR_H,
        borderRadius: 14,
        overflow: "hidden",
        background: think ? `${color}${alpha(0.16)}` : `${color}${alpha(0.88)}`,
        border: `1.5px solid ${color}${alpha(think ? 0.65 : 1)}`,
        boxShadow: think ? "none" : `0 10px 30px -10px ${color}${alpha(0.7)}`,
      }}
    >
      {think ? (
        <>
          {/* diagonal hatching: time burning */}
          <div
            style={{
              position: "absolute",
              inset: 0,
              backgroundImage: `repeating-linear-gradient(115deg, ${color}${alpha(0.12)} 0px, ${color}${alpha(0.12)} 10px, transparent 10px, transparent 22px)`,
              backgroundPosition: `${-frame * 1.2}px 0px`,
            }}
          />
          {/* shimmer while the model is thinking */}
          <div
            style={{
              position: "absolute",
              top: 0,
              bottom: 0,
              left: shimmerX - 200,
              width: 200,
              background: `linear-gradient(90deg, transparent, ${color}${alpha(drawing ? 0.35 : 0.14)}, transparent)`,
            }}
          />
        </>
      ) : null}
      <div
        style={{
          position: "absolute",
          inset: 0,
          display: "flex",
          alignItems: "center",
          justifyContent: think ? "flex-start" : "center",
          paddingLeft: think ? 24 : 0,
          fontFamily: fonts.mono,
          fontSize: type.small,
          fontWeight: think ? 500 : 700,
          color: think ? colors.text : colors.bg,
          whiteSpace: "nowrap",
          opacity: labelOn,
          transform: `translateY(${(1 - labelOn) * 8}px)`,
        }}
      >
        {seg.label}
      </div>
    </div>
  );
};

const LaneLabel: React.FC<{ name: string; color: string; y: number; delay: number; frame: number; emphasis: number }> = ({
  name,
  color,
  y,
  delay,
  frame,
  emphasis,
}) => {
  const s = enter(frame, delay);
  return (
    <div
      style={{
        position: "absolute",
        left: PANEL.x + 52,
        top: y - 22,
        height: 44,
        display: "flex",
        alignItems: "center",
        gap: 16,
        opacity: s,
        transform: `translateX(${(1 - s) * -24}px)`,
      }}
    >
      <div
        style={{
          width: 16,
          height: 16,
          borderRadius: 999,
          background: color,
          boxShadow: `0 0 ${12 + emphasis * 18}px ${color}${alpha(0.6 + emphasis * 0.4)}`,
        }}
      />
      <div style={{ fontFamily: fonts.display, fontSize: 30, fontWeight: 600, color: colors.text, letterSpacing: "-0.01em" }}>{name}</div>
    </div>
  );
};

export const WhyItHappens: React.FC = () => {
  const frame = useCurrentFrame();
  const t = playT(frame);

  // Diagram entrance.
  const panelIn = enter(frame, 0, springs.soft);
  const trackIn = progress(frame, 4, 30);

  // Beats after the sweep.
  const frameworksBeat = progress(frame, 146, 162) * (1 - progress(frame, 186, 198));
  const shareBeat = progress(frame, 194, 212);

  // Overlap highlight and bracket.
  const bandIn = enter(frame, 106, springs.soft);
  const bracketDraw = progress(frame, 112, 136, Easing.bezier(0.65, 0, 0.35, 1));
  const bracketLabel = enter(frame, 128, springs.snappy);

  // Playhead visibility: in at start, out after sweep.
  const playheadOn = progress(frame, 8, 18) * (1 - progress(frame, PLAY_END + 2, PLAY_END + 16));
  const playX = xAt(t);

  // Budget lane: segments revealed by the playhead.
  const budgetSegs = [
    { from: 0, to: A_WRITE_END, label: "$100", hot: false },
    { from: A_WRITE_END, to: B_WRITE_END, label: "$30", hot: false },
    { from: B_WRITE_END, to: 1, label: "$30", hot: true },
  ];

  // The lanes dim slightly while the shared-state line lands, so the eye goes to the budget.
  const laneDim = 1 - 0.45 * shareBeat;

  const dangerGlow = shareBeat;

  // Brief mono caption as B's write lands; gone before the closing headline.
  const captionOut = progress(frame, CAPTION_OUT, CAPTION_OUT + 10, Easing.bezier(0.5, 0, 0.75, 0));
  const captionOn = enter(frame, CAPTION_IN, springs.snappy) * (1 - captionOut);

  return (
    <Background tint={colors.danger} intensity={0.9}>
      <AbsoluteFill style={{ opacity: sceneFade(frame, DURATION, 10, 14) }}>
        {BEATS.map((b) => (
          <HeadlineBeat key={b.text} {...b} />
        ))}

        {/* Diagram panel */}
        <div
          style={{
            position: "absolute",
            left: PANEL.x,
            top: PANEL.y,
            width: PANEL.w,
            height: PANEL.h,
            borderRadius: radius.lg,
            background: colors.panel,
            border: `1px solid ${colors.panelBorder}`,
            boxShadow: "0 40px 100px -40px rgba(0,0,0,0.85)",
            backdropFilter: "blur(14px)",
            opacity: panelIn,
            transform: `translateY(${(1 - panelIn) * 50}px) scale(${0.97 + 0.03 * panelIn})`,
          }}
        />

        <AbsoluteFill style={{ opacity: panelIn, transform: `translateY(${(1 - panelIn) * 50}px)` }}>
          {/* time axis */}
          <div
            style={{
              position: "absolute",
              left: TRACK_X0,
              top: 436,
              width: TRACK_W * trackIn,
              height: 1,
              background: `linear-gradient(90deg, ${colors.textFaint}, ${colors.textFaint}${alpha(0.2)})`,
            }}
          />
          <div
            style={{
              position: "absolute",
              left: TRACK_X1 - 160,
              top: 444,
              width: 160,
              textAlign: "right",
              fontFamily: fonts.mono,
              fontSize: 22,
              letterSpacing: "0.18em",
              textTransform: "uppercase",
              color: colors.textFaint,
              opacity: trackIn,
            }}
          >
            {"time →"}
          </div>

          {/* lane guides */}
          {[LANE_A_Y, LANE_B_Y].map((y, i) => (
            <div
              key={y}
              style={{
                position: "absolute",
                left: TRACK_X0,
                top: y,
                width: TRACK_W * progress(frame, 6 + i * 4, 34 + i * 4),
                height: 1,
                borderTop: `1px dashed ${colors.textFaint}${alpha(0.55)}`,
              }}
            />
          ))}

          {/* overlap band (behind bars) */}
          <div
            style={{
              position: "absolute",
              left: xAt(OVERLAP.from),
              top: LANE_A_Y - BAR_H / 2 - 16,
              width: (OVERLAP.to - OVERLAP.from) * TRACK_W,
              height: LANE_B_Y - LANE_A_Y + BAR_H + 32,
              borderRadius: 18,
              background: `${colors.danger}${alpha(0.1 * bandIn)}`,
              border: `1.5px solid ${colors.danger}${alpha(0.45 * bandIn)}`,
              boxShadow: `0 0 60px -10px ${colors.danger}${alpha(0.35 * bandIn)}`,
              opacity: bandIn,
              transform: `scaleY(${0.9 + 0.1 * bandIn})`,
            }}
          />

          <LaneLabel name="Agent A" color={colors.agentA} y={LANE_A_Y} delay={6} frame={frame} emphasis={frameworksBeat} />
          <LaneLabel name="Agent B" color={colors.agentB} y={LANE_B_Y} delay={10} frame={frame} emphasis={frameworksBeat} />

          {/* write connectors: each write lands on the shared budget */}
          {[
            { x: xAt(laneA[2].from + (laneA[2].to - laneA[2].from) / 2), y0: LANE_A_Y + BAR_H / 2, color: colors.agentA, at: laneA[2].to },
            { x: xAt(laneB[2].from + (laneB[2].to - laneB[2].from) / 2), y0: LANE_B_Y + BAR_H / 2, color: colors.agentB, at: laneB[2].to },
          ].map((c, i) => {
            const p = Math.max(0, Math.min(1, (t - c.at + 0.02) / 0.05));
            if (p <= 0) return null;
            const y1 = BUDGET_Y - BUDGET_H / 2;
            return (
              <div
                key={i}
                style={{
                  position: "absolute",
                  left: c.x - 1,
                  top: c.y0 + 4,
                  width: 0,
                  height: (y1 - c.y0 - 8) * p,
                  borderLeft: `2px dashed ${c.color}${alpha(0.8 * laneDim + 0.2)}`,
                }}
              />
            );
          })}

          <div style={{ position: "absolute", inset: 0, opacity: laneDim }}>
            {laneA.map((s) => (
              <Bar key={"a" + s.label + s.from} seg={s} y={LANE_A_Y} color={colors.agentA} t={t} frame={frame} />
            ))}
            {laneB.map((s) => (
              <Bar key={"b" + s.label + s.from} seg={s} y={LANE_B_Y} color={colors.agentB} t={t} frame={frame} />
            ))}
          </div>

          {/* red bracket under the overlap */}
          <svg
            width={1920}
            height={1080}
            style={{ position: "absolute", left: 0, top: 0, overflow: "visible" }}
            viewBox="0 0 1920 1080"
          >
            {(() => {
              const x0 = xAt(OVERLAP.from);
              const x1 = xAt(OVERLAP.to);
              const yTop = LANE_B_Y + BAR_H / 2 + 26;
              const yBar = yTop + 16;
              const mid = (x0 + x1) / 2;
              const d = `M ${x0} ${yTop} L ${x0} ${yBar} L ${mid - 14} ${yBar} L ${mid} ${yBar + 12} L ${mid + 14} ${yBar} L ${x1} ${yBar} L ${x1} ${yTop}`;
              const len = (x1 - x0) + 2 * 16 + 40;
              return (
                <path
                  d={d}
                  fill="none"
                  stroke={colors.danger}
                  strokeWidth={4}
                  strokeLinecap="round"
                  strokeLinejoin="round"
                  strokeDasharray={len}
                  strokeDashoffset={len * (1 - bracketDraw)}
                  style={{ filter: `drop-shadow(0 0 10px ${colors.danger}${alpha(0.7)})` }}
                />
              );
            })()}
          </svg>
          <div
            style={{
              position: "absolute",
              left: xAt(OVERLAP.from),
              width: (OVERLAP.to - OVERLAP.from) * TRACK_W,
              top: LANE_B_Y + BAR_H / 2 + 66,
              display: "flex",
              justifyContent: "center",
              opacity: bracketLabel,
              transform: `translateY(${(1 - bracketLabel) * 14}px)`,
            }}
          >
            <div
              style={{
                fontFamily: fonts.display,
                fontSize: 32,
                fontWeight: 700,
                color: colors.danger,
                letterSpacing: "-0.01em",
                whiteSpace: "nowrap",
              }}
            >
              both decided on stale data
            </div>
          </div>

          {/* shared budget lane */}
          <div
            style={{
              position: "absolute",
              left: PANEL.x + 52,
              top: BUDGET_Y - 22,
              height: 44,
              display: "flex",
              alignItems: "center",
              gap: 16,
              opacity: enter(frame, 14),
            }}
          >
            <div
              style={{
                width: 16,
                height: 16,
                borderRadius: 4,
                background: dangerGlow > 0.01 ? colors.danger : colors.money,
                boxShadow: `0 0 ${12 + dangerGlow * 20}px ${dangerGlow > 0.01 ? colors.danger : colors.money}${alpha(0.7)}`,
              }}
            />
            <div style={{ fontFamily: fonts.display, fontSize: 30, fontWeight: 600, color: colors.text, letterSpacing: "-0.01em" }}>
              Shared budget
            </div>
          </div>
          <div
            style={{
              position: "absolute",
              left: TRACK_X0,
              top: BUDGET_Y - BUDGET_H / 2,
              width: TRACK_W * progress(frame, 10, 40),
              height: BUDGET_H,
              borderRadius: 14,
              border: `1.5px solid ${interpolateColor(dangerGlow)}`,
              background: `${colors.money}${alpha(0.04)}`,
              boxShadow: dangerGlow > 0 ? `0 0 ${50 * dangerGlow}px -6px ${colors.danger}${alpha(0.6 * dangerGlow)}` : "none",
            }}
          />
          {budgetSegs.map((s, i) => {
            const raw = Math.max(0, Math.min(1, (t - s.from) / (s.to - s.from)));
            const visible = s.from === 0 ? Math.max(raw, progress(frame, 14, 30)) : raw;
            if (visible <= 0) return null;
            const hotPulse = s.hot ? enter(frame, PLAY_START + 118, springs.bouncy) : 0;
            const textOn = s.from === 0 ? progress(frame, 18, 34) : interpolate(raw, [0.2, 0.8], [0, 1], { extrapolateLeft: "clamp", extrapolateRight: "clamp" });
            const c = s.hot ? colors.danger : colors.money;
            return (
              <div
                key={i}
                style={{
                  position: "absolute",
                  left: xAt(s.from) + 6,
                  top: BUDGET_Y - BUDGET_H / 2 + 6,
                  width: Math.max(0, (s.to - s.from) * TRACK_W * (s.from === 0 ? 1 : visible) - 12),
                  height: BUDGET_H - 12,
                  borderRadius: 10,
                  background: `${c}${alpha(s.hot ? 0.2 + 0.1 * hotPulse : 0.13)}`,
                  display: "flex",
                  alignItems: "center",
                  justifyContent: "center",
                  overflow: "hidden",
                }}
              >
                <span
                  style={{
                    fontFamily: fonts.mono,
                    fontSize: type.small,
                    fontWeight: 700,
                    color: c,
                    opacity: textOn,
                    transform: `scale(${s.hot ? 0.8 + 0.2 * hotPulse : 1})`,
                  }}
                >
                  {s.label}
                </span>
              </div>
            );
          })}

          {/* the punchline under the budget lane */}
          <div
            style={{
              position: "absolute",
              left: TRACK_X0,
              width: TRACK_W,
              top: BUDGET_Y + BUDGET_H / 2 + 14,
              textAlign: "right",
              fontFamily: fonts.mono,
              fontSize: type.small,
              fontWeight: 500,
              color: colors.danger,
              opacity: captionOn,
              transform: `translateY(${(1 - enter(frame, CAPTION_IN, springs.snappy)) * 10 - 8 * captionOut}px)`,
              filter: `blur(${6 * captionOut}px)`,
            }}
          >
            {captionOn > 0.001 ? "B's write overwrote A's" : null}
          </div>

          {/* playhead */}
          <div
            style={{
              position: "absolute",
              left: playX - 1,
              top: 424,
              width: 2,
              height: BUDGET_Y + BUDGET_H / 2 + 14 - 424,
              background: `linear-gradient(180deg, ${colors.text}, ${colors.text}${alpha(0.35)})`,
              boxShadow: `0 0 14px ${colors.text}${alpha(0.5)}`,
              opacity: playheadOn,
            }}
          >
            <div
              style={{
                position: "absolute",
                left: -7,
                top: -7,
                width: 16,
                height: 16,
                borderRadius: 999,
                background: colors.text,
                boxShadow: `0 0 18px ${colors.text}${alpha(0.8)}`,
              }}
            />
          </div>
        </AbsoluteFill>
      </AbsoluteFill>
    </Background>
  );
};

/** Budget outline color: money gold at rest, danger red on the final beat. */
const interpolateColor = (p: number) => (p > 0.5 ? `${colors.danger}${alpha(0.5 + 0.5 * p)}` : `${colors.money}${alpha(0.45 * (1 - p))}`);
