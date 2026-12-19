package com.nexora.capture.config

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * Document-classification tunables (`nexora.capture.classification.*`).
 *
 * The task spec (§4 "Do not invent a confidence threshold. Keep thresholds
 * configurable and document the chosen defaults") — so the documented
 * defaults live HERE, in one place, and every decision that consults them
 * stores its reason (§6).
 *
 *  - [minConfidence]   — the winning type's signal coverage (matched/total
 *                       signals) must reach this floor to be CLASSIFIED.
 *                       Default 0.5: at least half of a type's defining
 *                       signals must be present — a document that triggers
 *                       one keyword out of five is NOT that type.
 *  - [tieBand]         — a runner-up within this distance of the winner's
 *                       score means "no single type clearly wins" →
 *                       UNCLASSIFIED with a reason, never an arbitrary pick.
 *                       Default 0.15.
 */
@ConfigurationProperties(prefix = "nexora.capture.classification")
data class ClassificationProperties(
    val minConfidence: Double = 0.5,
    val tieBand: Double = 0.15
)
