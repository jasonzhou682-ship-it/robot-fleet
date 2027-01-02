package dev.robotfleet.delivery.model;

import dev.robotfleet.dispatch.model.Instruction;

import java.util.UUID;

/**
 * 设备对本次状态查询的答复，不能直接作为动作成功回执。
 *
 * <p>由 MQTT 网关从 {@code fleet/local/demo/{robotId}/state} 主题解析得到，先经随机挑战号（nonce）
 * 确认真的是回复本次查询，再交给 {@code RobotSessions.verify()} 与数据库进度核对。
 * 它只用于判断“车辆能否继续投递/是否离线冲突”，推进任务必须依赖 {@code result} 主题里的结果回报。
 *
 * @param robotId        上报的车辆编号，必须与主题一致
 * @param sessionId      设备会话标识（模拟车每次会话生成）
 * @param seq            该会话内递增的快照序号，用于丢弃过期或重复快照（不大于上次序号直接忽略）
 * @param nonce          平台本次查询下发的随机挑战号，用来确认该答复对应刚发出的查询
 * @param last           设备最后一个已执行的命令（{@link Instruction}），空闲时为 null
 * @param loaded         设备自报的载货状态（可空，null 视为不匹配）
 * @param position       设备自报的位置：停车点 P1/P2 或 A、B
 * @param missingCommand 设备明确答复“查无结果”的命令号，作为人工核对补发原命令的证据
 */
public record RobotState(String robotId, UUID sessionId, long seq, UUID nonce, Instruction last,
                         Boolean loaded, String position, String missingCommand) {}
