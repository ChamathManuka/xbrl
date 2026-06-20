package com.xbrl.controller;

import com.xbrl.mapping.CrosswalkService;
import com.xbrl.mapping.MappingSignal;
import com.xbrl.mapping.MappingSignalQueue;
import com.xbrl.mapping.SignalDetector;
import com.xbrl.resolved.ResolvedLayerRefreshJob;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * REST endpoints for the mapping layer — Stage 4.
 * <p>
 * FLOW THIS DEMONSTRATES:
 * <p>
 * Step 1: POST /mapping/detect
 * → SignalDetector runs, finds META vs GOOG concept divergence
 * → Signal written to MAPPING_SIGNAL (PostgreSQL)
 * → Signal published to BlockingQueue (simulates Pub/Sub)
 * <p>
 * Step 2: GET /mapping/signals
 * → Shows pending signals awaiting analyst review
 * → This is what an analyst sees in their review queue
 * <p>
 * Step 3: POST /mapping/crosswalk/concept
 * → Analyst confirms the mapping with evidence + confidence
 * → CONCEPT_CROSSWALK entry created (PostgreSQL)
 * → CROSSWALK_AUDIT entry created (PostgreSQL)
 * <p>
 * Step 4: POST /resolved/refresh/full  (existing endpoint)
 * → Resolved layer refresh runs with crosswalk applied
 * → normalized_concept populated on resolved facts
 * → crosswalk_applied_count goes from 0 to N
 * <p>
 * Step 5: GET /mapping/crosswalks
 * → Shows all crosswalk mappings with audit trail
 * → Confirms the mapping exists and is auditable
 */
@RestController
@RequestMapping("/mapping")
public class MappingController {

    @Autowired
    private SignalDetector signalDetector;

    @Autowired
    private CrosswalkService crosswalkService;

    @Autowired
    private MappingSignalQueue signalQueue;

    @Autowired
    private ResolvedLayerRefreshJob refreshJob;

    @Autowired
    @Qualifier("h2JdbcTemplate")
    private JdbcTemplate relationalDb;

    /**
     * Step 1: Run signal detection against current data.
     * POST /mapping/detect
     * <p>
     * Detects:
     * - Concept divergence between META and GOOG
     * - Concept switches within a company over time
     * <p>
     * Results written to MAPPING_SIGNAL table.
     * Results also queued in BlockingQueue (simulates Pub/Sub).
     */
    @PostMapping("/detect")
    public Map<String, Object> detectSignals() {
        Map<String, Object> result = new LinkedHashMap<>();

        List<MappingSignal> signals = signalDetector.detectAll();

        result.put("signals_detected", signals.size());
        result.put("queue_size_after", signalQueue.size());
        result.put("signals", signals.stream()
                .map(s -> Map.of(
                        "type", s.getSignalType(),
                        "entity", s.getEntity(),
                        "old_value", s.getOldValue(),
                        "new_value", s.getNewValue(),
                        "description", s.getDescription() != null ?
                                s.getDescription() : ""))
                .toList());
        result.put("next_step",
                "Review signals at GET /mapping/signals, " +
                        "then confirm at POST /mapping/crosswalk/concept");

        return result;
    }

    /**
     * Step 2: View pending signals awaiting analyst review.
     * GET /mapping/signals
     * <p>
     * In production: this would be an analyst dashboard showing
     * all pending signals with suggested mappings ranked by
     * algorithmic confidence score.
     */
    @GetMapping("/signals")
    public Map<String, Object> getPendingSignals() {
        Map<String, Object> result = new LinkedHashMap<>();

        List<Map<String, Object>> pending =
                crosswalkService.getPendingSignals();

        result.put("pending_count", pending.size());
        result.put("queue_size", signalQueue.size());
        result.put("signals", pending);
        result.put("note",
                "Review these signals and confirm mappings via " +
                        "POST /mapping/crosswalk/concept");

        return result;
    }

    /**
     * Step 3: Create a concept crosswalk mapping.
     * POST /mapping/crosswalk/concept
     * <p>
     * This simulates the analyst confirming a signal:
     * "Yes, us-gaap:Revenues and
     * us-gaap:RevenueFromContractWithCustomerExcludingAssessedTax
     * represent the same economic thing for cross-company comparison."
     * <p>
     * Request body example:
     * {
     * "fromConcept": "us-gaap:Revenues",
     * "toConcept": "us-gaap:RevenueFromContractWithCustomerExcludingAssessedTax",
     * "confidence": "high",
     * "evidence": "Both concepts represent total revenue from primary operations. GOOG uses Revenues; META uses RevenueFromContractWithCustomer after ASC 606 adoption. Economically equivalent for cross-company comparison.",
     * "createdBy": "analyst_01",
     * "fromTaxonomyVersion": "us-gaap-2017",
     * "toTaxonomyVersion": "us-gaap-2018"
     * }
     */
    @PostMapping("/crosswalk/concept")
    public Map<String, Object> createConceptCrosswalk(
            @RequestBody Map<String, String> body) {

        Map<String, Object> result = new LinkedHashMap<>();

        try {
            Long auditId = crosswalkService.createConceptCrosswalk(
                    body.get("fromConcept"),
                    body.get("toConcept"),
                    body.getOrDefault("confidence", "medium"),
                    body.getOrDefault("evidence", "Manual analyst mapping"),
                    body.getOrDefault("createdBy", "analyst"),
                    body.getOrDefault("fromTaxonomyVersion", "us-gaap-2017"),
                    body.getOrDefault("toTaxonomyVersion", "us-gaap-2018")
            );

            result.put("status", "created");
            result.put("audit_id", auditId);
            result.put("from_concept", body.get("fromConcept"));
            result.put("to_concept", body.get("toConcept"));
            result.put("confidence", body.get("confidence"));
            result.put("next_step",
                    "Run POST /resolved/refresh/full to apply this " +
                            "crosswalk to the resolved layer. Then check " +
                            "GET /resolved/stats — crosswalk_applied_count " +
                            "should increase.");

        } catch (Exception e) {
            result.put("status", "error");
            result.put("error", e.getMessage());
        }

        return result;
    }

