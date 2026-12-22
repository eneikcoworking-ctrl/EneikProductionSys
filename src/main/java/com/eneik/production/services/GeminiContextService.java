package com.eneik.production.services;

import com.eneik.production.models.persistence.ContextChunkEntity;
import com.eneik.production.models.persistence.RoleEntity;
import com.eneik.production.repositories.ContextChunkRepository;
import com.eneik.production.services.settings.SystemSettingsService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.StreamSupport;
import java.util.stream.Collectors;

/**
 * RAG (retrieval-augmented generation) layer for Gemini calls (2026-07-25, operator directive: "Gemini needs
 * to keep learning the context of my system and to be as competent as possible on every call...
 * mathematically sound solutions that are cheap in tokens"). Two concrete, testable mechanisms, deliberately NOT
 * fine-tuning or a hosted vector DB - both unnecessary at this corpus size:
 *
 * 1. Standing knowledge (OBSERVER_LOG, engineering-invariants charter, BARCAN role charters) is chunked
 *    and embedded once (re-indexed on a schedule, idempotent per source), not re-sent as raw text on every
 *    call - that's the token-cost lever.
 * 2. Per-call retrieval ranks the indexed corpus by EXACT cosine similarity to the query (dot product /
 *    norms - real linear algebra, not a heuristic), and callers inject only the top-k most relevant chunks
 *    into their prompt instead of the whole corpus.
 *
 * Fully opt-in: gated behind {@code gemini_context_learning_enabled} (default off) so an operator who
 * hasn't opted in gets byte-for-byte the old prompt behavior and pays zero extra Gemini cost.
 */
@Service
public class GeminiContextService {
    private static final Logger log = LoggerFactory.getLogger(GeminiContextService.class);

    private static final int MAX_CHUNK_CHARS = 1400;
    private static final int DEFAULT_TOP_K = 5;
    public static final int DEFAULT_MEMORILLA_SLOTS = 16;
    public static final int MAX_LATENT_SLOT_CHARS = 240;
    public static final double MEMORILLA_RELEVANCE_LAMBDA = 0.65;
    private static final double MEMORILLA_COLLINEAR_CEILING = 0.96;
    // Bounds on the dynamic similarity floor below - same Otsu-style reasoning as
    // WishlistContentSimilarityMatcher.dynamicClusterThreshold, tuned for Gemini text-embedding cosine
    // similarities (which typically run higher than lexical/Jaccard scores), so a genuinely irrelevant
    // corpus never gets force-included just because "something" has to be the top of the ranking.
    private static final double MIN_SIMILARITY_FLOOR = 0.35;
    private static final double MAX_SIMILARITY_FLOOR = 0.80;

    private final ContextChunkRepository repository;
    private final MLPredictionServiceClient mlPredictionServiceClient;
    private final SystemSettingsService settingsService;
    private final String repoRoot;

    public GeminiContextService(ContextChunkRepository repository,
                                 MLPredictionServiceClient mlPredictionServiceClient,
                                 SystemSettingsService settingsService,
                                 @Value("${eneik.operator.system-repo-root:}") String repoRoot) {
        this.repository = repository;
        this.mlPredictionServiceClient = mlPredictionServiceClient;
        this.settingsService = settingsService;
        this.repoRoot = repoRoot;
    }

    // 2026-07-26 operator directive ("the overall figure runs out fast" - reduce spend): OBSERVER_LOG.md is
    // append-only and grows forever (4700+ lines and counting) - indexing the WHOLE file every reindex
    // would make embedding cost scale with total project history, not current relevance. Bounded to the
    // tail (most recent activity is what matters for pattern-matching against a live anomaly anyway).
    private static final int OBSERVER_LOG_TAIL_CHARS = 60_000;

    /**
     * Re-indexes the standing knowledge base: OBSERVER_LOG.md (tail only), the engineering-invariants
     * charter, the AI review guidelines, every BARCAN-TAG role charter, and the philosopher-patterns
     * corpus (docs/philosopher-patterns/) found under the mounted repo root. Idempotent per source
     * (delete-then-insert IF content changed - see indexDocument's content-hash skip), safe to call daily
     * or on demand. A no-op when the repo root isn't mounted (e.g. a local unit-test context) or the
     * feature flag is off.
     */
    /**
     * Reindex the corpus when the embedding model behind it has changed underneath it.
     *
     * 2026-08-23. Vectors from two different models cannot be compared, and the comparison does not fail -
     * it returns zero, which reads as "not similar". Without this, switching the model would leave
     * retrieval empty for up to a day until the nightly cron, and empty is exactly the state that went
     * unnoticed for three days after the Gemini account ran out. A dimension probe is one call and settles
     * the question at boot rather than leaving it to be discovered.
     */
    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    public void reindexIfEmbeddingModelChanged() {
        float[] probe = mlPredictionServiceClient.embed("dimension probe");
        if (probe == null) {
            log.warn("GeminiContextService: the embedding service gave no vector at startup, so whether the "
                    + "corpus matches the current model is unknown. Retrieval will return nothing until it "
                    + "answers - this is the condition that hid for three days once already.");
            return;
        }
        long stale = -1;
        try {
            stale = repository.countByEmbeddingDimsNot(probe.length);
        } catch (Exception ignored) {
        }
        if (stale < 0) {
            List<ContextChunkEntity> all = repository.findAll();
            if (all != null && !all.isEmpty()) {
                stale = all.stream()
                        .filter(chunk -> parseEmbedding(chunk.getEmbedding()).length != probe.length)
                        .count();
            } else {
                stale = 0;
            }
        }
        if (stale == 0) {
            return;
        }
        log.warn("GeminiContextService: {} chunk(s) are stored at a dimension other than {} - the embedding "
                + "model changed. Reindexing now rather than waiting for the nightly run, because until it "
                + "finishes the corpus is invisible to every prompt.", stale, probe.length);
        reindexStandingKnowledge();

        // 2026-08-23. Whatever is still at the old dimension after a full reindex has no source left to be
        // rebuilt from - brief and requirement chunks of projects that are finished and gone. The dimension
        // filter already excludes them from retrieval, so they mislead nothing; they do occupy the store and
        // inflate every count taken over it, which is how "1399 of 1543 chunks invisible" read as an alarm
        // when it was a graveyard. Deleted by the system rather than by hand, so the store's contents stay
        // something the system maintains rather than something an operator remembers to clean.
        java.util.Set<String> refs = null;
        try {
            List<String> staleRefs = repository.findDistinctSourceRefsByEmbeddingDimsNot(probe.length);
            if (staleRefs != null && !staleRefs.isEmpty()) {
                refs = new java.util.HashSet<>(staleRefs);
            }
        } catch (Exception ignored) {
        }
        if (refs == null) {
            List<ContextChunkEntity> orphaned = repository.findAll().stream()
                    .filter(chunk -> parseEmbedding(chunk.getEmbedding()).length != probe.length)
                    .toList();
            refs = orphaned.stream()
                    .map(ContextChunkEntity::getSourceRef)
                    .collect(java.util.stream.Collectors.toSet());
        }
        if (!refs.isEmpty()) {
            refs.forEach(repository::deleteBySourceRef);
            log.warn("GeminiContextService: removed stale chunk(s) across {} source(s) that no reindex could "
                    + "rebuild - their source documents no longer exist.", refs.size());
        }
    }

