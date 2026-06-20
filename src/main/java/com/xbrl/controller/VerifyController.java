package com.xbrl.controller;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Verification endpoints — confirms both databases are working.
 * <p>
 * GET /verify/duckdb      — DuckDB tables and row counts
 * GET /verify/postgres    — PostgreSQL tables and row counts
 * GET /verify/all         — both together
 */
@RestController
@RequestMapping("/verify")
public class VerifyController {

    @Autowired
    @Qualifier("duckDbJdbcTemplate")
    private JdbcTemplate duckDb;

    @Autowired
    @Qualifier("h2JdbcTemplate")
    private JdbcTemplate relationalDb;

    /**
     * Verify DuckDB — columnar layer.
     * Shows tables, schema, and row counts.
     * After ingestion: fact count should be in the thousands.
     */
    @GetMapping("/duckdb")
    public Map<String, Object> verifyDuckDb() {
        Map<String, Object> result = new LinkedHashMap<>();

        // All tables in DuckDB
        result.put("tables", duckDb.queryForList("SHOW TABLES"));

        // FACT table structure
        result.put("fact_schema", duckDb.queryForList("DESCRIBE fact"));

        // FACT_DIMENSION structure
        result.put("fact_dimension_schema",
                duckDb.queryForList("DESCRIBE fact_dimension"));

        // Row counts — key metric after ingestion
        result.put("fact_count",
                duckDb.queryForObject("SELECT COUNT(*) FROM fact", Long.class));

        result.put("fact_dimension_count",
                duckDb.queryForObject(
                        "SELECT COUNT(*) FROM fact_dimension", Long.class));

        result.put("resolved_count",
                duckDb.queryForObject(
                        "SELECT COUNT(*) FROM resolved_facts", Long.class));

        // Sample facts if any exist — shows natural key in action
        List<Map<String, Object>> sample = duckDb.queryForList(
                "SELECT concept, entity, period_start, period_end, " +
                        "unit, dim_hash, value_numeric, filing_id " +
                        "FROM fact LIMIT 5");
        result.put("sample_facts", sample);

        // Show dim_hash values — proves sentinel constant in use
        // All should be EMPTY_DIM_HASH in Stage 2
        List<Map<String, Object>> dimHashes = duckDb.queryForList(
                "SELECT DISTINCT dim_hash, COUNT(*) as fact_count " +
                        "FROM fact GROUP BY dim_hash LIMIT 5");
        result.put("dim_hash_distribution", dimHashes);

        return result;
    }

    /**
     * Verify PostgreSQL — relational layer.
     */
    @GetMapping("/postgres")
    public Map<String, Object> verifyPostgres() {
        Map<String, Object> result = new LinkedHashMap<>();

        // Row counts for all our tables
        result.put("filing_count",
                relationalDb.queryForObject(
                        "SELECT COUNT(*) FROM filing", Long.class));

        result.put("pipeline_run_count",
                relationalDb.queryForObject(
                        "SELECT COUNT(*) FROM pipeline_run", Long.class));

        result.put("fact_quality_count",
                relationalDb.queryForObject(
                        "SELECT COUNT(*) FROM fact_quality", Long.class));

        result.put("concept_crosswalk_count",
                relationalDb.queryForObject(
                        "SELECT COUNT(*) FROM concept_crosswalk", Long.class));

        // Sample filings — shows provenance in action
        List<Map<String, Object>> filings = relationalDb.queryForList(
                "SELECT filing_id, entity, form_type, filing_date, " +
                        "taxonomy_version FROM filing " +
                        "ORDER BY filing_date DESC LIMIT 5");
        result.put("recent_filings", filings);

        // Pipeline runs — shows lineage tracking
        List<Map<String, Object>> runs = relationalDb.queryForList(
                "SELECT pipeline_id, pipeline_version, filing_id, " +
                        "facts_produced, status FROM pipeline_run LIMIT 5");
        result.put("pipeline_runs", runs);

        return result;
    }

    /**
     * Verify both databases together.
     * Use this after ingestion to confirm everything worked.
     */
    @GetMapping("/all")
    public Map<String, Object> verifyAll() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("duckdb", verifyDuckDb());
        result.put("postgres", verifyPostgres());
        return result;
    }
}