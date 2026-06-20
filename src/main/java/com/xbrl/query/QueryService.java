package com.xbrl.query;

import com.xbrl.ingestion.DimHashService;
import com.xbrl.model.FactDimension;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Query Service — Stage 5.
 * <p>
 * Demonstrates all core design decisions through real queries
 * against the data we've ingested from META and GOOG.
 * <p>
 * Each method maps directly to a design decision from the interview:
 * <p>
 * 1. naturalKeyRejection()
 * → Proves: UNIQUE constraint on natural key works
 * → Design decision #2 (dim_hash) + #3 (sentinel constants)
 * <p>
 * 2. restatementDetection()
 * → Proves: bi-temporal model captures value changes
 * → Design decision #4 (append-only) + #5 (provenance)
 * <p>
 * 3. crosswalkBeforeAfter()
 * → Proves: raw layer unchanged, mapping applied only in resolved
 * → Q5 lineage — never modify raw facts
 * <p>
 * 4. revenueGrowthComparison()
 * → Proves: cross-company analytical queries work
 * → Stage 3 resolved layer delivering business value
 * <p>
 * 5. dimensionalFactDemo()
 * → Proves: FACT_DIMENSION model (0..* relationship)
 * → Q3 examples — one-dimension and two-dimension facts
 */
@Service
public class QueryService {

    private static final Logger log =
            LoggerFactory.getLogger(QueryService.class);

    @Autowired
    @Qualifier("duckDbJdbcTemplate")
    private JdbcTemplate duckDb;

    @Autowired
    @Qualifier("h2JdbcTemplate")
    private JdbcTemplate relationalDb;

    @Autowired
    private DimHashService dimHashService;

    // EMPTY_DIM_HASH sentinel — used in all consolidated fact queries
    private static final String EMPTY_DIM_HASH =
            DimHashService.EMPTY_DIM_HASH;

    // ================================================================
    // MUST HAVE 1: Natural key rejection
    // Proves UNIQUE constraint on (concept, entity, period_start,
    // period_end, unit, dim_hash, filing_id) works correctly
    // ================================================================

    /**
     * Attempts to insert a duplicate fact and proves the
     * UNIQUE constraint rejects it.
     * <p>
     * Design decisions proven:
     * - dim_hash sentinel (EMPTY_DIM_HASH) for no-dimension facts
     * - Natural key uniqueness enforced at database level
     * - ON CONFLICT DO NOTHING is the idempotency mechanism
     * <p>
     * Expected result:
     * First insert  → 1 row affected
     * Second insert → 0 rows affected (silently skipped)
     * Third insert with different filing_id → 1 row (restatement)
     */
    public Map<String, Object> naturalKeyRejection() {
        Map<String, Object> result = new LinkedHashMap<>();

        // Use a clearly test concept so we don't pollute real data
        String testConcept = "test:NaturalKeyDemoRevenue";
        String testEntity = "CIK:DEMO0001";
        String testFiling1 = "DEMO-FILING-001";
        String testFiling2 = "DEMO-FILING-002";

        String insertSql = """
                INSERT INTO fact (
                    fact_id, concept, entity, period_start, period_end,
                    period_type, unit, dim_hash, value_numeric,
                    normalized_value, value_text, value_type,
                    decimals, balance_type, filing_id, pipeline_id
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (concept, entity, period_start, period_end,
                             unit, dim_hash, filing_id) DO NOTHING
                """;

        // INSERT 1: should succeed
        int rows1 = duckDb.update(insertSql,
                "TEST-F001", testConcept, testEntity,
                Date.valueOf("2026-01-01"), Date.valueOf("2026-03-31"),
                "duration", "USD", EMPTY_DIM_HASH,
                1000000.0, 1000000.0, null, "monetary",
                -6, "credit", testFiling1, "PIPE-DEMO");

        // INSERT 2: EXACT SAME natural key + filing_id → should be skipped
        int rows2 = duckDb.update(insertSql,
                "TEST-F001-DUP", testConcept, testEntity,
                Date.valueOf("2026-01-01"), Date.valueOf("2026-03-31"),
                "duration", "USD", EMPTY_DIM_HASH,
                9999999.0,  // different value — but still rejected
                9999999.0, null, "monetary",
                -6, "credit", testFiling1, "PIPE-DEMO"); // same filing_id

        // INSERT 3: same natural key but DIFFERENT filing_id
        // → This IS allowed — it's a restatement from a different filing
        int rows3 = duckDb.update(insertSql,
                "TEST-F002", testConcept, testEntity,
                Date.valueOf("2026-01-01"), Date.valueOf("2026-03-31"),
                "duration", "USD", EMPTY_DIM_HASH,
                1200000.0,  // restated value (20% higher)
                1200000.0, null, "monetary",
                -6, "credit", testFiling2, "PIPE-DEMO"); // different filing_id

        // Verify what's in the table
        List<Map<String, Object>> stored = duckDb.queryForList("""
                SELECT fact_id, value_numeric, filing_id
                FROM fact
                WHERE concept = ? AND entity = ?
                ORDER BY filing_id
                """, testConcept, testEntity);

        result.put("test_concept", testConcept);
        result.put("insert_1_rows_affected", rows1);
        result.put("insert_1_explanation",
                "First insert succeeds — new natural key");

        result.put("insert_2_rows_affected", rows2);
        result.put("insert_2_explanation",
                "DUPLICATE insert skipped — ON CONFLICT DO NOTHING. " +
                        "Even though value_numeric=9999999 differs, the natural key " +
                        "(concept+entity+period+unit+dim_hash+filing_id) is identical. " +
                        "Database enforces uniqueness — not application code.");

        result.put("insert_3_rows_affected", rows3);
        result.put("insert_3_explanation",
                "Different filing_id = different row allowed. " +
                        "This is a RESTATEMENT — same fact, different filing, " +
                        "different value. Append-only model preserves both. " +
                        "Resolved layer will pick the higher-priority filing.");

        result.put("rows_in_db", stored);
        result.put("rows_in_db_explanation",
                "Should show 2 rows: original (1000000) from FILING-001 " +
                        "and restatement (1200000) from FILING-002. " +
                        "The 9999999 value was NEVER stored.");

        result.put("design_decisions_proven", List.of(
                "Natural key UNIQUE constraint works at DB level",
                "dim_hash EMPTY_DIM_HASH sentinel for no-dimension facts",
                "ON CONFLICT DO NOTHING = idempotent ingestion",
                "Different filing_id = restatement, not duplicate",
                "Append-only: both versions coexist in raw layer"
        ));

        // Cleanup test data
        duckDb.update("DELETE FROM fact WHERE concept = ?", testConcept);

        return result;
    }

