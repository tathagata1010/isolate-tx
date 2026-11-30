package dev.isolate.server;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class JsonAndConfigTest {

    @Test
    void jsonRoundTripsEveryTypeAndEscapes() {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("s", "quote \" slash \\ newline \n tab \t unicode é \u0001");
        value.put("n", 42L);
        value.put("d", 1.5);
        value.put("b", true);
        value.put("nil", null);
        value.put("list", List.of(1L, "two", false));
        value.put("obj", Map.of("k", "v"));
        assertEquals(value, Json.parse(Json.write(value)));
        assertEquals("é", Json.parse("\"\\u00e9\""));
        assertEquals(-12L, Json.parse(" -12 "));
        assertEquals(1e3, Json.parse("1e3"));
    }

    @Test
    void jsonRejectsMalformedInputAndDeepNesting() {
        for (String bad : List.of("{", "{\"a\":}", "[1,]", "tru", "\"unterminated", "{\"a\":1} x", "{a:1}", "\"\\x\"")) {
            assertThrows(IllegalArgumentException.class, () -> Json.parse(bad), bad);
        }
        char[] open = new char[200];
        Arrays.fill(open, '[');
        assertThrows(IllegalArgumentException.class, () -> Json.parse(new String(open)));
        assertThrows(IllegalArgumentException.class, () -> Json.parseObject("[1]"));
        assertEquals(Map.of(), Json.parseObject(""));
    }

    @Test
    void configReadsEnvironmentAndFlagsWithFlagsWinning() {
        Map<String, String> env = Map.of("ISOLATE_PORT", "9000", "ISOLATE_API_KEY", "from-env",
                "ISOLATE_EFFECTS", "send-email=https://mail.example/send, refund=http://pay.local/r",
                "ISOLATE_DATA_DIR", "memory");
        ServerConfig c = ServerConfig.parse(new String[]{"--port", "8000", "--effect=audit=https://audit.example/x"}, env);
        assertEquals(8000, c.port());
        assertEquals("from-env", c.apiKey());
        assertNull(c.dataDir());
        assertEquals(URI.create("https://mail.example/send"), c.effects().get("send-email"));
        assertEquals(3, c.effects().size());

        ServerConfig d = ServerConfig.parse(new String[]{"--data", "/var/isolate", "--fsync", "false"}, Map.of());
        assertEquals(Path.of("/var/isolate"), d.dataDir());
        assertEquals(false, d.fsync());
        assertEquals(7070, d.port());
    }

    @Test
    void configRejectsBadInput() {
        assertThrows(IllegalArgumentException.class, () -> ServerConfig.parse(new String[]{"--nope", "1"}, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> ServerConfig.parse(new String[]{"--port", "abc"}, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> ServerConfig.parse(new String[]{"--effect", "x=ftp://h"}, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> ServerConfig.parse(new String[]{"--effect", "noequals"}, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> ServerConfig.parse(new String[]{"--port"}, Map.of()));
    }
}
