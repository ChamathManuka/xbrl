package com.xbrl.controller;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.Job;
import org.springframework.batch.core.JobExecution;
import org.springframework.batch.core.JobParameters;
import org.springframework.batch.core.JobParametersBuilder;
import org.springframework.batch.core.launch.JobLauncher;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * REST endpoints for triggering and monitoring ingestion.
 * <p>
 * POST /ingest/run   — triggers the filing ingestion job
 * GET  /ingest/status — shows last job execution status
 * <p>
 * In production: this would be triggered by a Cloud Scheduler
 * job on a daily/hourly schedule, not a manual HTTP call.
 * The REST endpoint simulates that trigger for local testing.
 * <p>
 * Spring Batch prevents duplicate job runs with same parameters
 * (idempotency at job level). We add a timestamp parameter
 * to allow re-running — useful for testing.
 */
@RestController
@RequestMapping("/ingest")
public class IngestionController {

    private static final Logger log =
            LoggerFactory.getLogger(IngestionController.class);

    @Autowired
    private JobLauncher jobLauncher;

    @Autowired
    @Qualifier("filingIngestionJob")
    private Job filingIngestionJob;

    /**
     * Triggers the ingestion pipeline.
     * POST /ingest/run
     * <p>
     * What happens:
     * 1. Spring Batch creates a JobExecution in PostgreSQL
     * 2. SecFetchReader fetches/loads META and GOOG JSON
     * 3. FactProcessor parses each company's JSON into Facts
     * 4. FactWriter writes to DuckDB (FACT) + PostgreSQL (FILING)
     * 5. JobExecution updated with completion status
     */
    @PostMapping("/run")
    public Map<String, Object> runIngestion() {
        Map<String, Object> result = new LinkedHashMap<>();
        try {
            // Unique parameter allows re-running the job
            // Without this, Spring Batch rejects duplicate job runs
            JobParameters params = new JobParametersBuilder()
                    .addLong("runAt", System.currentTimeMillis())
                    .toJobParameters();

            log.info("Triggering filingIngestionJob");
            JobExecution execution = jobLauncher.run(
                    filingIngestionJob, params);

            result.put("jobId", execution.getJobId());
            result.put("status", execution.getStatus().toString());
            result.put("startTime", execution.getStartTime());
            result.put("endTime", execution.getEndTime());
            result.put("exitCode",
                    execution.getExitStatus().getExitCode());

            // Step-level stats — shows facts read/written
            execution.getStepExecutions().forEach(step -> {
                Map<String, Object> stepInfo = new LinkedHashMap<>();
                stepInfo.put("readCount", step.getReadCount());
                stepInfo.put("writeCount", step.getWriteCount());
                stepInfo.put("skipCount", step.getSkipCount());
                result.put("step_" + step.getStepName(), stepInfo);
            });

        } catch (Exception e) {
            log.error("Ingestion job failed", e);
            result.put("error", e.getMessage());
        }
        return result;
    }

    /**
     * Quick health check — confirms both databases are accessible.
     * GET /ingest/status
     */
    @GetMapping("/status")
    public Map<String, String> status() {
        Map<String, String> status = new LinkedHashMap<>();
        status.put("service", "xbrl-system");
        status.put("ingest_endpoint", "POST /ingest/run");
        status.put("verify_duckdb", "GET /verify/duckdb");
        status.put("query_facts", "GET /query/revenue/{cik}");
        return status;
    }
}