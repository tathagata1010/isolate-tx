package dev.isolate.cli;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IsolateCliTest {
    @Test
    void refundDemoReproducesOverspendAndShowsSerializableRetry() throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ByteArrayOutputStream errors = new ByteArrayOutputStream();

        int exitCode = IsolateCli.run(new String[] {"demo"}, new PrintStream(output), new PrintStream(errors));

        String text = output.toString(StandardCharsets.UTF_8);
        assertEquals(0, exitCode);
        assertTrue(errors.toString(StandardCharsets.UTF_8).isEmpty());
        assertTrue(text.contains("READ_COMMITTED: $140.00 refunded from a $100.00 budget"), text);
        assertTrue(text.contains("invariant: VIOLATED"), text);
        assertTrue(text.contains("SERIALIZABLE:   $70.00 refunded from a $100.00 budget"), text);
        assertTrue(text.contains("automatic retries: 1; invariant: PRESERVED"), text);
        assertTrue(text.contains("no payment service is contacted"), text);
    }
}