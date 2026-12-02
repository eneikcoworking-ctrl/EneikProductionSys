package com.eneik.production.services.worker;

import com.eneik.production.services.worker.agy.LocalAgyCommandBuilder;
import com.eneik.production.services.worker.deepseek.DeepSeekApiClient;
import com.eneik.production.services.worker.deepseek.DeepSeekPatchParser;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CynefinModelRoutingTest {

    private final DeepSeekApiClient client = new DeepSeekApiClient(
            new ObjectMapper(),
            new DeepSeekPatchParser(),
            null
    );
    private final LocalAgyCommandBuilder agyBuilder = new LocalAgyCommandBuilder();

    @ParameterizedTest
    @CsvSource({
            "clear, deepseek-chat",
            "simple, deepseek-chat",
            "complicated, deepseek-chat",
            "COMPLICATED, deepseek-chat",
            "complex, deepseek-reasoner",
            "COMPLEX, deepseek-reasoner",
            "'', deepseek-chat"
    })
    @DisplayName("Cynefin Framework Routing: routes domain to optimal DeepSeek model")
    void testCynefinModelRouting(String domain, String expectedModel) {
        String model = client.resolveModel(domain);
        assertEquals(expectedModel, model);
    }

    @ParameterizedTest
    @CsvSource({
            "clear, Gemini 4 Hydrogen (Medium)",
            "simple, Gemini 4 Hydrogen (Medium)",
            "complicated, Gemini 4 Hydrogen (Medium)",
            "COMPLICATED, Gemini 4 Hydrogen (Medium)",
            "complex, Gemini 4 Neon (Medium)",
            "COMPLEX, Gemini 4 Neon (Medium)",
            "'', Gemini 4 Hydrogen (Medium)"
    })
    @DisplayName("Cynefin Framework Routing: routes domain to Philosopher AGY cascade (Gemini 4 Hydrogen/Neon)")
    void testAgyCynefinModelRouting(String domain, String expectedModel) {
        assertEquals(expectedModel, agyBuilder.resolveModel(domain));
    }
}
