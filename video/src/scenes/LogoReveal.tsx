import React from "react";
import { AbsoluteFill, interpolate, useCurrentFrame } from "remotion";
import { Background } from "../components/Background";
import { LogoMark } from "../components/Logo";
import { Headline } from "../components/Text";
import { durationOf } from "../timeline";
import { colors, ease, enter, fonts, gradients, progress, sceneFade, springs } from "../theme";

/*
 * LogoReveal (6 s): the hero moment.
 *   0-40    stage tint shifts danger red -> brand violet; the mark scales in with its squares overlapping
 *   20      squares separate (isolation); a ring pulse and a light sweep fire behind the mark
 *   44-72   mark glides left as the wordmark "Isolate" resolves letter by letter
 *   66-90   tagline "Transactions for AI agents." rises in
 *   90-150  hold the full lockup (> 2 s), slow push-in
 *   150-172 shared-element hand-off: tagline clears, the lockup shrinks and flies to the exact spot
 *           where TheFix's Isolate panel header sits, so the next scene grows out of the logo
 *   174-180 fade
 */

const MARK = 260;
const WORD_SIZE = 200;
const WORD_W = 575; // approx. rendered width of "Isolate" at WORD_SIZE, Inter 800
const GAP = 76;
const ROW_W = MARK + GAP + WORD_W;
const SEPARATE_AT = 20;
const LOCKUP_AT = 44;
const TAGLINE_AT = 66;
const MOVE_AT = 150;

// Where TheFix draws its Isolate header (LogoMark 44px at x 813, y 384; wordmark 34px). Matching it
// lets the lockup hand off to the next scene as one continuous object.
const HANDOFF_K = 44 / MARK;
const HANDOFF_MARK_C = { x: 785 + 28 + 22, y: 362 + 22 + 22 };
const HANDOFF_ROW_C = { x: HANDOFF_MARK_C.x + ((ROW_W - MARK) / 2) * HANDOFF_K, y: HANDOFF_MARK_C.y };
const ROW_Y_START = 540;
const ROW_Y_HOLD = 462;

/** Mix two #RRGGBB colors, returning #RRGGBB (Background appends a hex alpha suffix). */
const mixHex = (a: string, b: string, t: number) => {
  const pa = [1, 3, 5].map((i) => parseInt(a.slice(i, i + 2), 16));
  const pb = [1, 3, 5].map((i) => parseInt(b.slice(i, i + 2), 16));
  return (
    "#" +
    pa
      .map((v, i) =>
        Math.round(v + (pb[i] - v) * t)
          .toString(16)
          .padStart(2, "0"),
      )
      .join("")
  );
};

/** Expanding ring that fades as it grows. */
const Ring: React.FC<{ frame: number; start: number; color: string; maxScale: number; width: number }> = ({
  frame,
  start,
  color,
  maxScale,
  width,
}) => {
  const p = progress(frame, start, start + 46, ease.out);
  if (frame < start) return null;
  return (
    <div
      style={{
        position: "absolute",
        width: MARK,
        height: MARK,
        left: -MARK / 2,
        top: -MARK / 2,
        borderRadius: "50%",
        border: `${width}px solid ${color}`,
        boxShadow: `0 0 40px ${color}66, inset 0 0 30px ${color}44`,
        transform: `scale(${interpolate(p, [0, 1], [0.7, maxScale])})`,
        opacity: interpolate(p, [0, 0.15, 1], [0, 0.85, 0]),
      }}
    />
  );
};

