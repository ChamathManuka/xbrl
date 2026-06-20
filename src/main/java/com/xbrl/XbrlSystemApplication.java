package com.xbrl;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * XBRL Big Data System — Spring Boot Application
 * <p>
 * Architecture overview:
 * <p>
 * ┌─────────────────────────────────────────────────────┐
 * │  RAW LAYER (DuckDB — simulates BigQuery)            │
 * │  FACT, FACT_DIMENSION tables                        │
 * │  Append-only, columnar, never modified after write  │
 * └──────────────────────────┬──────────────────────────┘
 * │ incremental MERGE
 * ▼
 * ┌─────────────────────────────────────────────────────┐
 * │  RESOLVED LAYER (DuckDB — simulates BigQuery)       │
 * │  RESOLVED_FACTS table                               │
 * │  Best filing per natural key, amendments applied    │
 * └──────────────────────────┬──────────────────────────┘
 * │ crosswalk joins
 * ▼
 * ┌─────────────────────────────────────────────────────┐
 * │  MAPPING LAYER (H2 — simulates Cloud SQL/Postgres)  │
 * │  CONCEPT_CROSSWALK, MEMBER_CROSSWALK,               │
 * │  ENTITY_CROSSWALK, CROSSWALK_AUDIT                  │
 * └─────────────────────────────────────────────────────┘
 * <p>
 * ┌─────────────────────────────────────────────────────┐
 * │  OPERATIONAL LAYER (H2 — simulates Cloud SQL)       │
 * │  FILING, PIPELINE_RUN, FACT_QUALITY,                │
 * │  FILING_AMENDMENT, FILING_RETRACTION,               │
 * │  MAPPING_SIGNAL, CURRENCY_CONVERSION                │
 * └─────────────────────────────────────────────────────┘
 * <p>
 * Pipeline: Spring Batch jobs
 * Stage 2: filingIngestionJob  (SEC fetch → parse → validate → write)
 * Stage 3: resolvedRefreshJob  (incremental resolved layer MERGE)
 * Stage 4: Signal detection → mapping signal queue (BlockingQueue)
 * Stage 5: REST endpoints for analytical queries
 */
@SpringBootApplication
@EnableScheduling
public class XbrlSystemApplication {

    public static void main(String[] args) {
        SpringApplication.run(XbrlSystemApplication.class, args);
    }
}
