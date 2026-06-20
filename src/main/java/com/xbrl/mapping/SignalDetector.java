package com.xbrl.mapping;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Signal Detector — Stage 4.
 * <p>
 * WHAT THIS DOES:
 * Analyses the raw FACT table in DuckDB to detect situations
 * that MAY require a crosswalk mapping. Detected signals are:
 * <p>
 * 1. CONCEPT_DIVERGENCE
 * Two companies reporting the same economic thing (revenue, assets)
 * using different concept names. This is the META vs GOOG situation:
 * META: us-gaap:RevenueFromContractWithCustomerExcludingAssessedTax
 * GOOG: us-gaap:Revenues
 * Same economic meaning, different concept QNames.
 * Needs a crosswalk for cross-company comparison to work correctly.
 * <p>
 * 2. CONCEPT_SWITCH
 * One company switches from one concept to another between filings.
 * e.g. META used us-gaap:SalesRevenueNet in older filings,
 * then switched to us-gaap:RevenueFromContractWithCustomer
 * after ASC 606 adoption in 2018.
 * Needs a crosswalk for historical time series continuity.
 * <p>
 * IMPORTANT — signals are NOT automatic crosswalk entries:
 * A signal means "something may need mapping." It does NOT mean
 * a mapping is automatically created. A human analyst reviews
 * signals and decides which ones represent true economic equivalence.
 * This is the "confidence" dimension in CROSSWALK_AUDIT:
 * system-detected → low confidence → analyst review required
 * analyst confirmed → high confidence → safe to apply
 * <p>
 * In production: signals also published to Cloud Pub/Sub
 * for async downstream processing. Here: Java BlockingQueue
 * simulates Pub/Sub, MAPPING_SIGNAL table is the persistent record.
 */
@Service
public class SignalDetector {

    private static final Logger log =
            LoggerFactory.getLogger(SignalDetector.class);

    @Autowired
    @Qualifier("duckDbJdbcTemplate")
    private JdbcTemplate duckDb;

    @Autowired
    @Qualifier("h2JdbcTemplate")
    private JdbcTemplate relationalDb;

    @Autowired
    private MappingSignalQueue signalQueue;

    /**
     * Detects concept divergence across companies.
     * <p>
     * Logic: find concept name patterns that appear in some companies
     * but not others for the same economic category (identified by
     * the concept's local name suffix pattern).
     * <p>
     * Concrete example from our data:
     * - META reports revenue as: RevenueFromContractWithCustomer...
     * - GOOG reports revenue as: Revenues AND RevenueFromContract...
     * - GOOG's us-gaap:Revenues = META's RevenueFromContract... ?
     * → Signal raised, analyst decides
     * <p>
     * In production: this would compare against a taxonomy-level
     * "concept similarity" graph. Here: simple keyword matching
     * on concept local names.
     */
    public List<MappingSignal> detectConceptDivergence() {
        log.info("Detecting concept divergence across companies...");

        // Find concepts used by only one company in revenue category
        // These are candidates for crosswalk — same economic thing,
        // different concept names
        List<Map<String, Object>> divergent = duckDb.queryForList("""
                SELECT
                    concept,
                    COUNT(DISTINCT entity) as company_count,
                    LIST(DISTINCT entity) as companies,
                    COUNT(*) as fact_count
                FROM fact
                WHERE (concept LIKE '%Revenue%' OR concept LIKE '%Revenues%')
                  AND value_type = 'monetary'
                  AND period_type = 'duration'
                GROUP BY concept
                ORDER BY fact_count DESC
                LIMIT 20
                """);

        List<MappingSignal> signals = new ArrayList<>();

        // Find which revenue concepts are used by only one company
        // vs. which are shared — the gap is the divergence
        Set<String> allRevenueConcepts = divergent.stream()
                .map(r -> (String) r.get("concept"))
                .collect(Collectors.toSet());

        log.info("Revenue concepts found: {}", allRevenueConcepts.size());

        // Detect the specific META vs GOOG divergence:
        // META uses RevenueFromContractWithCustomer but not Revenues
        // GOOG uses both — so they're likely equivalent for META
        boolean metaHasRevenues = duckDb.queryForObject(
                "SELECT COUNT(*) FROM fact WHERE entity = ? " +
                        "AND concept = 'us-gaap:Revenues' AND period_type = 'duration'",
                Long.class, "CIK0001326801") > 0;

        boolean metaHasRFCWC = duckDb.queryForObject(
                "SELECT COUNT(*) FROM fact WHERE entity = ? " +
                        "AND concept LIKE '%RevenueFromContractWithCustomer%' " +
                        "AND period_type = 'duration'",
                Long.class, "CIK0001326801") > 0;

        boolean googHasRevenues = duckDb.queryForObject(
                "SELECT COUNT(*) FROM fact WHERE entity = ? " +
                        "AND concept = 'us-gaap:Revenues' AND period_type = 'duration'",
                Long.class, "CIK0001652044") > 0;

        if (!metaHasRevenues && metaHasRFCWC && googHasRevenues) {
            log.info("Detected concept divergence: META uses " +
                    "RevenueFromContractWithCustomer but not Revenues. " +
                    "GOOG uses Revenues. These may be equivalent.");

            MappingSignal signal = MappingSignal.builder()
                    .signalType("CONCEPT_DIVERGENCE")
                    .entity("CIK0001326801")
                    .filingId("SYSTEM_DETECTED")
                    .oldValue("us-gaap:Revenues")
                    .newValue("us-gaap:RevenueFromContractWithCustomer" +
                            "ExcludingAssessedTax")
                    .description("META does not report us-gaap:Revenues. " +
                            "Uses RevenueFromContractWithCustomerExcludingAssessedTax " +
                            "instead. GOOG uses us-gaap:Revenues. " +
                            "May require crosswalk for cross-company comparison.")
                    .status("pending")
                    .detectedAt(LocalDateTime.now())
                    .build();

            signals.add(signal);
            persistSignal(signal);
            signalQueue.publish(signal);
        }

        return signals;
    }