/** Wordmark that resolves letter by letter, then gets a single light glint across it. */
const Wordmark: React.FC<{ frame: number; delay: number }> = ({ frame, delay }) => {
  const letters = "Isolate".split("");
  const glint = progress(frame, delay + 30, delay + 62, ease.inOut);
  return (
    <div
      style={{
        position: "relative",
        fontFamily: fonts.display,
        fontWeight: 800,
        fontSize: WORD_SIZE,
        letterSpacing: "-0.045em",
        lineHeight: 1,
        color: colors.text,
        display: "flex",
        whiteSpace: "nowrap",
      }}
    >
      {letters.map((ch, i) => {
        const s = enter(frame, delay + i * 2.5, springs.soft);
        return (
          <span
            key={i}
            style={{
              display: "inline-block",
              opacity: s,
              transform: `translateY(${interpolate(s, [0, 1], [36, 0])}px)`,
              filter: `blur(${interpolate(s, [0, 1], [14, 0])}px)`,
            }}
          >
            {ch}
          </span>
        );
      })}
      {/* glint: a soft bright band sweeping across, clipped to the glyphs */}
      <div
        style={{
          position: "absolute",
          inset: 0,
          display: "flex",
          backgroundImage: `linear-gradient(100deg, transparent ${glint * 140 - 30}%, rgba(255,255,255,0.0) ${glint * 140 - 20}%, ${colors.accent2} ${glint * 140 - 8}%, rgba(255,255,255,0.0) ${glint * 140 + 4}%, transparent ${glint * 140 + 14}%)`,
          WebkitBackgroundClip: "text",
          color: "transparent",
          opacity: glint > 0 && glint < 1 ? 0.9 : 0,
          pointerEvents: "none",
        }}
      >
        {letters.map((ch, i) => (
          <span key={i} style={{ display: "inline-block" }}>
            {ch}
          </span>
        ))}
      </div>
    </div>
  );
};

