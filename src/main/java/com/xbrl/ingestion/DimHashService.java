package com.xbrl.ingestion;

import com.xbrl.model.FactDimension;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;

/**
 * Computes the dim_hash for a fact's dimension set.
 * <p>
 * PURPOSE:
 * A fact's natural key is:
 * (concept, entity, period_start, period_end, unit, dim_hash)
 * The dimension set is variable length (0 to N pairs) — it cannot
 * sit directly in a database UNIQUE constraint as a set.
 * dim_hash collapses it into one fixed-width, comparable value.
 * <p>
 * ALGORITHM: SHA-256 of the canonicalized dimension string
 * <p>
 * CANONICALIZATION (critical for correctness):
 * The same dimension set must always produce the same hash
 * regardless of the order they appear in the source XBRL.
 * We sort dimension→member pairs alphabetically by dimension
 * before hashing. Without this, two facts with dimensions in
 * different order would get different hashes — treating them
 * as different facts when they're actually the same.
 * <p>
 * Example:
 * {GeographyAxis:US, ProductAxis:FamilyOfApps}
 * {ProductAxis:FamilyOfApps, GeographyAxis:US}
 * Both → sorted → "GeographyAxis:US|ProductAxis:FamilyOfApps"
 * Both → same SHA-256 hash ✓
 * <p>
 * SENTINEL for no-dimension facts:
 * A fact with zero dimensions still needs a dim_hash value
 * for the natural key constraint (NULL would break UNIQUE).
 * We use SHA-256("") — hash of empty string — as the sentinel.
 * Zero rows in FACT_DIMENSION always corresponds to this sentinel.
 * <p>
 * COLLISION RISK:
 * SHA-256 has 2^256 possible values. Collision probability across
 * even billions of dimension sets is negligible in practice.
 */
@Service
public class DimHashService {

    /**
     * SHA-256 of empty string — sentinel for no-dimension facts.
     * Pre-computed constant: never recompute at runtime.
     * Every no-dimension fact gets this exact value in dim_hash.
     * <p>
     * Why not NULL: databases treat NULLs as non-comparable,
     * breaking the UNIQUE constraint on the natural key.
     * A fixed constant makes "no dimensions" an explicit,
     * comparable, meaningful state — not an unknown.
     */
    public static final String EMPTY_DIM_HASH =
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

    /**
     * Computes dim_hash for a list of dimension-member pairs.
     *
     * @param dimensions zero to N FactDimension objects
     * @return EMPTY_DIM_HASH if empty, SHA-256 of canonical string otherwise
     */
    public String compute(List<FactDimension> dimensions) {
        if (dimensions == null || dimensions.isEmpty()) {
            return EMPTY_DIM_HASH;
        }

        // Step 1: Sort by dimension name — canonical ordering
        // Critical: ensures same set in different order
        // always produces the same hash
        String canonical = dimensions.stream()
                .sorted(Comparator.comparing(FactDimension::getDimension))
                .map(d -> d.getDimension() + ":" + d.getMember())
                .reduce("", (a, b) -> a.isEmpty() ? b : a + "|" + b);

        // Step 2: SHA-256 of the canonical string
        return sha256(canonical);
    }

    /**
     * Returns true if hash represents the empty/no-dimension sentinel.
     * Used to distinguish consolidated facts from dimensional facts
     * without needing to join FACT_DIMENSION table.
     */
    public boolean isConsolidated(String dimHash) {
        return EMPTY_DIM_HASH.equals(dimHash);
    }

    private String sha256(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(
                    input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 is guaranteed available in all JVMs
            throw new RuntimeException("SHA-256 not available", e);
        }
    }
}
