package dev.isolate.bench;

import dev.isolate.AgentTransaction;

import java.util.SplittableRandom;

/**
 * Stands in for an LLM call: sleeps for a "thinking" time and bills tokens to the transaction.
 * Real LLM calls take seconds; the benchmark scales that down to milliseconds so runs stay short.
 * The ratio that matters (think time much larger than coordinator overhead) is preserved.
 */
final class SimulatedLlm {
    private final SplittableRandom random;
    private final int minMillis;
    private final int maxMillis;
    private final int minTokens;
    private final int maxTokens;

    SimulatedLlm(long seed, int minMillis, int maxMillis, int minTokens, int maxTokens) {
        this.random = new SplittableRandom(seed);
        this.minMillis = minMillis;
        this.maxMillis = maxMillis;
        this.minTokens = minTokens;
        this.maxTokens = maxTokens;
    }

    void think(AgentTransaction tx) throws InterruptedException {
        int millis = minMillis + random.nextInt(maxMillis - minMillis + 1);
        if (millis > 0) {
            Thread.sleep(millis);
        }
        tx.recordTokens(minTokens + random.nextInt(maxTokens - minTokens + 1));
    }

    int nextInt(int bound) {
        return random.nextInt(bound);
    }
}