export const LogoReveal: React.FC = () => {
  const frame = useCurrentFrame();
  const total = durationOf("LogoReveal");

  // Stage tint: red -> violet over the first ~40 frames.
  const tintT = progress(frame, 2, 42, ease.inOut);
  const tint = mixHex(colors.danger, colors.accent, tintT);
  const intensity = 1 + 0.5 * progress(frame, SEPARATE_AT, SEPARATE_AT + 40) - 0.3 * progress(frame, MOVE_AT, MOVE_AT + 24);

  // Mark entrance and separation.
  const markIn = enter(frame, 0, springs.soft);
  const sep = enter(frame, SEPARATE_AT, springs.soft);

  // Lockup: mark glides from center to its place left of the wordmark.
  const lock = enter(frame, LOCKUP_AT, springs.soft);
  const markShift = (1 - lock) * ((GAP + WORD_W) / 2);

  // Slow, almost subliminal push-in; settles at exactly 1 before the hand-off so the target is precise.
  const push = interpolate(frame, [0, MOVE_AT], [0.97, 1], { extrapolateRight: "clamp", easing: ease.inOut });

  // Hand-off move: tagline and effects clear first, then the lockup flies to TheFix's panel header.
  const clear = progress(frame, MOVE_AT, MOVE_AT + 12, ease.inOut);
  const mv = enter(frame, MOVE_AT + 4, { damping: 200, stiffness: 120, mass: 0.9 });

  // Brand glow behind the mark swells as the squares separate.
  const glow = progress(frame, SEPARATE_AT - 4, SEPARATE_AT + 36, ease.out) * (1 - clear);
  const sweepRot = interpolate(frame, [SEPARATE_AT, total], [-40, 160]);
  const sweepOpacity = interpolate(glow, [0, 1], [0, 0.55]) * (1 - 0.5 * progress(frame, 100, MOVE_AT, ease.inOut));

  // Row settles upward to make room for the tagline (mark starts dead-center on screen).
  const rise = enter(frame, TAGLINE_AT - 14, springs.soft);
  const rowYHold = interpolate(rise, [0, 1], [ROW_Y_START, ROW_Y_HOLD]);
  const rowX = interpolate(mv, [0, 1], [960, HANDOFF_ROW_C.x]);
  const rowY = interpolate(mv, [0, 1], [rowYHold, HANDOFF_ROW_C.y]);
  const rowK = interpolate(mv, [0, 1], [1, HANDOFF_K]);

  // Tagline underline accent
  const rule = progress(frame, TAGLINE_AT + 12, TAGLINE_AT + 40, ease.out);
  const taglineTop = rowYHold + MARK / 2 + 60;

  return (
    <Background tint={tint} intensity={intensity}>
      <AbsoluteFill style={{ opacity: sceneFade(frame, total, 8, 6) }}>
        <AbsoluteFill style={{ transform: `scale(${push})` }}>
          {/* Lockup row, centered on (rowX, rowY) */}
          <div
            style={{
              position: "absolute",
              left: rowX - ROW_W / 2,
              top: rowY - MARK / 2,
              width: ROW_W,
              height: MARK,
              display: "flex",
              alignItems: "center",
              gap: GAP,
              transform: `scale(${rowK})`,
              transformOrigin: "50% 50%",
            }}
          >
            <div
              style={{
                position: "relative",
                width: MARK,
                height: MARK,
                flexShrink: 0,
                transform: `translateX(${markShift}px)`,
              }}
            >
              {/* Effects layer, centered on the mark */}
              <div style={{ position: "absolute", left: MARK / 2, top: MARK / 2, width: 0, height: 0 }}>
                {/* soft brand glow */}
                <div
                  style={{
                    position: "absolute",
                    width: 900,
                    height: 900,
                    left: -450,
                    top: -450,
                    borderRadius: "50%",
                    background: `radial-gradient(circle, ${colors.accent}55 0%, ${colors.accent2}1f 32%, transparent 62%)`,
                    opacity: glow,
                    transform: `scale(${interpolate(glow, [0, 1], [0.5, 1])})`,
                  }}
                />
                {/* rotating light sweep */}
                <div
                  style={{
                    position: "absolute",
                    width: 760,
                    height: 760,
                    left: -380,
                    top: -380,
                    borderRadius: "50%",
                    background: `conic-gradient(from ${sweepRot}deg, transparent 0deg, ${colors.accent2}55 30deg, transparent 70deg, transparent 180deg, ${colors.accent}55 210deg, transparent 250deg)`,
                    maskImage: "radial-gradient(circle, black 18%, transparent 68%)",
                    WebkitMaskImage: "radial-gradient(circle, black 18%, transparent 68%)",
                    opacity: sweepOpacity,
                  }}
                />
                <Ring frame={frame} start={SEPARATE_AT + 4} color={colors.accent} maxScale={2.6} width={3} />
                <Ring frame={frame} start={SEPARATE_AT + 12} color={colors.accent2} maxScale={3.3} width={2} />
              </div>
              {/* the mark itself */}
              <div
                style={{
                  position: "absolute",
                  inset: 0,
                  opacity: markIn,
                  transform: `scale(${interpolate(markIn, [0, 1], [0.6, 1]) * (1 + 0.04 * Math.sin(Math.PI * sep))})`,
                  filter: `blur(${interpolate(markIn, [0, 1], [12, 0])}px)`,
                }}
              >
                <LogoMark size={MARK} animateFrom={SEPARATE_AT} />
              </div>
            </div>
            <div style={{ width: WORD_W, flexShrink: 0, display: "flex", justifyContent: "flex-start" }}>
              <Wordmark frame={frame} delay={LOCKUP_AT + 6} />
            </div>
          </div>

          {/* Tagline + rule: clears (drifts down, fades) before the hand-off move */}
          <div
            style={{
              position: "absolute",
              left: 0,
              right: 0,
              top: taglineTop,
              display: "flex",
              flexDirection: "column",
              alignItems: "center",
              opacity: 1 - clear,
              transform: `translateY(${clear * 24}px)`,
              filter: `blur(${clear * 6}px)`,
            }}
          >
            <Headline text="*Transactions* for AI agents." delay={TAGLINE_AT} size={68} weight={600} stagger={4} />
            <div
              style={{
                marginTop: 34,
                width: 260,
                height: 3,
                borderRadius: 2,
                backgroundImage: gradients.brand,
                transform: `scaleX(${rule})`,
                opacity: rule,
              }}
            />
          </div>
        </AbsoluteFill>
      </AbsoluteFill>
    </Background>
  );
};
