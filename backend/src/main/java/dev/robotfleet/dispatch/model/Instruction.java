package dev.robotfleet.dispatch.model;

import dev.robotfleet.task.Order.Action;

/** 派单、设备投递和结果核对共用的命令标识。 */
public record Instruction(String commandId, String taskId, String assignmentId, String robotId, Action actionId) {}
