package com.xbrl.controller;

import com.xbrl.resolved.ResolvedLayerRefreshJob;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * REST endpoints for the resolved layer.
 * <p>
 * POST /resolved/refresh/full         — full recompute from raw
 * POST /resolved/refresh/{pipelineId} — incremental refresh
 * GET  /resolved/revenue/{cik}        — time series revenue query
 * GET  /resolved/compare/revenue      — META vs GOOG comparison
 * GET  /resolved/amendments           — show restatement detections
 */
@RestController
@RequestMapping("/resolved")
public class ResolvedController {

    @Autowired
    private ResolvedLayerRefreshJob refreshJob;

    @Autowired
    @Qualifier("duckDbJdbcTemplate")
    private JdbcTemplate duckDb;

    @Autowired
    @Qualifier("h2JdbcTemplate")
    private JdbcTemplate relationalDb;

    /**
     * Trigger FULL resolved layer refresh.
     * POST /resolved/refresh/full
     * <p>
     * Use after initial ingestion or after bulk crosswalk changes.
     * Recomputes ALL resolved facts from raw FACT table.
     */
    @PostMapping("/refresh/full")
    public Map<String, Object> fullRefresh() {
        Map<String, Object> result = new LinkedHashMap<>();
        long start = System.currentTimeMillis();

        try {
            refreshJob.fullRefresh();

            Long resolvedCount = duckDb.queryForObject(
                    "SELECT COUNT(*) FROM resolved_facts", Long.class);

            result.put("status", "completed");
            result.put("resolved_fact_count", resolvedCount);
            result.put("elapsed_ms", System.currentTimeMillis() - start);

            // Show amendment priority in action —
            // facts where the resolved filing differs from
            // the original (i.e., an amendment won)
            result.put("note",
                    "resolved_facts now contains best-known value " +
                            "per natural key with amendment priority applied");

        } catch (Exception e) {
            result.put("status", "error");
            result.put("error", e.getMessage());
        }
        return result;
    }

    /**
     * Trigger INCREMENTAL refresh for a specific pipeline run.
     * POST /resolved/refresh/{pipelineId}
     * <p>
     * Only recomputes natural keys touched by that pipeline run.
     * Much faster than full refresh for routine ingestion.
     */
    @PostMapping("/refresh/{pipelineId}")
    public Map<String, Object> incrementalRefresh(
            @PathVariable String pipelineId) {
        Map<String, Object> result = new LinkedHashMap<>();
        long start = System.currentTimeMillis();

        try {
            refreshJob.incrementalRefresh(pipelineId);

            Long resolvedCount = duckDb.queryForObject(
                    "SELECT COUNT(*) FROM resolved_facts", Long.class);

            result.put("status", "completed");
            result.put("pipeline_id", pipelineId);
            result.put("resolved_fact_count", resolvedCount);
            result.put("elapsed_ms", System.currentTimeMillis() - start);

        } catch (Exception e) {
            result.put("status", "error");
            result.put("error", e.getMessage());
        }
        return result;
    }

