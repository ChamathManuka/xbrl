package com.xbrl.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Represents one dimension→member pair for a Fact.
 * Maps to: FACT_DIMENSION table in DuckDB.
 * <p>
 * Relationship to Fact: 0..* (zero to many per fact)
 * - Zero rows  = default/consolidated fact
 * (no dimensional breakdown — total/consolidated value)
 * - One row    = one-dimensional fact
 * (e.g. revenue for Family of Apps segment only)
 * - Two rows   = two-dimensional fact
 * (e.g. revenue for Family of Apps segment, US geography)
 * <p>
 * Table primary key: (fact_id, dimension) — composite
 * NOT (fact_id, dimension, member) — that would allow two different
 * members on the same axis for one fact, which is logically invalid.
 * <p>
 * Null handling: dimension and member are never null.
 * Zero rows in this table (not null rows) represents "no dimensions."
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class FactDimension {

    /**
     * FK to Fact — links this dimension to its parent fact.
     */
    private String factId;

    /**
     * The axis being sliced along.
     * May be a standard SRT axis (reusable across companies):
     * e.g. "srt:ProductOrServiceAxis"
     * "us-gaap:StatementGeographicalAxis"
     * Or a company-specific custom axis (rare):
     * e.g. "meta:RevenueSegmentAxis"
     * <p>
     * The axis name always ends in "Axis" by convention.
     * "Dimension" and "Axis" are interchangeable terms —
     * "Axis" is the naming convention suffix on the XML element.
     */
    private String dimension;

    /**
     * The specific value on this axis for this fact.
     * For standard axes, members are usually company-defined
     * in the extension taxonomy:
     * e.g. "meta:FamilyOfAppsMember"
     * "meta:RealityLabsMember"
     * Sometimes members are also standardized:
     * e.g. "srt:AmericasMember"
     * "country:US"
     * <p>
     * Member names always end in "Member" by convention.
     * Each member is part of a Domain — the full set of
     * allowed values for its dimension.
     */
    private String member;
}
