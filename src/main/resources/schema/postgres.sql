-- =============================================================
-- H2 SCHEMA  (simulates Cloud SQL / PostgreSQL relational layer)
-- =============================================================
-- All CHECK constraints on single lines for H2 compatibility
-- AUTO_INCREMENT replaced with GENERATED ALWAYS AS IDENTITY
-- =============================================================

-- FILING table must come first — all other tables reference it
CREATE TABLE IF NOT EXISTS filing
(
    filing_id
    VARCHAR
    PRIMARY
    KEY,
    entity
    VARCHAR
    NOT
    NULL,
    form_type
    VARCHAR
    NOT
    NULL,
    filing_date
    DATE
    NOT
    NULL,
    report_period
    DATE
    NOT
    NULL,
    taxonomy_version
    VARCHAR
    NOT
    NULL,
    entity_name
    VARCHAR,
    ingested_at
    TIMESTAMP
    NOT
    NULL
    DEFAULT
    CURRENT_TIMESTAMP
);

-- PIPELINE_RUN: one row per pipeline execution
-- Maps to Spring Batch JobExecution at framework level
-- filing_id tells you WHAT was parsed
-- pipeline_version tells you HOW (which code version)
CREATE TABLE IF NOT EXISTS pipeline_run
(
    pipeline_id
    VARCHAR
    PRIMARY
    KEY,
    pipeline_version
    VARCHAR
    NOT
    NULL,
    filing_id
    VARCHAR
    NOT
    NULL
    REFERENCES
    filing
(
    filing_id
),
    started_at TIMESTAMP NOT NULL,
    completed_at TIMESTAMP,
    facts_produced INTEGER DEFAULT 0,
    facts_rejected INTEGER DEFAULT 0,
    dimensions_produced INTEGER DEFAULT 0,
    quality_flags_raised INTEGER DEFAULT 0,
    status VARCHAR NOT NULL DEFAULT 'RUNNING',
    failure_reason VARCHAR
    );

-- FACT_QUALITY: validation results — never silently drop bad data
-- Two categories: syntax (spec violations) + semantic (business logic)
-- Downstream consumers decide how to handle flagged facts
CREATE TABLE IF NOT EXISTS fact_quality
(
    id
    BIGINT
    GENERATED
    ALWAYS AS
    IDENTITY
    PRIMARY
    KEY,
    fact_id
    VARCHAR
    NOT
    NULL,
    filing_id
    VARCHAR
    NOT
    NULL
    REFERENCES
    filing
(
    filing_id
),
    check_category VARCHAR NOT NULL CHECK
(
    check_category
    IN
(
    'syntax',
    'semantic'
)),
    check_type VARCHAR NOT NULL,
    severity VARCHAR NOT NULL CHECK
(
    severity
    IN
(
    'error',
    'warning',
    'info'
)),
    description VARCHAR NOT NULL,
    checked_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    resolved BOOLEAN DEFAULT FALSE,
    resolution_note VARCHAR
    );

-- FILING_AMENDMENT: explicit supersession between filings
-- Priority: 10-K/A > 10-K > 10-Q/A > 10-Q
-- Applied PER FACT not per filing — amendment may only correct some facts
CREATE TABLE IF NOT EXISTS filing_amendment
(
    id
    BIGINT
    GENERATED
    ALWAYS AS
    IDENTITY
    PRIMARY
    KEY,
    original_filing_id
    VARCHAR
    NOT
    NULL
    REFERENCES
    filing
(
    filing_id
),
    amendment_filing_id VARCHAR NOT NULL REFERENCES filing
(
    filing_id
),
    amendment_type VARCHAR NOT NULL,
    filed_at DATE NOT NULL,
    facts_changed INTEGER DEFAULT 0,
    description VARCHAR
    );

