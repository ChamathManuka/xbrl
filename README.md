# XBRL Financial Data System

A big data system for ingesting, managing, and querying XBRL financial
reporting data from SEC EDGAR filings. Built to demonstrate the full
lifecycle of financial fact data — from raw SEC filings through to
analytical queries — with complete data lineage tracking at every layer.

Uses **Meta Platforms (META)** and **Alphabet (GOOG)** as real-world
examples, pulling data directly from SEC EDGAR's public API.

---

## Table of Contents

- [Architecture Overview](#architecture-overview)
- [Technology Stack](#technology-stack)
- [Prerequisites](#prerequisites)
- [Database Setup](#database-setup)
- [Running the Application](#running-the-application)
- [End-to-End Flow](#end-to-end-flow)
- [API Reference](#api-reference)
- [Key Design Decisions](#key-design-decisions)
- [Data Lineage](#data-lineage)
- [Project Structure](#project-structure)

---

## Architecture Overview

The system is organised into three layers, each with a distinct
responsibility and storage technology:

```
SEC EDGAR (Public API)
        │
        │  companyfacts JSON
        ▼
┌─────────────────────────────────────────────────────────────┐
│  RAW LAYER  —  DuckDB  (simulates BigQuery)                 │
│                                                             │
│  FACT              One row per reported fact, append-only.  │
│  FACT_DIMENSION    Zero to many dimension→member pairs      │
│                    per fact (0..* relationship).            │
│                                                             │
│  Append-only. Never modified after write.                   │
│  Every fact carries filing_id + pipeline_id for lineage.   │
└──────────────────┬──────────────────────────────────────────┘
                   │  signals (async)    │  filing lifecycle
                   ▼                    ▼
┌─────────────────────────────────────────────────────────────┐
│  OPERATIONAL + MAPPING LAYER  —  PostgreSQL                 │
│  (simulates Cloud SQL)                                      │
│                                                             │
│  Operational:   FILING, PIPELINE_RUN, FACT_QUALITY         │
│  Lifecycle:     FILING_AMENDMENT, FILING_RETRACTION        │
│  Mapping:       CONCEPT_CROSSWALK, MEMBER_CROSSWALK,       │
│                 ENTITY_CROSSWALK, CROSSWALK_AUDIT          │
│  Signals:       MAPPING_SIGNAL                             │
│  FX:            CURRENCY_CONVERSION                        │
│                                                             │
│  Enforces referential integrity and audit trails.           │
│  Crosswalk mappings require analyst confirmation.           │
└──────────────────┬──────────────────────────────────────────┘
                   │  replicate small tables into DuckDB
                   ▼
┌─────────────────────────────────────────────────────────────┐
│  RESOLVED LAYER  —  DuckDB  (simulates BigQuery)            │
│                                                             │
│  RESOLVED_FACTS    One winner per natural key.              │
│                    Amendment priority applied.              │
│                    Retractions excluded.                    │
│                    Crosswalk normalisation applied.         │
│                                                             │
│  Incrementally refreshed after each ingestion run.         │
│  Source for all downstream analytical queries.             │
└──────────────────┬──────────────────────────────────────────┘
                   │  query + optional currency conversion
                   ▼
         Analytical consumers
         (dashboards, ML models, reports)
```

### Production mapping

| Local | Production (GCP) |
|---|---|
| DuckDB | BigQuery (columnar, partitioned by period_end, clustered by entity + concept) |
| PostgreSQL | Cloud SQL (PostgreSQL) |
| Java BlockingQueue | Cloud Pub/Sub |
| Local file cache | Google Cloud Storage |
| Spring Batch | Cloud Dataflow |
| Datastream CDC | PostgreSQL → BigQuery replication |

---

## Technology Stack

- **Java 17** + **Spring Boot 3.2**
- **Spring Batch** — pipeline orchestration and job tracking
- **DuckDB** — columnar analytical database (BigQuery simulation)
- **PostgreSQL** — relational operational database (Cloud SQL simulation)
- **SEC EDGAR API** — source of real XBRL financial data (no API key required)

---

## Prerequisites

- Java 17+
- Maven 3.8+
- PostgreSQL 14+ running locally

---

## Database Setup

### 1. Create PostgreSQL database and user

```bash
sudo -u postgres psql
```

```sql
CREATE DATABASE xbrl_db;
CREATE USER xbrl_user WITH PASSWORD 'password';
GRANT ALL PRIVILEGES ON DATABASE xbrl_db TO xbrl_user;

-- PostgreSQL 15+ also requires schema-level grant:
\c xbrl_db
GRANT ALL ON SCHEMA public TO xbrl_user;
\q
```

### 2. Verify connection

```bash
psql -h localhost -U xbrl_user -d xbrl_db
```

### 3. Schema is auto-created on startup

Spring Boot automatically runs `src/main/resources/schema/postgres.sql`
against PostgreSQL on startup (`spring.sql.init.mode=always`).
All tables use `CREATE TABLE IF NOT EXISTS` so restarts are safe.

DuckDB schema (`src/main/resources/schema/duckdb.sql`) is initialised
manually by `DuckDbConfig.java` at startup. The DuckDB file is created
at `data/xbrl_facts.duckdb`.

### 4. Create the data directory

```bash
mkdir -p data/raw
```

---

## Running the Application

```bash
mvn spring-boot:run
```

On startup you should see:

```
DuckDB schema initialized: FACT, FACT_DIMENSION, RESOLVED_FACTS
Started XbrlSystemApplication in X seconds
```

Verify both databases at:
```
GET http://localhost:8080/verify/all
```

---

## End-to-End Flow

Run these steps in order. Each step builds on the previous one.

---

### Step 1 — Ingest raw facts from SEC EDGAR

```
POST http://localhost:8080/ingest/run
```

**What happens:**

1. `SecFetchReader` calls SEC EDGAR companyfacts API for META and GOOG.
   Results cached to `data/raw/` — subsequent runs use the cache.
2. `FactProcessor` parses each company's JSON into `Fact` objects:
   - Computes `dim_hash` (SHA-256 of canonical sorted dimension set)
   - Applies sentinel constants (`NONE` for non-numeric unit,
     `SHA256("")` for no-dimension facts)
   - Handles instant vs duration periods
   - Derives `normalized_value` (base currency units)
   - Derives `balance_type` from concept definition
3. `FactWriter` writes to both databases:
   - `FACT` + `FACT_DIMENSION` → DuckDB (append-only, never updated)
   - `FILING` + `PIPELINE_RUN` → PostgreSQL (provenance)
   - `ON CONFLICT DO NOTHING` on natural key = idempotent ingestion

**Expected result:** ~38,000 facts for META + GOOG across all historical filings.

**Verify:**
```
GET http://localhost:8080/verify/all
```

---

### Step 2 — Populate the resolved layer

```
POST http://localhost:8080/resolved/refresh/full
```

**What happens:**

1. PostgreSQL `FILING` table replicated into DuckDB as a temp table
   (`filing_meta`) — this solves the cross-database join problem.
   DuckDB cannot JOIN directly against PostgreSQL tables.
2. Window function `ROW_NUMBER()` ranks facts within each natural key
   group by amendment priority:
   ```
   10-K/A (4) > 10-K (3) > 10-Q/A (2) > 10-Q (1)
   ```
3. Retracted filings excluded via `FILING_RETRACTION` join.
4. Rank 1 fact per natural key written to `RESOLVED_FACTS`.
5. Raw `FACT` table is never touched — only `RESOLVED_FACTS` is written.

**Expected result:** ~20,700 resolved facts
(fewer than raw because many natural keys appear in multiple filings —
comparative period figures, amendments — resolved to one winner each).

**Verify:**
```
GET http://localhost:8080/resolved/stats
```

---

### Step 3 — Detect mapping signals

```
POST http://localhost:8080/mapping/detect
```

**What happens:**

1. `SignalDetector` analyses the raw fact table to find:
   - **CONCEPT_DIVERGENCE**: META uses
     `us-gaap:RevenueFromContractWithCustomerExcludingAssessedTax`
     while GOOG uses `us-gaap:Revenues` — same economic meaning,
     different concept names. Prevents cross-company comparison.
   - **CONCEPT_SWITCH**: concepts that disappeared before 2018
     (ASC 606 adoption — companies switched revenue concepts).
2. Signals written to `MAPPING_SIGNAL` table in PostgreSQL.
3. Signals published to `MappingSignalQueue` (Java `BlockingQueue`,
   simulating Cloud Pub/Sub) for async downstream processing.

**View pending signals:**
```
GET http://localhost:8080/mapping/signals
```

---

### Step 4 — Create crosswalk mapping (analyst confirmation)

```
POST http://localhost:8080/mapping/crosswalk/concept
Content-Type: application/json

{
  "fromConcept": "us-gaap:Revenues",
  "toConcept": "us-gaap:RevenueFromContractWithCustomerExcludingAssessedTax",
  "confidence": "high",
  "evidence": "Both concepts represent total revenue from primary operations. GOOG uses us-gaap:Revenues; META uses RevenueFromContractWithCustomer after ASC 606 adoption in 2018. Economically equivalent for cross-company comparison.",
  "createdBy": "analyst_01",
  "fromTaxonomyVersion": "us-gaap-2017",
  "toTaxonomyVersion": "us-gaap-2018"
}
```

**What happens:**

1. `CrosswalkService` creates a `CROSSWALK_AUDIT` record first —
   who decided this, what evidence, what confidence level.
2. `CONCEPT_CROSSWALK` entry created linking the two concepts.
3. Only `high` and `medium` confidence crosswalks are applied
   to the resolved layer. `low` confidence requires further review.

**View crosswalks with audit trail:**
```
GET http://localhost:8080/mapping/crosswalks
```

**Or run Steps 3+4 in one call (demo mode):**
```
POST http://localhost:8080/mapping/demo
```

---

### Step 5 — Re-refresh resolved layer with crosswalk applied

```
POST http://localhost:8080/resolved/refresh/full
```

After creating a crosswalk, re-run the resolved refresh.
The `normalized_concept` column on `RESOLVED_FACTS` is now populated
for GOOG's revenue facts — pointing to META's canonical concept.

**Raw `FACT` table is unchanged** — GOOG still has `us-gaap:Revenues`.
Only `RESOLVED_FACTS.normalized_concept` reflects the mapping.
This proves the core lineage principle: never modify raw data.

**Incremental refresh** (faster — only recomputes touched natural keys):
```
POST http://localhost:8080/resolved/refresh/{pipelineId}
```

---

### Step 6 — Query the resolved layer

All analytical queries run against `RESOLVED_FACTS`, not the raw `FACT` table.

**Natural key rejection — proves UNIQUE constraint:**
```
GET http://localhost:8080/query/natural-key-rejection
```
Inserts a duplicate fact, proves it is silently rejected.
Inserts same natural key with a different `filing_id`, proves it is
allowed (this is a restatement — different filing, different value).

**Restatement detection — proves bi-temporal model:**
```
GET http://localhost:8080/query/restatements
```
Finds facts where the same natural key has different values across
filings (actual restatements, not just comparative period repetition).
Shows raw layer preserving all versions and resolved layer showing winner.

**Crosswalk proof — proves raw layer never modified:**
```
GET http://localhost:8080/query/crosswalk-proof
```
Shows GOOG's `us-gaap:Revenues` unchanged in raw `FACT` table,
while `RESOLVED_FACTS` has `normalized_concept` populated.

**Revenue growth — proves analytical value:**
```
GET http://localhost:8080/query/revenue-growth
```
Year-over-year revenue growth for META and GOOG using SQL window
functions — identical query pattern to BigQuery at scale.

**Dimensional fact demo — proves FACT_DIMENSION model:**
```
GET http://localhost:8080/query/dimensional-demo
```
Inserts four facts with 0, 1, and 2 dimensions for the same concept
and period. Proves dim_hash distinguishes each case and the composite
primary key `(fact_id, dimension)` prevents two members on the same
axis for one fact.

**Run all queries at once:**
```
GET http://localhost:8080/query/run-all
```

---

## API Reference

| Method | Endpoint | Description |
|---|---|---|
| `POST` | `/ingest/run` | Trigger filing ingestion job |
| `GET` | `/ingest/status` | Service health check |
| `GET` | `/verify/duckdb` | DuckDB tables and row counts |
| `GET` | `/verify/postgres` | PostgreSQL tables and row counts |
| `GET` | `/verify/all` | Both databases combined |
| `POST` | `/resolved/refresh/full` | Full resolved layer recompute |
| `POST` | `/resolved/refresh/{pipelineId}` | Incremental refresh |
| `GET` | `/resolved/revenue/{cik}` | Revenue time series for one company |
| `GET` | `/resolved/compare/revenue` | META vs GOOG revenue comparison |
| `GET` | `/resolved/amendments` | Detect restatements |
| `GET` | `/resolved/stats` | Resolved layer summary stats |
| `POST` | `/mapping/detect` | Run signal detection |
| `GET` | `/mapping/signals` | View pending signals |
| `POST` | `/mapping/crosswalk/concept` | Create concept crosswalk |
| `GET` | `/mapping/crosswalks` | View all crosswalks + audit trail |
| `POST` | `/mapping/demo` | Full mapping demo end-to-end |
| `GET` | `/query/natural-key-rejection` | Prove UNIQUE constraint |
| `GET` | `/query/restatements` | Prove bi-temporal model |
| `GET` | `/query/crosswalk-proof` | Prove raw layer immutability |
| `GET` | `/query/revenue-growth` | YoY revenue growth comparison |
| `GET` | `/query/dimensional-demo` | Prove FACT_DIMENSION model |
| `GET` | `/query/run-all` | Run all Stage 5 queries |

---

## Key Design Decisions

### Natural key

A fact is uniquely identified by:
```
(concept, entity, period_start, period_end, unit, dim_hash, filing_id)
```
No NULLs allowed in any natural key column — sentinel constants used
wherever meaningful absence exists:

| Column | Sentinel | Reason |
|---|---|---|
| `unit` | `"NONE"` | Non-numeric facts have no unit |
| `dim_hash` | `SHA256("")` | No-dimension facts still need a key value |
| `period_start` | same as `period_end` | Instant facts have one date, not a range |

### dim_hash

The dimension set is variable length (0 to N pairs) and cannot sit
directly in a database `UNIQUE` constraint. `dim_hash` collapses it
into one fixed-width SHA-256 value.

Canonicalisation before hashing is critical — dimension→member pairs
are sorted alphabetically so the same set in different order always
produces the same hash.

### Append-only raw layer

Facts are never updated in place. When a restatement arrives (same
natural key, different filing), a new row is inserted with a different
`filing_id`. The resolved layer picks the highest-priority filing per
natural key. This enables:

- Full audit trail of every reported value
- Point-in-time queries ("what was known as of date X")
- Safe reprocessing (pipeline bugs fixed without data loss)

### Amendment priority

Applied per fact, not per filing:
```
10-K/A (4) > 10-K (3) > 10-Q/A (2) > 10-Q (1) > others (0)
```
A `10-Q/A` amendment may only correct three facts, leaving all
other facts to be sourced from the original `10-Q`.

### Cross-database joins

DuckDB (raw/resolved layer) and PostgreSQL (operational/mapping layer)
cannot be joined in a single SQL statement. Small PostgreSQL tables
are replicated into DuckDB as temporary tables before each resolved
refresh — mirroring the Datastream CDC replication pattern used in
production between Cloud SQL and BigQuery.

### Two-layer architecture

```
Raw layer      → immutable, every fact ever filed, full provenance
Resolved layer → derived, one winner per natural key, query-optimised
```
Consumers query the resolved layer for everyday analytics.
The raw layer is available for audit, debugging, and reprocessing.

---

## Data Lineage

Every fact in the system carries enough information to answer:

**Where did it come from?**
- `filing_id` → `FILING` table → accession number, filing date, form type
- `pipeline_id` → `PIPELINE_RUN` table → pipeline version, run timestamp

**Has it changed?**
- Same natural key across multiple `filing_id` values = restatement
- `FILING_AMENDMENT` records explicit supersession relationships
- `FILING_RETRACTION` records full filing withdrawals

**Is the concept still current?**
- `CONCEPT_CROSSWALK` maps deprecated/renamed concepts
- `normalized_concept` on resolved facts shows if remapping was applied
- `CROSSWALK_AUDIT` records who made the mapping decision and why

**Was there anything wrong with it?**
- `FACT_QUALITY` flags syntax and semantic validation issues
- Facts are never dropped — flags travel alongside the fact
- Downstream consumers choose their own quality threshold

**Lineage of the lineage (meta-lineage):**
- `CROSSWALK_AUDIT` audits the mapping decisions themselves
- Every crosswalk entry records: created_by, evidence, confidence, timestamp
- Low-confidence mappings are not applied automatically

---

## Project Structure

```
src/main/java/com/xbrl/
├── config/
│   ├── BatchConfig.java          Spring Batch wired to PostgreSQL
│   ├── DuckDbConfig.java         DuckDB as JdbcTemplate (not DataSource)
│   └── IngestionJobConfig.java   Spring Batch job and step definitions
│
├── model/
│   ├── Fact.java                 Core fact POJO — maps to DuckDB FACT table
│   ├── FactDimension.java        Dimension→member pair — maps to FACT_DIMENSION
│   ├── FilingRecord.java         Filing metadata — maps to PostgreSQL FILING
│   └── QualityFlag.java          Validation issue — maps to FACT_QUALITY
│
├── batch/
│   ├── SecFetchReader.java       ItemReader — fetches SEC EDGAR JSON
│   ├── CompanyFactsJson.java     DTO: reader → processor
│   ├── FactProcessor.java        ItemProcessor — parses JSON into Facts
│   ├── ProcessedCompanyFacts.java DTO: processor → writer
│   └── FactWriter.java           ItemWriter — writes to DuckDB + PostgreSQL
│
├── ingestion/
│   └── DimHashService.java       SHA-256 canonical dimension set hashing
│
├── resolved/
│   └── ResolvedLayerRefreshJob.java  Full + incremental resolved refresh
│
├── mapping/
│   ├── MappingSignal.java        Signal DTO
│   ├── MappingSignalQueue.java   BlockingQueue simulating Cloud Pub/Sub
│   ├── SignalDetector.java       Detects concept divergence and switches
│   └── CrosswalkService.java     Creates and manages crosswalk mappings
│
├── query/
│   └── QueryService.java         All Stage 5 analytical queries
│
└── controller/
    ├── IngestionController.java  POST /ingest/run
    ├── VerifyController.java     GET /verify/*
    ├── ResolvedController.java   GET+POST /resolved/*
    ├── MappingController.java    GET+POST /mapping/*
    └── QueryController.java      GET /query/*

src/main/resources/
├── application.properties        All configuration
└── schema/
    ├── postgres.sql              PostgreSQL schema (11 tables)
    └── duckdb.sql                DuckDB schema (reference — applied by DuckDbConfig)
```

---

## Notes on Production Differences

This system uses DuckDB and PostgreSQL locally to simulate a GCP
production architecture. The code structure, SQL patterns, and data
model are production-equivalent. The differences are:

| Concern | Local | Production |
|---|---|---|
| Columnar storage | DuckDB file | BigQuery table |
| Write API | JDBC | BigQuery Storage Write API |
| Relational DB | PostgreSQL local | Cloud SQL (PostgreSQL) |
| Message queue | Java BlockingQueue | Cloud Pub/Sub |
| File storage | local `data/raw/` | Google Cloud Storage |
| Replication | manual temp tables | Datastream CDC |
| Pipeline runner | Spring Batch local | Cloud Dataflow |
| XBRL validation | custom checks | Arelle processor + custom semantic checks |
| Concurrency | single DuckDB connection | BigQuery managed concurrency |
| Partitioning | DuckDB indexes | BigQuery partition by period_end, cluster by entity + concept |
