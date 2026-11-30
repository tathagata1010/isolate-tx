/**
 * Design tokens for the Isolate launch video. Every scene imports from here, never hard-codes a color,
 * font or easing, so the whole film reads as one piece.
 */
import { loadFont as loadInter } from "@remotion/google-fonts/Inter";
import { loadFont as loadMono } from "@remotion/google-fonts/JetBrainsMono";
import { Easing, interpolate, spring, SpringConfig } from "remotion";

const inter = loadInter("normal", { weights: ["400", "500", "600", "700", "800"], subsets: ["latin"] });
const mono = loadMono("normal", { weights: ["400", "500", "700"], subsets: ["latin"] });

export const FPS = 30;
export const WIDTH = 1920;
export const HEIGHT = 1080;

export const fonts = {
  display: inter.fontFamily,
  mono: mono.fontFamily,
};

export const colors = {
  bg: "#07090F",
  bgRaised: "#0E1220",
  panel: "rgba(20, 26, 44, 0.72)",
  panelBorder: "rgba(140, 160, 255, 0.16)",
  grid: "rgba(120, 140, 255, 0.06)",
  text: "#F2F4FF",
  textDim: "#9AA3C7",
  textFaint: "#5B6385",
  accent: "#7C5CFF", // Isolate violet
  accent2: "#2DE2C5", // teal
  danger: "#FF4D6D",
  success: "#3DDC97",
  warn: "#FFB547",
  money: "#FFD166",
  agentA: "#5CC8FF",
  agentB: "#FF8FD8",
} as const;

export const gradients = {
  brand: `linear-gradient(100deg, ${colors.accent} 0%, ${colors.accent2} 100%)`,
  danger: `linear-gradient(100deg, ${colors.danger} 0%, #FF9F43 100%)`,
};

/** Type scale in px at 1920x1080. */
export const type = {
  hero: 132,
  h1: 96,
  h2: 68,
  h3: 48,
  body: 34,
  small: 26,
  micro: 20,
};

export const radius = { sm: 10, md: 18, lg: 28 };

/** Springs: snappy for UI elements, soft for big type. */
export const springs: Record<"snappy" | "soft" | "bouncy", Partial<SpringConfig>> = {
  snappy: { damping: 200, stiffness: 180, mass: 0.6 },
  soft: { damping: 200, stiffness: 90, mass: 1 },
  bouncy: { damping: 12, stiffness: 140, mass: 0.7 },
};

export const ease = {
  out: Easing.bezier(0.16, 1, 0.3, 1),
  inOut: Easing.bezier(0.65, 0, 0.35, 1),
  in: Easing.bezier(0.7, 0, 0.84, 0),
};

/** 0 → 1 between two frames with the house easing, clamped. */
export const progress = (frame: number, from: number, to: number, easing = ease.out) =>
  interpolate(frame, [from, to], [0, 1], { extrapolateLeft: "clamp", extrapolateRight: "clamp", easing });

/** Spring that starts at `delay` frames. */
export const enter = (frame: number, delay = 0, config: Partial<SpringConfig> = springs.snappy) =>
  spring({ frame: frame - delay, fps: FPS, config });

/**
 * Fade in over `inFrames` at the start and out over `outFrames` before `total`. Use as opacity for a
 * whole scene so cuts feel deliberate.
 */
export const sceneFade = (frame: number, total: number, inFrames = 10, outFrames = 10) =>
  Math.min(progress(frame, 0, inFrames, ease.inOut), 1 - progress(frame, total - outFrames, total, ease.inOut));

export const sec = (s: number) => Math.round(s * FPS);
