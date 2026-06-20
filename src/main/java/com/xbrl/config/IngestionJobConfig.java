package com.xbrl.config;

import com.xbrl.batch.*;
import org.springframework.batch.core.Job;
import org.springframework.batch.core.Step;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Spring Batch Job configuration for filing ingestion.
 * <p>
 * JOB: filingIngestionJob
 * Maps to our Stage 2 pipeline:
 * SecFetchReader  → fetch SEC JSON per company
 * FactProcessor   → parse JSON → Facts + FilingRecords
 * FactWriter      → write to DuckDB + PostgreSQL
 * <p>
 * CHUNK SIZE: 1 (one company at a time)
 * Each company's full JSON is one "item" — processed and written
 * as a unit. Chunk size of 1 means each company is its own
 * transaction boundary. If META processing fails, GOOG is
 * unaffected and can still succeed.
 * <p>
 * SPRING BATCH JOB REPOSITORY:
 * Spring Batch automatically tracks JobExecution in PostgreSQL
 * (BATCH_JOB_INSTANCE, BATCH_JOB_EXECUTION tables).
 * This is our framework-level PIPELINE_RUN equivalent —
 * tracking job start/end, exit status, step counts.
 * Our application-level PIPELINE_RUN table tracks the
 * business-level lineage (which pipeline_version, which filing).
 */
@Configuration
public class IngestionJobConfig {

    @Autowired
    private JobRepository jobRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private SecFetchReader secFetchReader;

    @Autowired
    private FactProcessor factProcessor;

    @Autowired
    private FactWriter factWriter;

    /**
     * The ingestion job — registered as a Spring bean.
     * Triggered via REST endpoint (not auto-run on startup
     * because spring.batch.job.enabled=false in properties).
     */
    @Bean
    public Job filingIngestionJob() {
        return new JobBuilder("filingIngestionJob", jobRepository)
                .start(ingestionStep())
                .build();
    }

    /**
     * Single step: read → process → write.
     * <p>
     * chunk(1): process one company at a time.
     * faultTolerant().skip(Exception.class): if one company's
     * processing fails, log and continue to next company.
     * skipLimit(10): fail the job if more than 10 companies fail.
     */
    @Bean
    public Step ingestionStep() {
        return new StepBuilder("ingestionStep", jobRepository)
                .<CompanyFactsJson, ProcessedCompanyFacts>chunk(
                        1, transactionManager)
                .reader(secFetchReader)
                .processor(factProcessor)
                .writer(factWriter)
                .faultTolerant()
                .skip(Exception.class)
                .skipLimit(10)
                .build();
    }
}