-- FILING_RETRACTION: full filing withdrawal
-- Facts from retracted filings NEVER deleted from DuckDB raw layer
-- Resolved layer excludes them by joining this table
CREATE TABLE IF NOT EXISTS filing_retraction
(
    id
    BIGINT
    GENERATED
    ALWAYS AS
    IDENTITY
    PRIMARY
    KEY,
    filing_id
    VARCHAR
    NOT
    NULL
    REFERENCES
    filing
(
    filing_id
),
    retracted_at TIMESTAMP NOT NULL,
    reason VARCHAR NOT NULL,
    retracted_by VARCHAR NOT NULL,
    replacement_filing_id VARCHAR
    );

-- CROSSWALK_AUDIT: audit trail for ALL crosswalk mapping decisions
-- Shared across concept/member/entity crosswalks via mapping_type
-- Crosswalk mappings are JUDGMENT CALLS not ground truth
-- This is "lineage of your lineage" — meta-lineage
CREATE TABLE IF NOT EXISTS crosswalk_audit
(
    id
    BIGINT
    GENERATED
    ALWAYS AS
    IDENTITY
    PRIMARY
    KEY,
    mapping_type
    VARCHAR
    NOT
    NULL
    CHECK (
    mapping_type
    IN
(
    'concept',
    'member',
    'entity'
)),
    from_value VARCHAR NOT NULL,
    to_value VARCHAR NOT NULL,
    created_by VARCHAR NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    evidence VARCHAR NOT NULL,
    confidence VARCHAR NOT NULL CHECK
(
    confidence
    IN
(
    'high',
    'medium',
    'low'
)),
    superseded_by BIGINT
    );

-- CONCEPT_CROSSWALK: maps deprecated/renamed concepts across taxonomy versions
-- e.g. us-gaap:SalesRevenueNet (2017) -> us-gaap:RevenueFromContractWithCustomer (2018)
-- Never modify raw facts — apply crosswalk only in resolved/query layer
CREATE TABLE IF NOT EXISTS concept_crosswalk
(
    id
    BIGINT
    GENERATED
    ALWAYS AS
    IDENTITY
    PRIMARY
    KEY,
    from_concept
    VARCHAR
    NOT
    NULL,
    to_concept
    VARCHAR
    NOT
    NULL,
    from_taxonomy_version
    VARCHAR
    NOT
    NULL,
    to_taxonomy_version
    VARCHAR
    NOT
    NULL,
    relationship
    VARCHAR
    NOT
    NULL,
    confidence
    VARCHAR
    NOT
    NULL
    CHECK (
    confidence
    IN
(
    'high',
    'medium',
    'low'
)),
    effective_date DATE NOT NULL,
    audit_id BIGINT REFERENCES crosswalk_audit
(
    id
)
    );

-- MEMBER_CROSSWALK: maps old dimension members to new ones after restructuring
-- e.g. meta:CoreBusinessMember -> meta:FamilyOfAppsMember (segment split)
-- Enables adjusted time series without modifying raw facts
CREATE TABLE IF NOT EXISTS member_crosswalk
(
    id
    BIGINT
    GENERATED
    ALWAYS AS
    IDENTITY
    PRIMARY
    KEY,
    entity
    VARCHAR
    NOT
    NULL,
    from_member
    VARCHAR
    NOT
    NULL,
    to_member
    VARCHAR
    NOT
    NULL,
    dimension
    VARCHAR
    NOT
    NULL,
    effective_from
    DATE
    NOT
    NULL,
    relationship
    VARCHAR
    NOT
    NULL,
    coverage_pct
    DECIMAL
(
    5,
    2
),
    source VARCHAR NOT NULL,
    confidence VARCHAR NOT NULL CHECK
(
    confidence
    IN
(
    'high',
    'medium',
    'low'
)),
    audit_id BIGINT REFERENCES crosswalk_audit
(
    id
)
    );

