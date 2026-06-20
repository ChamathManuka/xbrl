package com.xbrl.model;

import lombok.Builder;
import lombok.Data;

import java.time.LocalDate;
import java.util.List;

/**
 * Represents one XBRL Fact — the smallest meaningful unit
 * of reported financial data.
 * <p>
 * Formula: Fact = Concept + Context(entity, period, dimensions)
 * + Unit + Value + Decimals + Provenance
 * <p>
 * Maps to: FACT table in DuckDB (columnar layer)
 * Related: FactDimension rows in FACT_DIMENSION table (0..* per fact)
 */
@Data
@Builder
public class Fact {

    // ---- IDENTITY ----

    /**
     * System-generated unique ID for this fact row.
     * Format: {entity}_{concept_local}_{period_end}_{dim_hash_short}
     * e.g. "CIK0001326801_Revenues_20260331_e3b0c44"
     */
    private String factId;

    // ---- NATURAL KEY COLUMNS (no NULLs — sentinel constants used) ----

    /**
     * Fully qualified concept name: namespace:localName
     * e.g. "us-gaap:Revenues", "meta:FamilyOfAppsRevenue"
     * Namespace MUST be preserved — same local name in different
     * namespaces are different concepts.
     */
    private String concept;

    /**
     * Entity identifier with scheme prefix.
     * Format: "CIK:{10-digit-CIK}"
     * e.g. "CIK:0001326801" for Meta
     * Scheme prefix ensures cross-jurisdiction uniqueness.
     * Deliberate denormalization from FilingRecord.entity —
     * needed here for natural key constraint on FACT table.
     */
    private String entity;

    /**
     * Period start date.
     * For duration facts: actual start date (e.g. 2026-01-01)
     * For instant facts: SAME as periodEnd (sentinel — never null)
     * period_type distinguishes which interpretation applies.
     */
    private LocalDate periodStart;

    /**
     * Period end date.
     * For duration: actual end date (e.g. 2026-03-31)
     * For instant: the "as of" date (e.g. 2026-03-31)
     */
    private LocalDate periodEnd;

    /**
     * 'duration' — income statement / cash flow facts
     * (reported over a time range)
     * 'instant'  — balance sheet facts
     * (reported as of a single date)
     * periodStart = periodEnd for these
     */
    private String periodType;

    /**
     * Unit of measurement.
     * 'USD', 'EUR', 'shares', 'USD/shares', 'pure' (ratios)
     * Sentinel: 'NONE' for non-numeric facts (never null —
     * null would break natural key UNIQUE constraint)
     */
    private String unit;

    /**
     * SHA-256 hash of the canonicalized dimension set.
     * Canonicalization: sort dimension→member pairs alphabetically
     * before hashing to ensure order-independence.
     * <p>
     * Purpose: collapse variable-length dimension set into
     * one fixed-width value for natural key enforcement.
     * <p>
     * Sentinel: SHA256("") constant for no-dimension facts
     * (never null — same reason as unit)
     * <p>
     * Computed by DimHashService at ingestion time.
     */
    private String dimHash;

    // ---- VALUE COLUMNS (nullable based on value_type) ----

    /**
     * Numeric value exactly as reported in the filing.
     * e.g. 42300 (with decimals=-6, meaning millions)
     * NULL for non-numeric facts (strings, dates, booleans)
     */
    private Double valueNumeric;

    /**
     * Value normalized to base units at ingestion time.
     * e.g. 42300 * 10^6 = 42300000000 (actual dollars)
     * Formula: normalizedValue = valueNumeric * 10^(-decimals)
     * Stored once at ingestion — not recomputed on every query.
     * NULL for non-numeric facts.
     */
    private Double normalizedValue;

    /**
     * String/date/boolean value for non-numeric facts.
     * e.g. "--12-31" for fiscal year end date
     * NULL for numeric facts.
     */
    private String valueText;

    /**
     * Type from taxonomy concept definition:
     * 'monetary', 'string', 'date', 'boolean', 'integer',
     * 'decimal', 'shares', 'perShare', 'pure'
     * Never null — always derivable from concept definition.
     */
    private String valueType;

    /**
     * Rounding tolerance from the filing.
     * decimals=-6 → accurate to nearest million
     * decimals=-3 → accurate to nearest thousand
     * decimals=0  → accurate to the dollar
     * Used in calculation validation:
     * |parent - sum(children)| <= max(0.5 * 10^(-decimals))
     * NULL for non-numeric facts.
     */
    private Integer decimals;

    /**
     * Sign convention from taxonomy concept definition.
     * 'debit'  → positive value adds to assets/expenses
     * 'credit' → positive value adds to liabilities/equity/revenue
     * NULL for non-numeric facts.
     * <p>
     * Denormalized from taxonomy onto fact at ingestion time
     * to avoid joining taxonomy on every calculation query.
     * If taxonomy changes balance type (rare), pipeline_id
     * enables targeted reprocessing of affected facts.
     */
    private String balanceType;

    // ---- PROVENANCE COLUMNS ----

    /**
     * Accession number of the filing this fact came from.
     * e.g. "0001628280-26-028526"
     * FK to FILING table in H2 (logical — enforced at app layer,
     * not as DB constraint across DuckDB→H2)
     */
    private String filingId;

    /**
     * Which pipeline run produced this fact row.
     * FK to PIPELINE_RUN table in H2.
     * Enables: find all facts produced by a buggy pipeline version
     * → targeted reprocessing of only those facts.
     */
    private String pipelineId;

    // ---- RELATED DIMENSIONS ----

    /**
     * Zero to many dimension→member pairs for this fact.
     * Stored separately in FACT_DIMENSION table.
     * Carried here transiently during processing —
     * not persisted in FACT table itself.
     * <p>
     * Zero items → default/consolidated fact (no dimensional slice)
     * One item   → one-dimensional fact (e.g. by segment)
     * N items    → N-dimensional fact (e.g. by segment AND geography)
     */
    private List<FactDimension> dimensions;
}
