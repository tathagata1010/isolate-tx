import React from "react";
import { interpolate, useCurrentFrame } from "remotion";
import { colors, enter, fonts, radius, springs, type } from "../theme";
import { alpha } from "./Background";

/** Frosted glass card used for every boxed element. */
export const Panel: React.FC<{
  children: React.ReactNode;
  style?: React.CSSProperties;
  glow?: string;
  delay?: number;
}> = ({ children, style, glow, delay = 0 }) => {
  const frame = useCurrentFrame();
  const s = enter(frame, delay);
  return (
    <div
      style={{
        background: colors.panel,
        border: `1px solid ${glow ? glow + alpha(0.55) : colors.panelBorder}`,
        borderRadius: radius.lg,
        boxShadow: glow
          ? `0 0 0 1px ${glow}${alpha(0.25)}, 0 30px 80px -20px ${glow}${alpha(0.45)}`
          : "0 30px 80px -30px rgba(0,0,0,0.8)",
        backdropFilter: "blur(14px)",
        opacity: s,
        transform: `translateY(${interpolate(s, [0, 1], [40, 0])}px) scale(${interpolate(s, [0, 1], [0.96, 1])})`,
        ...style,
      }}
    >
      {children}
    </div>
  );
};

/** Pill label: status, technology name, tag. */
export const Chip: React.FC<{ children: React.ReactNode; color?: string; delay?: number; size?: number; style?: React.CSSProperties }> = ({
  children,
  color = colors.accent2,
  delay = 0,
  size = type.small,
  style,
}) => {
  const frame = useCurrentFrame();
  const s = enter(frame, delay, springs.bouncy);
  return (
    <div
      style={{
        display: "inline-flex",
        alignItems: "center",
        gap: 10,
        padding: `${size * 0.35}px ${size * 0.8}px`,
        borderRadius: 999,
        border: `1px solid ${color}${alpha(0.5)}`,
        background: `${color}${alpha(0.12)}`,
        color,
        fontFamily: fonts.mono,
        fontWeight: 500,
        fontSize: size,
        opacity: Math.min(1, s * 1.5),
        transform: `scale(${interpolate(s, [0, 1], [0.6, 1])})`,
        whiteSpace: "nowrap",
        ...style,
      }}
    >
      {children}
    </div>
  );
};

/** Animated number, e.g. a dollar balance counting to a target. */
export const Counter: React.FC<{
  from: number;
  to: number;
  start: number;
  duration: number;
  format?: (n: number) => string;
  style?: React.CSSProperties;
}> = ({ from, to, start, duration, format = (n) => Math.round(n).toLocaleString("en-US"), style }) => {
  const frame = useCurrentFrame();
  const v = interpolate(frame, [start, start + duration], [from, to], {
    extrapolateLeft: "clamp",
    extrapolateRight: "clamp",
    easing: (t) => 1 - Math.pow(1 - t, 3),
  });
  return <span style={{ fontVariantNumeric: "tabular-nums", ...style }}>{format(v)}</span>;
};

export const dollars = (n: number) => `$${Math.round(n).toLocaleString("en-US")}`;

/**
 * An AI agent on screen: colored avatar, name, a status line and an optional "thinking" shimmer with
 * a live token counter (tokens cost money: that's the point of the film).
 */
export const AgentCard: React.FC<{
  name: string;
  color: string;
  status: React.ReactNode;
  statusColor?: string;
  thinking?: boolean;
  tokens?: number;
  delay?: number;
  glow?: string;
  width?: number;
  children?: React.ReactNode;
}> = ({ name, color, status, statusColor = colors.textDim, thinking = false, tokens, delay = 0, glow, width = 560, children }) => {
  const frame = useCurrentFrame();
  const shimmer = (frame * 3) % 200;
  return (
    <Panel delay={delay} glow={glow} style={{ width, padding: 36 }}>
      <div style={{ display: "flex", alignItems: "center", gap: 20 }}>
        <div
          style={{
            width: 64,
            height: 64,
            borderRadius: 18,
            background: `linear-gradient(135deg, ${color}, ${color}${alpha(0.4)})`,
            boxShadow: `0 0 30px ${color}${alpha(0.5)}`,
            display: "flex",
            alignItems: "center",
            justifyContent: "center",
            fontFamily: fonts.mono,
            fontWeight: 700,
            fontSize: 28,
            color: colors.bg,
          }}
        >
          AI
        </div>
        <div style={{ flex: 1 }}>
          <div style={{ fontFamily: fonts.display, fontWeight: 700, fontSize: 34, color: colors.text }}>{name}</div>
          <div style={{ fontFamily: fonts.mono, fontSize: 22, color: statusColor, marginTop: 4 }}>{status}</div>
        </div>
        {tokens !== undefined ? (
          <div style={{ textAlign: "right" }}>
            <div style={{ fontFamily: fonts.mono, fontSize: 18, color: colors.textFaint, letterSpacing: "0.1em" }}>TOKENS</div>
            <div style={{ fontFamily: fonts.mono, fontSize: 30, fontWeight: 700, color: colors.money, fontVariantNumeric: "tabular-nums" }}>
              {Math.round(tokens).toLocaleString("en-US")}
            </div>
          </div>
        ) : null}
      </div>
      {thinking ? (
        <div style={{ marginTop: 24, display: "flex", flexDirection: "column", gap: 10 }}>
          {[0.92, 0.75, 0.55].map((w, i) => (
            <div
              key={i}
              style={{
                height: 12,
                width: `${w * 100}%`,
                borderRadius: 6,
                background: `linear-gradient(90deg, ${color}${alpha(0.12)} ${shimmer - 60}%, ${color}${alpha(0.55)} ${shimmer - 20}%, ${color}${alpha(0.12)} ${shimmer + 20}%)`,
                backgroundSize: "200% 100%",
              }}
            />
          ))}
        </div>
      ) : null}
      {children}
    </Panel>
  );
};

/** Big number with a label: for the proof section. */
export const StatTile: React.FC<{ value: React.ReactNode; label: string; sub?: string; color?: string; delay?: number; width?: number }> = ({
  value,
  label,
  sub,
  color = colors.accent2,
  delay = 0,
  width = 520,
}) => (
  <Panel delay={delay} style={{ width, padding: "40px 44px" }}>
    <div style={{ fontFamily: fonts.display, fontWeight: 800, fontSize: 96, letterSpacing: "-0.04em", color, lineHeight: 1 }}>{value}</div>
    <div style={{ fontFamily: fonts.display, fontWeight: 600, fontSize: 32, color: colors.text, marginTop: 18 }}>{label}</div>
    {sub ? <div style={{ fontFamily: fonts.mono, fontSize: 20, color: colors.textFaint, marginTop: 10 }}>{sub}</div> : null}
  </Panel>
);
