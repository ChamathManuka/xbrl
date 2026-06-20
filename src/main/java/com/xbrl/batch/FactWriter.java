package com.xbrl.batch;

import com.xbrl.model.Fact;
import com.xbrl.model.FactDimension;
import com.xbrl.model.FilingRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.item.Chunk;
import org.springframework.batch.item.ItemWriter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;

/**
 * Spring Batch ItemWriter.
 * Writes ProcessedCompanyFacts to both databases.
 * <p>
 * TWO DATABASES, TWO RESPONSIBILITIES:
 * <p>
 * DuckDB (columnar — simulates BigQuery):
 * → FACT table: one row per fact, append-only
 * → FACT_DIMENSION table: zero to many rows per fact
 * Natural key UNIQUE constraint prevents duplicate facts
 * from same filing being inserted twice (idempotency layer 2)
 * <p>
 * PostgreSQL (relational — simulates Cloud SQL):
 * → FILING table: one row per unique accession number
 * → PIPELINE_RUN table: one row per pipeline execution
 * Foreign key constraints enforced here (not in DuckDB)
 * <p>
 * IDEMPOTENCY:
 * Layer 1: SecFetchReader caches JSON — same company not re-fetched
 * Layer 2: FILING INSERT uses ON CONFLICT DO NOTHING — same filing
 * accession number can be processed multiple times safely
 * Layer 3: FACT INSERT uses ON CONFLICT DO NOTHING — same natural
 * key from same filing is silently skipped
 * <p>
 * APPEND-ONLY:
 * Facts are never updated — only inserted.
 * If a filing is reprocessed (e.g., pipeline bug fix):
 * - New pipeline_id → new pipeline run
 * - ON CONFLICT DO NOTHING → existing facts unchanged
 * - Only genuinely new facts (new filings) get inserted
 * This preserves the raw layer's immutability guarantee.
 */
@Component
public class FactWriter implements ItemWriter<ProcessedCompanyFacts> {

    private static final Logger log =
            LoggerFactory.getLogger(FactWriter.class);

    // DuckDB template — columnar layer (FACT, FACT_DIMENSION)
    @Autowired
    @Qualifier("duckDbJdbcTemplate")
    private JdbcTemplate duckDb;

    // H2/PostgreSQL template — relational layer (FILING, PIPELINE_RUN)
    @Autowired
    @Qualifier("h2JdbcTemplate")
    private JdbcTemplate relationalDb;

    @Override
    public void write(Chunk<? extends ProcessedCompanyFacts> chunk)
            throws Exception {

        for (ProcessedCompanyFacts processed : chunk) {
            log.info("Writing {} facts, {} filings for {}",
                    processed.getFacts().size(),
                    processed.getFilings().size(),
                    processed.getEntity());

            // Step 1: Write FILING records to PostgreSQL FIRST
            // Facts reference filing_id — filing must exist before facts
            // (logical FK ordering — DB doesn't enforce cross-DB FKs)
            writeFilings(processed.getFilings());

            // Step 2: Write PIPELINE_RUN to PostgreSQL
            writePipelineRun(processed);

            // Step 3: Write FACT rows to DuckDB
            writeFacts(processed.getFacts());

            // Step 4: Write FACT_DIMENSION rows to DuckDB
            // (Stage 2: all facts are consolidated — no dimensions written)
            writeFactDimensions(processed.getFacts());

            log.info("Write complete for {}", processed.getEntity());
        }
    }

    /**
     * Writes filing records to PostgreSQL FILING table.
     * <p>
     * ON CONFLICT DO NOTHING implements idempotency:
     * Same accession number processed twice → second insert silently skipped.
     * This is correct — a filing's metadata doesn't change between runs.
     */
    private void writeFilings(List<FilingRecord> filings) {
        String sql = """
                INSERT INTO filing
                    (filing_id, entity, form_type, filing_date,
                     report_period, taxonomy_version, entity_name, ingested_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (filing_id) DO NOTHING
                """;

        int inserted = 0;
        for (FilingRecord f : filings) {
            try {
                int rows = relationalDb.update(sql,
                        f.getFilingId(),
                        f.getEntity(),
                        f.getFormType(),
                        f.getFilingDate() != null ?
                                Date.valueOf(f.getFilingDate()) : null,
                        f.getReportPeriod() != null ?
                                Date.valueOf(f.getReportPeriod()) : null,
                        f.getTaxonomyVersion(),
                        f.getEntityName(),
                        Timestamp.valueOf(
                                f.getIngestedAt() != null ?
                                        f.getIngestedAt() : LocalDateTime.now())
                );
                if (rows > 0) inserted++;
            } catch (Exception e) {
                log.warn("Filing insert failed for {}: {}",
                        f.getFilingId(), e.getMessage());
            }
        }
        log.debug("Filed: {} new / {} total", inserted, filings.size());
    }