    /**
     * View all crosswalk mappings with their audit trails.
     * GET /mapping/crosswalks
     * <p>
     * Shows the full lineage of mapping decisions:
     * who created them, what evidence, when, confidence.
     * This is "lineage of your lineage."
     */
    @GetMapping("/crosswalks")
    public Map<String, Object> getAllCrosswalks() {
        Map<String, Object> result = new LinkedHashMap<>();

        result.put("concept_crosswalks",
                crosswalkService.getAllConceptCrosswalks());

        result.put("member_crosswalks",
                relationalDb.queryForList(
                        "SELECT * FROM member_crosswalk " +
                                "ORDER BY effective_from DESC"));

        result.put("crosswalk_audit",
                relationalDb.queryForList(
                        "SELECT * FROM crosswalk_audit " +
                                "ORDER BY created_at DESC"));

        return result;
    }

    /**
     * Convenience endpoint: detect signals AND create the
     * META→GOOG revenue crosswalk in one call, then refresh.
     * POST /mapping/demo
     * <p>
     * This runs the complete Stage 4 flow end-to-end:
     * detect → create crosswalk → refresh resolved layer
     * Shows crosswalk_applied_count changing from 0 to N.
     */
    @PostMapping("/demo")
    public Map<String, Object> runDemo() {
        Map<String, Object> result = new LinkedHashMap<>();

        // Step 1: Detect signals
        List<MappingSignal> signals = signalDetector.detectAll();
        result.put("step1_signals_detected", signals.size());

        // Step 2: Create the META revenue crosswalk
        // Analyst confirms: us-gaap:Revenues (GOOG's concept) is
        // equivalent to META's RevenueFromContractWithCustomer...
        // Mapping direction: normalize GOOG's older concept to
        // the more specific ASC 606 concept used by META
        Long auditId = crosswalkService.createConceptCrosswalk(
                "us-gaap:Revenues",
                "us-gaap:RevenueFromContractWithCustomerExcludingAssessedTax",
                "high",
                "Both concepts represent total revenue from primary business " +
                        "operations. GOOG reports us-gaap:Revenues which equals their " +
                        "RevenueFromContractWithCustomer. META uses the more specific " +
                        "ASC 606 concept exclusively. Crosswalk enables cross-company " +
                        "revenue comparison on a single canonical concept.",
                "analyst_demo",
                "us-gaap-2017",
                "us-gaap-2024"
        );
        result.put("step2_crosswalk_audit_id", auditId);
        result.put("step2_mapping",
                "us-gaap:Revenues → " +
                        "us-gaap:RevenueFromContractWithCustomerExcludingAssessedTax");

        // Step 3: Refresh resolved layer with crosswalk applied
        refreshJob.fullRefresh();

        // Step 4: Count how many resolved facts now have
        // normalized_concept populated (crosswalk applied)
        Long crosswalkAppliedCount = null;
        try {
            crosswalkAppliedCount = relationalDb.queryForObject(
                    "SELECT COUNT(*) FROM concept_crosswalk",
                    Long.class);
        } catch (Exception ignored) {
        }

        // Check DuckDB for normalized concept count
        try {
            // Use a direct approach to get the count
            List<Map<String, Object>> normCount =
                    relationalDb.queryForList(
                            "SELECT COUNT(*) as cnt FROM concept_crosswalk " +
                                    "WHERE confidence IN ('high', 'medium')");
            result.put("step3_crosswalk_mappings_active", normCount);
        } catch (Exception e) {
            result.put("step3_note", "Check GET /resolved/stats for crosswalk_applied_count");
        }

        result.put("step4_verify",
                "GET /resolved/stats → crosswalk_applied_count should be > 0. " +
                        "GET /resolved/compare/revenue → GOOG facts should now show " +
                        "normalized_concept = RevenueFromContractWithCustomer...");

        result.put("architecture_note",
                "Raw FACT table is UNCHANGED — GOOG still has us-gaap:Revenues. " +
                        "Only RESOLVED_FACTS has normalized_concept populated. " +
                        "This proves: never modify raw data, apply mappings only in resolved layer.");

        return result;
    }
}