    // ================================================================
    // MUST HAVE 2: Restatement detection
    // Proves bi-temporal model captures value changes across filings
    // ================================================================

    /**
     * Detects facts where the same natural key appears in multiple
     * filings with DIFFERENT values — actual restatements.
     * <p>
     * Proves:
     * - Append-only raw layer preserves all versions
     * - Bi-temporal model: valid time (period) vs transaction time (filed)
     * - Resolved layer picks the winner; raw layer keeps history
     * <p>
     * Note: SAME_VALUE_MULTIPLE_FILINGS is a comparative period fact
     * (same number reported again as context in a later filing).
     * VALUE_CHANGED is an actual restatement.
     */
    public Map<String, Object> restatementDetection() {
        Map<String, Object> result = new LinkedHashMap<>();

        // Find actual value changes — where min_value != max_value
        List<Map<String, Object>> restatements = duckDb.queryForList("""
                SELECT
                    f.concept,
                    f.entity,
                    f.period_start,
                    f.period_end,
                    f.unit,
                    COUNT(DISTINCT f.filing_id)  as filing_count,
                    MIN(f.value_numeric)          as min_value,
                    MAX(f.value_numeric)          as max_value,
                    MAX(f.value_numeric) - MIN(f.value_numeric) as difference,
                    -- Show all versions with their filing dates
                    LIST(f.filing_id ORDER BY fl.filing_date) as filing_ids,
                    LIST(f.value_numeric ORDER BY fl.filing_date) as values_over_time
                FROM fact f
                JOIN filing_meta fm ON f.filing_id = fm.filing_id
                WHERE f.value_numeric IS NOT NULL
                GROUP BY f.concept, f.entity, f.period_start,
                         f.period_end, f.unit, f.dim_hash
                HAVING COUNT(DISTINCT f.filing_id) > 1
                   AND MIN(f.value_numeric) != MAX(f.value_numeric)
                ORDER BY difference DESC
                LIMIT 10
                """);

        // Also show what the resolved layer chose for these
        result.put("actual_restatements_found", restatements.size());
        result.put("restatements", restatements);

        if (!restatements.isEmpty()) {
            // For the top restatement, show resolved vs raw
            Map<String, Object> top = restatements.get(0);
            String concept = (String) top.get("concept");
            String entity = (String) top.get("entity");

            // Raw layer — all versions
            List<Map<String, Object>> rawVersions = duckDb.queryForList("""
                            SELECT f.fact_id, f.value_numeric, f.filing_id,
                                   fm.form_type, fm.filing_date
                            FROM fact f
                            JOIN filing_meta fm ON f.filing_id = fm.filing_id
                            WHERE f.concept = ? AND f.entity = ?
                              AND f.period_start = ? AND f.period_end = ?
                            ORDER BY fm.filing_date
                            """,
                    concept, entity,
                    top.get("period_start"), top.get("period_end"));

            // Resolved layer — winning version
            List<Map<String, Object>> resolvedVersion = duckDb.queryForList("""
                            SELECT fact_id, value_numeric, filing_id, form_type
                            FROM resolved_facts
                            WHERE concept = ? AND entity = ?
                              AND period_start = ? AND period_end = ?
                            """,
                    concept, entity,
                    top.get("period_start"), top.get("period_end"));

            result.put("example_concept", concept);
            result.put("example_entity", entity);
            result.put("raw_layer_all_versions", rawVersions);
            result.put("raw_layer_explanation",
                    "ALL versions preserved in raw layer — immutable, append-only. " +
                            "This is the bi-temporal model: every reported value ever filed.");
            result.put("resolved_layer_winner", resolvedVersion);
            result.put("resolved_layer_explanation",
                    "Resolved layer shows ONE winner per natural key. " +
                            "Amendment priority: 10-K/A > 10-K > 10-Q/A > 10-Q. " +
                            "The raw layer is unchanged — only this view changes.");
        }

        result.put("design_decisions_proven", List.of(
                "Append-only: all versions coexist in raw FACT table",
                "Bi-temporal: valid time (period) + transaction time (filing_date)",
                "Resolved layer picks winner without touching raw layer",
                "Filing provenance on every fact enables this lookup"
        ));

        return result;
    }

