package com.eneik.production.services.compiler;

import com.eneik.production.services.worker.verification.FailureDigestFormatter;
import com.eneik.production.services.worker.verification.LocalVerificationRunner;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pass 6.1 Falsification Suite:
 * 1) Zero-token 1-hop Contract Skeleton Extractor (LARGER/CodeNib) across Java, Python, TS/JS, SQL
 * 2) HEAD-SHA LRU cache hit/invalidation and <=16 MB memory ceiling
 * 3) Semantic Conflict Lock (DONALD_DEVIDSON_01 / SOL_KRIPKE_01) for concurrent WIP slots
 * 4) Simple Observation Masking & <=35-line Failure Digest Formatter (JetBrains Research, NeurIPS 2025/2026)
 */
class Pass61ContractSkeletonAndMaskingTest {

    @BeforeEach
    void resetCache() {
        ContractSkeletonExtractor.clearCache();
    }

    @Test
    @DisplayName("Pass 6.1: Java + SQL 1-hop contract skeleton surfaces neighbor DTO/Service signatures, routes, and tables")
    void javaAndSqlOneHopContractSkeleton() {
        Map<String, String> repo = new LinkedHashMap<>();
        repo.put("src/main/java/com/acme/orders/OrderController.java", """
                package com.acme.orders;
                import com.acme.orders.OrderService;
                import com.acme.orders.OrderDto;
                @RequestMapping("/api/orders")
                public class OrderController {
                    @PostMapping("/create")
                    public OrderDto createOrder(OrderDto req) { return null; }
                }
                """);
        repo.put("src/main/java/com/acme/orders/OrderService.java", """
                package com.acme.orders;
                import com.acme.orders.OrderEntity;
                public class OrderService {
                    public OrderDto persistOrder(String customerId, long amountCents) { return null; }
                }
                """);
        repo.put("src/main/java/com/acme/orders/OrderDto.java", """
                package com.acme.orders;
                public record OrderDto(String id, String customerId, long amountCents) {}
                """);
        repo.put("src/main/java/com/acme/orders/OrderEntity.java", """
                package com.acme.orders;
                @Table(name = "orders")
                public class OrderEntity {
                    public String getId() { return null; }
                }
                """);
        repo.put("src/main/resources/db/migration/V1__create_orders.sql", """
                CREATE TABLE orders (
                    id VARCHAR(64) PRIMARY KEY,
                    amount_cents BIGINT NOT NULL
                );
                """);
        repo.put("src/main/java/com/acme/auth/AuthService.java", """
                package com.acme.auth;
                public class AuthService {
                    public boolean verifyToken(String token) { return false; }
                }
                """);

        var graph = ContractSkeletonExtractor.buildGraphFromMap("test-java", "abc12345", repo);
        var res = ContractSkeletonExtractor.resolveOneHop(
                graph,
                false,
                List.of("src/main/java/com/acme/orders/OrderController.java"),
                List.of("src/main/java/com/acme/orders/OrderController.java")
        );

        assertTrue(res.neighborFiles().contains("src/main/java/com/acme/orders/OrderService.java"));
        assertTrue(res.neighborFiles().contains("src/main/java/com/acme/orders/OrderDto.java"));
        assertFalse(res.neighborFiles().contains("src/main/java/com/acme/auth/AuthService.java"),
                "Unrelated 2-hop/disjoint AuthService must NOT leak into 1-hop skeleton");
        assertTrue(res.skeletonBlock().contains("### 1-HOP CONTRACT SKELETON"));
        assertTrue(res.skeletonBlock().contains("OrderDto persistOrder(String customerId, long amountCents)"));
        assertTrue(res.skeletonBlock().contains("record OrderDto"));
        assertFalse(res.skeletonBlock().contains("OrderController.java"),
                "Already-loaded seed file must not be duplicated in neighbor skeleton block");

        // Verify Entity -> SQL table cross-link
        var entityHop = ContractSkeletonExtractor.resolveOneHop(
                graph, false,
                List.of("src/main/java/com/acme/orders/OrderEntity.java"),
                List.of("src/main/java/com/acme/orders/OrderEntity.java")
        );
        assertTrue(entityHop.neighborFiles().contains("src/main/resources/db/migration/V1__create_orders.sql"));
        assertTrue(entityHop.skeletonBlock().contains("CREATE TABLE orders"));
    }