    @Scheduled(cron = "${gemini-context.reindex-cron:0 0 3 * * ?}")
    public void reindexStandingKnowledge() {
        if (!settingsService.effectiveBoolean("gemini_context_learning_enabled")) {
            return;
        }
        if (repoRoot == null || repoRoot.isBlank()) {
            log.info("GeminiContextService: repo root not configured, skipping standing-knowledge re-index");
            return;
        }
        Path root = Path.of(repoRoot);
        indexFileIfPresent(root.resolve("OBSERVER_LOG.md"), "observer_log", OBSERVER_LOG_TAIL_CHARS);
        indexFileIfPresent(root.resolve("docs/FACTORY_MECHANISMS.md"), "factory_mechanisms", -1);
        indexFileIfPresent(root.resolve("docs/ENGINEERING_INVARIANTS_CHARTER.md"), "engineering_charter", -1);
        indexFileIfPresent(root.resolve("docs/AI_REVIEW_GUIDELINES.md"), "ai_review_guidelines", -1);
        // The orchestrator's own accumulated experience/knowledge about this project (architecture
        // decisions, confirmed bugs, standing principles) - a manually-refreshed snapshot maintained by
        // Claude, not a live feed (operator directive 2026-07-25: "put in your own experience and knowledge of the project").
        indexFileIfPresent(root.resolve("docs/CLAUDE_OPERATOR_KNOWLEDGE.md"), "claude_operator_notes", -1);
        // 2026-07-26 operator directive ("knew most of the mathematically ideal programming
        // patterns"): a catalog of structural/operational failure signatures the observer can match
        // against evidence-snapshot symptoms - she never sees code, so these are written as
        // symptom -> pattern, not code smells.
        indexFileIfPresent(root.resolve("docs/OPERATIONAL_FAILURE_PATTERNS.md"), "operational_failure_patterns", -1);

        try (DirectoryStream<Path> charters = Files.newDirectoryStream(root, "BARCAN-TAG-*.md")) {
            for (Path charterFile : charters) {
                indexFileIfPresent(charterFile, "role_charter", -1);
            }
        } catch (IOException e) {
            log.warn("GeminiContextService: failed to list BARCAN-TAG charter files under {}: {}", root, e.getMessage());
        }

        // 2026-07-26: philosopher-patterns corpus (operator-built, docs/philosopher-patterns/) - 78
        // per-philosopher pattern files plus one common-patterns digest. Safe to bulk-index despite its
        // size (~660KB) because it is stable content - the content-hash skip in indexDocument means every
        // reindex after the first one costs nothing for this corpus unless a file actually changes. Index
        // and QA/README/generator files are deliberately excluded - not prose content for RAG.
        indexFileIfPresent(root.resolve("docs/philosopher-patterns/00_COMMON_ANALYTIC_PROGRAMMING_PATTERNS.md"),
                "philosopher_pattern_common", -1);
        indexFileIfPresent(root.resolve("docs/philosopher-patterns/01_PARALLEL_DEVELOPMENT_CONFLICT_PREVENTION.md"),
                "parallel_development_conflict_prevention", -1);
        Path philosophersDir = root.resolve("docs/philosopher-patterns/philosophers");
        if (Files.isDirectory(philosophersDir)) {
            try (DirectoryStream<Path> philosopherFiles = Files.newDirectoryStream(philosophersDir, "*.md")) {
                for (Path philosopherFile : philosopherFiles) {
                    indexFileIfPresent(philosopherFile, "philosopher_pattern", -1);
                }
            } catch (IOException e) {
                log.warn("GeminiContextService: failed to list philosopher-pattern files under {}: {}", philosophersDir, e.getMessage());
            }
        }
    }

    /** @param tailChars if positive, only the last this-many characters of the file are indexed. */
    /**
     * Whether this source's stored vectors were produced by the model that is answering now.
     *
     * 2026-08-23. The skip above is content-addressed - a cost fix from 2026-07-26, correct while every
     * vector was billed. It cannot see that the EMBEDDING MODEL changed rather than the text, and vectors
     * from two models are not comparable: cosine similarity across dimensions returns 0.0, which reads as
     * "not similar" rather than "cannot be compared". Measured on the first switch: of the whole corpus
     * only the two files that happened to be edited that day were reindexed, and the other 1523 chunks
     * stayed invisible while every log line said the reindex had run.
     *
     * Cheap by construction: one probe embedding for the whole pass, and one chunk read per source.
     */
    private boolean storedAtCurrentDimension(String sourceRef) {
        float[] probe = currentDimensionProbe();
        if (probe == null) {
            return true;   // Unknown, so do not force work on a guess; the dimension filter still protects retrieval.
        }
        return repository.findBySourceRef(sourceRef).stream()
                .findFirst()
                .map(chunk -> parseEmbedding(chunk.getEmbedding()).length == probe.length)
                .orElse(false);
    }

    private float[] probeCache;

    private float[] currentDimensionProbe() {
        if (probeCache == null) {
            probeCache = mlPredictionServiceClient.embed("dimension probe");
        }
        return probeCache;
    }

