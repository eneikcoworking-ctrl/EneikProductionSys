package com.eneik.production.services.compiler;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;

/**
 * Ruth Barcan Marcus Actualist Lineage Envelope (BARCAN-TAG-01_ACTUALIST-OBJECT).
 *
 * Immutable Java value object carrying the ground-truth operator intent from the root wishlist (W_root)
 * through every compiled slice (W_slice) and generated task. LLM output is structurally unable to
 * overwrite {@code rawOperatorBrief}, {@code rootWishlistId}, or an already-established {@code tocConstraintRef}.
 */
public record LineageEnvelope(
        UUID rootWishlistId,
        UUID sliceWishlistId,
        String rawOperatorBrief,
        String tocConstraintRef,
        String projectSlug,
        String briefSha256
) {
    public static final String DEFAULT_DECOMPOSITION_CONSTRAINT = "TOC-CONSTRAINT-DECOMPOSITION";
    public static final int DESCRIPTION_EXCERPT_MAX_CHARS = 4000;

    public LineageEnvelope {
        rawOperatorBrief = rawOperatorBrief == null ? "" : rawOperatorBrief.trim();
        tocConstraintRef = (tocConstraintRef == null || tocConstraintRef.isBlank())
                ? DEFAULT_DECOMPOSITION_CONSTRAINT
                : tocConstraintRef.trim();
        projectSlug = projectSlug == null ? "" : projectSlug.trim();
        briefSha256 = (briefSha256 == null || briefSha256.isBlank())
                ? sha256Hex(rawOperatorBrief)
                : briefSha256;
    }

    public static LineageEnvelope of(UUID rootWishlistId,
                                     UUID sliceWishlistId,
                                     String rawOperatorBrief,
                                     String tocConstraintRef,
                                     String projectSlug) {
        UUID effectiveRoot = rootWishlistId != null ? rootWishlistId : sliceWishlistId;
        String normalizedBrief = rawOperatorBrief == null ? "" : rawOperatorBrief.trim();
        return new LineageEnvelope(
                effectiveRoot,
                sliceWishlistId,
                normalizedBrief,
                tocConstraintRef,
                projectSlug,
                sha256Hex(normalizedBrief)
        );
    }

    /**
     * Immutability guard for {@code tocConstraintRef}:
     * Once a concrete (non-blank, non-generic-default) constraint reference is established on a wishlist
     * or its root wishlist, LLM decomposition output MUST NOT overwrite it.
     */
    public static String preserveConstraintRef(String rootConstraintRef,
                                               String existingSliceConstraintRef,
                                               String candidateFromLlm) {
        if (isConcreteConstraint(rootConstraintRef)) {
            return rootConstraintRef.trim();
        }
        if (isConcreteConstraint(existingSliceConstraintRef)) {
            return existingSliceConstraintRef.trim();
        }
        if (candidateFromLlm != null && !candidateFromLlm.isBlank()) {
            return candidateFromLlm.trim();
        }
        return DEFAULT_DECOMPOSITION_CONSTRAINT;
    }

    public static String preserveConstraintRef(String existingConstraintRef, String candidateFromLlm) {
        return preserveConstraintRef(null, existingConstraintRef, candidateFromLlm);
    }

    public static boolean isConcreteConstraint(String ref) {
        if (ref == null || ref.isBlank()) {
            return false;
        }
        String trimmed = ref.trim();
        return !DEFAULT_DECOMPOSITION_CONSTRAINT.equalsIgnoreCase(trimmed)
                && !"toc".equalsIgnoreCase(trimmed)
                && !"none".equalsIgnoreCase(trimmed)
                && !"unknown".equalsIgnoreCase(trimmed);
    }

    public String formatForTaskDescription() {
        StringBuilder sb = new StringBuilder();
        sb.append("Lineage Envelope (Barcan Marcus Actualist Grounding - Immutable):\n");
        sb.append("- rootWishlistId: ").append(rootWishlistId != null ? rootWishlistId : "unknown").append("\n");
        sb.append("- tocConstraintRef: ").append(tocConstraintRef).append("\n");
        sb.append("- briefSha256: ").append(briefSha256).append("\n");
        if (!rawOperatorBrief.isBlank()) {
            String excerpt = rawOperatorBrief.length() <= DESCRIPTION_EXCERPT_MAX_CHARS
                    ? rawOperatorBrief
                    : rawOperatorBrief.substring(0, DESCRIPTION_EXCERPT_MAX_CHARS - 3) + "...";
            sb.append("- rawOperatorBrief (verbatim, any language):\n").append(excerpt).append("\n");
        }
        return sb.toString();
    }

    public static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((input == null ? "" : input).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            return "unavailable";
        }
    }
}