    @Test
    @DisplayName("Pass 6.1: Python and TypeScript 1-hop imports & routes resolve cleanly")
    void pythonAndTsOneHopResolution() {
        Map<String, String> pyRepo = Map.of(
                "app/server.py", """
                        from app.storage import NoteStore
                        @app.post("/notes")
                        def create_note(title: str) -> dict:
                            pass
                        """,
                "app/storage.py", """
                        class NoteStore:
                            def __init__(self, db_path: str):
                                pass
                            def save_note(self, title: str, body: str) -> int:
                                pass
                            def _internal_helper(self):
                                pass
                        """,
                "web/client.ts", """
                        import { NotePayload } from './types';
                        export async function fetchNotes(): Promise<NotePayload[]> { return []; }
                        """,
                "web/types.ts", """
                        export interface NotePayload { id: number; title: string; }
                        """
        );
        var graph = ContractSkeletonExtractor.buildGraphFromMap("polyglot", "deadbeef", pyRepo);

        var pyRes = ContractSkeletonExtractor.resolveOneHop(graph, false, List.of("app/server.py"), List.of("app/server.py"));
        assertTrue(pyRes.neighborFiles().contains("app/storage.py"));
        assertTrue(pyRes.skeletonBlock().contains("class NoteStore"));
        assertTrue(pyRes.skeletonBlock().contains("def save_note(self, title: str, body: str) -> int"));
        assertFalse(pyRes.skeletonBlock().contains("_internal_helper"), "Private Python helpers must be excluded");

        var tsRes = ContractSkeletonExtractor.resolveOneHop(graph, false, List.of("web/client.ts"), List.of("web/client.ts"));
        assertTrue(tsRes.neighborFiles().contains("web/types.ts"));
        assertTrue(tsRes.skeletonBlock().contains("export interface NotePayload"));
    }

    @Test
    @DisplayName("Pass 6.1: HEAD-SHA LRU cache hits on same commit, invalidates on new commit, stays <= 16 MB")
    void headShaCacheHitAndInvalidation(@TempDir Path tempDir) throws Exception {
        runGit(tempDir, "init");
        runGit(tempDir, "config", "user.email", "test@eneik.local");
        runGit(tempDir, "config", "user.name", "Test");

        Files.createDirectories(tempDir.resolve("app"));
        Files.writeString(tempDir.resolve("app/storage.py"), "class Repo:\n    def get(self, id: int) -> str:\n        return ''\n", StandardCharsets.UTF_8);
        Files.writeString(tempDir.resolve("app/api.py"), "from app.storage import Repo\ndef handle(): pass\n", StandardCharsets.UTF_8);
        runGit(tempDir, "add", ".");
        runGit(tempDir, "commit", "-m", "init");

        var first = ContractSkeletonExtractor.extractForWorkspace(tempDir, List.of("app/api.py"), List.of("app/api.py"));
        assertFalse(first.cacheHit(), "First call must build graph");
        assertFalse(first.headSha().isBlank(), "HEAD SHA must be captured");
        assertTrue(first.skeletonBlock().contains("def get(self, id: int) -> str"));
        assertTrue(ContractSkeletonExtractor.getCacheBytes() > 0);
        assertTrue(ContractSkeletonExtractor.getCacheBytes() <= ContractSkeletonExtractor.MAX_CACHE_BYTES);

        var second = ContractSkeletonExtractor.extractForWorkspace(tempDir, List.of("app/api.py"), List.of("app/api.py"));
        assertTrue(second.cacheHit(), "Second call on identical HEAD SHA must hit LRU cache");
        assertEquals(first.headSha(), second.headSha());

        // New commit changes HEAD SHA -> cache miss and updated signature
        Files.writeString(tempDir.resolve("app/storage.py"), "class Repo:\n    def get_v2(self, id: int) -> dict:\n        return {}\n", StandardCharsets.UTF_8);
        runGit(tempDir, "add", ".");
        runGit(tempDir, "commit", "-m", "v2");

        var third = ContractSkeletonExtractor.extractForWorkspace(tempDir, List.of("app/api.py"), List.of("app/api.py"));
        assertFalse(third.cacheHit(), "New HEAD SHA must invalidate cache entry");
        assertNotEquals(first.headSha(), third.headSha());
        assertTrue(third.skeletonBlock().contains("def get_v2(self, id: int) -> dict"));
    }

