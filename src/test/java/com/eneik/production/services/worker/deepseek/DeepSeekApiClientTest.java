package com.eneik.production.services.worker.deepseek;

import com.eneik.production.models.persistence.AccountEntity;
import com.eneik.production.models.persistence.TaskEntity;
import com.eneik.production.services.settings.SystemSettingsService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;

import java.io.ByteArrayOutputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.Flow;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Popperian falsification barriers for WO #21 (Mechanism #23, D003 defense-in-depth):
 * DeepSeekApiClient.resolveApiKey MUST ignore account.getApiKey() when provider != "DEEPSEEK"
 * and fall back to global deepseek_api_key from settings/env.
 */
class DeepSeekApiClientTest {

    private static final String VALID_RESPONSE_JSON = """
            {
              "id": "chatcmpl-wo21",
              "choices": [
                {
                  "message": {
                    "content": "{\\"summary\\": \\"ok\\", \\"rationale\\": \\"BARCAN-02\\", \\"scope_status\\": \\"SUFFICIENT\\", \\"files\\": []}"
                  }
                }
              ],
              "usage": {
                "prompt_tokens": 120,
                "completion_tokens": 30
              }
            }
            """;

    @Test
    @DisplayName("Gate 21-3: DeepSeekApiClient ignores apiKey of non-DEEPSEEK accounts (LOCAL_AGY, GOOGLE_JULES, null) and uses deepseek_api_key setting")
    void gate21_3_ignoresNonDeepSeekAccountApiKeyAndUsesGlobalSetting() throws Exception {
        for (String foreignProvider : new String[]{"LOCAL_AGY", "GOOGLE_JULES", null}) {
            HttpClient mockHttpClient = mock(HttpClient.class);
            @SuppressWarnings("unchecked")
            HttpResponse<String> mockResponse = mock(HttpResponse.class);
            SystemSettingsService mockSettings = mock(SystemSettingsService.class);

            when(mockSettings.effectiveValue("deepseek_base_url")).thenReturn("https://api.deepseek.com");
            when(mockSettings.effectiveValue("deepseek_api_key")).thenReturn("sk-global-deepseek-setting");
            when(mockResponse.statusCode()).thenReturn(200);
            when(mockResponse.body()).thenReturn(VALID_RESPONSE_JSON);
            doReturn(mockResponse).when(mockHttpClient).send(any(HttpRequest.class), any());

            DeepSeekApiClient client = new DeepSeekApiClient(
                    new ObjectMapper(), new DeepSeekPatchParser(new ObjectMapper()), mockSettings, mockHttpClient);

            TaskEntity task = new TaskEntity();
            task.setTitle("Gate 21-3 task");
            task.setCynefinDomain("clear");

            AccountEntity foreignAccount = new AccountEntity();
            foreignAccount.setName("remotecli4");
            foreignAccount.setProvider(foreignProvider);
            foreignAccount.setApiKey("foreign-non-deepseek-secret");

            DeepSeekResponse response = client.generateSolution(task, "", foreignAccount, null);
            assertNotNull(response);

            ArgumentCaptor<HttpRequest> requestCaptor = ArgumentCaptor.forClass(HttpRequest.class);
            verify(mockHttpClient).send(requestCaptor.capture(), any());
            String authHeader = requestCaptor.getValue().headers().firstValue("Authorization").orElse("");
            assertEquals("Bearer sk-global-deepseek-setting", authHeader,
                    "Provider=" + foreignProvider + " apiKey must NOT be sent to DeepSeek API");
        }
    }

    @Test
    @DisplayName("Gate 21-3b: DeepSeekApiClient uses account.getApiKey() when provider == DEEPSEEK")
    void gate21_3b_usesAccountApiKeyForGenuineDeepSeekAccount() throws Exception {
        HttpClient mockHttpClient = mock(HttpClient.class);
        @SuppressWarnings("unchecked")
        HttpResponse<String> mockResponse = mock(HttpResponse.class);
        SystemSettingsService mockSettings = mock(SystemSettingsService.class);

        when(mockSettings.effectiveValue("deepseek_base_url")).thenReturn("https://api.deepseek.com");
        when(mockSettings.effectiveValue("deepseek_api_key")).thenReturn("sk-global-deepseek-setting");
        when(mockResponse.statusCode()).thenReturn(200);
        when(mockResponse.body()).thenReturn(VALID_RESPONSE_JSON);
        doReturn(mockResponse).when(mockHttpClient).send(any(HttpRequest.class), any());

        DeepSeekApiClient client = new DeepSeekApiClient(
                new ObjectMapper(), new DeepSeekPatchParser(new ObjectMapper()), mockSettings, mockHttpClient);

        TaskEntity task = new TaskEntity();
        task.setTitle("Gate 21-3b task");
        task.setCynefinDomain("clear");

        AccountEntity deepSeekAccount = new AccountEntity();
        deepSeekAccount.setName("deepseek-primary");
        deepSeekAccount.setProvider("DEEPSEEK");
        deepSeekAccount.setApiKey("sk-account-specific-deepseek");

        DeepSeekResponse response = client.generateSolution(task, "", deepSeekAccount, null);
        assertNotNull(response);

        ArgumentCaptor<HttpRequest> requestCaptor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(mockHttpClient).send(requestCaptor.capture(), any());
        String authHeader = requestCaptor.getValue().headers().firstValue("Authorization").orElse("");
        assertEquals("Bearer sk-account-specific-deepseek", authHeader,
                "Genuine DEEPSEEK account apiKey must be used for Authorization header");
    }

