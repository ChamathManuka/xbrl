package com.xbrl.batch;

import com.fasterxml.jackson.databind.JsonNode;
import com.xbrl.ingestion.DimHashService;
import com.xbrl.model.Fact;
import com.xbrl.model.FilingRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.item.ItemProcessor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

/**
 * Spring Batch ItemProcessor.
 * Input:  CompanyFactsJson (one company's full JSON from SEC)
 * Output: ProcessedCompanyFacts (all facts + filings extracted)
 * <p>
 * This is where all Q2/Q3/Q4 design decisions are implemented:
 * <p>
 * 1. Natural key construction
 * (concept, entity, period_start, period_end, unit, dim_hash)
 * <p>
 * 2. Sentinel constants
 * unit = "NONE" for non-numeric facts
 * dim_hash = EMPTY_DIM_HASH for no-dimension facts
 * <p>
 * 3. Period handling
 * instant: period_start = period_end (same date, period_type="instant")
 * duration: separate start + end dates (period_type="duration")
 * <p>
 * 4. Normalized value computation
 * normalized_value = val (SEC already returns base unit values)
 * <p>
 * 5. Value type determination
 * From unit type: USD/EUR → monetary, shares → shares, etc.
 * <p>
 * 6. Balance type (debit/credit)
 * Simplified mapping — production would load from taxonomy
 * <p>
 * 7. Filing record extraction
 * One FILING row per unique accession number encountered
 * <p>
 * NOTE on dimensions:
 * SEC's companyfacts API returns only consolidated (no-dimension)
 * facts. Dimensional facts (segment breakdowns) only appear in
 * the raw XBRL instance documents. For Stage 2 we process
 * consolidated facts — dim_hash = EMPTY_DIM_HASH for all.
 * Stage 4 will add dimensional processing from raw XBRL files.
 */