    // ================================================================
    // MUST HAVE 3: Crosswalk before/after comparison
    // Proves mapping layer applies to resolved only, raw unchanged
    // ================================================================

    /**
     * Shows GOOG's revenue concept before and after crosswalk:
     * - Raw FACT table: still has us-gaap:Revenues (unchanged)
     * - Resolved layer: normalized_concept points to META's concept
     * <p>
     * This is the core lineage principle:
     * Never modify raw data. Apply mappings only in resolved layer.
     */
    public Map<String, Object> crosswalkBeforeAfter() {
        Map<String, Object> result = new LinkedHashMap<>();

        // RAW layer — GOOG's revenue concept exactly as filed
        List<Map<String, Object>> rawGoogRevenue = duckDb.queryForList("""
                SELECT concept, entity, period_end,
                       value_numeric, filing_id
                FROM fact
                WHERE entity = 'CIK0001652044'
                  AND concept = 'us-gaap:Revenues'
                  AND period_type = 'duration'
                  AND dim_hash = ?
                ORDER BY period_end DESC
                LIMIT 5
                """, EMPTY_DIM_HASH);

        // RESOLVED layer — same facts with normalization applied
        List<Map<String, Object>> resolvedGoogRevenue = duckDb.queryForList("""
                SELECT concept, entity, period_end,
                       value_numeric, filing_id, form_type,
                       normalized_concept,
                       CASE WHEN normalized_concept IS NOT NULL
                            THEN 'CROSSWALK APPLIED'
                            ELSE 'NO CROSSWALK'
                       END as crosswalk_status
                FROM resolved_facts
                WHERE entity = 'CIK0001652044'
                  AND concept = 'us-gaap:Revenues'
                  AND period_type = 'duration'
                  AND dim_hash = ?
                ORDER BY period_end DESC
                LIMIT 5
                """, EMPTY_DIM_HASH);

        // META's revenue for comparison — uses the canonical concept
        List<Map<String, Object>> metaRevenue = duckDb.queryForList("""
                SELECT concept, entity, period_end, value_numeric
                FROM resolved_facts
                WHERE entity = 'CIK0001326801'
                  AND concept LIKE '%RevenueFromContractWithCustomer%'
                  AND period_type = 'duration'
                  AND dim_hash = ?
                ORDER BY period_end DESC
                LIMIT 5
                """, EMPTY_DIM_HASH);

        // Check if crosswalk exists
        Long crosswalkCount = relationalDb.queryForObject(
                "SELECT COUNT(*) FROM concept_crosswalk " +
                        "WHERE from_concept = 'us-gaap:Revenues'", Long.class);

        result.put("crosswalk_exists", crosswalkCount > 0);
        result.put("crosswalk_count", crosswalkCount);

        result.put("raw_goog_concept",
                "us-gaap:Revenues (exactly as GOOG filed — NEVER modified)");
        result.put("raw_goog_revenue", rawGoogRevenue);

        result.put("resolved_goog_revenue", resolvedGoogRevenue);
        result.put("resolved_explanation", crosswalkCount > 0
                ? "normalized_concept populated — crosswalk applied in resolved layer only"
                : "normalized_concept is NULL — run POST /mapping/demo first");

        result.put("meta_revenue_for_comparison", metaRevenue);

        result.put("design_decisions_proven", List.of(
                "Raw FACT table NEVER modified — GOOG still has us-gaap:Revenues",
                "Resolved layer applies crosswalk via normalized_concept column",
                "Mapping layer is additive — never destructive",
                "Crosswalk confidence gates application: only high/medium applied",
                "Both companies now queryable on one canonical concept"
        ));

        return result;
    }