    @Test
    @DisplayName("Gate 27-1 (D003): DeepSeekApiClient sends default max_tokens=8192, respects deepseek_max_tokens, and keeps cache prefix at offset 0")
    void gate27_1_sendsExplicitMaxTokensAndRespectsSetting() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        HttpClient mockHttpClient = mock(HttpClient.class);
        @SuppressWarnings("unchecked")
        HttpResponse<String> mockResponse = mock(HttpResponse.class);
        SystemSettingsService mockSettings = mock(SystemSettingsService.class);

        when(mockSettings.effectiveValue("deepseek_base_url")).thenReturn("https://api.deepseek.com");
        when(mockSettings.effectiveValue("deepseek_api_key")).thenReturn("sk-wo27-key");
        when(mockResponse.statusCode()).thenReturn(200);
        when(mockResponse.body()).thenReturn(VALID_RESPONSE_JSON);
        doReturn(mockResponse).when(mockHttpClient).send(any(HttpRequest.class), any());

        DeepSeekApiClient client = new DeepSeekApiClient(
                mapper, new DeepSeekPatchParser(mapper), mockSettings, mockHttpClient);

        TaskEntity task = new TaskEntity();
        task.setTitle("Gate 27-1 task");
        task.setCynefinDomain("clear");

        // 1. Default max_tokens = 8192
        when(mockSettings.effectiveValue("deepseek_max_tokens")).thenReturn(null);
        client.generateSolution(task, "", null, null);

        // 2. Invalid/non-positive setting falls back to 8192
        when(mockSettings.effectiveValue("deepseek_max_tokens")).thenReturn("-100");
        client.generateSolution(task, "", null, null);

        // 3. Valid custom setting = 6144
        when(mockSettings.effectiveValue("deepseek_max_tokens")).thenReturn("6144");
        client.generateSolution(task, "", null, null);

        ArgumentCaptor<HttpRequest> requestCaptor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(mockHttpClient, times(3)).send(requestCaptor.capture(), any());

        JsonNode payloadDefault = mapper.readTree(readRequestBody(requestCaptor.getAllValues().get(0)));
        assertEquals(8192, payloadDefault.path("max_tokens").asInt());
        String systemPrompt = payloadDefault.path("messages").path(0).path("content").asText();
        assertTrue(systemPrompt.startsWith(DeepSeekApiClient.getOntologicalCachePrefix()),
                "BARCAN_TAG_ONTOLOGICAL_CACHE_PREFIX must stay byte-for-byte at offset 0");

        JsonNode payloadInvalid = mapper.readTree(readRequestBody(requestCaptor.getAllValues().get(1)));
        assertEquals(8192, payloadInvalid.path("max_tokens").asInt());

