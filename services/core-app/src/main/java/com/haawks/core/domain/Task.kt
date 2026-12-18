package com.haawks.core.domain

import jakarta.persistence.*
import org.hibernate.annotations.CreationTimestamp
import java.time.Instant
import java.util.*

@Entity
@Table(schema = "tenant_common", name = "tasks")
class Task(
    @Id
    val id: UUID = UUID.randomUUID(),

    @Column(nullable = false)
    val tenantId: UUID,

    @Column(nullable = false)
    val firmId: UUID,

    @Column
    var workGroupId: UUID? = null,

    @Column(nullable = false, length = 255)
    var title: String,

    @Column
    var description: String? = null,

    @Column
    var assigneeId: UUID? = null,

    @Column
    var dueDate: Instant? = null,

    @Column(nullable = false, length = 50)
    var priority: String = "MEDIUM",

    @Column(nullable = false, length = 50)
    var status: String = "OPEN",

    @Column
    var createdBy: UUID? = null,

    @Column(nullable = false)
    val createdAt: Instant = Instant.now(),

    @Column(nullable = false)
    var updatedAt: Instant = Instant.now(),

    @Column
    var completedAt: Instant? = null,

    @Column
    var deletedAt: Instant? = null,

    // ── Linked items (§407: "links to documents, email or checklist items") ──
    @Column
    var documentId: UUID? = null,

    @Column
    var emailId: UUID? = null,

    @Column
    var checklistItemId: UUID? = null
) {
    constructor() : this(tenantId = UUID(0, 0), firmId = UUID(0, 0), title = "")
}