    /**
     * Revenue time series for one company.
     * GET /resolved/revenue/{cik}
     * <p>
     * Demonstrates:
     * - Querying RESOLVED layer (not raw FACT)
     * - Annual duration facts only (period covers ~12 months)
     * - Ordered by period end date
     * <p>
     * This is the canonical "time series" query pattern —
     * one of the most common analytical queries on this system.
     * <p>
     * Example: GET /resolved/revenue/CIK0001326801
     */
    @GetMapping("/revenue/{cik}")
    public Map<String, Object> revenueSeries(
            @PathVariable String cik) {
        Map<String, Object> result = new LinkedHashMap<>();

        // Query resolved layer — not raw FACT
        // This gives us the best-known value per period
        // with amendments already applied
        List<Map<String, Object>> revenue = duckDb.queryForList("""
                        SELECT
                            concept,
                            entity,
                            period_start,
                            period_end,
                            normalized_value,
                            unit,
                            form_type,
                            filing_id,
                            -- Show if crosswalk remapping was applied
                            COALESCE(normalized_concept, concept) as effective_concept
                        FROM resolved_facts
                        WHERE entity = ?
                          AND concept LIKE '%Revenue%'
                          AND dim_hash = ?
                          AND period_type = 'duration'
                          -- Annual facts: period spans roughly 12 months
                          AND DATEDIFF('month', period_start, period_end) >= 10
                        ORDER BY period_end DESC
                        LIMIT 20
                        """,
                cik,
                // EMPTY_DIM_HASH — consolidated/total facts only
                "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        );

        result.put("entity", cik);
        result.put("query", "annual revenue from resolved layer");
        result.put("count", revenue.size());
        result.put("data", revenue);
        return result;
    }

    /**
     * Cross-company revenue comparison.
     * GET /resolved/compare/revenue
     * <p>
     * Demonstrates:
     * - Cross-company query (META vs GOOG)
     * - Same concept across different entities
     * - Resolved layer makes this trivial — no amendment
     * logic needed in the query itself
     * <p>
     * This is only possible because both companies use the
     * SAME standard concept (us-gaap:Revenues) — proving
     * why standard taxonomies matter for comparability.
     */
    @GetMapping("/compare/revenue")
    public Map<String, Object> compareRevenue() {
        Map<String, Object> result = new LinkedHashMap<>();

        List<Map<String, Object>> comparison = duckDb.queryForList("""
                        SELECT
                            entity,
                            period_end,
                            concept,
                            normalized_value,
                            unit,
                            form_type
                        FROM resolved_facts
                        WHERE entity IN ('CIK0001326801', 'CIK0001652044')
                          AND concept LIKE '%Revenue%'
                          AND dim_hash = ?
                          AND period_type = 'duration'
                          AND DATEDIFF('month', period_start, period_end) >= 10
                        ORDER BY period_end DESC, entity
                        LIMIT 30
                        """,
                "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        );

        result.put("query", "META vs GOOG annual revenue comparison");
        result.put("note",
                "Both companies use us-gaap:Revenues — " +
                        "standard taxonomy enables cross-company comparison");
        result.put("count", comparison.size());
        result.put("data", comparison);
        return result;
    }

    /**
     * Detect restatements — natural keys with multiple filing versions.
     * GET /resolved/amendments
     * <p>
     * Shows the bi-temporal model in action:
     * - Raw FACT table has ALL versions (immutable)
     * - Resolved layer shows the WINNER (best-known value)
     * - This query shows where they DIFFER (restatements)
     * <p>
     * A restatement = same natural key, multiple filing_ids,
     * different values across those filings.
     */
    @GetMapping("/amendments")
    public Map<String, Object> detectAmendments() {
        Map<String, Object> result = new LinkedHashMap<>();

        // Find natural keys that appear in more than one filing
        // These are candidates for restatements/amendments
        List<Map<String, Object>> multiFilingFacts =
                duckDb.queryForList("""
                        SELECT
                            concept,
                            entity,
                            period_start,
                            period_end,
                            unit,
                            dim_hash,
                            COUNT(DISTINCT filing_id) as filing_count,
                            MIN(value_numeric) as min_value,
                            MAX(value_numeric) as max_value,
                            -- If min != max, value actually changed
                            CASE WHEN MIN(value_numeric) != MAX(value_numeric)
                                 THEN 'VALUE_CHANGED'
                                 ELSE 'SAME_VALUE_MULTIPLE_FILINGS'
                            END as restatement_type
                        FROM fact
                        WHERE value_numeric IS NOT NULL
                        GROUP BY concept, entity, period_start,
                                 period_end, unit, dim_hash
                        HAVING COUNT(DISTINCT filing_id) > 1
                        ORDER BY filing_count DESC
                        LIMIT 20
                        """);

        result.put("query",
                "natural keys appearing in multiple filings");
        result.put("note",
                "VALUE_CHANGED = actual restatement. " +
                        "SAME_VALUE_MULTIPLE_FILINGS = comparative period " +
                        "figure (same value reported again in later filing)");
        result.put("count", multiFilingFacts.size());
        result.put("data", multiFilingFacts);
        return result;
    }

    /**
     * Show resolved layer summary stats.
     * GET /resolved/stats
     */
    @GetMapping("/stats")
    public Map<String, Object> stats() {
        Map<String, Object> result = new LinkedHashMap<>();

        result.put("raw_fact_count",
                duckDb.queryForObject(
                        "SELECT COUNT(*) FROM fact", Long.class));

        result.put("resolved_fact_count",
                duckDb.queryForObject(
                        "SELECT COUNT(*) FROM resolved_facts", Long.class));

        result.put("facts_by_entity",
                duckDb.queryForList(
                        "SELECT entity, COUNT(*) as count " +
                                "FROM resolved_facts " +
                                "GROUP BY entity ORDER BY count DESC"));

        result.put("facts_by_form_type",
                duckDb.queryForList(
                        "SELECT form_type, COUNT(*) as count " +
                                "FROM resolved_facts " +
                                "GROUP BY form_type ORDER BY count DESC"));

        // Show the amendment priority in action:
        // cases where resolved filing_id differs from what
        // the oldest filing for that key would give
        result.put("crosswalk_applied_count",
                duckDb.queryForObject(
                        "SELECT COUNT(*) FROM resolved_facts " +
                                "WHERE normalized_concept IS NOT NULL", Long.class));

        return result;
    }
}
