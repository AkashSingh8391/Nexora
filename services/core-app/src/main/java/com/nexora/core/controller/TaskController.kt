package com.nexora.core.controller

import com.nexora.core.api.RequestContexts
import com.nexora.core.api.middleware.RequirePermission
import com.nexora.core.dto.TaskRequest
import com.nexora.core.service.TaskService
import jakarta.validation.Valid
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*
import java.util.*

@RestController
@RequestMapping("/api/v1/tasks")
class TaskController(private val taskService: TaskService) {

    /** Firm Admin view: all tasks in the firm, optionally filtered by work group or client. */
    @GetMapping
    @RequirePermission("task:read")
    fun list(@RequestParam(required = false) workGroupId: String?,
             @RequestParam(required = false) clientId: String?): ResponseEntity<List<Map<String, Any?>>> {
        val tasks = taskService.listForFirm(workGroupId, clientId)
        return ResponseEntity.ok(tasks.map { t ->
            mapOf(
                "id" to t.id.toString(),
                "workGroupId" to t.workGroupId?.toString(),
                "title" to t.title,
                "description" to t.description,
                "assigneeId" to t.assigneeId?.toString(),
                "dueDate" to t.dueDate?.toString(),
                "priority" to t.priority,
                "status" to t.status,
                "documentId" to t.documentId?.toString(),
                "emailId" to t.emailId?.toString(),
                "createdAt" to t.createdAt.toString()
            )
        })
    }

    /** "My Tasks" (§407): tasks assigned to the calling user. */
    @GetMapping("/my")
    @RequirePermission("task:read")
    fun myTasks(@RequestAttribute("X-User-ID") userId: String,
                @RequestParam(required = false) workGroupId: String?): ResponseEntity<List<Map<String, Any?>>> {
        val tasks = taskService.myTasks(userId, workGroupId)
        return ResponseEntity.ok(tasks.map { t ->
            mapOf(
                "id" to t.id.toString(),
                "workGroupId" to t.workGroupId?.toString(),
                "title" to t.title,
                "description" to t.description,
                "dueDate" to t.dueDate?.toString(),
                "priority" to t.priority,
                "status" to t.status,
                "documentId" to t.documentId?.toString(),
                "emailId" to t.emailId?.toString(),
                "createdAt" to t.createdAt.toString()
            )
        })
    }

    @PostMapping
    @RequirePermission("task:write")
    fun create(@Valid @RequestBody req: TaskRequest): ResponseEntity<Map<String, Any?>> {
        val createdBy = RequestContexts.actingUserId()

        val task = taskService.create(req, createdBy)
        return ResponseEntity.ok(mapOf(
            "id" to task.id.toString(),
            "workGroupId" to task.workGroupId?.toString(),
            "title" to task.title,
            "description" to task.description,
            "assigneeId" to task.assigneeId?.toString(),
            "dueDate" to task.dueDate?.toString(),
            "priority" to task.priority,
            "status" to task.status,
            "documentId" to task.documentId?.toString(),
            "emailId" to task.emailId?.toString(),
            "createdAt" to task.createdAt.toString()
        ))
    }

    /** Reassign a task (§407: "Record creation, assignment, due-date changes..."). */
    @PatchMapping("/{taskId}/assignee")
    @RequirePermission("task:write")
    fun reassign(@PathVariable taskId: String,
                 @RequestParam assigneeId: String): ResponseEntity<Map<String, Any?>> {
        val updatedBy = RequestContexts.actingUserId()

        val task = taskService.reassign(taskId, assigneeId, updatedBy)
        return ResponseEntity.ok(mapOf(
            "id" to task.id.toString(),
            "assigneeId" to task.assigneeId?.toString(),
            "updatedAt" to task.updatedAt.toString()
        ))
    }

    @PatchMapping("/{taskId}/status")
    @RequirePermission("task:write")
    fun updateStatus(@PathVariable taskId: String,
                     @RequestParam status: String): ResponseEntity<Map<String, Any?>> {
        val updatedBy = RequestContexts.actingUserId()

        val task = taskService.updateStatus(taskId, status, updatedBy)
        return ResponseEntity.ok(mapOf(
            "id" to task.id.toString(),
            "status" to task.status,
            "completedAt" to task.completedAt?.toString()
        ))
    }
}
