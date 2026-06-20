-- =============================================================
-- DUCKDB SCHEMA  (simulates BigQuery columnar layer)
-- =============================================================
-- In production: BigQuery, partitioned by period_end,
--                clustered by entity + concept
-- Locally: DuckDB file at data/xbrl_facts.duckdb
-- =============================================================


-- =============================================================
-- FACT TABLE
-- The core of the system. One row per reported fact.
-- Append-only — never updated after insert.
--
-- Natural key: (concept, entity, period_start, period_end,
--               unit, dim_hash)
-- No NULLs in natural key columns — sentinel constants used:
--   unit     = 'NONE'   for non-numeric facts
--   dim_hash = SHA256('') for no-dimension facts
--
-- In BigQuery: partitioned by period_end (date),
--              clustered by entity, concept
-- =============================================================
CREATE TABLE IF NOT EXISTS fact
(

    -- Primary key (system generated)
    fact_id
    VARCHAR
    NOT
    NULL,

    -- ---- NATURAL KEY COLUMNS (no NULLs allowed) ----

    -- What: concept namespace + local name
    -- e.g. 'us-gaap:Revenues' or 'meta:FamilyOfAppsRevenue'
    -- Namespace matters: same local name in different namespaces
    -- are different concepts
    concept
    VARCHAR
    NOT
    NULL,

    -- Who: entity identifier + scheme combined
    -- e.g. 'CIK:0001326801'
    -- Scheme prefix ensures cross-jurisdiction uniqueness
    entity
    VARCHAR
    NOT
    NULL,

    -- When: duration facts have start+end, instant facts
    -- have period_start = period_end (never NULL — sentinel)
    period_start
    DATE
    NOT
    NULL,
    period_end
    DATE
    NOT
    NULL,

    -- Duration vs instant discriminator
    -- 'duration' = income statement style (start → end)
    -- 'instant'  = balance sheet style (as of date)
    period_type
    VARCHAR
    NOT
    NULL
    CHECK (
    period_type
    IN
(
    'duration',
    'instant'
)),

    -- In what: 'USD', 'shares', 'USD/shares'
    -- Sentinel 'NONE' for non-numeric facts (never NULL)
    unit VARCHAR NOT NULL DEFAULT 'NONE',

    -- Dimension set fingerprint
    -- SHA-256 of canonicalized (sorted) dimension→member pairs
    -- Sentinel SHA256('') for no-dimension facts (never NULL)
    -- Purpose: makes variable-length dimension set comparable
    --          as a single column in the natural key constraint
    dim_hash VARCHAR NOT NULL,

    -- ---- VALUE COLUMNS (nullable based on value_type) ----

    -- Numeric value exactly as reported in the filing
    -- NULL for non-numeric facts
    value_numeric DOUBLE,

    -- Reported value normalized to base units
    -- e.g. if reported as 42300 with decimals=-6,
    -- normalized_value = 42300000000 (actual dollars)
    -- NULL for non-numeric facts
    -- Stored at ingestion time — not recomputed every query
    normalized_value DOUBLE,

    -- String/date/boolean value for non-numeric facts
    -- NULL for numeric facts
    value_text VARCHAR,

    -- Type discriminator — derived from concept definition
    -- in the taxonomy at ingestion time
    -- 'monetary', 'string', 'date', 'boolean', 'integer',
    -- 'decimal', 'shares', 'perShare', 'pure'
    value_type VARCHAR NOT NULL,

    -- Rounding precision from the filing
    -- decimals=-6 means accurate to nearest million
    -- Used for calculation validation tolerance
    -- NULL for non-numeric facts
    decimals INTEGER,

    -- Sign convention from taxonomy concept definition
    -- 'debit', 'credit', or NULL for non-numeric
    -- Denormalized here to avoid taxonomy join on every
    -- calculation validation query
    balance_type VARCHAR CHECK
(
    balance_type
    IN
(
    'debit',
    'credit',
    NULL
)),

    -- ---- PROVENANCE COLUMNS (no NULLs) ----

    -- Which filing this fact came from
    -- Accession number: e.g. '0001628280-26-028526'
    -- Foreign key to FILING table in H2 (logical FK, not enforced
    -- cross-database — enforced at application layer)
    filing_id VARCHAR NOT NULL,

    -- Which pipeline run produced this row
    -- Enables targeted reprocessing if pipeline bug found
    -- FK to PIPELINE_RUN table in H2
    pipeline_id VARCHAR NOT NULL,

    -- ---- NATURAL KEY CONSTRAINT ----
    -- Enforces: no two facts can describe the same
    -- (what, who, when, in-what, which-slice) combination
    -- from the same filing
    UNIQUE
(
    concept,
    entity,
    period_start,
    period_end,
    unit,
    dim_hash,
    filing_id
)
    );


