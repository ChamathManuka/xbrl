package com.xbrl.model;

import lombok.Builder;
import lombok.Data;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * Represents one SEC filing — the anchor for all provenance.
 * Maps to: FILING table in H2 (relational layer).
 * <p>
 * Every Fact references a filing_id which points here.
 * taxonomy_version lives here (not on Fact) because all facts
 * within one filing share the same taxonomy version.
 * <p>
 * entity is ALSO on Fact (deliberate denormalization) because
 * entity must be in Fact's natural key constraint — which must
 * be enforceable on the FACT table alone without a cross-DB join.
 */
@Data
@Builder
public class FilingRecord {

    /**
     * SEC accession number — globally unique per filing.
     * Format: {CIK}-{year}-{sequence}
     * e.g. "0001628280-26-028526"
     * <p>
     * This is our idempotency key:
     * Before processing: IF EXISTS in FILING table → skip
     * IF NOT EXISTS → process
     * No Redis needed — this DB check is sufficient at our scale.
     */
    private String filingId;

    /**
     * CIK-prefixed entity identifier.
     * Format: "CIK:{10-digit-CIK}"
     * e.g. "CIK:0001326801"
     * Must match entity on all FACT rows for this filing.
     */
    private String entity;

    /**
     * Filing form type.
     * '10-Q', '10-K', '10-Q/A', '10-K/A', '8-K', etc.
     * <p>
     * Used in amendment priority resolution (resolved layer):
     * 10-K/A > 10-K > 10-Q/A > 10-Q
     * Priority applied PER FACT — not per filing.
     * An amendment may only correct some facts, leaving others
     * to be sourced from the original filing.
     */
    private String formType;

    /**
     * When SEC received this filing.
     * This is the TRANSACTION TIME in the bi-temporal model:
     * "when was this fact known to the world"
     * Used to answer: "what did we know about Q1 2025 revenue
     * as of May 2025?" (before any amendments)
     */
    private LocalDate filingDate;

    /**
     * The financial period this filing covers.
     * e.g. 2026-03-31 for a Q1 2026 10-Q
     * This is the VALID TIME domain endpoint in bi-temporal model:
     * "what period does this data describe"
     */
    private LocalDate reportPeriod;

    /**
     * Which taxonomy DTS was active for this filing.
     * e.g. "us-gaap-2024", "us-gaap-2025"
     * <p>
     * Critical for:
     * - Label resolution (always resolve from filing-time taxonomy)
     * - Hypercube validation (valid dimensions at filing time)
     * - Calculation validation (roll-up math at filing time)
     * - Detecting semantic drift (same concept, different meaning)
     * <p>
     * NOT stored on Fact because it doesn't vary per fact
     * within a filing. Resolved via: fact.filing_id → filing.taxonomy_version
     */
    private String taxonomyVersion;

    /**
     * Company name at time of filing (from DEI facts).
     * e.g. "Meta Platforms, Inc."
     * Note: name changes don't change CIK — the ENTITY_CROSSWALK
     * table documents name change events.
     */
    private String entityName;

    /**
     * When our system ingested this filing.
     */
    private LocalDateTime ingestedAt;
}
