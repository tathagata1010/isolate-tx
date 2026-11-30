import React from "react";
import { interpolate, useCurrentFrame } from "remotion";
import { colors, enter, fonts, springs } from "../theme";

/**
 * The Isolate mark: two overlapping rounded squares (two agents on the same data) that slide apart
 * into their own lanes, joined by a thin bridge (the commit point). `animateFrom` is the frame where
 * the separation starts; pass a negative number to show it already settled.
 */
export const LogoMark: React.FC<{ size?: number; animateFrom?: number }> = ({ size = 160, animateFrom = -100 }) => {
  const frame = useCurrentFrame();
  const s = enter(frame, animateFrom, springs.soft);
  const gap = interpolate(s, [0, 1], [-size * 0.28, size * 0.06]);
  const sq = size * 0.5;
  const square = (color: string, dx: number, dy: number, rot: number): React.CSSProperties => ({
    position: "absolute",
    width: sq,
    height: sq,
    left: size / 2 - sq / 2 + dx,
    top: size / 2 - sq / 2 + dy,
    borderRadius: sq * 0.28,
    border: `${Math.max(3, size * 0.045)}px solid ${color}`,
    boxShadow: `0 0 ${size * 0.18}px ${color}88, inset 0 0 ${size * 0.12}px ${color}55`,
    transform: `rotate(${rot}deg)`,
  });
  return (
    <div style={{ position: "relative", width: size, height: size }}>
      <div
        style={{
          position: "absolute",
          left: size * 0.3,
          right: size * 0.3,
          top: size / 2 - 1.5,
          height: 3,
          background: `linear-gradient(90deg, ${colors.accent}, ${colors.accent2})`,
          opacity: s,
          borderRadius: 2,
        }}
      />
      <div style={square(colors.accent, -(sq / 2 + gap / 2), -gap * 0.25, interpolate(s, [0, 1], [-8, 0]))} />
      <div style={square(colors.accent2, sq / 2 + gap / 2, gap * 0.25, interpolate(s, [0, 1], [8, 0]))} />
    </div>
  );
};

/** Mark plus wordmark, side by side. */
export const Logo: React.FC<{ size?: number; animateFrom?: number; wordDelay?: number }> = ({ size = 120, animateFrom = -100, wordDelay = 0 }) => {
  const frame = useCurrentFrame();
  const w = enter(frame, wordDelay, springs.soft);
  return (
    <div style={{ display: "flex", alignItems: "center", gap: size * 0.32 }}>
      <LogoMark size={size} animateFrom={animateFrom} />
      <div
        style={{
          fontFamily: fonts.display,
          fontWeight: 800,
          fontSize: size * 0.82,
          letterSpacing: "-0.045em",
          color: colors.text,
          opacity: w,
          transform: `translateX(${interpolate(w, [0, 1], [-30, 0])}px)`,
          filter: `blur(${interpolate(w, [0, 1], [8, 0])}px)`,
        }}
      >
        Isolate
      </div>
    </div>
  );
};