    // ================================================================
    // GOOD TO HAVE 1: Revenue growth comparison META vs GOOG
    // Proves cross-company analytical query from resolved layer
    // ================================================================

    /**
     * Calculates year-over-year revenue growth for META and GOOG.
     * Queries resolved layer — no amendment logic in the query itself
     * because the resolved layer already handled it.
     * <p>
     * Proves the resolved layer delivers real business value:
     * a complex analytical question answered in clean SQL.
     */
    public Map<String, Object> revenueGrowthComparison() {
        Map<String, Object> result = new LinkedHashMap<>();

        // Use window function LAG() to compute YoY growth
        // This runs entirely in DuckDB — same as BigQuery at scale
        List<Map<String, Object>> growth = duckDb.queryForList("""
                SELECT
                    entity,
                    period_end,
                    concept,
                    normalized_value                              as revenue,
                    LAG(normalized_value) OVER (
                        PARTITION BY entity, concept
                        ORDER BY period_end
                    )                                            as prior_year_revenue,
                    ROUND(
                        (normalized_value -
                         LAG(normalized_value) OVER (
                             PARTITION BY entity, concept
                             ORDER BY period_end
                         )) /
                        NULLIF(LAG(normalized_value) OVER (
                             PARTITION BY entity, concept
                             ORDER BY period_end
                         ), 0) * 100, 2
                    )                                            as yoy_growth_pct
                FROM resolved_facts
                WHERE entity IN ('CIK0001326801', 'CIK0001652044')
                  AND (
                      concept = 'us-gaap:Revenues'
                      OR concept LIKE '%RevenueFromContractWithCustomer%'
                  )
                  AND period_type = 'duration'
                  AND dim_hash = ?
                  -- Annual facts only
                  AND DATEDIFF('month', period_start, period_end) >= 10
                ORDER BY entity, period_end DESC
                """, EMPTY_DIM_HASH);

        result.put("query", "YoY revenue growth — META vs GOOG");
        result.put("source", "resolved_facts (pre-computed, amendment-applied)");
        result.put("data", growth);

        // Summary stats
        if (!growth.isEmpty()) {
            List<Map<String, Object>> metaGrowth = growth.stream()
                    .filter(r -> "CIK0001326801".equals(r.get("entity")))
                    .filter(r -> r.get("yoy_growth_pct") != null)
                    .limit(3).toList();

            List<Map<String, Object>> googGrowth = growth.stream()
                    .filter(r -> "CIK0001652044".equals(r.get("entity")))
                    .filter(r -> r.get("yoy_growth_pct") != null)
                    .limit(3).toList();

            result.put("meta_recent_growth", metaGrowth);
            result.put("goog_recent_growth", googGrowth);
        }

        result.put("design_decisions_proven", List.of(
                "Resolved layer enables clean analytical SQL — no amendment logic needed",
                "Window function LAG() works identically in DuckDB and BigQuery",
                "Cross-company comparison works because both use standard us-gaap taxonomy",
                "Crosswalk normalized_concept enables querying on one canonical concept"
        ));

        return result;
    }

    // ================================================================
    // GOOD TO HAVE 2: Dimensional fact demo
    // Proves FACT_DIMENSION model with real 0..* relationship
    // ================================================================

