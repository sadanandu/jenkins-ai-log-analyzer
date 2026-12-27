package io.jenkins.plugins.ailoganalyzer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.AbortException;
import org.junit.jupiter.api.Test;

class ModelConfigurationTest {

    @Test
    void requestCarriesOnlyModelAndMessages() {
        assertEquals(
                "{\"model\":\"m\",\"messages\":[{\"role\":\"system\",\"content\":\"s\"},"
                        + "{\"role\":\"user\",\"content\":\"a \\\"b\\\"\\n[c]\"}]}",
                ModelConfiguration.requestBody("m", "s", "a \"b\"\n[c]"));
    }

    @Test
    void readsTheAnswer() throws AbortException {
        assertEquals("{ok}", ModelConfiguration.parse(200, "{\"choices\":[{\"message\":{\"content\":\"{ok}\"}}]}"));
        assertTrue(ModelConfiguration.parse(
                        200, "{\"choices\":[{\"finish_reason\":\"length\",\"message\":{\"content\":\"cut\"}}]}")
                .contains("incomplete"));
    }

    @Test
    void failuresDoNotRepeatTheResponse() {
        String[] bodies = {
            "", "<html>SECRET</html>", "[]", "{}", "{\"choices\":[]}", "{\"choices\":[1]}", "{\"choices\":[{}]}",
            "{\"choices\":[{\"message\":{\"content\":null}}]}", "{\"choices\":[{\"message\":{\"content\":\" \"}}]}"
        };
        for (String body : bodies) {
            assertThrows(AbortException.class, () -> ModelConfiguration.parse(200, body), body);
        }
        AbortException e = assertThrows(AbortException.class, () -> ModelConfiguration.parse(401, "bad key SECRET"));
        assertTrue(e.getMessage().contains("HTTP 401"));
        assertFalse(e.getMessage().contains("SECRET"));
    }
}