    @Test
    @DisplayName("Pass 6.1: Semantic Conflict Lock blocks concurrent WIP slots with 1-hop overlap and allows disjoint slots")
    void semanticConflictLockBlocksOneHopOverlap() {
        Map<String, String> repo = Map.of(
                "app/models.py", "class User:\n    pass\n",
                "app/user_service.py", "from app.models import User\ndef load_user(): pass\n",
                "app/profile_api.py", "from app.models import User\ndef get_profile(): pass\n",
                "app/billing_worker.py", "def charge_card(): pass\n"
        );
        var graph = ContractSkeletonExtractor.buildGraphFromMap("conflict-repo", "11223344", repo);
        UUID activeTaskId = UUID.randomUUID();
        Map<UUID, Collection<String>> activeScopes = Map.of(activeTaskId, List.of("app/user_service.py"));

        // Indirect 1-hop overlap through shared contract app/models.py -> MUST block
        var conflict = ContractSkeletonExtractor.detectSemanticConflict(
                graph, List.of("app/profile_api.py"), activeScopes);
        assertTrue(conflict.isPresent(), "Tasks sharing 1-hop contract app/models.py must trigger Semantic Conflict Lock");
        assertEquals(activeTaskId, conflict.get().conflictingTaskId());
        assertFalse(conflict.get().directFileOverlap());
        assertTrue(conflict.get().overlappingPaths().contains("app/models.py"));

        // Direct file overlap -> MUST block
        var direct = ContractSkeletonExtractor.detectSemanticConflict(
                graph, List.of("app/user_service.py"), activeScopes);
        assertTrue(direct.isPresent());
        assertTrue(direct.get().directFileOverlap());

        // Completely disjoint slice -> MUST allow parallel WIP
        var disjoint = ContractSkeletonExtractor.detectSemanticConflict(
                graph, List.of("app/billing_worker.py"), activeScopes);
        assertTrue(disjoint.isEmpty(), "Disjoint contract graph must be allowed in parallel WIP slot");
    }

    @Test
    @DisplayName("Pass 6.1: FailureDigestFormatter compresses >120-line Maven log to <=35 lines, keeping product frames & criteria")
    void failureDigestFormatterMasksMavenBoilerplateAndFrameworkFrames() {
        StringBuilder noisyMaven = new StringBuilder();
        for (int i = 0; i < 80; i++) {
            noisyMaven.append("[INFO] Downloading from central: https://repo.maven.apache.org/pkg-").append(i).append(".jar\n");
        }
        noisyMaven.append("""
                [INFO] Scanning for projects...
                [ERROR] Tests run: 4, Failures: 1, Errors: 0, Skipped: 0 <<< FAILURE! - in com.acme.notes.NoteStorageTest
                [ERROR] com.acme.notes.NoteStorageTest.rejectsEmptyTitle  Time elapsed: 0.01 s  <<< FAILURE!
                org.opentest4j.AssertionFailedError: expected: <400> but was: <201>
                	at org.junit.jupiter.api.AssertionFailureBuilder.build(AssertionFailureBuilder.java:151)
                	at java.base/jdk.internal.reflect.DirectMethodHandleAccessor.invoke(DirectMethodHandleAccessor.java:103)
                	at org.springframework.test.web.servlet.MockMvc.perform(MockMvc.java:200)
                	at com.acme.notes.NoteStorage.validateTitle(NoteStorage.java:44)
                	at com.acme.notes.NoteStorageTest.rejectsEmptyTitle(NoteStorageTest.java:28)
                [ERROR] Failed to execute goal org.apache.maven.plugins:maven-surefire-plugin:3.2.5:test
                [ERROR] -> [Help 1]
                [ERROR] Re-run Maven using the -X switch to enable full debug logging.
                """);

        String brief = """
                Acceptance criteria:
                - POST /notes must persist valid notes in sqlite
                - Empty title in NoteStorage.validateTitle must return HTTP 400 Bad Request
                - GET /health returns 200 OK
                """;

        String digest = FailureDigestFormatter.format(noisyMaven.toString(), "AssertionFailedError", brief);
        String[] lines = digest.split("\\r?\\n");

        assertTrue(lines.length <= FailureDigestFormatter.MAX_DIGEST_LINES,
                "Digest must be <= 35 lines, got " + lines.length + ":\n" + digest);
        assertTrue(digest.contains("[FAILURE_DIGEST class=TEST_ASSERTION_FAILURE]"));
        assertTrue(digest.contains("AssertionFailedError"));
        assertTrue(digest.contains("expected: <400> but was: <201>"));
        assertTrue(digest.contains("com.acme.notes.NoteStorage.validateTitle"), "Must retain product stack frame");
        assertFalse(digest.contains("AssertionFailureBuilder.java"), "Must mask JUnit framework stack frames");
        assertFalse(digest.contains("DirectMethodHandleAccessor"), "Must mask JDK reflection frames");
        assertFalse(digest.contains("Downloading from central"), "Must mask Maven [INFO] noise");
        assertFalse(digest.contains("Failed to execute goal"), "Must mask Maven boilerplate footer");
        assertTrue(digest.contains("Empty title in NoteStorage.validateTitle"), "Must highlight matched brief criterion");
        assertTrue(digest.contains("[observation masked:"), "Must report omitted verbose lines");

        // Backward compatibility through LocalVerificationRunner.extractFailureFeedback
        String compat = LocalVerificationRunner.extractFailureFeedback(noisyMaven.toString(), 1500);
        assertTrue(compat.contains("AssertionFailedError"));
        assertTrue(compat.split("\\r?\\n").length <= FailureDigestFormatter.MAX_DIGEST_LINES);
    }

