package com.xbrl.mapping;

import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * Represents a signal detected during ingestion that MAY
 * indicate a crosswalk mapping is needed.
 * <p>
 * A signal is NOT a crosswalk entry — it is a candidate
 * that requires analyst review before a mapping is created.
 * <p>
 * Signal types:
 * CONCEPT_DIVERGENCE  — two companies use different concepts
 * for the same economic line item
 * CONCEPT_SWITCH      — one company switched concepts between
 * filing periods (e.g. ASC 606 adoption)
 * MEMBER_APPEARED     — new dimension member in extension taxonomy
 * MEMBER_DISAPPEARED  — dimension member gone from extension taxonomy
 * <p>
 * Lifecycle:
 * detected (pending) → analyst reviews → crosswalk_created or dismissed
 * <p>
 * In production: also published to Cloud Pub/Sub for async
 * downstream processing. Here: Java BlockingQueue simulates Pub/Sub.
 * This DTO is what goes onto the queue and into the DB.
 */
@Data
@Builder
public class MappingSignal {
    private String signalType;
    private String entity;
    private String filingId;
    private String oldValue;
    private String newValue;
    private String description;
    private String status;
    private LocalDateTime detectedAt;
}