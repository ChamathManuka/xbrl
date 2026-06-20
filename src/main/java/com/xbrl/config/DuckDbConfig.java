package com.xbrl.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.sql.DriverManager;

/**
 * DuckDB configuration — columnar layer (simulates BigQuery)
 * <p>
 * Root cause of "Connection was closed" error:
 * JdbcTemplate calls connection.close() after every query.
 * Our custom adapter returned the same connection every time,
 * so after the first query closed it, all subsequent calls failed.
 * <p>
 * Fix: Spring's SingleConnectionDataSource with suppressClose=true
 * This wraps the connection so close() calls are intercepted
 * and ignored — the underlying DuckDB connection stays alive
 * for the lifetime of the application.
 * <p>
 * Why NOT a connection pool (HikariCP) for DuckDB:
 * DuckDB supports only ONE writer at a time. A connection pool
 * would create multiple connections and potentially allow
 * concurrent writes — causing conflicts. Single connection
 * is the correct pattern for DuckDB in a batch write scenario.
 * <p>
 * NOT registered as a DataSource bean — only as JdbcTemplate.
 * This prevents Spring Boot's auto-init from running postgres.sql
 * against DuckDB (which doesn't support foreign keys or
 * GENERATED ALWAYS AS IDENTITY).
 */
@Configuration
public class DuckDbConfig {

    @Value("${xbrl.duckdb.path}")
    private String duckDbPath;

    /**
     * JdbcTemplate for DuckDB columnar layer.
     * Injected via @Qualifier("duckDbJdbcTemplate").
     * <p>
     * Uses SingleConnectionDataSource(suppressClose=true) so
     * JdbcTemplate's connection.close() calls don't actually
     * close the underlying DuckDB connection.
     */
    @Bean(name = "duckDbJdbcTemplate")
    public JdbcTemplate duckDbJdbcTemplate() throws Exception {
        Files.createDirectories(Paths.get("./data"));
        Class.forName("org.duckdb.DuckDBDriver");

        // SingleConnectionDataSource from Spring —
        // suppressClose=true is the key fix:
        // JdbcTemplate calls close() after every operation,
        // SingleConnectionDataSource intercepts it and does nothing,
        // keeping the DuckDB connection alive across all queries
        SingleConnectionDataSource dataSource = new SingleConnectionDataSource(
                DriverManager.getConnection("jdbc:duckdb:" + duckDbPath),
                true  // suppressClose — the fix for "Connection was closed"
        );

        JdbcTemplate template = new JdbcTemplate(dataSource);
        initializeDuckDbSchema(template);
        return template;
    }

    private void initializeDuckDbSchema(JdbcTemplate template) {
        String[] statements = {

                // FACT — core columnar store, append-only
                // No foreign keys — DuckDB doesn't support them
                // No GENERATED AS IDENTITY — app generates IDs
                // Natural key uniqueness via UNIQUE constraint only
                // In BigQuery: partitioned by period_end,
                //              clustered by entity, concept
                "CREATE TABLE IF NOT EXISTS fact (" +
                        "  fact_id          VARCHAR NOT NULL," +
                        "  concept          VARCHAR NOT NULL," +
                        "  entity           VARCHAR NOT NULL," +
                        "  period_start     DATE NOT NULL," +
                        "  period_end       DATE NOT NULL," +
                        "  period_type      VARCHAR NOT NULL," +
                        "  unit             VARCHAR NOT NULL DEFAULT 'NONE'," +
                        "  dim_hash         VARCHAR NOT NULL," +
                        "  value_numeric    DOUBLE," +
                        "  normalized_value DOUBLE," +
                        "  value_text       VARCHAR," +
                        "  value_type       VARCHAR NOT NULL," +
                        "  decimals         INTEGER," +
                        "  balance_type     VARCHAR," +
                        "  filing_id        VARCHAR NOT NULL," +
                        "  pipeline_id      VARCHAR NOT NULL," +
                        "  UNIQUE (concept, entity, period_start, period_end," +
                        "          unit, dim_hash, filing_id)" +
                        ")",

                // FACT_DIMENSION — 0..* rows per fact
                // PRIMARY KEY (fact_id, dimension) enforces:
                // one fact has AT MOST ONE member per dimension axis
                // Zero rows = default/consolidated (no dimensional slice)
                "CREATE TABLE IF NOT EXISTS fact_dimension (" +
                        "  fact_id    VARCHAR NOT NULL," +
                        "  dimension  VARCHAR NOT NULL," +
                        "  member     VARCHAR NOT NULL," +
                        "  PRIMARY KEY (fact_id, dimension)" +
                        ")",

                // RESOLVED_FACTS — pre-computed current best value
                // Derived from raw FACT — never source of truth
                // Amendment priority: 10-K/A > 10-K > 10-Q/A > 10-Q
                // Incrementally refreshed after each ingestion
                // PRIMARY KEY = natural key (one row per unique fact)
                "CREATE TABLE IF NOT EXISTS resolved_facts (" +
                        "  fact_id             VARCHAR NOT NULL," +
                        "  concept             VARCHAR NOT NULL," +
                        "  entity              VARCHAR NOT NULL," +
                        "  period_start        DATE NOT NULL," +
                        "  period_end          DATE NOT NULL," +
                        "  period_type         VARCHAR NOT NULL," +
                        "  unit                VARCHAR NOT NULL," +
                        "  dim_hash            VARCHAR NOT NULL," +
                        "  value_numeric       DOUBLE," +
                        "  normalized_value    DOUBLE," +
                        "  value_text          VARCHAR," +
                        "  value_type          VARCHAR NOT NULL," +
                        "  decimals            INTEGER," +
                        "  balance_type        VARCHAR," +
                        "  filing_id           VARCHAR NOT NULL," +
                        "  pipeline_id         VARCHAR NOT NULL," +
                        "  form_type           VARCHAR NOT NULL," +
                        "  resolved_at         TIMESTAMP NOT NULL," +
                        "  normalized_concept  VARCHAR," +
                        "  normalized_member   VARCHAR," +
                        "  PRIMARY KEY (concept, entity, period_start," +
                        "               period_end, unit, dim_hash)" +
                        ")",

                // Indexes simulate BigQuery clustering
                // BigQuery: cluster by entity, concept within partition
                // DuckDB: explicit indexes for same query performance
                "CREATE INDEX IF NOT EXISTS idx_fact_entity ON fact(entity)",
                "CREATE INDEX IF NOT EXISTS idx_fact_concept ON fact(concept)",
                "CREATE INDEX IF NOT EXISTS idx_fact_period ON fact(period_end)",
                "CREATE INDEX IF NOT EXISTS idx_fact_filing ON fact(filing_id)",
                "CREATE INDEX IF NOT EXISTS idx_fact_dim_member ON fact_dimension(member)",
                "CREATE INDEX IF NOT EXISTS idx_resolved_entity ON resolved_facts(entity, concept)",
                "CREATE INDEX IF NOT EXISTS idx_resolved_period ON resolved_facts(period_end)"
        };

        for (String sql : statements) {
            try {
                template.execute(sql);
            } catch (Exception e) {
                System.out.println("DuckDB init note: " + e.getMessage());
            }
        }
        System.out.println("DuckDB schema initialized: FACT, FACT_DIMENSION, RESOLVED_FACTS");
    }
}