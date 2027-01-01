package dev.robotfleet.delivery.model;

import dev.robotfleet.dispatch.model.Instruction;

import java.util.UUID;

/** 设备对本次状态查询的答复，不能直接作为动作成功回执。 */
public record RobotState(String robotId, UUID sessionId, long seq, UUID nonce, Instruction last,
                         Boolean loaded, String position, String missingCommand) {}
