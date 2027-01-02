package dev.robotfleet.dispatch.model;

import dev.robotfleet.task.Order.Action;

/**
 * 派单、设备投递和结果核对共用的命令标识。
 *
 * <p>持久化模式里一张任务的每个动作对应一条命令：{@code DispatchService.start()} 用本结构写入
 * {@code device_command} 并作为 outbox 消息的载荷投递；设备（MQTT 模拟车）回传的结果也按它解析；
 * {@code DispatchService.complete()} 用它校验回报。任一字段都不能少，校验不通过会被拒绝。
 *
 * @param commandId    命令号（UUID），同一动作重传时保持不变
 * @param taskId       任务号
 * @param assignmentId 本次有效分配的分配号
 * @param robotId      目标车辆编号
 * @param actionId     要执行的动作（A1~A4）
 */
public record Instruction(String commandId, String taskId, String assignmentId, String robotId, Action actionId) {}
