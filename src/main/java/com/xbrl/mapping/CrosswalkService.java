package com.xbrl.mapping;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * Crosswalk Service — creates and manages concept/member/entity
 * crosswalk mappings in PostgreSQL.
 * <p>
 * TWO MODES OF CROSSWALK CREATION:
 * <p>
 * 1. AUTOMATED (low confidence):
 * System detects a signal and creates a draft crosswalk entry
 * with confidence=low. Requires analyst review before being
 * applied to the resolved layer.
 * <p>
 * 2. MANUAL (analyst-confirmed, high/medium confidence):
 * Analyst reviews a signal and creates a crosswalk with
 * explicit evidence and high/medium confidence.
 * Immediately applied in next resolved layer refresh.
 * <p>
 * Every crosswalk entry has a corresponding CROSSWALK_AUDIT record:
 * who created it, what evidence supports it, when, confidence level.
 * This is "lineage of your lineage" — the mapping layer's own audit trail.
 * <p>
 * KEY PRINCIPLE:
 * Never modify raw facts to apply a crosswalk.
 * Only the RESOLVED layer applies crosswalks (via normalized_concept column).
 * Raw facts always reflect what the company actually filed.
 */
@Service
public class CrosswalkService {

    private static final Logger log =
            LoggerFactory.getLogger(CrosswalkService.class);

    @Autowired
    @Qualifier("h2JdbcTemplate")
    private JdbcTemplate relationalDb;

    /**
     * Creates a concept crosswalk mapping.
     * <p>
     * This is what the analyst does after reviewing a
     * CONCEPT_DIVERGENCE or CONCEPT_SWITCH signal:
     * confirms that from_concept and to_concept represent
     * the same economic thing and should be normalized.
     *
     * @param fromConcept the deprecated/alternative concept
     * @param toConcept   the preferred/canonical concept
     * @param confidence  'high', 'medium', or 'low'
     * @param evidence    what evidence supports this mapping
     * @param createdBy   analyst ID or 'system'
     */
    public Long createConceptCrosswalk(
            String fromConcept, String toConcept,
            String confidence, String evidence,
            String createdBy,
            String fromTaxonomyVersion, String toTaxonomyVersion) {

        log.info("Creating concept crosswalk: {} → {} [{}]",
                fromConcept, toConcept, confidence);

        // Step 1: Create the audit record first
        // Every crosswalk must have an audit trail —
        // who decided this, why, with what confidence
        Long auditId = createCrosswalkAudit(
                "concept", fromConcept, toConcept,
                createdBy, evidence, confidence);

        // Step 2: Create the crosswalk entry
        String sql = """
                INSERT INTO concept_crosswalk
                    (from_concept, to_concept, from_taxonomy_version,
                     to_taxonomy_version, relationship, confidence,
                     effective_date, audit_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT DO NOTHING
                """;

        relationalDb.update(sql,
                fromConcept, toConcept,
                fromTaxonomyVersion, toTaxonomyVersion,
                "equivalent-concept",
                confidence,
                java.sql.Date.valueOf(LocalDate.now()),
                auditId);

        log.info("Concept crosswalk created: {} → {} [audit: {}]",
                fromConcept, toConcept, auditId);

        return auditId;
    }

    /**
     * Creates a member crosswalk for segment restructuring.
     * <p>
     * Used when a company reorganizes its reportable segments:
     * the old member maps to the new member so time series
     * continuity is preserved in the resolved layer.
     */
    public Long createMemberCrosswalk(
            String entity, String fromMember, String toMember,
            String dimension, String relationship,
            Double coveragePct, String confidence,
            String evidence, String createdBy) {

        log.info("Creating member crosswalk for {}: {} → {}",
                entity, fromMember, toMember);

        Long auditId = createCrosswalkAudit(
                "member", fromMember, toMember,
                createdBy, evidence, confidence);

        relationalDb.update("""
                        INSERT INTO member_crosswalk
                            (entity, from_member, to_member, dimension,
                             effective_from, relationship, coverage_pct,
                             source, confidence, audit_id)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT DO NOTHING
                        """,
                entity, fromMember, toMember, dimension,
                java.sql.Date.valueOf(LocalDate.now()),
                relationship, coveragePct,
                "analyst-confirmed", confidence, auditId);

        return auditId;
    }

    /**
     * Gets all pending mapping signals for analyst review.
     * These are signals detected automatically that haven't
     * been confirmed or dismissed yet.
     */
    public List<Map<String, Object>> getPendingSignals() {
        return relationalDb.queryForList(
                "SELECT * FROM mapping_signal WHERE status = 'pending' " +
                        "ORDER BY detected_at DESC");
    }

    /**
     * Marks a signal as resolved — either crosswalk created
     * or dismissed (no mapping needed).
     */
    public void resolveSignal(Long signalId, String resolution,
                              Long crosswalkId) {
        relationalDb.update("""
                        UPDATE mapping_signal
                        SET status = ?,
                            resolved_crosswalk_id = ?,
                            resolved_at = ?
                        WHERE id = ?
                        """,
                resolution, crosswalkId,
                Timestamp.valueOf(LocalDateTime.now()),
                signalId);
    }

    /**
     * Gets all concept crosswalk mappings.
     * Used by resolved layer refresh to apply normalizations.
     */
    public List<Map<String, Object>> getAllConceptCrosswalks() {
        return relationalDb.queryForList("""
                SELECT cc.*, ca.created_by, ca.evidence, ca.confidence
                FROM concept_crosswalk cc
                LEFT JOIN crosswalk_audit ca ON cc.audit_id = ca.id
                ORDER BY cc.effective_date DESC
                """);
    }

    /**
     * Creates audit record for a crosswalk mapping.
     * Every mapping decision is auditable:
     * who, when, what evidence, how confident.
     * <p>
     * This is "lineage of your lineage" —
     * the mapping layer's own provenance trail.
     */
    private Long createCrosswalkAudit(
            String mappingType, String fromValue, String toValue,
            String createdBy, String evidence, String confidence) {

        KeyHolder keyHolder = new GeneratedKeyHolder();

        relationalDb.update(con -> {
            PreparedStatement ps = con.prepareStatement("""
                    INSERT INTO crosswalk_audit
                        (mapping_type, from_value, to_value, created_by,
                         created_at, evidence, confidence)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, mappingType);
            ps.setString(2, fromValue);
            ps.setString(3, toValue);
            ps.setString(4, createdBy);
            ps.setTimestamp(5, Timestamp.valueOf(LocalDateTime.now()));
            ps.setString(6, evidence);
            ps.setString(7, confidence);
            return ps;
        }, keyHolder);

        // H2 returns the full inserted row as generated keys.
        // getKey() fails when multiple columns are returned.
        // getKeys() gives the full row map — we extract "id".
        // H2 uppercases column names so check both cases.
        Map<String, Object> keys = keyHolder.getKeys();
        if (keys == null) return null;
        Object id = keys.getOrDefault("id", keys.get("ID"));
        return id != null ? ((Number) id).longValue() : null;
    }
}