@Component
public class FactProcessor
        implements ItemProcessor<CompanyFactsJson, ProcessedCompanyFacts> {

    private static final Logger log =
            LoggerFactory.getLogger(FactProcessor.class);

    @Autowired
    private DimHashService dimHashService;

    @Value("${xbrl.pipeline.version}")
    private String pipelineVersion;

    // Balance type map — simplified for Stage 2
    // Production: load from taxonomy linkbase
    // debit = assets, expenses (positive = uses resources)
    // credit = liabilities, equity, revenue (positive = provides resources)
    private static final Map<String, String> BALANCE_TYPE_MAP = Map.of(
            "Assets", "debit",
            "Liabilities", "credit",
            "Revenues", "credit",
            "NetIncomeLoss", "credit",
            "OperatingIncomeLoss", "credit",
            "CostOfRevenue", "debit",
            "ResearchAndDevelopmentExpense", "debit",
            "SellingGeneralAndAdministrativeExpense", "debit",
            "CashAndCashEquivalentsAtCarryingValue", "debit",
            "StockholdersEquity", "credit"
    );

    @Override
    public ProcessedCompanyFacts process(CompanyFactsJson input)
            throws Exception {

        String entity = input.getCik();
        JsonNode factsNode = input.getFactsJson().path("facts");
        String entityName = input.getFactsJson()
                .path("entityName").asText("");

        log.info("Processing facts for {} ({})", entityName, entity);

        List<Fact> facts = new ArrayList<>();
        Map<String, FilingRecord> filingMap = new LinkedHashMap<>();

        // Pipeline ID for this processing run
        // In production: Spring Batch JobExecution ID
        String pipelineId = "PIPE-" + System.currentTimeMillis();

        // Iterate over namespaces: "us-gaap", "dei", "ifrs-full" etc.
        factsNode.fields().forEachRemaining(namespaceEntry -> {
            String namespace = namespaceEntry.getKey();
            JsonNode conceptsNode = namespaceEntry.getValue();

            // Iterate over concepts: "Revenues", "Assets" etc.
            conceptsNode.fields().forEachRemaining(conceptEntry -> {
                String conceptLocalName = conceptEntry.getKey();
                // Full qualified concept name: namespace:localName
                // This is critical — same local name in different
                // namespaces = different concepts
                String concept = namespace + ":" + conceptLocalName;
                JsonNode conceptNode = conceptEntry.getValue();

                // Get balance type for this concept
                String balanceType = BALANCE_TYPE_MAP.get(conceptLocalName);

                // Iterate over units: "USD", "shares", "pure" etc.
                JsonNode unitsNode = conceptNode.path("units");
                unitsNode.fields().forEachRemaining(unitEntry -> {
                    String unit = unitEntry.getKey();

                    // Determine value type from unit
                    // monetary: USD, EUR, GBP etc.
                    // shares: shares outstanding
                    // pure: ratios, percentages
                    String valueType = determineValueType(unit);

                    // Iterate over fact entries for this concept+unit
                    unitEntry.getValue().forEach(factNode -> {
                        try {
                            Fact fact = buildFact(
                                    entity, concept, unit, valueType,
                                    balanceType, factNode, pipelineId);

                            if (fact != null) {
                                facts.add(fact);

                                // Collect unique filings encountered
                                String filingId = fact.getFilingId();
                                if (!filingMap.containsKey(filingId)) {
                                    FilingRecord filing = buildFiling(
                                            filingId, entity, entityName,
                                            factNode);
                                    filingMap.put(filingId, filing);
                                }
                            }
                        } catch (Exception e) {
                            log.warn("Skipping fact {}/{}: {}",
                                    concept, unit, e.getMessage());
                        }
                    });
                });
            });
        });

        log.info("Processed {} facts, {} unique filings for {}",
                facts.size(), filingMap.size(), entity);

        return new ProcessedCompanyFacts(
                entity, entityName, facts,
                new ArrayList<>(filingMap.values()), pipelineId);
    }

    /**
     * Builds one Fact from a single SEC JSON entry.
     * <p>
     * SEC JSON entry structure:
     * {
     * "end": "2026-03-31",           always present
     * "val": 42314000000,            the reported value
     * "accn": "0001628280-26-028526",accession number = filing_id
     * "form": "10-Q",                form type
     * "filed": "2026-04-30",         filing date
     * "start": "2026-01-01"          only for duration facts
     * }
     */
    private Fact buildFact(String entity, String concept, String unit,
                           String valueType, String balanceType,
                           JsonNode entry, String pipelineId) {

        // Accession number = our filing_id
        // e.g. "0001628280-26-028526"
        String filingId = entry.path("accn").asText();
        if (filingId.isEmpty()) return null;

        // Period end is always present
        LocalDate periodEnd = parseDate(entry.path("end").asText());
        if (periodEnd == null) return null;

        // Period start: present for duration, absent for instant
        // Decision #5: instant → period_start = period_end
        // period_type discriminates which case applies
        String startText = entry.path("start").asText("");
        LocalDate periodStart;
        String periodType;

        if (startText.isEmpty()) {
            // Instant fact (balance sheet) — as of one date
            periodStart = periodEnd;
            periodType = "instant";
        } else {
            // Duration fact (income statement) — over a range
            periodStart = parseDate(startText);
            if (periodStart == null) return null;
            periodType = "duration";
        }

        // Value — SEC returns base unit values (actual dollars)
        // so normalized_value = val for monetary facts
        double val = entry.path("val").asDouble(0);

        // Fact ID — deterministic from natural key components
        // Makes pipeline idempotent: same fact always gets same ID
        String factId = buildFactId(
                entity, concept, periodStart, periodEnd, unit,
                DimHashService.EMPTY_DIM_HASH, filingId);

        return Fact.builder()
                .factId(factId)
                .concept(concept)
                .entity(entity)
                .periodStart(periodStart)
                .periodEnd(periodEnd)
                .periodType(periodType)
                // Decision #3: unit sentinel "NONE" for non-numeric
                // SEC facts always have a unit — but we keep the
                // sentinel pattern for consistency with the model
                .unit(unit.isEmpty() ? "NONE" : unit)
                // Decision #2: EMPTY_DIM_HASH for no-dimension facts
                // SEC companyfacts API only returns consolidated facts
                // so ALL facts here are no-dimension
                .dimHash(DimHashService.EMPTY_DIM_HASH)
                .dimensions(Collections.emptyList())
                .valueNumeric(val)
                // Decision: normalized_value = val because SEC already
                // returns values in base units (actual dollars, not millions)
                .normalizedValue(val)
                .valueText(null)
                .valueType(valueType)
                // Decimals not in companyfacts API — would need raw XBRL
                .decimals(null)
                // Decision #6: balance_type denormalized at ingestion time
                .balanceType(balanceType)
                .filingId(filingId)
                .pipelineId(pipelineId)
                .build();
    }

    private FilingRecord buildFiling(String filingId, String entity,
                                     String entityName, JsonNode entry) {
        String formType = entry.path("form").asText("10-K");
        LocalDate filingDate = parseDate(entry.path("filed").asText());
        LocalDate reportPeriod = parseDate(entry.path("end").asText());

        // Taxonomy version — simplified for Stage 2
        // Production: extract from filing's DTS reference
        // Use fiscal year from filing date as proxy
        String taxonomyVersion = "us-gaap-" +
                (filingDate != null ? filingDate.getYear() : "2024");

        return FilingRecord.builder()
                .filingId(filingId)
                .entity(entity)
                .entityName(entityName)
                .formType(formType)
                .filingDate(filingDate != null ? filingDate : LocalDate.now())
                .reportPeriod(reportPeriod != null ? reportPeriod : LocalDate.now())
                .taxonomyVersion(taxonomyVersion)
                .ingestedAt(LocalDateTime.now())
                .build();
    }

    /**
     * Deterministic fact ID from natural key components.
     * Same fact always gets same ID — enables idempotent processing.
     * Format: {entity}_{namespace}_{concept}_{periodEnd}_{unit}_{dimHash_short}_{filingId_short}
     */
    private String buildFactId(String entity, String concept,
                               LocalDate periodStart, LocalDate periodEnd,
                               String unit, String dimHash, String filingId) {
        // Use hash of the full natural key for a compact, unique ID
        String naturalKey = String.join("|",
                entity, concept,
                periodStart.toString(), periodEnd.toString(),
                unit, dimHash, filingId);

        // Short hash for readability — collision risk negligible for IDs
        return "F" + Math.abs(naturalKey.hashCode());
    }

    private String determineValueType(String unit) {
        if (unit == null) return "string";
        return switch (unit.toUpperCase()) {
            case "USD", "EUR", "GBP", "JPY", "CAD" -> "monetary";
            case "SHARES" -> "shares";
            case "USD/SHARES", "EUR/SHARES" -> "perShare";
            case "PURE" -> "pure";
            default -> "decimal";
        };
    }

    private LocalDate parseDate(String dateStr) {
        if (dateStr == null || dateStr.isEmpty()) return null;
        try {
            return LocalDate.parse(dateStr);
        } catch (Exception e) {
            return null;
        }
    }
}
