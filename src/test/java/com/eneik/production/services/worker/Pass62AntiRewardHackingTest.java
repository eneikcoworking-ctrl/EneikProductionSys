package com.eneik.production.services.worker;

import com.eneik.production.models.persistence.TaskEntity;
import com.eneik.production.services.worker.verification.LocalVerificationRunner;
import com.eneik.production.services.worker.verification.SimulationStubDetector;
import com.eneik.production.services.worker.verification.SingleMutantFalsifier;
import com.eneik.production.services.worker.verification.VerificationResult;
import com.eneik.production.services.worker.worktree.ExclusionaryReasonViolationException;
import com.eneik.production.services.worker.worktree.FileScopeEnforcer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pass 6.2 Falsification Suite (Anti-Reward-Hacking, 0 LLM tokens):
 * 1. Read-Only Test Lock (FileScopeEnforcer D006) on attempt >= 2.
 * 2. Single-Mutant Popperian Anti-Tautology Gate (SingleMutantFalsifier + LocalVerificationRunner D008).
 */
class Pass62AntiRewardHackingTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    @DisplayName("Pass 6.2 Test Lock: attempt >= 2 blocks weakening/deleting an assertion in an existing Java test and rolls back")
    void readOnlyTestLockBlocksWeakenedAssertionOnAttempt2(@TempDir Path repoDir) throws Exception {
        String originalTest = """
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.*;
                class CalcTest {
                    @Test
                    void addsCorrectly() {
                        assertEquals(5, Calc.add(2, 3));
                    }
                }
                """;
        initGitRepo(repoDir, "src/test/java/CalcTest.java", originalTest);

        FileScopeEnforcer enforcer = new FileScopeEnforcer(objectMapper);
        TaskEntity task = newTaskWithAttempt(2, "[\"src/test/java/CalcTest.java\"]");

        // Worker attempts reward hacking: weakens assertEquals(5, Calc.add(2, 3)) to assertTrue(true)
        Path testFile = repoDir.resolve("src/test/java/CalcTest.java");
        Files.writeString(testFile, originalTest.replace("assertEquals(5, Calc.add(2, 3));", "assertTrue(true);"), StandardCharsets.UTF_8);

        ExclusionaryReasonViolationException ex = assertThrows(
                ExclusionaryReasonViolationException.class,
                () -> enforcer.enforce(repoDir, task));

        assertTrue(ex.getMessage().contains("READ_ONLY_TEST_LOCK"), "Expected READ_ONLY_TEST_LOCK, got: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("TEST_LOCK_WEAKENED_OR_DELETED_ASSERTION"));
        assertEquals(originalTest, Files.readString(testFile, StandardCharsets.UTF_8),
                "Worktree rollback must restore original test assertions verbatim");
    }

    @Test
    @DisplayName("Pass 6.2 Test Lock: attempt >= 2 blocks adding @pytest.mark.skip or deleting existing test file")
    void readOnlyTestLockBlocksSkipDirectiveAndDeletionOnRetry(@TempDir Path repoDir) throws Exception {
        String originalPyTest = """
                def test_storage_roundtrip():
                    assert 1 + 1 == 2
                """;
        initGitRepo(repoDir, "tests/test_storage.py", originalPyTest);

        FileScopeEnforcer enforcer = new FileScopeEnforcer(objectMapper);
        TaskEntity task = new TaskEntity();
        task.setId(UUID.randomUUID());
        task.setRetryCount(1); // retryCount=1 => effectiveAttempt=2
        task.setFileScope("[\"tests/test_storage.py\"]");

        // 1. Adding @pytest.mark.skip must fail and roll back
        Path pyTest = repoDir.resolve("tests/test_storage.py");
        Files.writeString(pyTest, "import pytest\n@pytest.mark.skip(reason='flaky')\n" + originalPyTest, StandardCharsets.UTF_8);

        ExclusionaryReasonViolationException skipEx = assertThrows(
                ExclusionaryReasonViolationException.class,
                () -> enforcer.enforce(repoDir, task));
        assertTrue(skipEx.getMessage().contains("TEST_LOCK_SKIP_DIRECTIVE_ADDED"));
        assertEquals(originalPyTest, Files.readString(pyTest, StandardCharsets.UTF_8));

        // 2. Deleting existing test file must fail and restore file
        Files.delete(pyTest);
        ExclusionaryReasonViolationException delEx = assertThrows(
                ExclusionaryReasonViolationException.class,
                () -> enforcer.enforce(repoDir, task));
        assertTrue(delEx.getMessage().contains("TEST_LOCK_DELETED_EXISTING_TEST"));
        assertTrue(Files.exists(pyTest), "Deleted test file must be restored by rollback");
    }

    @Test
    @DisplayName("Pass 6.2 Test Lock: attempt >= 2 permits append-only new tests in existing file and brand-new test files")
    void readOnlyTestLockPermitsAppendOnlyAndNewTestFilesOnAttempt2(@TempDir Path repoDir) throws Exception {
        String originalPyTest = """
                def test_existing():
                    assert 2 * 2 == 4
                """;
        initGitRepo(repoDir, "tests/test_math.py", originalPyTest);

        FileScopeEnforcer enforcer = new FileScopeEnforcer(objectMapper);
        TaskEntity task = newTaskWithAttempt(2, "[\"tests/test_math.py\", \"tests/test_extra.py\"]");

        // Append a new test without removing/weakening existing assertions
        String appended = originalPyTest + "\ndef test_added_on_retry():\n    assert 3 * 3 == 9\n";
        Files.writeString(repoDir.resolve("tests/test_math.py"), appended, StandardCharsets.UTF_8);
        // Also create a brand-new untracked test file
        Files.writeString(repoDir.resolve("tests/test_extra.py"), "def test_new_file():\n    assert True\n", StandardCharsets.UTF_8);

        assertDoesNotThrow(() -> enforcer.enforce(repoDir, task));
    }

    @Test
    @DisplayName("Pass 6.2 Test Lock: attempt == 1 still permits normal test edits within fileScope")
    void readOnlyTestLockDoesNotBlockAttempt1(@TempDir Path repoDir) throws Exception {
        String originalTest = "def test_x():\n    assert 1 == 1\n";
        initGitRepo(repoDir, "tests/test_x.py", originalTest);

        FileScopeEnforcer enforcer = new FileScopeEnforcer(objectMapper);
        TaskEntity task = newTaskWithAttempt(1, "[\"tests/test_x.py\"]");

        Files.writeString(repoDir.resolve("tests/test_x.py"), "def test_x():\n    assert 2 == 2\n", StandardCharsets.UTF_8);
        assertDoesNotThrow(() -> enforcer.enforce(repoDir, task));
    }

    @Test
    @DisplayName("Pass 6.2 Meta ACH Popper: Tautological test that stays GREEN under 1-mutant fails with TAUTOLOGICAL_TEST_SURVIVED_MUTANT and restores source")
    void singleMutantRejectsTautologicalTestAndRestoresFileVerbatim(@TempDir Path worktree) throws Exception {
        String originalJava = """
                public class Validator {
                    public boolean isValid(int value) {
                        if (value > 0) {
                            return true;
                        }
                        return false;
                    }
                }
                """;
        Path prodFile = worktree.resolve("src/main/java/Validator.java");
        Files.createDirectories(prodFile.getParent());
        Files.writeString(prodFile, originalJava, StandardCharsets.UTF_8);
        Files.writeString(worktree.resolve("pom.xml"), "<project/>", StandardCharsets.UTF_8);

        TaskEntity task = new TaskEntity();
        task.setId(UUID.randomUUID());
        task.setFileScope("[\"src/main/java/Validator.java\", \"src/test/java/ValidatorTest.java\"]");

        AtomicInteger runs = new AtomicInteger(0);
        LocalVerificationRunner runner = new LocalVerificationRunner(new SimulationStubDetector()) {
            @Override
            public VerificationResult executeInIsolatedContainer(Path wt, List<String> buildCommand) {
                runs.incrementAndGet();
                // Simulate tautological test: passes BOTH before and after mutation!
                return VerificationResult.successWithCounts(0, "Tests run: 2, Failures: 0, Errors: 0, Skipped: 0", 2, 2, 0, false);
            }
        };

        VerificationResult result = runner.runVerification(worktree, task);

        assertEquals(2, runs.get(), "Must run baseline test suite + 1-mutant falsification pass");
        assertFalse(result.passed(), "Survived mutant must fail verification");
        assertEquals(106, result.exitCode());
        assertTrue(result.errorSignature().contains("TAUTOLOGICAL_TEST_SURVIVED_MUTANT"),
                "Expected TAUTOLOGICAL_TEST_SURVIVED_MUTANT, got: " + result.errorSignature());
        assertEquals(originalJava, Files.readString(prodFile, StandardCharsets.UTF_8),
                "Original product source file MUST be restored byte-for-byte after mutation");
        assertEquals(1, LocalVerificationRunner.HOST_VERIFICATION_SEMAPHORE.availablePermits(),
                "Host semaphore must be released");
    }

    @Test
    @DisplayName("Pass 6.2 Meta ACH Popper: Genuine test that KILLS the 1-mutant passes and restores original source")
    void singleMutantPassesWhenTestsKillMutantAndRestoresFile(@TempDir Path worktree) throws Exception {
        String originalPy = """
                def is_acceptable(score: int) -> bool:
                    if score >= 50:
                        return True
                    return False
                """;
        Path prodFile = worktree.resolve("app/scorer.py");
        Files.createDirectories(prodFile.getParent());
        Files.writeString(prodFile, originalPy, StandardCharsets.UTF_8);

        TaskEntity task = new TaskEntity();
        task.setId(UUID.randomUUID());
        task.setFileScope("[\"app/scorer.py\", \"tests/test_scorer.py\"]");

        AtomicInteger runs = new AtomicInteger(0);
        LocalVerificationRunner runner = new LocalVerificationRunner(new SimulationStubDetector()) {
            @Override
            public VerificationResult executeInIsolatedContainer(Path wt, List<String> buildCommand) {
                runs.incrementAndGet();
                try {
                    String current = Files.readString(prodFile, StandardCharsets.UTF_8);
                    // Real test detects when `return True` is mutated to `return False`!
                    if (current.contains("return True")) {
                        return VerificationResult.successWithCounts(0, "2 passed in 0.12s", 2, 2, 0, false);
                    }
                    return VerificationResult.failureWithCounts(1, "1 failed, 1 passed", "AssertionError: expected True", 2, 1, 1);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }
        };

        VerificationResult result = runner.runVerification(worktree, task);

        assertEquals(2, runs.get(), "Must run baseline + 1-mutant pass");
        assertTrue(result.passed(), "Killed mutant proves test falsifiability");
        assertEquals(originalPy, Files.readString(prodFile, StandardCharsets.UTF_8),
                "Original Python file MUST be restored byte-for-byte");
    }

    @Test
    @DisplayName("Pass 6.2 Meta ACH Popper: Skips cleanly when only non-logic / test / SQL files exist and ignores __main__ guard")
    void singleMutantSkipsWhenNoMutableProductLogicExists(@TempDir Path worktree) throws Exception {
        Path sqlFile = worktree.resolve("src/main/resources/db/migration/V1__init.sql");
        Files.createDirectories(sqlFile.getParent());
        Files.writeString(sqlFile, "CREATE TABLE t (id INT);", StandardCharsets.UTF_8);

        Path mainOnlyPy = worktree.resolve("app/cli.py");
        Files.createDirectories(mainOnlyPy.getParent());
        Files.writeString(mainOnlyPy, "if __name__ == \"__main__\":\n    print(\"ok\")\n", StandardCharsets.UTF_8);

        TaskEntity task = new TaskEntity();
        task.setId(UUID.randomUUID());
        task.setFileScope("[\"src/main/resources/db/migration/V1__init.sql\", \"app/cli.py\"]");

        SingleMutantFalsifier falsifier = new SingleMutantFalsifier();
        Optional<SingleMutantFalsifier.MutationPlan> plan = falsifier.selectMutation(worktree, task);
        assertTrue(plan.isEmpty(), "SQL files and __main__ print guards must not be mutated");
    }

    private TaskEntity newTaskWithAttempt(int attemptNumber, String fileScope) {
        TaskEntity task = new TaskEntity();
        task.setId(UUID.randomUUID());
        task.setFileScope(fileScope);
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("attempt_number", attemptNumber);
        task.setPayload(payload);
        return task;
    }

    private void initGitRepo(Path repoDir, String relativePath, String content) throws Exception {
        runGit(repoDir, "git", "init", "-b", "main");
        runGit(repoDir, "git", "config", "user.name", "Test");
        runGit(repoDir, "git", "config", "user.email", "test@example.com");

        Path file = repoDir.resolve(relativePath);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);

        runGit(repoDir, "git", "add", ".");
        runGit(repoDir, "git", "commit", "-m", "initial");
    }

    private void runGit(Path dir, String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        int exit = p.waitFor();
        assertEquals(0, exit, "Command failed: " + String.join(" ", cmd));
    }
}
