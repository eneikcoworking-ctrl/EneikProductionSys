package com.eneik.production.services.worker.deepseek;

import com.eneik.production.models.persistence.AccountEntity;
import com.eneik.production.models.persistence.TaskEntity;
import com.eneik.production.services.settings.SystemSettingsService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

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
}