        JsonNode payloadCustom = mapper.readTree(readRequestBody(requestCaptor.getAllValues().get(2)));
        assertEquals(6144, payloadCustom.path("max_tokens").asInt());
    }

    @Test
    @DisplayName("Gate 27-2 (D003/D008): DeepSeekApiClient throws DeepSeekOutputTruncatedException on finish_reason=length and on JsonEOFException")
    void gate27_2_detectsFinishReasonLengthAndJsonEofTruncation() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        HttpClient mockHttpClient = mock(HttpClient.class);
        @SuppressWarnings("unchecked")
        HttpResponse<String> mockResponse = mock(HttpResponse.class);
        SystemSettingsService mockSettings = mock(SystemSettingsService.class);

        when(mockSettings.effectiveValue("deepseek_base_url")).thenReturn("https://api.deepseek.com");
        when(mockSettings.effectiveValue("deepseek_api_key")).thenReturn("sk-wo27-key");
        when(mockResponse.statusCode()).thenReturn(200);
        doReturn(mockResponse).when(mockHttpClient).send(any(HttpRequest.class), any());

        DeepSeekApiClient client = new DeepSeekApiClient(
                mapper, new DeepSeekPatchParser(mapper), mockSettings, mockHttpClient);

        TaskEntity task = new TaskEntity();
        task.setTitle("Gate 27-2 task");
        task.setCynefinDomain("clear");

        // Case A: finish_reason = "length"
        String finishReasonLengthBody = """
                {
                  "id": "chatcmpl-trunc-length",
                  "choices": [
                    {
                      "finish_reason": "length",
                      "message": {
                        "content": "{\\"summary\\": \\"ok\\", \\"files\\": [{\\"path\\": \\"A.java\\", \\"content\\": \\"cut"
                      }
                    }
                  ],
                  "usage": {
                    "prompt_tokens": 500,
                    "completion_tokens": 8192
                  }
                }
                """;
        when(mockResponse.body()).thenReturn(finishReasonLengthBody);

        DeepSeekOutputTruncatedException exLength = assertThrows(
                DeepSeekOutputTruncatedException.class,
                () -> client.generateSolution(task, "", null, null)
        );
        assertEquals("deepseek-chat", exLength.getModel());
        assertEquals("length", exLength.getFinishReason());
        assertEquals(8192, exLength.getCompletionTokens());

        // Case B: finish_reason != "length" but truncated JSON triggers JsonEOFException
        String truncatedJsonBody = """
                {
                  "id": "chatcmpl-trunc-eof",
                  "choices": [
                    {
                      "finish_reason": "stop",
                      "message": {
                        "content": "{\\"summary\\": \\"ok\\", \\"files\\": [{\\"path\\": \\"A.java\\", \\"content\\": \\"unterminated"
                      }
                    }
                  ],
                  "usage": {
                    "prompt_tokens": 500,
                    "completion_tokens": 4096
                  }
                }
                """;
        when(mockResponse.body()).thenReturn(truncatedJsonBody);

        DeepSeekOutputTruncatedException exEof = assertThrows(
                DeepSeekOutputTruncatedException.class,
                () -> client.generateSolution(task, "", null, null)
        );
        assertEquals("deepseek-chat", exEof.getModel());
        assertEquals(4096, exEof.getCompletionTokens());
        assertNotNull(exEof.getCause());
    }

    @Test
    @DisplayName("Gate 27-5 (D003/D013): DeepSeekApiClient.resolveMaxTokens works against real SystemSettingsService registry without mocking effectiveValue")
    void gate27_5_resolveMaxTokensWorksWithRealSystemSettingsRegistry() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        MockEnvironment envDefault = new MockEnvironment();
        SystemSettingsService realSettingsDefault = new SystemSettingsService(jdbcTemplate, envDefault);

        DeepSeekApiClient clientDefault = new DeepSeekApiClient(
                new ObjectMapper(), new DeepSeekPatchParser(new ObjectMapper()), realSettingsDefault, mock(HttpClient.class));

        assertEquals(DeepSeekApiClient.DEFAULT_MAX_TOKENS, assertDoesNotThrow(clientDefault::resolveMaxTokens),
                "Real SystemSettingsService must recognize deepseek_max_tokens and default to 8192");

        MockEnvironment envOverride = new MockEnvironment().withProperty("deepseek.max-tokens", "6144");
        SystemSettingsService realSettingsOverride = new SystemSettingsService(jdbcTemplate, envOverride);
        DeepSeekApiClient clientOverride = new DeepSeekApiClient(
                new ObjectMapper(), new DeepSeekPatchParser(new ObjectMapper()), realSettingsOverride, mock(HttpClient.class));

        assertEquals(6144, clientOverride.resolveMaxTokens(),
                "Real SystemSettingsService must resolve deepseek.max-tokens override");
    }

    @Test
    @DisplayName("Gate 27-6 (D003/D008): All deepseek_* keys read by DeepSeekApiClient are registered in real SystemSettingsService")
    void gate27_6_allDeepSeekApiClientKeysRegisteredInRealSystemSettingsService() {
        SystemSettingsService realSettings = new SystemSettingsService(mock(JdbcTemplate.class), new MockEnvironment());
        List<String> requiredKeys = List.of(
                "deepseek_api_key",
                "deepseek_base_url",
                "deepseek_fallback_url",
                "deepseek_fallback_api_key",
                "deepseek_chat_model",
                "deepseek_reasoner_model",
                "deepseek_max_tokens"
        );

        for (String key : requiredKeys) {
            assertDoesNotThrow(() -> realSettings.effectiveValue(key),
                    "SystemSettingsService.DEFINITIONS must register key: " + key);
            assertNotNull(assertDoesNotThrow(() -> realSettings.toDto(key)),
                    "SystemSettingsService.toDto must succeed for registered key: " + key);
        }
    }

    private static String readRequestBody(HttpRequest request) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(ByteBuffer item) {
                byte[] bytes = new byte[item.remaining()];
                item.get(bytes);
                out.writeBytes(bytes);
            }

            @Override
            public void onError(Throwable throwable) {
                throw new RuntimeException(throwable);
            }

            @Override
            public void onComplete() {
            }
        });
        return out.toString(StandardCharsets.UTF_8);
    }
}