    @Test
    @DisplayName("Pass 6.1: FailureDigestFormatter compresses verbose pytest traceback and strips _pytest frames")
    void failureDigestFormatterHandlesPytestTraceback() {
        StringBuilder pyLog = new StringBuilder();
        for (int i = 0; i < 60; i++) {
            pyLog.append("collected item ").append(i).append("\n");
        }
        pyLog.append("""
                =================================== FAILURES ===================================
                FAILED tests/test_server.py::test_rejects_blank_title - AssertionError: assert 201 == 400
                  File "/usr/local/lib/python3.12/site-packages/_pytest/runner.py", line 341, in from_call
                  File "/usr/local/lib/python3.12/site-packages/pluggy/_callers.py", line 103, in _multicall
                  File "app/server.py", line 72, in handle_create_note
                  File "tests/test_server.py", line 41, in test_rejects_blank_title
                E   assert 201 == 400
                """);

        String digest = FailureDigestFormatter.format(pyLog.toString(), "PYTEST_FAIL", null);
        assertTrue(digest.split("\\r?\\n").length <= FailureDigestFormatter.MAX_DIGEST_LINES);
        assertTrue(digest.contains("FAILED tests/test_server.py::test_rejects_blank_title"));
        assertTrue(digest.contains("E   assert 201 == 400"));
        assertTrue(digest.contains("app/server.py"));
        assertFalse(digest.contains("site-packages/_pytest"));
        assertFalse(digest.contains("site-packages/pluggy"));
    }

    @Test
    @DisplayName("Pass 6.1: formatJudgeRefutation keeps short verdicts intact and masks verbose ones")
    void formatJudgeRefutationCompressesLongVerdictsOnly() {
        String shortReason = "PR does not implement GET /notes pagination required by brief.";
        assertEquals(shortReason, FailureDigestFormatter.formatJudgeRefutation(shortReason, null));

        StringBuilder verbose = new StringBuilder("BLIND_JUDGE_REFUTED: missing validation\n");
        for (int i = 0; i < 60; i++) {
            verbose.append("[INFO] filler line ").append(i).append("\n");
        }
        verbose.append("ERROR: expected 400 on invalid JSON payload\n");
        String compressed = FailureDigestFormatter.formatJudgeRefutation(verbose.toString(), null);
        assertTrue(compressed.split("\\r?\\n").length <= FailureDigestFormatter.MAX_DIGEST_LINES);
        assertTrue(compressed.contains("JUDGE_REFUTATION"));
        assertTrue(compressed.contains("expected 400 on invalid JSON payload"));
    }

    private static void runGit(Path dir, String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.addAll(Arrays.asList(args));
        Process p = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = p.waitFor();
        assertEquals(0, code, "git " + Arrays.toString(args) + " failed: " + out);
    }
}
