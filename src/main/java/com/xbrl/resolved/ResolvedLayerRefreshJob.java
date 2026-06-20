package com.xbrl.resolved;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Resolved Layer Refresh — Stage 3.
 * <p>
 * CRITICAL ARCHITECTURAL POINT — cross-database joins:
 * DuckDB holds FACT table. PostgreSQL holds FILING table.
 * You CANNOT join them in a single SQL statement —
 * each database only knows about its own tables.
 * <p>
 * Solution: fetch filing metadata from PostgreSQL into Java,
 * then pass it into DuckDB as inline VALUES or a temp table.
 * This is the same pattern used in production when BigQuery
 * needs data from Cloud SQL — you fetch it in application code
 * and pass it across, or you replicate the small table into
 * BigQuery (as we discussed in the scaling section).
 * <p>
 * Here we replicate filing metadata into a DuckDB temp table
 * for the duration of the refresh — clean, efficient, and
 * demonstrates exactly why the replication pattern exists.
 */
@Service
public class ResolvedLayerRefreshJob {

    private static final Logger log =
            LoggerFactory.getLogger(ResolvedLayerRefreshJob.class);

    @Autowired
    @Qualifier("duckDbJdbcTemplate")
    private JdbcTemplate duckDb;

    @Autowired
    @Qualifier("h2JdbcTemplate")
    private JdbcTemplate relationalDb;

    /**
     * FULL REFRESH — recomputes all resolved facts from scratch.
     * <p>
     * Steps:
     * 1. Fetch filing metadata from PostgreSQL into Java
     * 2. Load it into a DuckDB temp table
     * 3. Run window-function SQL entirely within DuckDB
     * 4. Drop temp table
     * <p>
     * This simulates the Datastream CDC replication pattern:
     * small PostgreSQL tables replicated into BigQuery so
     * analytical queries can run in one system.
     */
    public void fullRefresh() {
        log.info("Starting FULL resolved layer refresh");
        long start = System.currentTimeMillis();

        try {
            // Step 1: Fetch filing metadata from PostgreSQL
            List<Map<String, Object>> filings = fetchFilingMetadata();
            log.info("Loaded {} filing records from PostgreSQL", filings.size());

            // Step 2: Get retracted filing IDs
            List<String> retracted = getRetractedFilings();
            log.info("Retracted filings to exclude: {}", retracted.size());

            // Step 3: Load filing metadata into DuckDB temp table
            // This is the "replication" step — small table, fast
            loadFilingsToDuckDb(filings);

            // Step 4: Clear and recompute resolved_facts
            // Now the JOIN is entirely within DuckDB — no cross-DB issue
            duckDb.execute("DELETE FROM resolved_facts");

            String insertSql = buildFullRefreshSql(retracted);
            int inserted = duckDb.update(insertSql);

            log.info("Full refresh complete: {} resolved facts in {}ms",
                    inserted, System.currentTimeMillis() - start);

        } finally {
            // Step 5: Always clean up temp table
            cleanupTempTable();
        }
    }

    /**
     * INCREMENTAL REFRESH — only recomputes natural keys touched
     * by a specific pipeline run.
     * <p>
     * Same cross-DB pattern: fetch PostgreSQL data into Java,
     * load into DuckDB temp table, run SQL in DuckDB.
     */
    public void incrementalRefresh(String pipelineId) {
        log.info("Starting INCREMENTAL resolved refresh for: {}", pipelineId);
        long start = System.currentTimeMillis();

        try {
            // Find which natural keys this pipeline run touched
            List<Map<String, Object>> touchedKeys =
                    getTouchedNaturalKeys(pipelineId);
            log.info("Natural keys to refresh: {}", touchedKeys.size());

            if (touchedKeys.isEmpty()) {
                log.info("No keys to refresh");
                return;
            }

            // Fetch and load filing metadata into DuckDB temp table
            List<Map<String, Object>> filings = fetchFilingMetadata();
            loadFilingsToDuckDb(filings);

            List<String> retracted = getRetractedFilings();

            // For each touched key, upsert the winning fact
            int upserted = 0;
            for (Map<String, Object> key : touchedKeys) {
                try {
                    if (upsertResolvedFact(key, retracted)) upserted++;
                } catch (Exception e) {
                    log.warn("Failed to refresh key {}: {}",
                            key.get("concept"), e.getMessage());
                }
            }

            log.info("Incremental refresh complete: {} upserted in {}ms",
                    upserted, System.currentTimeMillis() - start);

        } finally {
            cleanupTempTable();
        }
    }