    /**
     * Detects concept switches within one company over time.
     * <p>
     * Logic: find cases where a company reported a concept in
     * older filings but switched to a different concept in newer ones
     * for what appears to be the same economic line item.
     * <p>
     * This is the ASC 606 adoption pattern — companies switched
     * from us-gaap:SalesRevenueNet (pre-2018) to
     * us-gaap:RevenueFromContractWithCustomer (post-2018).
     * Without a crosswalk, historical time series breaks at 2018.
     */
    public List<MappingSignal> detectConceptSwitches() {
        log.info("Detecting concept switches within companies...");

        // Find companies that have concepts appearing in some years
        // but not others — potential concept switches
        List<Map<String, Object>> switches = duckDb.queryForList("""
                SELECT
                    entity,
                    concept,
                    MIN(period_end) as first_seen,
                    MAX(period_end) as last_seen,
                    COUNT(DISTINCT filing_id) as filing_count
                FROM fact
                WHERE concept LIKE '%Revenue%'
                  AND value_type = 'monetary'
                  AND period_type = 'duration'
                GROUP BY entity, concept
                HAVING COUNT(DISTINCT filing_id) < 5
                ORDER BY entity, first_seen
                """);

        List<MappingSignal> signals = new ArrayList<>();

        // Look for concepts that appear only in early filings
        // (before 2018 — ASC 606 adoption year)
        for (Map<String, Object> row : switches) {
            String lastSeen = row.get("last_seen") != null ?
                    row.get("last_seen").toString() : "";

            if (lastSeen.compareTo("2018-01-01") < 0) {
                String entity = (String) row.get("entity");
                String concept = (String) row.get("concept");

                log.info("Potential concept switch: {} stopped using {} " +
                        "after {}", entity, concept, lastSeen);

                MappingSignal signal = MappingSignal.builder()
                        .signalType("CONCEPT_SWITCH")
                        .entity(entity)
                        .filingId("SYSTEM_DETECTED")
                        .oldValue(concept)
                        .newValue("UNKNOWN - requires analyst review")
                        .description(String.format(
                                "Entity %s last reported %s in %s. " +
                                        "Likely switched to a newer concept. " +
                                        "Check for ASC 606 adoption.", entity, concept, lastSeen))
                        .status("pending")
                        .detectedAt(LocalDateTime.now())
                        .build();

                signals.add(signal);
                persistSignal(signal);
                signalQueue.publish(signal);
            }
        }

        log.info("Detected {} concept switch signals", signals.size());
        return signals;
    }

    /**
     * Runs all detectors and returns all signals found.
     */
    public List<MappingSignal> detectAll() {
        List<MappingSignal> all = new ArrayList<>();
        all.addAll(detectConceptDivergence());
        all.addAll(detectConceptSwitches());
        log.info("Total signals detected: {}", all.size());
        return all;
    }

    private void persistSignal(MappingSignal signal) {
        try {
            relationalDb.update("""
                            INSERT INTO mapping_signal
                                (signal_type, entity, filing_id, old_value,
                                 new_value, detected_at, status)
                            VALUES (?, ?, ?, ?, ?, ?, ?)
                            """,
                    signal.getSignalType(),
                    signal.getEntity(),
                    signal.getFilingId(),
                    signal.getOldValue(),
                    signal.getNewValue(),
                    Timestamp.valueOf(signal.getDetectedAt()),
                    signal.getStatus()
            );
            log.debug("Signal persisted: {}", signal.getSignalType());
        } catch (Exception e) {
            log.warn("Failed to persist signal: {}", e.getMessage());
        }
    }
}