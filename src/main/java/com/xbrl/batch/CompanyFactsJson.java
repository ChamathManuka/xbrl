package com.xbrl.batch;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.AllArgsConstructor;
import lombok.Data;

/**
 * Wrapper DTO passed from SecFetchReader to FactProcessor.
 * <p>
 * Spring Batch pipeline:
 * SecFetchReader → CompanyFactsJson → FactProcessor → List<Fact> → FactWriter
 * <p>
 * One instance per company — carries the full JSON blob
 * from SEC EDGAR along with company identity metadata.
 * <p>
 * The full JSON contains ALL concepts, ALL filings, ALL periods
 * for one company — the processor will explode this into
 * individual Fact objects (one per reported value).
 */
@Data
@AllArgsConstructor
public class CompanyFactsJson {

    /**
     * CIK-prefixed entity identifier.
     * e.g. "CIK0001326801"
     * Will become fact.entity for all facts from this company.
     */
    private String cik;

    /**
     * Company name at time of fetch.
     * e.g. "Meta Platforms Inc"
     * Stored on FILING.entity_name — not on individual facts.
     */
    private String entityName;

    /**
     * Full SEC companyfacts JSON for this company.
     * Structure:
     * {
     * "cik": 1326801,
     * "entityName": "Meta Platforms, Inc.",
     * "facts": {
     * "us-gaap": {
     * "Revenues": {
     * "label": "...",
     * "units": {
     * "USD": [
     * { "end": "2026-03-31", "val": 42314000000,
     * "accn": "0001628280-26-028526",
     * "form": "10-Q", "filed": "2026-04-30" }
     * ]
     * }
     * }
     * }
     * }
     * }
     */
    private JsonNode factsJson;
}
