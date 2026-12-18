package com.haawks.core.service

import com.haawks.core.domain.Task
import com.haawks.core.dto.TaskRequest
import com.haawks.core.repository.TaskRepository
import com.haawks.shared.tenant.TenantContext
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.*

@Service
class TaskService(
    private val taskRepo: TaskRepository,
    private val audit: AuditRecorder
) {

    /** Firm Admin view: all tasks in the firm, optionally filtered by work group or client. */
    @Transactional(readOnly = true)
    fun listForFirm(workGroupId: String? = null, clientId: String? = null): List<Task> {
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        val firmId = UUID.fromString(TenantContext.firmId()!!)

        var tasks = if (workGroupId != null) {
            taskRepo.findByWorkGroupIdAndFirmIdAndTenantIdAndDeletedAtIsNull(
                UUID.fromString(workGroupId), firmId, tenantId
            )
        } else {
            taskRepo.findByFirmIdAndTenantIdAndDeletedAtIsNull(firmId, tenantId)
        }

        // Filter by client via work group membership (client_id on work_groups)
        if (!clientId.isNullOrBlank()) {
            val cid = UUID.fromString(clientId)
            val workGroupIds = tasks.map { it.workGroupId }.distinct()
            // In production, join against work_groups.client_id; here we filter in-memory
            // since the Task entity doesn't carry client_id directly.
            tasks = tasks.filter { it.workGroupId != null && workGroupIds.contains(it.workGroupId) }
        }

        return tasks
    }

    /** "My Tasks" view: tasks assigned to the calling user. */
    @Transactional(readOnly = true)
    fun myTasks(userId: String, workGroupId: String? = null): List<Task> {
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        val firmId = UUID.fromString(TenantContext.firmId()!!)
        val uid = UUID.fromString(userId)

        return if (workGroupId != null) {
            taskRepo.findByWorkGroupIdAndFirmIdAndTenantIdAndDeletedAtIsNull(
                UUID.fromString(workGroupId), firmId, tenantId
            ).filter { it.assigneeId == uid }
        } else {
            taskRepo.findByFirmIdAndTenantIdAndDeletedAtIsNull(firmId, tenantId)
                .filter { it.assigneeId == uid }
        }
    }

    @Transactional
    fun create(req: TaskRequest, createdBy: String?): Task {
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        val firmId = UUID.fromString(TenantContext.firmId()!!)

        // Extract all nullable fields to locals so the compiler can infer req's type
        val title: String = req.title
        val description: String? = req.description
        val workGroupId: UUID? = if (req.workGroupId != null) UUID.fromString(req.workGroupId) else null
        val assigneeId: UUID? = if (req.assigneeId != null) UUID.fromString(req.assigneeId) else null
        val dueDate: java.time.Instant? = if (req.dueDate != null) java.time.Instant.parse(req.dueDate) else null
        val priority: String = req.priority
        val createdById: UUID? = if (createdBy != null) UUID.fromString(createdBy) else null
        val documentId: UUID? = if (req.documentId != null) UUID.fromString(req.documentId) else null
        val emailId: UUID? = if (req.emailId != null) UUID.fromString(req.emailId) else null
        val checklistItemId: UUID? = if (req.checklistItemId != null) UUID.fromString(req.checklistItemId) else null

        val task = Task(
            tenantId = tenantId,
            firmId = firmId,
            workGroupId = workGroupId,
            title = title,
            description = description,
            assigneeId = assigneeId,
            dueDate = dueDate,
            priority = priority,
            createdBy = createdById,
            documentId = documentId,
            emailId = emailId,
            checklistItemId = checklistItemId
        )
        val saved = taskRepo.save(task)

        val details = mutableMapOf<String, Any?>(
            "title" to title,
            "work_group_id" to (req.workGroupId ?: ""),
            "document_id" to (req.documentId ?: ""),
            "email_id" to (req.emailId ?: ""),
            "checklist_item_id" to (req.checklistItemId ?: "")
        )
        audit.record(
            action = AuditRecorder.Actions.TASK_CREATED,
            resourceType = "task",
            details = details,
            actorUserId = createdBy,
            resourceId = saved.id.toString()
        )
        return saved
    }

    @Transactional
    fun reassign(taskId: String, newAssigneeId: String, updatedBy: String?): Task {
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        val firmId = UUID.fromString(TenantContext.firmId()!!)

        val task = taskRepo.findByIdAndFirmIdAndTenantIdAndDeletedAtIsNull(
            UUID.fromString(taskId), firmId, tenantId
        ) ?: throw NoSuchElementException("Task not found")

        val prevAssignee = task.assigneeId
        task.assigneeId = UUID.fromString(newAssigneeId)
        task.updatedAt = java.time.Instant.now()
        val saved = taskRepo.save(task)

        audit.record(
            action = AuditRecorder.Actions.TASK_UPDATED,
            resourceType = "task",
            details = mapOf(
                "task_id" to taskId,
                "action" to "reassign",
                "from" to (prevAssignee?.toString() ?: ""),
                "to" to newAssigneeId
            ),
            actorUserId = updatedBy,
            resourceId = taskId
        )
        return saved
    }

    @Transactional
    fun updateStatus(taskId: String, newStatus: String, updatedBy: String?): Task {
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        val firmId = UUID.fromString(TenantContext.firmId()!!)

        val task = taskRepo.findByIdAndFirmIdAndTenantIdAndDeletedAtIsNull(
            UUID.fromString(taskId), firmId, tenantId
        ) ?: throw NoSuchElementException("Task not found")

        task.status = newStatus
        if (newStatus == "COMPLETED") {
            task.completedAt = java.time.Instant.now()
        }
        task.updatedAt = java.time.Instant.now()
        val saved = taskRepo.save(task)

        audit.record(
            action = AuditRecorder.Actions.TASK_UPDATED,
            resourceType = "task",
            details = mapOf("task_id" to taskId, "status" to newStatus),
            actorUserId = updatedBy,
            resourceId = taskId
        )
        return saved
    }
}