    private void indexFileIfPresent(Path file, String sourceType, int tailChars) {
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            String content = Files.readString(file);
            if (tailChars > 0 && content.length() > tailChars) {
                content = content.substring(content.length() - tailChars);
            }
            indexDocument(sourceType, file.getFileName().toString(), content);
        } catch (IOException e) {
            log.warn("GeminiContextService: failed to read {}: {}", file, e.getMessage());
        }
    }

    /**
     * Delete-then-insert re-index of one source document, chunked and embedded - but skipped entirely when
     * the source's content hasn't changed since last time (2026-07-26 cost fix: reindexing used to
     * re-embed EVERY source on EVERY cron tick regardless of whether anything changed - real, recurring
     * cost for stable content like role charters and the philosopher-patterns corpus).
     */
    public void indexDocument(String sourceType, String sourceRef, String content) {
        if (content == null || content.isBlank()) {
            repository.deleteBySourceRef(sourceRef);
            return;
        }
        String contentHash = sha256Hex(content);
        if (repository.existsBySourceRefAndContentHash(sourceRef, contentHash)
                && storedAtCurrentDimension(sourceRef)) {
            log.debug("GeminiContextService: {} unchanged since last index, skipping re-embed", sourceRef);
            return;
        }
        repository.deleteBySourceRef(sourceRef);
        List<String> chunks = chunkText(content);
        List<ContextChunkEntity> toSave = new ArrayList<>();
        for (int i = 0; i < chunks.size(); i++) {
            float[] vector = mlPredictionServiceClient.embed(chunks.get(i));
            if (vector == null) {
                log.warn("GeminiContextService: embedding failed for {} chunk {}/{}, skipping that chunk (partial index)",
                        sourceRef, i + 1, chunks.size());
                continue;
            }
            ContextChunkEntity entity = new ContextChunkEntity();
            entity.setSourceType(sourceType);
            entity.setSourceRef(sourceRef);
            entity.setChunkIndex(i);
            entity.setContent(chunks.get(i));
            entity.setEmbedding(serializeEmbedding(vector));
            entity.setEmbeddingDims(vector.length);
            entity.setContentHash(contentHash);
            toSave.add(entity);
        }
        repository.saveAll(toSave);
        log.info("GeminiContextService: indexed {} ({}) - {} of {} chunk(s) embedded", sourceRef, sourceType, toSave.size(), chunks.size());
    }

    /**
     * Incremental append-only indexing (Frege Salva Veritate / Clark Extended Mind):
     * Preserves already-embedded historical chunks whose individual content hash matches at the current
     * embedding dimension, and embeds ONLY newly appended or modified chunks. Eliminates O(N) re-embedding
     * on append-only logs (OBSERVER_LOG.md, FACTORY_MECHANISMS.md) so the factory never loses early memory.
     *
     * @return number of newly embedded chunks persisted in this pass.
     */
    public int indexAppendOnlyDocument(String sourceType, String sourceRef, String content) {
        if (content == null || content.isBlank()) {
            repository.deleteBySourceRef(sourceRef);
            return 0;
        }
        List<String> chunks = chunkText(content);
        List<ContextChunkEntity> existing = repository.findBySourceRef(sourceRef);
        float[] probe = currentDimensionProbe();
        int targetDim = probe != null ? probe.length : -1;

        Map<String, ContextChunkEntity> existingByChunkHash = new java.util.HashMap<>();
        if (existing != null) {
            for (ContextChunkEntity entity : existing) {
                if (entity.getContent() != null) {
                    int dims = entity.getEmbeddingDims() > 0
                            ? entity.getEmbeddingDims()
                            : parseEmbedding(entity.getEmbedding()).length;
                    if (targetDim < 0 || dims == targetDim) {
                        existingByChunkHash.putIfAbsent(sha256Hex(entity.getContent()), entity);
                    }
                }
            }
        }

        List<ContextChunkEntity> toSave = new ArrayList<>();
        for (int i = 0; i < chunks.size(); i++) {
            String chunkText = chunks.get(i);
            String chunkHash = sha256Hex(chunkText);
            if (existingByChunkHash.containsKey(chunkHash)) {
                continue;
            }
            float[] vector = mlPredictionServiceClient.embed(chunkText);
            if (vector == null) {
                log.warn("GeminiContextService: incremental embedding failed for {} chunk {}/{}, skipping",
                        sourceRef, i + 1, chunks.size());
                continue;
            }
            ContextChunkEntity entity = new ContextChunkEntity();
            entity.setSourceType(sourceType);
            entity.setSourceRef(sourceRef);
            entity.setChunkIndex(i);
            entity.setContent(chunkText);
            entity.setEmbedding(serializeEmbedding(vector));
            entity.setEmbeddingDims(vector.length);
            entity.setContentHash(chunkHash);
            toSave.add(entity);
        }
        if (!toSave.isEmpty()) {
            repository.saveAll(toSave);
            log.info("GeminiContextService: incrementally indexed {} ({}) - {} new chunk(s) embedded ({} preserved)",
                    sourceRef, sourceType, toSave.size(), existingByChunkHash.size());
        }
        return toSave.size();
    }

    private static String sha256Hex(String content) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            // SHA-256 is a mandatory JDK algorithm - never actually throws in practice.
            throw new IllegalStateException(e);
        }
    }

    /** Greedy paragraph-aware chunking: never splits a paragraph unless it alone exceeds the chunk size. */
    static List<String> chunkText(String content) {
        String[] paragraphs = content.split("\\n\\s*\\n");
        List<String> chunks = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String paragraph : paragraphs) {
            String trimmed = paragraph.strip();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (trimmed.length() > MAX_CHUNK_CHARS) {
                if (!current.isEmpty()) {
                    chunks.add(current.toString().strip());
                    current.setLength(0);
                }
                for (int i = 0; i < trimmed.length(); i += MAX_CHUNK_CHARS) {
                    chunks.add(trimmed.substring(i, Math.min(trimmed.length(), i + MAX_CHUNK_CHARS)));
                }
                continue;
            }
            if (current.length() + trimmed.length() + 2 > MAX_CHUNK_CHARS && !current.isEmpty()) {
                chunks.add(current.toString().strip());
                current.setLength(0);
            }
            if (!current.isEmpty()) {
                current.append("\n\n");
            }
            current.append(trimmed);
        }
        if (!current.isEmpty()) {
            chunks.add(current.toString().strip());
        }
        return chunks;
    }

    public record RetrievedChunk(String sourceRef, String content, double similarity) {
    }

    private record ScoredChunk(UUID id, String sourceRef, double similarity) {
    }

    /**
     * Ranks the indexed corpus by exact cosine similarity to the query, applies a dynamic (Otsu-style,
     * data-driven) similarity floor so a weakly-related corpus doesn't get force-included, and returns at
     * most topK chunks above that floor. Returns an empty list (never throws) whenever retrieval isn't
     * possible - feature flag off, no indexed corpus, or the query embedding call itself fails - so callers
     * can always safely treat the result as "nothing extra to add", not an error.
     */
    public List<RetrievedChunk> retrieveRelevantContext(String query, int topK) {
        return retrieveFiltered(query, topK, null);
    }

    /** Scoped to chunks whose sourceRef starts with the given prefix (e.g. a role tag - role charter and
     * philosopher-pattern files share that filename prefix, so this covers both in one call). */
    public List<RetrievedChunk> retrieveRelevantContext(String query, int topK, String sourceRefPrefix) {
        if (sourceRefPrefix == null) {
            return retrieveFiltered(query, topK, null);
        }
        return retrieveFiltered(query, topK, () -> repository.findVectorRowsBySourceRefStartingWith(sourceRefPrefix), null);
    }

    /** Scoped to chunks whose sourceType is one of the given values (role-independent standing knowledge). */
    public List<RetrievedChunk> retrieveRelevantContextBySourceTypes(String query, int topK, List<String> sourceTypes) {
        if (sourceTypes == null || sourceTypes.isEmpty()) {
            return List.of();
        }
        return retrieveFiltered(query, topK, () -> repository.findVectorRowsBySourceTypeIn(sourceTypes), null);
    }

    private List<RetrievedChunk> retrieveFiltered(String query, int topK, Predicate<ContextChunkRepository.VectorRow> filter) {
        return retrieveFiltered(query, topK, repository::findAllVectorRows, filter);
    }

    private List<RetrievedChunk> retrieveFiltered(String query, int topK,
                                                 Supplier<List<ContextChunkRepository.VectorRow>> corpusSupplier,
                                                 Predicate<ContextChunkRepository.VectorRow> filter) {
        if (!settingsService.effectiveBoolean("gemini_context_learning_enabled")) {
            return List.of();
        }
        if (repository.count() == 0) {
            return List.of();
        }
        float[] queryVector = mlPredictionServiceClient.embed(query);
        if (queryVector == null) {
            return List.of();
        }
        List<ContextChunkRepository.VectorRow> corpus = corpusSupplier.get();
        if (filter != null) {
            corpus = corpus.stream().filter(filter).toList();
        }
        if (corpus.isEmpty()) {
            return List.of();
        }

        // 2026-08-23. cosineSimilarity returns 0.0 when two vectors have different lengths - a value that
        // cannot be told apart from "not similar at all", so a corpus stored under a different embedding
        // model would rank uniformly at zero and retrieval would come back empty for a reason nobody could
        // see. That is the same shape as the empty list this method returned for three days after the
        // Gemini quota ran out. Incomparable chunks are now excluded by dimension and counted out loud.
        int queryDimension = queryVector.length;
        List<ScoredChunk> scored = corpus.stream()
                .map(chunk -> java.util.Map.entry(chunk, parseEmbedding(chunk.getEmbedding())))
                .filter(entry -> entry.getValue().length == queryDimension)
                .map(entry -> new ScoredChunk(entry.getKey().getId(), entry.getKey().getSourceRef(),
                        cosineSimilarity(queryVector, entry.getValue())))
                .sorted(Comparator.comparingDouble(ScoredChunk::similarity).reversed())
                .collect(Collectors.toList());

        if (scored.isEmpty()) {
            log.warn("GeminiContextService: none of the {} stored chunks is comparable with a query vector "
                    + "of dimension {} - the corpus was indexed under a different embedding model and "
                    + "must be reindexed before retrieval can return anything. Retrieval is EMPTY, and "
                    + "that is a fact about the index, not about the query.", corpus.size(), queryDimension);
            return List.of();
        }
        if (scored.size() < corpus.size()) {
            log.warn("GeminiContextService: {} of {} chunks were skipped as stored at a different dimension "
                    + "than {}; they are invisible to retrieval until reindexed.",
                    corpus.size() - scored.size(), corpus.size(), queryDimension);
        }

        double floor = dynamicSimilarityFloor(scored.stream().map(ScoredChunk::similarity).toList());
        List<ScoredChunk> selected = scored.stream()
                .filter(c -> c.similarity() >= floor)
                .limit(topK)
                .toList();
        List<UUID> selectedIds = selected.stream().map(ScoredChunk::id).toList();
        Map<UUID, ContextChunkEntity> contentById = StreamSupport
                .stream(repository.findAllById(selectedIds).spliterator(), false)
                .collect(Collectors.toMap(ContextChunkEntity::getId, chunk -> chunk));

        List<RetrievedChunk> retrieved = new ArrayList<>();
        for (ScoredChunk chunk : selected) {
            ContextChunkEntity content = contentById.get(chunk.id());
            if (content != null) {
                retrieved.add(new RetrievedChunk(chunk.sourceRef(), content.getContent(), chunk.similarity()));
            }
        }
        return retrieved;
    }

    // Common corpus/type constants shared by buildRoleAndPatternContext below and reindexStandingKnowledge
    // above - kept as a single list here so a future third common-knowledge file only needs to be added in
    // one place.
    /**
     * The corpus that holds this system's METHOD, as opposed to the material any one project happens to be
     * about. Anything reasoning about how this factory should work draws from here and from nowhere else.
     */
    private static final List<String> METHOD_SOURCE_TYPES = List.of(
            "philosopher_pattern", "philosopher_pattern_common", "role_charter", "engineering_charter",
            "operational_failure_patterns", "ai_review_guidelines", "claude_operator_notes",
            // The observer log is this factory's own record of itself, standing knowledge alongside the
            // charters - not the material of any one project. Omitting it was an error in this list,
            // caught by a test that had been asserting its retrievability all along.
            "observer_log",
            "factory_mechanisms",
            "parallel_development_conflict_prevention");

    private static final List<String> ROLE_INDEPENDENT_PATTERN_SOURCE_TYPES =
            List.of("philosopher_pattern_common", "parallel_development_conflict_prevention");
    private static final int RAW_FALLBACK_MAX_CHARS = 8000;

    /**
     * Single, universal entry point for "give this role its charter + philosopher-pattern context" -
     * 2026-08-07 fix for a pattern that had been independently, inconsistently reimplemented as raw,
     * unbounded file reads in at least 4 places (FalsificationCycleService's three prompt builders and
     * JulesDispatchService's per-task dispatch prompt), none of them using this already-indexed corpus.
     * Confirmed live: the code-defect falsification audit alone produced a ~1.5-2MB prompt from 13 roles'
     * full raw charters + full philosopher-pattern files, which Jules rejected with HTTP 400 on every retry.
     *
     * Retrieves the role's own charter+philosopher-pattern chunks (scoped by sourceRef prefix - both share
     * the role-tag filename prefix) plus the role-independent common-patterns/parallel-dev-conflict chunks,
     * ranked by cosine similarity to query. Falls back to a size-capped raw read of just the role's own
     * charter file (never the unbounded original, never the philosopher corpus) when RAG retrieval is
     * unavailable (flag off, empty index, embedding failure) - a caller never gets nothing just because
     * indexing hasn't run yet for this role.
     */
    public String buildRoleAndPatternContext(RoleEntity role, String query, int topKPerSource) {
        return buildRoleScopedContext(role, query, topKPerSource) + buildCommonPatternContext(query, topKPerSource);
    }

    /**
     * Just the role's own charter + philosopher-pattern chunks - split out from buildRoleAndPatternContext
     * so a caller auditing many roles in one cycle (FalsificationCycleService, 13 active roles) can call
     * this once per role and buildCommonPatternContext exactly once for the whole cycle, instead of
     * re-retrieving the same role-independent common corpus on every role.
     */
    public String buildRoleScopedContext(RoleEntity role, String query, int topK) {
        if (role == null) {
            return "";
        }
        List<RetrievedChunk> roleChunks = retrieveRelevantContext(query, topK, role.getTag());
        if (roleChunks.isEmpty()) {
            return rawRoleContextFallback(role);
        }
        StringBuilder block = new StringBuilder();
        block.append("\n\n=== ROLE ").append(role.getTag())
                .append(" CHARTER & PHILOSOPHER PATTERNS (retrieved by relevance to the current task) ===\n");
        for (RetrievedChunk c : roleChunks) {
            block.append("[").append(c.sourceRef()).append("]\n").append(c.content()).append("\n\n");
        }
        return block.toString();
    }

    /**
     * Just this role's philosopher-pattern chunks, excluding its charter - for a caller (JulesDispatchService's
     * per-task dispatch) that already sends the role's full raw charter verbatim through a different,
     * dedicated loader (RoleCapabilityLoader.loadRawCharter - deliberately NOT retrieval-scoped, since a
     * single role's own charter is small enough to send whole and losing any of it would be a real
     * regression, per that call site's own comment) and only needs the philosopher-pattern/common-pattern
     * side of this corpus, without duplicating charter content a second time via retrieval.
     */
    public String buildPhilosopherPatternContext(RoleEntity role, String query, int topK) {
        if (role == null) {
            return "";
        }
        List<RetrievedChunk> chunks = retrieveFiltered(query, topK,
                () -> repository.findVectorRowsBySourceTypeAndSourceRefStartingWith("philosopher_pattern", role.getTag()),
                null);
        if (chunks.isEmpty()) {
            return rawPhilosopherPatternFallback(role);
        }
        StringBuilder block = new StringBuilder();
        block.append("\n\n=== ROLE ").append(role.getTag())
                .append(" PHILOSOPHER PATTERNS (retrieved by relevance to the current task) ===\n");
        for (RetrievedChunk c : chunks) {
            block.append("[").append(c.sourceRef()).append("]\n").append(c.content()).append("\n\n");
        }
        return block.toString();
    }

    /** Role-independent common-patterns/parallel-dev-conflict chunks - call once per audit cycle, not per role. */
    public String buildCommonPatternContext(String query, int topK) {
        List<RetrievedChunk> commonChunks = retrieveRelevantContextBySourceTypes(query, topK,
                ROLE_INDEPENDENT_PATTERN_SOURCE_TYPES);
        if (commonChunks.isEmpty()) {
            return rawCommonPatternFallback();
        }
        StringBuilder block = new StringBuilder();
        block.append("\n\n=== COMMON ANALYTIC PROGRAMMING PATTERNS (retrieved by relevance) ===\n");
        for (RetrievedChunk c : commonChunks) {
            block.append("[").append(c.sourceRef()).append("]\n").append(c.content()).append("\n\n");
        }
        return block.toString();
    }

    private String rawRoleContextFallback(RoleEntity role) {
        if (role.getRulesPath() == null || role.getRulesPath().isBlank()) {
            return "";
        }
        try {
            Path path = Path.of(role.getRulesPath());
            if (!Files.isRegularFile(path)) {
                return "";
            }
            String raw = Files.readString(path);
            String capped = raw.length() <= RAW_FALLBACK_MAX_CHARS
                    ? raw
                    : raw.substring(0, RAW_FALLBACK_MAX_CHARS) + "\n[...truncated, RAG retrieval unavailable...]";
            return "\n\n=== ROLE " + role.getTag() + " CHARTER (raw fallback - RAG retrieval unavailable) ===\n" + capped;
        } catch (IOException e) {
            log.warn("GeminiContextService: raw fallback charter read failed for role {}: {}", role.getTag(), e.getMessage());
            return "";
        }
    }

    private Path resolvePhilosopherPatternsPath(String relativeSubpath) {
        Path liveMount = Path.of("/app/eneik-system/docs/philosopher-patterns").resolve(relativeSubpath);
        if (Files.exists(liveMount)) {
            return liveMount;
        }
        Path hostPath = Path.of("/opt/EneikProductionSys/docs/philosopher-patterns").resolve(relativeSubpath);
        if (Files.exists(hostPath)) {
            return hostPath;
        }
        return Path.of("docs/philosopher-patterns").resolve(relativeSubpath);
    }

    private String rawPhilosopherPatternFallback(RoleEntity role) {
        java.nio.file.Path dir = resolvePhilosopherPatternsPath("philosophers");
        if (!Files.isDirectory(dir)) {
            return "";
        }
        StringBuilder block = new StringBuilder();
        int remaining = RAW_FALLBACK_MAX_CHARS;
        try (var stream = Files.newDirectoryStream(dir, role.getTag() + "*.md")) {
            for (java.nio.file.Path philFile : stream) {
                if (remaining <= 0) {
                    break;
                }
                String raw = Files.readString(philFile);
                String capped = raw.length() <= remaining ? raw : raw.substring(0, remaining);
                block.append("\n\n=== ROLE ").append(role.getTag()).append(" PHILOSOPHER PATTERN (raw fallback - RAG retrieval unavailable): ")
                        .append(philFile.getFileName()).append(" ===\n").append(capped);
                remaining -= capped.length();
            }
        } catch (IOException e) {
            log.warn("GeminiContextService: raw fallback philosopher-pattern read failed for role {}: {}", role.getTag(), e.getMessage());
            return "";
        }
        return block.toString();
    }

    private String rawCommonPatternFallback() {
        try {
            Path path = resolvePhilosopherPatternsPath("00_COMMON_ANALYTIC_PROGRAMMING_PATTERNS.md");
            if (!Files.isRegularFile(path)) {
                return "";
            }
            String raw = Files.readString(path);
            String capped = raw.length() <= RAW_FALLBACK_MAX_CHARS
                    ? raw
                    : raw.substring(0, RAW_FALLBACK_MAX_CHARS) + "\n[...truncated, RAG retrieval unavailable...]";
            return "\n\n=== COMMON ANALYTIC PROGRAMMING PATTERNS (raw fallback - RAG retrieval unavailable) ===\n" + capped;
        } catch (IOException e) {
            log.warn("GeminiContextService: raw fallback common-patterns read failed: {}", e.getMessage());
            return "";
        }
    }

    /** Convenience wrapper: retrieves with the default top-k and formats a ready-to-inject prompt block. */
    /**
     * 2026-08-23. This retrieved across the ENTIRE index, so the method this factory judges by competed for
     * ranking slots with client briefs and requirement text - including those of finished test projects,
     * which outnumber the method roughly ten to one. The three contexts of section 3 are FACTORY, DELIVERY
     * and PRODUCT, and they are not merged; storing them in one table and ranking them with one cosine
     * merges them at retrieval, which is the same error one layer down. A chunk of an old brief outranking
     * a Frege pattern is not a relevance failure, it is a category error.
     *
     * The role-scoped and common-pattern builders were already restricted by source type. This one, used by
     * the operations auditor, was not - so the only reasoner without a scope was the one ruling on the
     * factory itself.
     */
    /**
     * Stratified source types for product-codebase implementers (Type 0 / L0 workers).
     * Excludes orchestrator internal logs (observer_log, claude_operator_notes, operational_failure_patterns)
     * to strictly preserve the Tarski semantic boundary (THREE-LAYER ONTO-SEPARATION) and prevent
     * meta-level token contamination from leaking into client tasks.
     */
    public static final List<String> PRODUCT_WORKER_SOURCE_TYPES = List.of(
            "philosopher_pattern", "philosopher_pattern_common", "role_charter", "engineering_charter",
            "parallel_development_conflict_prevention");

    /**
     * Epistemically-stratified context builder for product workers (Jules).
     * Strictly draws from doctrine and programming patterns without orchestrator internal operational history.
     */
    public String buildProductWorkerContextBlock(RoleEntity role, String query) {
        List<RetrievedChunk> retrieved;
        if (role != null) {
            retrieved = retrieveFiltered(query, DEFAULT_TOP_K,
                    () -> {
                        try {
                            return repository.findVectorRowsBySourceTypeIn(PRODUCT_WORKER_SOURCE_TYPES);
                        } catch (Exception ignored) {
                            return repository.findAllVectorRows();
                        }
                    },
                    c -> PRODUCT_WORKER_SOURCE_TYPES.contains(c.getSourceType())
                            && (c.getSourceRef() == null || c.getSourceRef().startsWith(role.getTag())
                                    || "philosopher_pattern_common".equals(c.getSourceType())
                                    || "engineering_charter".equals(c.getSourceType())
                                    || "parallel_development_conflict_prevention".equals(c.getSourceType())));
        } else {
            retrieved = retrieveRelevantContextBySourceTypes(query, DEFAULT_TOP_K, PRODUCT_WORKER_SOURCE_TYPES);
        }
        if (retrieved.isEmpty()) {
            return "";
        }
        StringBuilder block = new StringBuilder(
                "RELEVANT SYSTEM KNOWLEDGE (retrieved from the indexed doctrine corpus by embedding similarity, "
                        + "top " + retrieved.size() + " of the doctrine corpus - this augments, never replaces, any "
                        + "explicit evidence already provided elsewhere in this prompt):\n");
        for (RetrievedChunk chunk : retrieved) {
            block.append("- [").append(chunk.sourceRef()).append("] ").append(chunk.content().replace("\n", " ")).append('\n');
        }
        return block.toString();
    }

    public String buildContextBlock(String query) {
        List<RetrievedChunk> retrieved = retrieveRelevantContextBySourceTypes(query, DEFAULT_TOP_K, METHOD_SOURCE_TYPES);
        if (retrieved.isEmpty()) {
            return "";
        }
        StringBuilder block = new StringBuilder(
                "RELEVANT SYSTEM KNOWLEDGE (retrieved from the indexed knowledge base by embedding similarity, "
                        + "top " + retrieved.size() + " of the full corpus - this augments, never replaces, any "
                        + "explicit evidence already provided elsewhere in this prompt):\n");
        for (RetrievedChunk chunk : retrieved) {
            block.append("- [").append(chunk.sourceRef()).append("] ").append(chunk.content().replace("\n", " ")).append('\n');
        }
        return block.toString();
    }

    /**
     * Stanford Memorilla Latent Semantic Memory slot (arXiv:2610.21375 / Ryle D002 / Clark Extended Mind / Church D014):
     * Represents one of K=16 query-conditioned orthogonal semantic memory slots distilled from the standing corpus.
     */
    public record LatentMemorySlot(
            int slotIndex,
            String sourceRef,
            String distilledToken,
            double querySimilarity,
            double orthogonalScore) {
    }

    private record VectorCandidate(
            UUID id,
            String sourceRef,
            float[] vector,
            double querySimilarity) {
    }

    /**
     * Retrieves up to kSlots (default K=16) query-conditioned orthogonal latent semantic memory slots
     * across the Factory's METHOD corpus.
     */
    public List<LatentMemorySlot> retrieveLatentMemorySlots(String query, int kSlots) {
        return retrieveLatentMemorySlots(query, kSlots, METHOD_SOURCE_TYPES, null);
    }

    /**
     * Retrieves up to kSlots query-conditioned orthogonal latent semantic memory slots across the specified source types.
     *
     * Two-stage Memorilla architecture:
     * Stage 1 (Query-Agnostic Standing Memory): Uses pre-computed embedding vectors stored in ContextChunkRepository.
     * Stage 2 (Query-Dependent Orthogonal Subspace Projection): Filters candidates above the Otsu dynamic similarity
     * floor and greedily selects K slots maximizing:
     *   orthogonalScore(v_i) = lambda * cos(v_i, q) - (1 - lambda) * max_{s in S} cos(v_i, v_s)
     * while suppressing near-collinear clones (cos(v_i, v_s) > MEMORILLA_COLLINEAR_CEILING), then distills each
     * selected chunk into a high-density semantic capsule token (<= 240 chars) with mandatory sourceRef attribution.
     */
    public List<LatentMemorySlot> retrieveLatentMemorySlots(String query, int kSlots, List<String> sourceTypes) {
        return retrieveLatentMemorySlots(query, kSlots, sourceTypes, null);
    }

    private List<LatentMemorySlot> retrieveLatentMemorySlots(
            String query,
            int kSlots,
            List<String> sourceTypes,
            Predicate<ContextChunkRepository.VectorRow> additionalFilter) {
        if (kSlots <= 0 || sourceTypes == null || sourceTypes.isEmpty()) {
            return List.of();
        }
        if (!settingsService.effectiveBoolean("gemini_context_learning_enabled")) {
            log.debug("Memorilla retrieveLatentMemorySlots empty: reason=learning_disabled sourceTypes={}", sourceTypes);
            return List.of();
        }
        if (repository.count() == 0) {
            log.warn("Memorilla retrieveLatentMemorySlots empty: reason=empty_corpus sourceTypes={}", sourceTypes);
            return List.of();
        }
        float[] queryVector = mlPredictionServiceClient.embed(query);
        if (queryVector == null) {
            log.warn("Memorilla retrieveLatentMemorySlots empty: reason=embed_unavailable sourceTypes={} queryLen={}",
                    sourceTypes, query != null ? query.length() : 0);
            return List.of();
        }
        List<ContextChunkRepository.VectorRow> corpus = repository.findVectorRowsBySourceTypeIn(sourceTypes);
        if (additionalFilter != null) {
            corpus = corpus.stream().filter(additionalFilter).toList();
        }
        if (corpus.isEmpty()) {
            log.warn("Memorilla retrieveLatentMemorySlots empty: reason=empty_corpus sourceTypes={} filtered={}",
                    sourceTypes, additionalFilter != null);
            return List.of();
        }

        int queryDimension = queryVector.length;
        List<VectorCandidate> candidates = corpus.stream()
                .map(row -> Map.entry(row, parseEmbedding(row.getEmbedding())))
                .filter(entry -> entry.getValue().length == queryDimension)
                .map(entry -> new VectorCandidate(
                        entry.getKey().getId(),
                        entry.getKey().getSourceRef(),
                        entry.getValue(),
                        cosineSimilarity(queryVector, entry.getValue())))
                .sorted(Comparator.comparingDouble(VectorCandidate::querySimilarity).reversed())
                .toList();

        if (candidates.isEmpty()) {
            log.warn("Memorilla retrieveLatentMemorySlots empty: reason=empty_corpus sourceTypes={} queryDimension={}",
                    sourceTypes, queryDimension);
            return List.of();
        }

        double floor = dynamicSimilarityFloor(candidates.stream().map(VectorCandidate::querySimilarity).toList());
        List<VectorCandidate> pool = new ArrayList<>(
                candidates.stream().filter(c -> c.querySimilarity() >= floor).toList());
        if (pool.isEmpty()) {
            log.debug("Memorilla retrieveLatentMemorySlots empty: reason=below_similarity_floor sourceTypes={} floor={} candidates={}",
                    sourceTypes, floor, candidates.size());
            return List.of();
        }

        List<VectorCandidate> selected = new ArrayList<>();
        List<Double> selectedOrthogonalScores = new ArrayList<>();

        while (selected.size() < kSlots && !pool.isEmpty()) {
            int bestIdx = -1;
            double bestOrthogonalScore = Double.NEGATIVE_INFINITY;

            for (int i = 0; i < pool.size(); i++) {
                VectorCandidate candidate = pool.get(i);
                double maxRedundancy = 0.0;
                for (VectorCandidate alreadySelected : selected) {
                    double interSim = cosineSimilarity(candidate.vector(), alreadySelected.vector());
                    if (interSim > maxRedundancy) {
                        maxRedundancy = interSim;
                    }
                }
                if (!selected.isEmpty() && maxRedundancy > MEMORILLA_COLLINEAR_CEILING) {
                    continue;
                }
                double orthogonalScore = selected.isEmpty()
                        ? candidate.querySimilarity()
                        : (MEMORILLA_RELEVANCE_LAMBDA * candidate.querySimilarity()
                                - (1.0 - MEMORILLA_RELEVANCE_LAMBDA) * maxRedundancy);
                if (orthogonalScore > bestOrthogonalScore) {
                    bestOrthogonalScore = orthogonalScore;
                    bestIdx = i;
                }
            }

            if (bestIdx < 0) {
                break;
            }
            selected.add(pool.remove(bestIdx));
            selectedOrthogonalScores.add(bestOrthogonalScore);
        }

        List<UUID> selectedIds = selected.stream().map(VectorCandidate::id).toList();
        Map<UUID, ContextChunkEntity> contentById = StreamSupport
                .stream(repository.findAllById(selectedIds).spliterator(), false)
                .collect(Collectors.toMap(ContextChunkEntity::getId, chunk -> chunk, (a, b) -> a));

        List<LatentMemorySlot> slots = new ArrayList<>(selected.size());
        for (int i = 0; i < selected.size(); i++) {
            VectorCandidate sel = selected.get(i);
            ContextChunkEntity entity = contentById.get(sel.id());
            if (entity != null && entity.getContent() != null) {
                String distilled = distillLatentMemoryToken(entity.getContent(), MAX_LATENT_SLOT_CHARS);
                slots.add(new LatentMemorySlot(
                        i + 1,
                        sel.sourceRef(),
                        distilled,
                        sel.querySimilarity(),
                        selectedOrthogonalScores.get(i)));
            }
        }
        return slots;
    }

    /**
     * Deterministic semantic compression of a raw knowledge chunk into a compact Memorilla latent slot token.
     * Prioritizes headings (#), philosophical/invariant markers (*Философия:*, *Идеал:*, *Закон:*), defect
     * identifiers (D001..D016), role tags (BARCAN-TAG-), and core declarative propositions, capping at maxChars.
     */
    static String distillLatentMemoryToken(String content, int maxChars) {
        if (content == null || content.isBlank() || maxChars <= 0) {
            return "";
        }
        String[] lines = content.split("\\R+");
        List<String> prioritySegments = new ArrayList<>();
        List<String> secondarySegments = new ArrayList<>();

        for (String rawLine : lines) {
            String line = rawLine.strip().replaceAll("\\s+", " ");
            if (line.isEmpty() || line.equals("---")) {
                continue;
            }
            boolean isPriority = line.startsWith("#")
                    || line.contains("*Философия:*")
                    || line.contains("*Идеал:*")
                    || line.contains("*Закон:*")
                    || line.contains("BARCAN-TAG-")
                    || line.matches(".*\\bD0(0[1-9]|1[0-6])\\b.*")
                    || line.contains("INVARIANT")
                    || line.contains("ИНВАРИАНТ");
            if (isPriority) {
                prioritySegments.add(line);
            } else {
                secondarySegments.add(line);
            }
        }

        StringBuilder sb = new StringBuilder();
        for (String seg : prioritySegments) {
            if (sb.length() >= maxChars) {
                break;
            }
            if (!sb.isEmpty()) {
                sb.append(" | ");
            }
            sb.append(seg);
        }
        for (String seg : secondarySegments) {
            if (sb.length() >= maxChars) {
                break;
            }
            if (!sb.isEmpty()) {
                sb.append(" | ");
            }
            sb.append(seg);
        }

        String joined = sb.toString().strip();
        if (joined.length() <= maxChars) {
            return joined;
        }
        return joined.substring(0, Math.max(0, maxChars - 3)).stripTrailing() + "...";
    }

    /**
     * Builds a 16-slot Memorilla Latent Semantic Memory block for Factory orchestrator / philosopher / auditor calls.
     */
    public String buildLatentSemanticMemoryBlock(String query) {
        List<LatentMemorySlot> slots = retrieveLatentMemorySlots(query, DEFAULT_MEMORILLA_SLOTS, METHOD_SOURCE_TYPES, null);
        if (slots.isEmpty()) {
            return "";
        }
        StringBuilder block = new StringBuilder(
                "MEMORILLA LATENT SEMANTIC MEMORY (K=" + slots.size()
                        + " orthogonal query-conditioned slots from standing doctrine & mechanisms corpus):\n");
        for (LatentMemorySlot slot : slots) {
            block.append(String.format(java.util.Locale.ROOT,
                    "- [Slot #%02d | %s | sim=%.2f] %s%n",
                    slot.slotIndex(), slot.sourceRef(), slot.querySimilarity(), slot.distilledToken()));
        }
        return block.toString();
    }

    /**
     * Builds a Tarski-stratified Memorilla Latent Semantic Memory block for product workers (Jules).
     * Strictly restricts retrieval to PRODUCT_WORKER_SOURCE_TYPES (never leaks observer_log or factory_mechanisms).
     */
    public String buildProductWorkerLatentMemoryBlock(RoleEntity role, String query) {
        Predicate<ContextChunkRepository.VectorRow> roleFilter = role == null ? null : c ->
                PRODUCT_WORKER_SOURCE_TYPES.contains(c.getSourceType())
                        && (c.getSourceRef() == null || c.getSourceRef().startsWith(role.getTag())
                                || "philosopher_pattern_common".equals(c.getSourceType())
                                || "engineering_charter".equals(c.getSourceType())
                                || "parallel_development_conflict_prevention".equals(c.getSourceType()));
        List<LatentMemorySlot> slots = retrieveLatentMemorySlots(
                query, DEFAULT_MEMORILLA_SLOTS, PRODUCT_WORKER_SOURCE_TYPES, roleFilter);
        if (slots.isEmpty()) {
            return "";
        }
        StringBuilder block = new StringBuilder(
                "MEMORILLA PRODUCT DOCTRINE MEMORY (K=" + slots.size()
                        + " orthogonal query-conditioned slots, Tarski L0-stratified):\n");
        for (LatentMemorySlot slot : slots) {
            block.append(String.format(java.util.Locale.ROOT,
                    "- [Slot #%02d | %s | sim=%.2f] %s%n",
                    slot.slotIndex(), slot.sourceRef(), slot.querySimilarity(), slot.distilledToken()));
        }
        return block.toString();
    }

    /**
     * Otsu's method applied to the similarity-score distribution: finds the threshold that maximizes
     * between-class variance between "relevant" and "irrelevant" chunks for THIS query, instead of a fixed
     * cutoff that's too strict for a broad query and too loose for a narrow one. Falls back to the fixed
     * MIN_SIMILARITY_FLOOR when there isn't enough real separation to compute one (fewer than 2 distinct
     * scores). Same technique as WishlistContentSimilarityMatcher.dynamicClusterThreshold, applied to a
     * different score distribution (embedding cosine similarity vs. lexical Jaccard).
     */
    static double dynamicSimilarityFloor(List<Double> scores) {
        List<Double> sorted = scores.stream().sorted().distinct().toList();
        if (sorted.size() < 2) {
            return MIN_SIMILARITY_FLOOR;
        }
        double bestThreshold = MIN_SIMILARITY_FLOOR;
        double bestVariance = -1;
        for (int i = 0; i < sorted.size() - 1; i++) {
            double candidate = (sorted.get(i) + sorted.get(i + 1)) / 2.0;
            List<Double> below = scores.stream().filter(s -> s < candidate).toList();
            List<Double> above = scores.stream().filter(s -> s >= candidate).toList();
            if (below.isEmpty() || above.isEmpty()) {
                continue;
            }
            double meanBelow = below.stream().mapToDouble(Double::doubleValue).average().orElse(0);
            double meanAbove = above.stream().mapToDouble(Double::doubleValue).average().orElse(0);
            double weightBelow = below.size() / (double) scores.size();
            double weightAbove = above.size() / (double) scores.size();
            double betweenClassVariance = weightBelow * weightAbove * Math.pow(meanAbove - meanBelow, 2);
            if (betweenClassVariance > bestVariance) {
                bestVariance = betweenClassVariance;
                bestThreshold = candidate;
            }
        }
        return Math.min(MAX_SIMILARITY_FLOOR, Math.max(MIN_SIMILARITY_FLOOR, bestThreshold));
    }

    // 2026-08-08: delegates to EmbeddingSimilarityUtil (extracted, ML-update patch Phase 2) so
    // FlowSpineService's duplicate-content detector can reuse the same computation without depending on
    // this RAG-indexing service. Kept as a thin static wrapper, not removed, so existing callers/tests in
    // this package don't need to change.
    static double cosineSimilarity(float[] a, float[] b) {
        return EmbeddingSimilarityUtil.cosineSimilarity(a, b);
    }

    static String serializeEmbedding(float[] vector) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < vector.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(vector[i]);
        }
        return sb.toString();
    }

    static float[] parseEmbedding(String csv) {
        if (csv == null || csv.isBlank()) {
            return new float[0];
        }
        String[] parts = csv.split(",");
        float[] vector = new float[parts.length];
        for (int i = 0; i < parts.length; i++) {
            vector[i] = Float.parseFloat(parts[i]);
        }
        return vector;
    }

    /**
     * Concatenates all 12 BARCAN-TAG charters and philosopher patterns into a static text block.
     */
    public String buildStaticCorpus() {
        if (repoRoot == null || repoRoot.isBlank()) {
            return "";
        }
        Path root = Path.of(repoRoot);
        StringBuilder sb = new StringBuilder();
        sb.append("=== BARCAN SYSTEM CHARTERS & PHILOSOPHER PATTERNS STANDING CORPUS ===\n\n");

        try (DirectoryStream<Path> charters = Files.newDirectoryStream(root, "BARCAN-TAG-*.md")) {
            for (Path charterFile : charters) {
                try {
                    sb.append("--- FILE: ").append(charterFile.getFileName()).append(" ---\n");
                    sb.append(Files.readString(charterFile, StandardCharsets.UTF_8)).append("\n\n");
                } catch (Exception e) {
                    log.warn("Failed to read charter file {}: {}", charterFile, e.getMessage());
                }
            }
        } catch (IOException e) {
            log.warn("Failed to list BARCAN-TAG charter files: {}", e.getMessage());
        }

        Path philosophersDir = root.resolve("docs/philosopher-patterns/philosophers");
        if (Files.isDirectory(philosophersDir)) {
            try (DirectoryStream<Path> philosopherFiles = Files.newDirectoryStream(philosophersDir, "*.md")) {
                for (Path pFile : philosopherFiles) {
                    try {
                        sb.append("--- FILE: ").append(pFile.getFileName()).append(" ---\n");
                        sb.append(Files.readString(pFile, StandardCharsets.UTF_8)).append("\n\n");
                    } catch (Exception e) {
                        log.warn("Failed to read philosopher pattern file {}: {}", pFile, e.getMessage());
                    }
                }
            } catch (IOException e) {
                log.warn("Failed to list philosopher pattern files: {}", e.getMessage());
            }
        }

        return sb.toString();
    }
}