    /**
     * Fetches filing metadata from PostgreSQL.
     * This is the data that needs to cross the database boundary.
     * Small table (hundreds/thousands of rows) — fast to fetch.
     */
    private List<Map<String, Object>> fetchFilingMetadata() {
        return relationalDb.queryForList(
                "SELECT filing_id, form_type, filing_date::text as filing_date " +
                        "FROM filing");
    }

    /**
     * Loads filing metadata into a DuckDB temporary table.
     * <p>
     * WHY A TEMP TABLE (not inline VALUES):
     * Inline VALUES with thousands of filings produces enormous SQL strings.
     * A temp table is cleaner, reusable within the session, and
     * automatically dropped when the connection closes.
     * <p>
     * This simulates the "replicated mapping table in BigQuery" pattern
     * from our architecture discussion — small PostgreSQL table
     * made available in the columnar layer for JOIN operations.
     */
    private void loadFilingsToDuckDb(List<Map<String, Object>> filings) {
        // Drop and recreate temp table
        duckDb.execute("DROP TABLE IF EXISTS filing_meta");
        duckDb.execute("""
                CREATE TEMPORARY TABLE filing_meta (
                    filing_id   VARCHAR,
                    form_type   VARCHAR,
                    filing_date VARCHAR
                )
                """);

        // Batch insert filing metadata
        // DuckDB temp table is now queryable in the same session
        String insertSql =
                "INSERT INTO filing_meta (filing_id, form_type, filing_date) " +
                        "VALUES (?, ?, ?)";

        for (Map<String, Object> f : filings) {
            try {
                duckDb.update(insertSql,
                        f.get("filing_id"),
                        f.get("form_type"),
                        f.get("filing_date") != null ?
                                f.get("filing_date").toString() : null);
            } catch (Exception e) {
                log.warn("Failed to load filing {}: {}",
                        f.get("filing_id"), e.getMessage());
            }
        }

        log.debug("Loaded {} filings into DuckDB temp table", filings.size());
    }

    private void cleanupTempTable() {
        try {
            duckDb.execute("DROP TABLE IF EXISTS filing_meta");
        } catch (Exception e) {
            log.warn("Temp table cleanup failed: {}", e.getMessage());
        }
    }

    /**
     * Full refresh SQL — runs entirely in DuckDB.
     * Now joins fact with filing_meta (temp table in DuckDB)
     * instead of trying to join with PostgreSQL's filing table.
     * <p>
     * Window function ROW_NUMBER() ranks facts within each
     * natural key group by amendment priority.
     * Row 1 = winner → goes into resolved_facts.
     */
    private String buildFullRefreshSql(List<String> retracted) {
        String retractedExclusion = retracted.isEmpty() ? ""
                : "AND f.filing_id NOT IN (" +
                retracted.stream()
                        .map(id -> "'" + id + "'")
                        .collect(Collectors.joining(",")) +
                ")";

        return """
                INSERT INTO resolved_facts (
                    fact_id, concept, entity, period_start, period_end,
                    period_type, unit, dim_hash, value_numeric,
                    normalized_value, value_text, value_type, decimals,
                    balance_type, filing_id, pipeline_id, form_type,
                    resolved_at, normalized_concept, normalized_member
                )
                SELECT
                    fact_id, concept, entity, period_start, period_end,
                    period_type, unit, dim_hash, value_numeric,
                    normalized_value, value_text, value_type, decimals,
                    balance_type, filing_id, pipeline_id, form_type,
                    NOW() as resolved_at,
                    NULL as normalized_concept,
                    NULL as normalized_member
                FROM (
                    SELECT
                        f.*,
                        fm.form_type,
                        fm.filing_date,
                        ROW_NUMBER() OVER (
                            PARTITION BY
                                f.concept, f.entity,
                                f.period_start, f.period_end,
                                f.unit, f.dim_hash
                            ORDER BY
                                CASE fm.form_type
                                    WHEN '10-K/A' THEN 4
                                    WHEN '10-K'   THEN 3
                                    WHEN '10-Q/A' THEN 2
                                    WHEN '10-Q'   THEN 1
                                    ELSE 0
                                END DESC,
                                fm.filing_date DESC
                        ) as rn
                    FROM fact f
                    JOIN filing_meta fm ON f.filing_id = fm.filing_id
                    WHERE 1=1
                """ + retractedExclusion + """
                ) ranked
                WHERE rn = 1
                ON CONFLICT (concept, entity, period_start, period_end,
                             unit, dim_hash)
                DO UPDATE SET
                    fact_id          = EXCLUDED.fact_id,
                    value_numeric    = EXCLUDED.value_numeric,
                    normalized_value = EXCLUDED.normalized_value,
                    filing_id        = EXCLUDED.filing_id,
                    form_type        = EXCLUDED.form_type,
                    resolved_at      = EXCLUDED.resolved_at
                """;
    }

