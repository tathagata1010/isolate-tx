/**
 * The film's running order. Durations are in frames at 30 fps. Scenes play back to back (no overlap);
 * each scene fades itself in and out with `sceneFade`, so cuts stay crisp and timing stays simple.
 * Change a duration here and the whole film re-times.
 */
import { sec } from "./theme";

export const scenes = [
  { id: "ColdOpen", duration: sec(5) },
  { id: "TheBug", duration: sec(14) },
  { id: "WhyItHappens", duration: sec(8) },
  { id: "LogoReveal", duration: sec(6) },
  { id: "TheFix", duration: sec(16) },
  { id: "HowYouUseIt", duration: sec(14) },
  { id: "Proof", duration: sec(9) },
  { id: "Everywhere", duration: sec(8) },
  { id: "CallToAction", duration: sec(10) },
] as const;

export type SceneId = (typeof scenes)[number]["id"];

export const totalFrames = scenes.reduce((sum, s) => sum + s.duration, 0);

export const durationOf = (id: SceneId) => scenes.find((s) => s.id === id)!.duration;