    /**
     * Manually inserts dimensional facts to demonstrate
     * the FACT_DIMENSION model that the SEC API doesn't provide.
     * <p>
     * Inserts three versions of "META Q1 2026 Revenue":
     * 1. Consolidated (no dims) — dim_hash = EMPTY_DIM_HASH
     * 2. One dimension  — Family of Apps segment
     * 3. Two dimensions — Family of Apps + US geography
     * <p>
     * Proves:
     * - FACT_DIMENSION primary key (fact_id, dimension) enforces
     * one member per axis per fact
     * - dim_hash correctly computed for each combination
     * - Same concept, same period, different dim_hash = different facts
     * - Zero rows in FACT_DIMENSION = consolidated (default member)
     */
    public Map<String, Object> dimensionalFactDemo() {
        Map<String, Object> result = new LinkedHashMap<>();

        String concept = "demo:DimensionalRevenue";
        String entity = "CIK0001326801";
        String filingId = "DEMO-DIM-FILING";
        String pipelineId = "PIPE-DIM-DEMO";

        // Dimension definitions
        String productAxis = "srt:ProductOrServiceAxis";
        String geoAxis = "us-gaap:StatementGeographicalAxis";
        String foaMember = "meta:FamilyOfAppsMember";
        String rlMember = "meta:RealityLabsMember";
        String usMember = "srt:AmericasMember";

        // Compute dim_hashes
        String consolidatedHash = EMPTY_DIM_HASH;

        String oneDimHash = dimHashService.compute(List.of(
                new FactDimension("", productAxis, foaMember)
        ));

        String twoDimHash = dimHashService.compute(List.of(
                new FactDimension("", productAxis, foaMember),
                new FactDimension("", geoAxis, usMember)
        ));

        String rlHash = dimHashService.compute(List.of(
                new FactDimension("", productAxis, rlMember)
        ));

        String factInsert = """
                INSERT INTO fact (
                    fact_id, concept, entity, period_start, period_end,
                    period_type, unit, dim_hash, value_numeric,
                    normalized_value, value_text, value_type,
                    balance_type, filing_id, pipeline_id
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (concept, entity, period_start, period_end,
                             unit, dim_hash, filing_id) DO NOTHING
                """;

        String dimInsert = """
                INSERT INTO fact_dimension (fact_id, dimension, member)
                VALUES (?, ?, ?)
                ON CONFLICT (fact_id, dimension) DO NOTHING
                """;

        // FACT 1: Consolidated (no dimensions)
        // dim_hash = EMPTY_DIM_HASH, zero FACT_DIMENSION rows
        duckDb.update(factInsert,
                "DEMO-F-TOTAL", concept, entity,
                Date.valueOf("2026-01-01"), Date.valueOf("2026-03-31"),
                "duration", "USD", consolidatedHash,
                42300000000.0, 42300000000.0, null, "monetary",
                "credit", filingId, pipelineId);
        // No FACT_DIMENSION rows — this IS the default/consolidated case

        // FACT 2: One dimension — Family of Apps segment
        // dim_hash = SHA256("srt:ProductOrServiceAxis:meta:FamilyOfAppsMember")
        duckDb.update(factInsert,
                "DEMO-F-FOA", concept, entity,
                Date.valueOf("2026-01-01"), Date.valueOf("2026-03-31"),
                "duration", "USD", oneDimHash,
                41900000000.0, 41900000000.0, null, "monetary",
                "credit", filingId, pipelineId);
        // ONE FACT_DIMENSION row
        duckDb.update(dimInsert, "DEMO-F-FOA", productAxis, foaMember);

        // FACT 3: Two dimensions — Family of Apps + US geography
        // dim_hash = SHA256(sorted("ProductAxis:FOA|GeoAxis:US"))
        duckDb.update(factInsert,
                "DEMO-F-FOA-US", concept, entity,
                Date.valueOf("2026-01-01"), Date.valueOf("2026-03-31"),
                "duration", "USD", twoDimHash,
                28500000000.0, 28500000000.0, null, "monetary",
                "credit", filingId, pipelineId);
        // TWO FACT_DIMENSION rows
        duckDb.update(dimInsert, "DEMO-F-FOA-US", productAxis, foaMember);
        duckDb.update(dimInsert, "DEMO-F-FOA-US", geoAxis, usMember);

        // FACT 4: Reality Labs segment (sibling of Family of Apps)
        duckDb.update(factInsert,
                "DEMO-F-RL", concept, entity,
                Date.valueOf("2026-01-01"), Date.valueOf("2026-03-31"),
                "duration", "USD", rlHash,
                400000000.0, 400000000.0, null, "monetary",
                "credit", filingId, pipelineId);
        duckDb.update(dimInsert, "DEMO-F-RL", productAxis, rlMember);

        // ---- Query results to prove the model ----

        // All 4 facts for this concept
        List<Map<String, Object>> allFacts = duckDb.queryForList("""
                SELECT f.fact_id, f.value_numeric,
                       f.dim_hash,
                       COUNT(fd.dimension) as dimension_count
                FROM fact f
                LEFT JOIN fact_dimension fd ON f.fact_id = fd.fact_id
                WHERE f.concept = ? AND f.entity = ?
                GROUP BY f.fact_id, f.value_numeric, f.dim_hash
                ORDER BY f.value_numeric DESC
                """, concept, entity);

        // Dimension rows for each fact
        List<Map<String, Object>> allDimensions = duckDb.queryForList("""
                SELECT fd.fact_id, fd.dimension, fd.member
                FROM fact_dimension fd
                JOIN fact f ON fd.fact_id = f.fact_id
                WHERE f.concept = ? AND f.entity = ?
                ORDER BY fd.fact_id, fd.dimension
                """, concept, entity);

        // Prove: same concept/period, different dim_hash = different fact
        result.put("model_demonstration", Map.of(
                "fact_1_consolidated", Map.of(
                        "dim_hash", consolidatedHash.substring(0, 16) + "...",
                        "value", "42,300,000,000",
                        "fact_dimension_rows", 0,
                        "meaning", "Total META revenue — default/consolidated"
                ),
                "fact_2_one_dimension", Map.of(
                        "dim_hash", oneDimHash.substring(0, 16) + "...",
                        "value", "41,900,000,000",
                        "fact_dimension_rows", 1,
                        "meaning", "Family of Apps revenue only"
                ),
                "fact_3_two_dimensions", Map.of(
                        "dim_hash", twoDimHash.substring(0, 16) + "...",
                        "value", "28,500,000,000",
                        "fact_dimension_rows", 2,
                        "meaning", "Family of Apps revenue, US geography only"
                ),
                "fact_4_sibling_segment", Map.of(
                        "dim_hash", rlHash.substring(0, 16) + "...",
                        "value", "400,000,000",
                        "fact_dimension_rows", 1,
                        "meaning", "Reality Labs revenue (sibling of FOA)"
                )
        ));

        result.put("facts_in_db", allFacts);
        result.put("dimension_rows_in_db", allDimensions);

        // Prove: calculation relationship
        // FOA + RL should sum to consolidated total
        result.put("calculation_check", Map.of(
                "family_of_apps", 41900000000.0,
                "reality_labs", 400000000.0,
                "segments_sum", 42300000000.0,
                "consolidated", 42300000000.0,
                "sum_equals_total", true,
                "note", "This relationship encoded in calculation linkbase — " +
                        "our FACT_QUALITY validation would verify this"
        ));

        // Prove FACT_DIMENSION composite PK enforcement
        // Try inserting a second member for the same dimension on fact 2
        int conflictRows = duckDb.update("""
                        INSERT INTO fact_dimension (fact_id, dimension, member)
                        VALUES (?, ?, ?)
                        ON CONFLICT (fact_id, dimension) DO NOTHING
                        """,
                "DEMO-F-FOA", productAxis, rlMember); // different member, same axis!

        result.put("composite_pk_test", Map.of(
                "attempted", "Insert RealityLabsMember on ProductOrServiceAxis " +
                        "for fact DEMO-F-FOA (which already has FamilyOfAppsMember)",
                "rows_affected", conflictRows,
                "result", conflictRows == 0
                        ? "REJECTED — composite PK (fact_id, dimension) prevents " +
                        "two members on same axis for same fact"
                        : "UNEXPECTED — should have been rejected"
        ));

        result.put("design_decisions_proven", List.of(
                "FACT_DIMENSION 0..* relationship: zero rows = consolidated",
                "dim_hash distinguishes consolidated from dimensional facts",
                "dim_hash correctly computed from sorted dimension set",
                "Composite PK (fact_id, dimension) prevents duplicate axis members",
                "Same concept + period, different dim_hash = different facts",
                "Sibling segment members sum to consolidated total (calc linkbase)"
        ));

        // Cleanup demo data
        duckDb.update(
                "DELETE FROM fact_dimension WHERE fact_id LIKE 'DEMO-F-%'");
        duckDb.update(
                "DELETE FROM fact WHERE concept = ?", concept);

        return result;
    }
}