-- =============================================================
-- FACT_DIMENSION TABLE
-- Zero to many rows per fact (0..* relationship)
-- Zero rows = default/consolidated fact (no dimensional slice)
-- One row = one-dimensional fact
-- N rows = N-dimensional fact
--
-- Primary key: (fact_id, dimension)
-- Composite key enforces: one fact can have at most ONE member
-- per dimension axis. Prevents a fact being simultaneously
-- FamilyOfApps AND RealityLabs on the same axis.
-- =============================================================
CREATE TABLE IF NOT EXISTS fact_dimension
(

    -- FK to fact table
    fact_id
    VARCHAR
    NOT
    NULL,

    -- The axis: e.g. 'srt:ProductOrServiceAxis'
    -- May be a standard SRT axis (reusable across companies)
    -- or a company-specific custom axis
    dimension
    VARCHAR
    NOT
    NULL,

    -- The value on that axis: e.g. 'meta:FamilyOfAppsMember'
    -- Usually company-defined in extension taxonomy
    -- even when the axis itself is standard
    member
    VARCHAR
    NOT
    NULL,

    -- Composite PK: (fact_id, dimension)
    -- NOT (fact_id, dimension, member) — that would defeat
    -- the constraint by allowing duplicate (fact_id, dimension)
    -- pairs with different members
    PRIMARY
    KEY
(
    fact_id,
    dimension
)
    );


-- =============================================================
-- RESOLVED_FACTS TABLE
-- Pre-computed "current best known value" per natural key.
-- Derived from raw FACT table — never source of truth.
-- Incrementally refreshed after each filing ingestion.
--
-- Amendment priority applied:
--   10-K/A > 10-K > 10-Q/A > 10-Q
-- Retracted filings excluded.
-- Crosswalk mappings applied (via join at refresh time).
--
-- In BigQuery: this is a materialized view or derived table
-- Queries hit this table — not the raw FACT table — for
-- everyday analytical queries (time series, comparisons etc)
-- =============================================================
CREATE TABLE IF NOT EXISTS resolved_facts
(

    -- Same columns as FACT but only the winning row
    -- per natural key
    fact_id
    VARCHAR
    NOT
    NULL,
    concept
    VARCHAR
    NOT
    NULL,
    entity
    VARCHAR
    NOT
    NULL,
    period_start
    DATE
    NOT
    NULL,
    period_end
    DATE
    NOT
    NULL,
    period_type
    VARCHAR
    NOT
    NULL,
    unit
    VARCHAR
    NOT
    NULL,
    dim_hash
    VARCHAR
    NOT
    NULL,
    value_numeric
    DOUBLE,
    normalized_value
    DOUBLE,
    value_text
    VARCHAR,
    value_type
    VARCHAR
    NOT
    NULL,
    decimals
    INTEGER,
    balance_type
    VARCHAR,

    -- Provenance preserved on resolved layer too
    -- so you can trace any resolved fact back to its source
    filing_id
    VARCHAR
    NOT
    NULL,
    pipeline_id
    VARCHAR
    NOT
    NULL,

    -- The filing's form type — used for priority logic
    -- and visible to query consumers
    form_type
    VARCHAR
    NOT
    NULL,

    -- When the resolved table was last updated for this key
    resolved_at
    TIMESTAMP
    NOT
    NULL,

    -- Normalized concept (crosswalk applied if applicable)
    -- NULL means no crosswalk mapping exists — use raw concept
    normalized_concept
    VARCHAR,

    -- Normalized member (member crosswalk applied)
    -- NULL means no crosswalk mapping exists
    normalized_member
    VARCHAR,

    -- Natural key uniqueness — one row per (what, who, when,
    -- in-what, which-slice) combination
    PRIMARY
    KEY
(
    concept,
    entity,
    period_start,
    period_end,
    unit,
    dim_hash
)
    );


-- =============================================================
-- INDEXES
-- In BigQuery: these are handled by partitioning + clustering
-- In DuckDB: explicit indexes for local query performance
-- =============================================================

-- Most common query pattern: get all facts for one company
CREATE INDEX IF NOT EXISTS idx_fact_entity
    ON fact(entity);

-- Second most common: filter by concept across companies
CREATE INDEX IF NOT EXISTS idx_fact_concept
    ON fact(concept);

-- Time series queries: filter by period
CREATE INDEX IF NOT EXISTS idx_fact_period
    ON fact(period_end);

-- Provenance queries: find all facts from one filing
CREATE INDEX IF NOT EXISTS idx_fact_filing
    ON fact(filing_id);

-- Dimension lookup: find all facts with a specific member
CREATE INDEX IF NOT EXISTS idx_fact_dim_member
    ON fact_dimension(member);

-- Resolved layer: common analytical query patterns
CREATE INDEX IF NOT EXISTS idx_resolved_entity_concept
    ON resolved_facts(entity, concept);

CREATE INDEX IF NOT EXISTS idx_resolved_period
    ON resolved_facts(period_end);
