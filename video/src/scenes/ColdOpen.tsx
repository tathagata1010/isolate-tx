import React from "react";
import { AbsoluteFill, interpolate, useCurrentFrame } from "remotion";
import { Background } from "../components/Background";
import { Headline } from "../components/Text";
import { durationOf } from "../timeline";
import { colors, ease, enter, fonts, progress, springs, type } from "../theme";

/**
 * 1. ColdOpen (0:00–0:05)
 * Black. A monospace line types itself, deliberately: "two agents. one $100 budget."
 * A soft pulse, the line lifts and recedes, and the question resolves in display type.
 * Then a beat of stillness before the fade.
 */

const LINE = "two agents. one $100 budget.";
const MONEY_START = LINE.indexOf("$100");
const MONEY_END = MONEY_START + "$100".length;

// Beats (frames, 30 fps)
const TYPE_START = 14; // caret blinks alone first
const CPS = 18;
const TYPE_END = TYPE_START + Math.ceil((LINE.length / CPS) * 30); // ~61
const PULSE_AT = TYPE_END + 4;
const LIFT_AT = TYPE_END + 12;
const QUESTION_AT = LIFT_AT + 6;

/** Typed line with a fixed layout (untyped chars reserved but invisible) so it never shifts. */
const TypedLine: React.FC<{ frame: number }> = ({ frame }) => {
  const chars = Math.max(0, Math.min(LINE.length, Math.floor(((frame - TYPE_START) / 30) * CPS)));
  const typing = frame >= TYPE_START && chars < LINE.length;
  const blinkOn = Math.floor(frame / 14) % 2 === 0;
  // Caret is lit from frame 0 (so the first frame / thumbnail is never empty), retires as the line lifts.
  const caretAlive = frame < LIFT_AT + 4;
  const caretOpacity = caretAlive ? (typing || frame < 10 ? 1 : blinkOn ? 1 : 0) : 0;
  const moneyGlow = progress(frame, TYPE_START + (MONEY_END / CPS) * 30, TYPE_START + (MONEY_END / CPS) * 30 + 18);

  return (
    <div
      style={{
        fontFamily: fonts.mono,
        fontSize: 52,
        fontWeight: 500,
        letterSpacing: "-0.01em",
        color: colors.text,
        whiteSpace: "pre",
        position: "relative",
      }}
    >
      {LINE.split("").map((c, i) => {
        const visible = i < chars;
        const isMoney = i >= MONEY_START && i < MONEY_END;
        return (
          <span
            key={i}
            style={{
              opacity: visible ? 1 : 0,
              color: isMoney ? interpolateColor(moneyGlow) : colors.text,
              textShadow: isMoney ? `0 0 ${24 * moneyGlow}px ${colors.money}66` : undefined,
            }}
          >
            {c}
          </span>
        );
      })}
      {/* Caret: absolutely positioned at the typing head so the line stays centered. */}
      <span
        style={{
          position: "absolute",
          top: 0,
          left: `${chars * 0.6}em`,
          marginLeft: "0.06em",
          color: colors.accent2,
          opacity: caretOpacity,
        }}
      >
        ▍
      </span>
    </div>
  );
};

/** Text color eases from white to money gold once "$100" is typed. */
const interpolateColor = (t: number) => {
  const a = [0xf2, 0xf4, 0xff];
  const b = [0xff, 0xd1, 0x66];
  const mix = a.map((v, i) => Math.round(v + (b[i] - v) * t));
  return `rgb(${mix[0]}, ${mix[1]}, ${mix[2]})`;
};

export const ColdOpen: React.FC = () => {
  const frame = useCurrentFrame();
  const total = durationOf("ColdOpen");

  // Lift: line rises, shrinks slightly and steps back in tone.
  const lift = enter(frame, LIFT_AT, springs.soft);
  const lineY = interpolate(lift, [0, 1], [0, -112]);
  const lineScale = interpolate(lift, [0, 1], [1, 0.8]);
  const lineDim = interpolate(lift, [0, 1], [1, 0.62]);

  // Soft pulse: a ring of light expands from the line once typing finishes.
  const pulse = progress(frame, PULSE_AT, PULSE_AT + 30, ease.out);
  const pulseOpacity = frame < PULSE_AT ? 0 : interpolate(pulse, [0, 0.15, 1], [0, 0.55, 0]);
  const pulseScale = interpolate(pulse, [0, 1], [0.6, 1.5]);

  // Question rule: a hairline grows under the question, then stays.
  const rule = enter(frame, QUESTION_AT + 16, springs.soft);

  // Slow cinematic push-in across the whole scene.
  const push = interpolate(frame, [0, total], [1, 1.035]);

  // Background glow wakes up a little when the question lands.
  const glow = interpolate(enter(frame, QUESTION_AT, springs.soft), [0, 1], [0.12, 0.3]);

  return (
    <Background intensity={glow} tint={colors.accent}>
      <AbsoluteFill
        style={{
          justifyContent: "center",
          alignItems: "center",
          // No fade-in: the caret holds frame 0. Fade out only.
          opacity: 1 - progress(frame, total - 10, total, ease.inOut),
          transform: `scale(${push})`,
        }}
      >
        {/* Pulse ring */}
        <div
          style={{
            position: "absolute",
            width: 1100,
            height: 260,
            borderRadius: "50%",
            background: `radial-gradient(ellipse at center, ${colors.accent}55 0%, ${colors.accent2}22 40%, transparent 70%)`,
            opacity: pulseOpacity,
            transform: `translateY(${lineY}px) scale(${pulseScale})`,
            filter: "blur(18px)",
          }}
        />

        {/* Typed line */}
        <div
          style={{
            position: "absolute",
            transform: `translateY(${lineY}px) scale(${lineScale})`,
            opacity: lineDim,
          }}
        >
          <TypedLine frame={frame} />
        </div>

        {/* The question */}
        <div
          style={{
            position: "absolute",
            transform: "translateY(44px)",
            display: "flex",
            flexDirection: "column",
            alignItems: "center",
          }}
        >
          <Headline text="What could go wrong?" delay={QUESTION_AT} size={type.hero} stagger={4} />
          <div
            style={{
              marginTop: 44,
              width: 320,
              height: 4,
              borderRadius: 2,
              background: `linear-gradient(90deg, transparent, ${colors.danger} 30%, ${colors.danger} 70%, transparent)`,
              boxShadow: `0 0 18px ${colors.danger}66`,
              opacity: rule,
              transform: `scaleX(${rule})`,
            }}
          />
        </div>
      </AbsoluteFill>
    </Background>
  );
};
