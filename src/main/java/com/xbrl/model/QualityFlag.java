package com.xbrl.model;

import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * Represents a validation issue detected on a Fact.
 * Maps to: FACT_QUALITY table in H2 (relational layer).
 * <p>
 * Core principle: NEVER silently drop bad data.
 * Flag it and let downstream consumers decide:
 * - Use only facts with no quality flags (strictest)
 * - Use all facts with flags visible (default for analysis)
 * - Use all facts and handle quality in their own layer
 * <p>
 * Two categories:
 * SYNTAX  — the XBRL/XML structure violates the spec
 * SEMANTIC — the XML is valid but data makes no business sense
 */
@Data
@Builder
public class QualityFlag {

    /**
     * Which fact has this issue.
     * FK to FACT table in DuckDB.
     */
    private String factId;

    /**
     * Which filing (for filtering without joining fact table).
     * FK to FILING table in H2.
     */
    private String filingId;

    /**
     * 'syntax' or 'semantic'
     * <p>
     * Syntax examples:
     * - duplicate_fact: same natural key appears twice in one filing
     * - invalid_member: member not in declared domain for this axis
     * - missing_context: fact references non-existent context ID
     * - calculation_inconsistency: children don't sum to parent
     * within decimals tolerance
     * <p>
     * Semantic examples:
     * - negative_revenue: revenue reported as negative value
     * - period_jump: value 10x+ different from prior period
     * - implausible_value: value outside expected range for concept type
     */
    private String checkCategory;

    /**
     * Specific check type within the category.
     * See checkCategory javadoc for examples.
     */
    private String checkType;

    /**
     * 'error'   — fact should not be trusted for analysis
     * 'warning' — fact may be usable, but investigate
     * 'info'    — informational, no impact on trust
     */
    private String severity;

    /**
     * Human-readable description of what was wrong.
     * e.g. "Children sum to 42100000000, parent reports
     * 42300000000, difference 200000000 exceeds
     * tolerance of 500000 (decimals=-6)"
     */
    private String description;

    /**
     * When this validation ran.
     */
    private LocalDateTime checkedAt;
}