-- ENTITY_CROSSWALK: maps entity identifiers across acquisitions/reincorporations
-- Three scenarios: name change (same CIK), acquisition (different CIK),
-- reincorporation (different CIK)
CREATE TABLE IF NOT EXISTS entity_crosswalk
(
    id
    BIGINT
    GENERATED
    ALWAYS AS
    IDENTITY
    PRIMARY
    KEY,
    from_entity
    VARCHAR
    NOT
    NULL,
    to_entity
    VARCHAR
    NOT
    NULL,
    relationship
    VARCHAR
    NOT
    NULL
    CHECK (
    relationship
    IN
(
    'name-change',
    'acquired-by',
    'reincorporation'
)),
    effective_from DATE NOT NULL,
    source VARCHAR NOT NULL,
    confidence VARCHAR NOT NULL CHECK
(
    confidence
    IN
(
    'high',
    'medium',
    'low'
)),
    audit_id BIGINT REFERENCES crosswalk_audit
(
    id
)
    );

-- MAPPING_SIGNAL: raw signals detected during ingestion
-- Signals MAY indicate a crosswalk is needed — not automatic
-- Human or downstream process reviews and decides
-- In production: also published to Cloud Pub/Sub
-- Here: Java BlockingQueue simulates Pub/Sub, this table is the audit record
CREATE TABLE IF NOT EXISTS mapping_signal
(
    id
    BIGINT
    GENERATED
    ALWAYS AS
    IDENTITY
    PRIMARY
    KEY,
    signal_type
    VARCHAR
    NOT
    NULL,
    entity
    VARCHAR
    NOT
    NULL,
    filing_id
    VARCHAR
    NOT
    NULL,
    old_value
    VARCHAR,
    new_value
    VARCHAR,
    detected_at
    TIMESTAMP
    NOT
    NULL
    DEFAULT
    CURRENT_TIMESTAMP,
    status
    VARCHAR
    NOT
    NULL
    DEFAULT
    'pending'
    CHECK (
    status
    IN
(
    'pending',
    'crosswalk_created',
    'dismissed'
)),
    resolved_crosswalk_id BIGINT,
    resolved_at TIMESTAMP
    );

-- CURRENCY_CONVERSION: normalized currency values
-- ONE table with rate_source column — NOT separate tables per source
-- Multiple rows per fact when multiple sources tracked
-- rate_source IS the lineage signal distinguishing sources
CREATE TABLE IF NOT EXISTS currency_conversion
(
    id
    BIGINT
    GENERATED
    ALWAYS AS
    IDENTITY
    PRIMARY
    KEY,
    fact_id
    VARCHAR
    NOT
    NULL,
    from_unit
    VARCHAR
    NOT
    NULL,
    to_unit
    VARCHAR
    NOT
    NULL,
    rate
    DECIMAL
(
    20,
    10
) NOT NULL,
    rate_date DATE NOT NULL,
    rate_source VARCHAR NOT NULL,
    converted_value DOUBLE PRECISION NOT NULL,
    converted_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
    );

-- =============================================================
-- INDEXES
-- =============================================================
CREATE INDEX IF NOT EXISTS idx_filing_entity ON filing(entity);
CREATE INDEX IF NOT EXISTS idx_filing_period ON filing(report_period);
CREATE INDEX IF NOT EXISTS idx_pipeline_filing ON pipeline_run(filing_id);
CREATE INDEX IF NOT EXISTS idx_quality_fact ON fact_quality(fact_id);
CREATE INDEX IF NOT EXISTS idx_quality_filing ON fact_quality(filing_id);
CREATE INDEX IF NOT EXISTS idx_quality_severity ON fact_quality(severity);
CREATE INDEX IF NOT EXISTS idx_signal_status ON mapping_signal(status);
CREATE INDEX IF NOT EXISTS idx_signal_entity ON mapping_signal(entity);
CREATE INDEX IF NOT EXISTS idx_concept_xwalk_from ON concept_crosswalk(from_concept);
CREATE INDEX IF NOT EXISTS idx_member_xwalk_entity ON member_crosswalk(entity, from_member);
