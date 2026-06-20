package com.xbrl.batch;

import com.xbrl.model.Fact;
import com.xbrl.model.FilingRecord;
import lombok.AllArgsConstructor;
import lombok.Data;

import java.util.List;

/**
 * Output from FactProcessor — input to FactWriter.
 * <p>
 * Spring Batch pipeline:
 * SecFetchReader → CompanyFactsJson
 * → FactProcessor
 * → ProcessedCompanyFacts  ← this class
 * → FactWriter
 * <p>
 * Contains everything needed to write to both databases:
 * - facts + pipelineId → DuckDB (FACT, FACT_DIMENSION tables)
 * - filings            → PostgreSQL (FILING table)
 * - pipelineId         → PostgreSQL (PIPELINE_RUN table)
 */
@Data
@AllArgsConstructor
public class ProcessedCompanyFacts {

    private String entity;
    private String entityName;

    /**
     * All facts extracted from this company's JSON.
     * Each fact maps to one row in DuckDB FACT table.
     * Facts with dimensions also have rows in FACT_DIMENSION.
     * (Stage 2: all facts are consolidated — no dimensions)
     */
    private List<Fact> facts;

    /**
     * Unique filings encountered across all facts.
     * Each maps to one row in PostgreSQL FILING table.
     * Deduplicated by accession number — one FILING row
     * per unique filing, even if it contributes many facts.
     */
    private List<FilingRecord> filings;

    /**
     * Pipeline run identifier for this processing job.
     * Written to PIPELINE_RUN in PostgreSQL and to
     * every FACT row in DuckDB for lineage tracking.
     * Enables: find all facts produced by a specific pipeline
     * version for targeted reprocessing on bug fix.
     */
    private String pipelineId;
}