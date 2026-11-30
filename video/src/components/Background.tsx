import React from "react";
import { AbsoluteFill, useCurrentFrame } from "remotion";
import { colors } from "../theme";

/**
 * The film's stage: near-black, a faint engineering grid, two slow drifting glows and a vignette.
 * `tint` shifts the main glow (e.g. danger red during the bug, brand violet after the reveal).
 */
export const Background: React.FC<{ tint?: string; intensity?: number; children?: React.ReactNode }> = ({
  tint = colors.accent,
  intensity = 1,
  children,
}) => {
  const frame = useCurrentFrame();
  const t = frame / 30;
  const x1 = 30 + Math.sin(t * 0.25) * 8;
  const y1 = 35 + Math.cos(t * 0.2) * 6;
  const x2 = 72 + Math.cos(t * 0.18) * 7;
  const y2 = 70 + Math.sin(t * 0.22) * 6;
  return (
    <AbsoluteFill style={{ backgroundColor: colors.bg, overflow: "hidden" }}>
      <AbsoluteFill
        style={{
          backgroundImage: `linear-gradient(${colors.grid} 1px, transparent 1px), linear-gradient(90deg, ${colors.grid} 1px, transparent 1px)`,
          backgroundSize: "64px 64px",
          backgroundPosition: `${(-frame * 0.15) % 64}px ${(-frame * 0.1) % 64}px`,
          maskImage: "radial-gradient(ellipse 75% 65% at 50% 50%, black 30%, transparent 100%)",
        }}
      />
      <AbsoluteFill
        style={{
          background: `radial-gradient(circle at ${x1}% ${y1}%, ${tint}${alpha(0.22 * intensity)} 0%, transparent 45%),
                       radial-gradient(circle at ${x2}% ${y2}%, ${colors.accent2}${alpha(0.12 * intensity)} 0%, transparent 40%)`,
        }}
      />
      <AbsoluteFill style={{ background: "radial-gradient(ellipse at center, transparent 55%, rgba(0,0,0,0.65) 100%)" }} />
      {children}
    </AbsoluteFill>
  );
};

/** Two-digit hex alpha suffix for a #RRGGBB color. */
export const alpha = (a: number) =>
  Math.round(Math.max(0, Math.min(1, a)) * 255)
    .toString(16)
    .padStart(2, "0");
