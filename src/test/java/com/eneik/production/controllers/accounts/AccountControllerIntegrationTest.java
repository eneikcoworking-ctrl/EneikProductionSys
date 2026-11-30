package com.eneik.production.controllers.accounts;

import com.eneik.production.dto.AccountDto;
import com.eneik.production.dto.ClaimDto;
import com.eneik.production.models.persistence.AccountStatus;
import com.eneik.production.models.persistence.RoleEntity;
import com.eneik.production.models.persistence.TaskEntity;
import com.eneik.production.models.persistence.TaskStatus;
import com.eneik.production.repositories.AccountRepository;
import com.eneik.production.repositories.RoleRepository;
import com.eneik.production.repositories.TaskRepository;
import com.eneik.production.services.jules.JulesRoleCapabilities;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

// Real HTTP calls cannot be rolled back, so this class must not share the suite-wide in-memory database:
// cleanDatabase() deletes every account/project/task row, and without an isolated schema it also erased the
// migration-seeded sovereign pool (V145 deepseek-worker-1..8) for whichever test ran next.
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.datasource.url=jdbc:h2:mem:accountcontroller;DB_CLOSE_DELAY=-1")
@ActiveProfiles("test")
class AccountControllerIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private AccountRepository accountRepository;

    @Autowired
    private RoleRepository roleRepository;

    @Autowired
    private TaskRepository taskRepository;

    @Autowired
    private com.eneik.production.repositories.ProjectRepository projectRepository;

    @Autowired
    private com.eneik.production.repositories.ClaimRepository claimRepository;

    @Autowired
    private com.eneik.production.repositories.JulesSessionRepository julesSessionRepository;

    @Autowired
    private com.eneik.production.repositories.WishlistItemRepository wishlistItemRepository;

    @BeforeEach
    void setUp() {
        cleanDatabase();
        restTemplate.getRestTemplate().setInterceptors(java.util.List.of((req, body, exec) -> {
            req.getHeaders().set("X-API-Key", "eneik-test-secret-key-42");
            return exec.execute(req, body);
        }));
    }

    // Real HTTP calls against a random-port server can't use @Transactional rollback, so anything this class
    // creates (including an "active" project) is really committed. Without this, the last test method's
    // project stays active for the rest of the suite and gets silently processed by any later test that calls
    // ContinuousOrchestrationService.continuousOrchestrate() (which scans every active project).
    @AfterEach
    void tearDown() {
        cleanDatabase();
    }

    private void cleanDatabase() {
        wishlistItemRepository.deleteAll();
        julesSessionRepository.deleteAll();
        claimRepository.deleteAll();
        jdbcTemplate.update("DELETE FROM task_conflicts");
        taskRepository.deleteAll();
        accountRepository.deleteAll();
        jdbcTemplate.update("DELETE FROM github_access_status");
        projectRepository.deleteAll();
    }

    @Autowired
    private org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;

    @Test
    void createListStatusHeartbeatAndDeleteAccount() {
        AccountDto created = createAccount("agent-api", " BARCAN-TAG-02, BARCAN-TAG-02 , BARCAN-TAG-11 ");

        assertThat(created.id()).isNotNull();
        assertThat(created.name()).isEqualTo("agent-api");
        assertThat(created.status()).isEqualTo(AccountStatus.idle);
        assertThat(created.capabilities()).isEqualTo(JulesRoleCapabilities.ALL_CAPABILITIES);
        assertThat(created.lastHeartbeat()).isNotNull();

        ResponseEntity<AccountDto[]> listResponse = restTemplate.getForEntity("/api/accounts", AccountDto[].class);
        assertThat(listResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(listResponse.getBody()).extracting(AccountDto::id).contains(created.id());

        ResponseEntity<AccountDto> offlineResponse = restTemplate.postForEntity(
                "/api/accounts/" + created.id() + "/status",
                new HttpEntity<>(Map.of("status", "offline")),
                AccountDto.class
        );
        assertThat(offlineResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(offlineResponse.getBody()).isNotNull();
        assertThat(offlineResponse.getBody().status()).isEqualTo(AccountStatus.offline);

        ResponseEntity<AccountDto> heartbeatResponse = restTemplate.postForEntity(
                "/api/accounts/" + created.id() + "/heartbeat",
                null,
                AccountDto.class
        );
        assertThat(heartbeatResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(heartbeatResponse.getBody()).isNotNull();
        assertThat(heartbeatResponse.getBody().status()).isEqualTo(AccountStatus.idle);

        ResponseEntity<Void> deleteResponse = restTemplate.exchange(
                "/api/accounts/" + created.id(),
                HttpMethod.DELETE,
                HttpEntity.EMPTY,
                Void.class
        );
        assertThat(deleteResponse.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(accountRepository.existsById(created.id())).isFalse();

        java.util.List<Map<String, Object>> deletionAudits = jdbcTemplate.queryForList(
                "SELECT * FROM defect_journal WHERE category = 'INSTITUTIONAL_AUDIT' AND defect_type = 'ACCOUNT_DELETION_RULE' AND source_component = ?",
                created.name()
        );
        assertThat(deletionAudits).hasSize(1);
        String desc = (String) deletionAudits.get(0).get("description");
        assertThat(desc).contains("Account 'agent-api'");
        assertThat(desc).contains("deleted");
        assertThat(desc).contains("ACCOUNT_DELETION_RULE");
        assertThat(desc).contains("носитель ключа оператора");
    }

    @Test
    void claimApiCanUseAccountCreatedThroughAccountApi() {
        AccountDto account = createAccount("backend-agent", "BARCAN-TAG-02");
        RoleEntity role = roleRepository.findById("BARCAN-TAG-02").orElseThrow();

        com.eneik.production.models.persistence.ProjectEntity project = new com.eneik.production.models.persistence.ProjectEntity();
        project.setName("Test Project");
        project.setSlug("test-project");
        project.setRepositoryName("test-repo");
        project.setStatus(com.eneik.production.models.persistence.ProjectStatus.active);
        projectRepository.saveAndFlush(project);

        TaskEntity task = new TaskEntity();
        task.setProject(project);
        task.setRole(role);
        task.setDescription("Implement backend endpoint");
        task.setStatus(TaskStatus.queued);
        taskRepository.saveAndFlush(task);

        ResponseEntity<ClaimDto> claimResponse = restTemplate.postForEntity(
                "/api/tasks/claim",
                Map.of(
                        "accountId", account.id().toString(),
                        "capableTags", new String[]{"BARCAN-TAG-02"}
                ),
                ClaimDto.class
        );

        assertThat(claimResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(claimResponse.getBody()).isNotNull();
        assertThat(claimResponse.getBody().taskId()).isEqualTo(task.getId());
        assertThat(claimResponse.getBody().roleTag()).isEqualTo("BARCAN-TAG-02");
        assertThat(accountRepository.findById(account.id()).orElseThrow().getStatus()).isEqualTo(AccountStatus.busy);
    }

    @Test
    void rejectInvalidCreateRequest() {
        ResponseEntity<Map> response = restTemplate.postForEntity(
                "/api/accounts",
                Map.of("name", "", "capabilities", ""),
                Map.class
        );

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody()).containsEntry("error", "name is required");
    }

    @Test
    void automaticGithubUsernameFallback() {
        // Create account with only name
        AccountDto created = createAccount("jules-agent", "BARCAN-TAG-01", null, null);
        assertThat(created.githubUsername()).isEqualTo("jules-agent");

        AccountDto createdWithExplicit = createAccount("jules-explicit", "BARCAN-TAG-01", "gh-user", "sk-123");
        assertThat(createdWithExplicit.githubUsername()).isEqualTo("gh-user");
        assertThat(createdWithExplicit.apiKeyMasked()).isNotNull();
    }

    private AccountDto createAccount(String name, String capabilities) {
        return createAccount(name, capabilities, null, null);
    }

    private AccountDto createAccount(String name, String capabilities, String githubUsername, String apiKey) {
        java.util.Map<String, String> body = new java.util.HashMap<>();
        body.put("name", name);
        body.put("capabilities", capabilities);
        if (githubUsername != null) body.put("githubUsername", githubUsername);
        if (apiKey != null) body.put("apiKey", apiKey);

        ResponseEntity<AccountDto> response = restTemplate.postForEntity(
                "/api/accounts",
                body,
                AccountDto.class
        );

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(response.getBody()).isNotNull();
        return response.getBody();
    }

    @Test
    void unauthenticatedMutatingAccountRequestsAreDeniedWith401() throws Exception {
        java.net.http.HttpClient client = java.net.http.HttpClient.newHttpClient();
        java.net.http.HttpRequest request = java.net.http.HttpRequest.newBuilder()
                .uri(java.net.URI.create(restTemplate.getRootUri() + "/api/accounts"))
                .header("Content-Type", "application/json")
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString("{\"name\":\"unauth-agent\",\"capabilities\":\"BARCAN-TAG-01\"}"))
                .build();
        java.net.http.HttpResponse<String> response = client.send(request, java.net.http.HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.body()).contains("\"code\":\"UNAUTHORIZED\"");
    }
}