    /**
     * Upserts one resolved fact for a given natural key.
     * Used during incremental refresh — per-key resolution.
     */
    private boolean upsertResolvedFact(Map<String, Object> key,
                                       List<String> retracted) {
        String retractedExclusion = retracted.isEmpty() ? "1=1"
                : "f.filing_id NOT IN (" +
                retracted.stream()
                        .map(id -> "'" + id + "'")
                        .collect(Collectors.joining(",")) +
                ")";

        // Find winner for this specific natural key
        // filing_meta temp table already loaded — join is within DuckDB
        List<Map<String, Object>> winners = duckDb.queryForList("""
                        SELECT
                            f.fact_id, f.concept, f.entity,
                            f.period_start, f.period_end, f.period_type,
                            f.unit, f.dim_hash,
                            f.value_numeric, f.normalized_value,
                            f.value_text, f.value_type, f.decimals,
                            f.balance_type, f.filing_id, f.pipeline_id,
                            fm.form_type
                        FROM fact f
                        JOIN filing_meta fm ON f.filing_id = fm.filing_id
                        WHERE f.concept = ?
                          AND f.entity = ?
                          AND f.period_start = ?
                          AND f.period_end = ?
                          AND f.unit = ?
                          AND f.dim_hash = ?
                          AND """ + retractedExclusion + """
                        ORDER BY
                            CASE fm.form_type
                                WHEN '10-K/A' THEN 4
                                WHEN '10-K'   THEN 3
                                WHEN '10-Q/A' THEN 2
                                WHEN '10-Q'   THEN 1
                                ELSE 0
                            END DESC,
                            fm.filing_date DESC
                        LIMIT 1
                        """,
                key.get("concept"), key.get("entity"),
                key.get("period_start"), key.get("period_end"),
                key.get("unit"), key.get("dim_hash")
        );

        if (winners.isEmpty()) return false;

        Map<String, Object> w = winners.get(0);
        String normalizedConcept = lookupCrosswalkedConcept(
                (String) w.get("concept"));

        duckDb.update("""
                        INSERT INTO resolved_facts (
                            fact_id, concept, entity, period_start, period_end,
                            period_type, unit, dim_hash, value_numeric,
                            normalized_value, value_text, value_type, decimals,
                            balance_type, filing_id, pipeline_id, form_type,
                            resolved_at, normalized_concept, normalized_member
                        ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                        ON CONFLICT (concept, entity, period_start, period_end,
                                     unit, dim_hash)
                        DO UPDATE SET
                            fact_id          = EXCLUDED.fact_id,
                            value_numeric    = EXCLUDED.value_numeric,
                            normalized_value = EXCLUDED.normalized_value,
                            filing_id        = EXCLUDED.filing_id,
                            form_type        = EXCLUDED.form_type,
                            resolved_at      = EXCLUDED.resolved_at,
                            normalized_concept = EXCLUDED.normalized_concept
                        """,
                w.get("fact_id"), w.get("concept"), w.get("entity"),
                w.get("period_start"), w.get("period_end"),
                w.get("period_type"), w.get("unit"), w.get("dim_hash"),
                w.get("value_numeric"), w.get("normalized_value"),
                w.get("value_text"), w.get("value_type"), w.get("decimals"),
                w.get("balance_type"), w.get("filing_id"), w.get("pipeline_id"),
                w.get("form_type"),
                Timestamp.valueOf(LocalDateTime.now()),
                normalizedConcept, null
        );

        return true;
    }

    private List<Map<String, Object>> getTouchedNaturalKeys(String pipelineId) {
        return duckDb.queryForList("""
                SELECT DISTINCT concept, entity, period_start,
                                period_end, unit, dim_hash
                FROM fact WHERE pipeline_id = ?
                """, pipelineId);
    }

    private List<String> getRetractedFilings() {
        try {
            return relationalDb.queryForList(
                    "SELECT filing_id FROM filing_retraction", String.class);
        } catch (Exception e) {
            log.warn("Could not fetch retracted filings: {}", e.getMessage());
            return List.of();
        }
    }

    private String lookupCrosswalkedConcept(String concept) {
        try {
            List<String> mapped = relationalDb.queryForList(
                    "SELECT to_concept FROM concept_crosswalk " +
                            "WHERE from_concept = ? AND confidence IN ('high','medium') " +
                            "LIMIT 1", String.class, concept);
            return mapped.isEmpty() ? null : mapped.get(0);
        } catch (Exception e) {
            return null;
        }
    }
}