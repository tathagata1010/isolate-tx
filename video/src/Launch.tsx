import React from "react";
import { AbsoluteFill, Audio, Series, staticFile } from "remotion";
import { scenes, SceneId } from "./timeline";
import { colors } from "./theme";
import { ColdOpen } from "./scenes/ColdOpen";
import { TheBug } from "./scenes/TheBug";
import { WhyItHappens } from "./scenes/WhyItHappens";
import { LogoReveal } from "./scenes/LogoReveal";
import { TheFix } from "./scenes/TheFix";
import { HowYouUseIt } from "./scenes/HowYouUseIt";
import { Proof } from "./scenes/Proof";
import { Everywhere } from "./scenes/Everywhere";
import { CallToAction } from "./scenes/CallToAction";

const components: Record<SceneId, React.FC> = {
  ColdOpen,
  TheBug,
  WhyItHappens,
  LogoReveal,
  TheFix,
  HowYouUseIt,
  Proof,
  Everywhere,
  CallToAction,
};

/** The whole film: scenes back to back, in the order of timeline.ts. */
export const Launch: React.FC = () => (
  <AbsoluteFill style={{ backgroundColor: colors.bg }}>
    {/* Original score, synthesized by audio/generate_score.py and timed to timeline.ts. */}
    <Audio src={staticFile("score.wav")} />
    <Series>
      {scenes.map((s) => {
        const Scene = components[s.id];
        return (
          <Series.Sequence key={s.id} durationInFrames={s.duration} name={s.id}>
            <Scene />
          </Series.Sequence>
        );
      })}
    </Series>
  </AbsoluteFill>
);