    /**
     * Writes pipeline run record to PostgreSQL PIPELINE_RUN table.
     * <p>
     * This is our application-level PIPELINE_RUN — separate from
     * Spring Batch's own JobExecution metadata tables.
     * Spring Batch tracks the job framework metadata.
     * Our table tracks the business-level pipeline lineage:
     * which pipeline_version processed which filing.
     */
    private void writePipelineRun(ProcessedCompanyFacts processed) {
        // Use first filing's ID as the reference filing for this run
        String filingId = processed.getFilings().isEmpty() ? null :
                processed.getFilings().get(0).getFilingId();

        if (filingId == null) return;

        String sql = """
                INSERT INTO pipeline_run
                    (pipeline_id, pipeline_version, filing_id,
                     started_at, completed_at, facts_produced,
                     facts_rejected, status)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (pipeline_id) DO NOTHING
                """;

        try {
            relationalDb.update(sql,
                    processed.getPipelineId(),
                    "v1.0.0",
                    filingId,
                    Timestamp.valueOf(LocalDateTime.now()),
                    Timestamp.valueOf(LocalDateTime.now()),
                    processed.getFacts().size(),
                    0,
                    "COMPLETED"
            );
        } catch (Exception e) {
            log.warn("Pipeline run insert failed: {}", e.getMessage());
        }
    }

    /**
     * Writes fact rows to DuckDB FACT table.
     * <p>
     * ON CONFLICT DO NOTHING on the UNIQUE natural key:
     * (concept, entity, period_start, period_end, unit, dim_hash, filing_id)
     * <p>
     * This means: if the exact same fact from the exact same filing
     * is inserted twice, the second insert is silently ignored.
     * This is correct — same fact from same filing has same value.
     * <p>
     * If the SAME natural key appears in a DIFFERENT filing
     * (restatement/amendment), it IS inserted — different filing_id
     * makes it a different row. The resolved layer then picks the
     * highest-priority filing for that natural key.
     */
    private void writeFacts(List<Fact> facts) {
        String sql = """
                INSERT INTO fact
                    (fact_id, concept, entity, period_start, period_end,
                     period_type, unit, dim_hash, value_numeric,
                     normalized_value, value_text, value_type, decimals,
                     balance_type, filing_id, pipeline_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (concept, entity, period_start, period_end,
                             unit, dim_hash, filing_id) DO NOTHING
                """;

        int inserted = 0;
        int skipped = 0;

        for (Fact f : facts) {
            try {
                int rows = duckDb.update(sql,
                        f.getFactId(),
                        f.getConcept(),
                        f.getEntity(),
                        f.getPeriodStart() != null ?
                                Date.valueOf(f.getPeriodStart()) : null,
                        f.getPeriodEnd() != null ?
                                Date.valueOf(f.getPeriodEnd()) : null,
                        f.getPeriodType(),
                        f.getUnit(),
                        f.getDimHash(),
                        f.getValueNumeric(),
                        f.getNormalizedValue(),
                        f.getValueText(),
                        f.getValueType(),
                        f.getDecimals(),
                        f.getBalanceType(),
                        f.getFilingId(),
                        f.getPipelineId()
                );
                if (rows > 0) inserted++;
                else skipped++;
            } catch (Exception e) {
                log.warn("Fact insert failed {}/{}: {}",
                        f.getConcept(), f.getFilingId(), e.getMessage());
            }
        }
        log.info("Facts: {} inserted, {} skipped (duplicates)",
                inserted, skipped);
    }

    /**
     * Writes dimension rows to DuckDB FACT_DIMENSION table.
     * <p>
     * Stage 2: SEC companyfacts API returns consolidated facts only
     * so no dimension rows are written here. All facts have
     * dim_hash = EMPTY_DIM_HASH and zero FACT_DIMENSION rows.
     * <p>
     * Stage 4 will add dimensional processing from raw XBRL files
     * where segment breakdowns are available.
     * <p>
     * The 0..* relationship is demonstrated here: zero rows per fact
     * is a valid, deliberate state — not a missing data problem.
     */
    private void writeFactDimensions(List<Fact> facts) {
        String sql = """
                INSERT INTO fact_dimension (fact_id, dimension, member)
                VALUES (?, ?, ?)
                ON CONFLICT (fact_id, dimension) DO NOTHING
                """;

        int dimensionRowsWritten = 0;
        for (Fact f : facts) {
            List<FactDimension> dims = f.getDimensions();
            if (dims == null || dims.isEmpty()) continue;

            for (FactDimension dim : dims) {
                try {
                    duckDb.update(sql,
                            f.getFactId(),
                            dim.getDimension(),
                            dim.getMember());
                    dimensionRowsWritten++;
                } catch (Exception e) {
                    log.warn("Dimension insert failed: {}", e.getMessage());
                }
            }
        }

        // Stage 2: this will always be 0
        // Stage 4: this will show actual segment dimension rows
        log.debug("Dimension rows written: {}", dimensionRowsWritten);
    }
}
