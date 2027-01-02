"""本机模拟器。一次数据库提交同时表示模拟动作完成和结果落盘。

模拟车设备端进程（MQTT 客户端），每个进程代表一辆车（R001 或 R002），与后端 MqttGateway 按如下协议通信：
- 连接：用户名和 client_id 都等于车号，密码取环境变量 FLEET_KEY_<车号>，连 127.0.0.1:FLEET_MQTT_PORT（默认 18883）；
- 订阅 fleet/local/demo/{车号}/control（调度端每秒一次的状态查询）和 /command（下发的动作命令）；
- 发布 fleet/local/demo/{车号}/state（对状态查询的答复）和 /result（动作执行结果）。

关键设计：设备状态完全由本地 SQLite 的 results 表推导（见 Device），每条命令先在一个写事务里落盘结果再回报，
因此断联、重连或进程重启后，已执行过的命令都能查到原结果并幂等重放（不重复执行）；每次连接生成新的 sessionId，
旧会话的命令不再执行；命令还带 expiresAt 过期时间，过期即忽略。另提供若干故障注入参数（丢命令、丢结果、
装货后断联、重连后上报冲突快照），用于回归验证调度端的重试、核对与人工补发流程。
"""
import argparse
import json
import os
from pathlib import Path
import sqlite3
import sys
import threading
import time
from uuid import uuid4

import paho.mqtt.client as mqtt

# 四个动作的固定顺序（与后端 Order.Action 的枚举声明顺序一致）：动作在元组中的下标就是“第几步”，从 0 开始。
ACTIONS = ("A1", "A2", "A3", "A4")


class Device:
    """模拟车的设备侧状态机与结果存储（一台车对应一个 SQLite 文件）。

    设计要点：
    - 每个成功执行的动作都先把结果（含唯一 eventId）写进 results 表并提交，之后才由调用方向调度端回报；
      “一次数据库提交”同时代表模拟动作完成和结果落盘，所以断联或重启后，已执行过的命令仍能查到原结果；
    - results 表以 commandId 为主键、(task, action) 唯一：同一命令号重复下发只返回第一次的结果（幂等），
      同一任务同一动作也只会落盘一次；
    - 设备不另外在内存里保存位置、载荷或已完成步数，而是每次从 results 表最后一行推出来（见 last()），
      因此进程重启后设备状态不会丢失。
    """

    def __init__(self, path, robot):
        """打开（或新建）设备数据库并建好结果表。

        :param path:  SQLite 文件路径；测试可传 ":memory:" 使用内存数据库
        :param robot: 本设备编号（R001 / R002）
        """
        self.robot = robot
        # isolation_level=None 关闭 sqlite3 模块的隐式事务：由 execute() 显式 BEGIN IMMEDIATE 开启写事务、
        # 借 with self.db 在退出时提交或回滚，保证“查是否已执行 + 校验动作顺序 + 写结果”在同一把写锁内完成。
        self.db = sqlite3.connect(path, isolation_level=None)
        # 结果表：id 为命令号（主键），body 为完整结果 JSON；UNIQUE(task, action) 防止同一任务同一动作重复落盘。
        self.db.execute("""CREATE TABLE IF NOT EXISTS results(
            id TEXT PRIMARY KEY, task TEXT, action TEXT, body TEXT NOT NULL,
            UNIQUE(task, action))""")

    def last(self):
        """返回设备当前“世界状态”摘要，供 /state 快照上报和动作顺序校验使用。

        取 results 表最后插入的一行（按 rowid 倒序的第一条，即最近一次成功执行的结果）：
        - 表为空（从未执行过任何命令）：视为刚就位的空闲设备，last=None，position 为初始停车点
          "P" + 车号末位（R001→P1、R002→P2），loaded=False；
        - 有记录：position、loaded 取自该结果，last 为该结果里的完整命令对象（command）。
        返回的字典同时作为设备状态快照的基础字段。
        """
        row = self.db.execute("SELECT body FROM results ORDER BY rowid DESC LIMIT 1").fetchone()
        if not row:
            return {"last": None, "position": "P" + self.robot[-1], "loaded": False}
        result = json.loads(row[0])
        return {**{k: result[k] for k in ("position", "loaded")}, "last": result["command"]}

    def lookup(self, command_id):
        """按命令号查询已落盘的结果（响应调度端带 lookup 的状态查询）。

        调度端在自动重试耗尽或人工批准补发时，会在 /control 查询里带 lookup=命令号，问设备“这条命令执行过没有”：
        查到就返回之前保存的结果 JSON（由调用方重新作为 /result 发出去），查不到返回 None。
        """
        row = self.db.execute("SELECT body FROM results WHERE id=?", (command_id,)).fetchone()
        return json.loads(row[0]) if row else None

    def execute(self, cmd):
        """校验并“执行”一条动作命令，把结果落盘后返回结果字典（本方法不发 MQTT，发送由调用方负责）。

        步骤（全部在一个 SQLite 写事务内，with 正常退出时提交、抛异常时回滚）：
        1. 参数校验：命令的 robotId 必须是本车，actionId 必须是 A1~A4，否则 ValueError("设备或动作不符")；
        2. 幂等检查：按 commandId 查 results——已存在且命令内容完全相同时直接返回原结果（重复下发不重做、eventId 不变），
           同号但内容不同则 ValueError("同号命令内容冲突")（命令号被挪用）；
        3. 顺序校验：last 为最近一次成功执行的命令，step 为本命令在 ACTIONS 中的下标（A1=0 … A4=3）：
           - A1（step==0）：要求设备空闲，即 last 为空或 last 是上一单的 A4（卸完货），否则 ValueError("上一单未卸货")；
           - A2~A4：要求 last 存在、属于同一任务同一分配（taskId、assignmentId 都相同），且 last 的动作正好是
             本动作的前一个（A1→A2→A3→A4），否则 ValueError("任务、分配或动作顺序不符")；
        4. 生成结果：eventId 为新 UUID（调度端收件箱的去重键）、command 原样带回、status 固定为 SUCCEEDED；
           loaded 在完成 A2、A3 后为 True，完成 A1、A4 后为 False；
           position 在完成 A1、A2 后为 A 点，完成 A3、A4 后为 B 点；
        5. 写入 results 表（提交事务），打印 EXECUTE 日志并返回结果字典。
        """
        if cmd["robotId"] != self.robot or cmd["actionId"] not in ACTIONS:
            raise ValueError("设备或动作不符")
        with self.db:
            # BEGIN IMMEDIATE：立刻取得写锁，避免两个连接同时做“查重 + 顺序校验 + 插入”。
            self.db.execute("BEGIN IMMEDIATE")
            found = self.lookup(cmd["commandId"])
            if found:
                if found["command"] != cmd:
                    raise ValueError("同号命令内容冲突")
                return found
            last = self.last()["last"]
            step = ACTIONS.index(cmd["actionId"])
            if step == 0:
                if last and last["actionId"] != "A4":
                    raise ValueError("上一单未卸货")
            elif (not last or last["taskId"] != cmd["taskId"]
                  or last["assignmentId"] != cmd["assignmentId"] or last["actionId"] != ACTIONS[step - 1]):
                raise ValueError("任务、分配或动作顺序不符")
            result = {"eventId": str(uuid4()), "command": cmd, "status": "SUCCEEDED",
                      "loaded": step in (1, 2), "position": "A" if step < 2 else "B"}
            self.db.execute("INSERT INTO results VALUES(?,?,?,?)",
                            (cmd["commandId"], cmd["taskId"], cmd["actionId"], json.dumps(result)))
        print("EXECUTE", self.robot, cmd["actionId"], cmd["commandId"], flush=True)
        return result


def main():
    """模拟车进程入口：解析参数、连接本地 MQTT 代理并一直运行到被停止。

    命令行参数：
    - robot：模拟哪台车（R001 / R002），同时用作 MQTT client_id、用户名和 SQLite 文件名；
    - --data：数据目录（必填，不存在会自动创建），数据库文件为 <data>/<robot>.sqlite3；
    - --drop-results N：前 N 次执行成功后故意不发送 /result（模拟结果丢失，验证调度端重试与人工补发）；
    - --drop-commands N（0~4）：前 N 条收到的命令不执行直接丢弃（模拟命令丢失）；
    - --load-outage N：首次完成 A2 装货并落盘后主动断联 N 秒（模拟装货后失联；0 表示关闭）；
    - --conflict-snapshots N：上述断联重连后，先发送 N 个载荷被取反（与真实状态不符）的状态快照（模拟上报冲突）；
    - --stdin-stop：标准输入读到一行时停止本进程（验收脚本用）。
    运行期间连接代理（断线自动重连），订阅本车的 /control 与 /command，在回调里处理状态查询和命令。
    """
    parser = argparse.ArgumentParser()
    parser.add_argument("robot", choices=("R001", "R002"))
    parser.add_argument("--data", type=Path, required=True)
    parser.add_argument("--drop-results", type=int, default=0)
    parser.add_argument("--drop-commands", type=int, choices=range(5), default=0)
    parser.add_argument("--load-outage", type=int, default=0, help="首次装货落盘后断联秒数")
    parser.add_argument("--conflict-snapshots", type=int, default=0, help="上述重连后反转载荷的快照数")
    parser.add_argument("--stdin-stop", action="store_true")
    args = parser.parse_args()
    # 确保数据目录存在；每台车一个独立的 SQLite 文件，重启后已执行的结果仍在。
    args.data.mkdir(parents=True, exist_ok=True)
    robot = args.robot
    device = Device(args.data / (robot + ".sqlite3"), robot)
    # 本车主题前缀，例如 fleet/local/demo/R001/，后面拼 control/command/state/result 组成完整主题。
    prefix = "fleet/local/demo/" + robot + "/"
    # Paho 客户端：client_id 必须与用户名相同（broker.py 的 Identity 插件会校验）；clean_session=True 表示每次连接都是新会话。
    client = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id=robot, clean_session=True)
    client.username_pw_set(robot, os.environ["FLEET_KEY_" + robot])
    # 断线后重连的等待时间在 1~3 秒之间。
    client.reconnect_delay_set(1, 3)
    # 以下状态在 Paho 网络线程与主线程之间按需共享：
    # session：本次连接的会话号（每次连接成功重新生成 UUID，未连接时为 None）。所有 state/result 都带它，
    #          调度端只接受与链路记录会话号一致的回报；/command 消息里的 sessionId 不等于当前会话就忽略。
    session = None
    # seq：本次连接内状态快照的递增序号，从 1 开始，每收到一次 /control 查询加一，连接成功时归零。
    seq = 0
    # resume_after：--load-outage 触发断联后要等待的秒数；主循环看到它非 0 就等待该秒数后重新连接，0 表示不重连。
    resume_after = 0
    # conflicts：剩余要发送“载荷取反”快照的次数（来自 --conflict-snapshots，断联重连后开始生效，用完归零）。
    conflicts = 0
    # 置位后主循环退出（--stdin-stop 读线程会置位，同时在 on_connect 失败等情况下也会让 loop_forever 返回）。
    stop = threading.Event()

    def connected(client, userdata, flags, reason, properties):
        """Paho 连接成功回调（在网络线程执行）：建立新会话并订阅本车主题。

        若代理拒绝连接（reason.is_failure）直接抛 RuntimeError("代理拒绝设备连接")；
        否则生成新的会话号（UUID）、把快照序号 seq 归零，订阅 /control 与 /command（QoS 1），打印 CONNECTED。
        每次重连都会换新会话，调度端据此区分旧会话下发的命令（旧会话的命令本设备不会再执行）。
        """
        nonlocal session, seq
        if reason.is_failure:
            raise RuntimeError("代理拒绝设备连接")
        session, seq = str(uuid4()), 0
        client.subscribe([(prefix + "control", 1), (prefix + "command", 1)])
        print("CONNECTED", robot, session, flush=True)

    def send(kind, payload):
        """向本车的 /state 或 /result 主题发布 JSON（QoS 1、不保留），并统一附上当前 sessionId。

        :param kind:    "state" 或 "result"
        :param payload: 消息体字典（复制一份并加上 sessionId 字段后序列化）
        """
        client.publish(prefix + kind, json.dumps({**payload, "sessionId": session}), qos=1, retain=False)

    def received(client, userdata, message):
        """Paho 消息到达回调（在网络线程执行）：处理 /control 状态查询与 /command 动作命令。

        - 保留消息（retain）或超过 8192 字节的载荷直接忽略（与后端 MqttGateway 的过滤规则一致）；
        - 主题是 /control（调度端状态查询，消息体带 nonce，可能带 lookup）：
          * seq 加一，作为本次快照序号；
          * 若带 lookup（命令号）：用 device.lookup 查这条命令是否已执行，查到则稍后把原结果重新发回；
          * 取 device.last() 作为状态主体；若 conflicts>0（断联实验后的冲突快照），把 loaded 取反并减一，
            打印 CONFLICT——只污染本次上报，不改设备真实状态；
          * 发送 /state：状态主体 + robotId + seq + nonce（原样回传挑战号）+ missingCommand
            （lookup 查无结果时填该命令号，告诉调度端“这条命令缺结果”；查到或没带 lookup 时为 None）；
          * 每 10 个快照打印一行 STATE；
          * 若 lookup 查到结果，紧接着把该结果作为 /result 重发（人工补发/重试耗尽后的结果回传路径）；
        - 主题是 /command：仅当消息里的 sessionId 等于当前会话、且当前时间小于 expiresAt（毫秒时间戳）时才处理，
          否则静默忽略（过期的重发命令、旧会话的命令都不执行）；
          * --drop-commands>0 时丢弃这条命令（打印 DROP_COMMAND），不执行；
          * 否则 device.execute 执行并返回结果（结果已落盘）；
          * 若 --load-outage>0 且刚执行的是 A2 装货：记下待重连等待秒数并清零该参数（只触发一次）、
            设定重连后要发的冲突快照数，打印 OFFLINE_AFTER_LOAD 后主动断开连接并返回——结果已落盘但故意
            不发 /result，模拟“装货后失联”；
          * 否则 --drop-results>0 时丢弃结果（打印 DROP），否则发送 /result；
        - 任何解析或业务校验异常（ValueError / KeyError / TypeError / SQLite 约束错误）只打印 REJECT 和异常类名，
          不向外抛，保证后续消息继续处理。
        """
        nonlocal seq, resume_after, conflicts
        if message.retain or len(message.payload) > 8192:
            return
        try:
            body = json.loads(message.payload)
            if message.topic == prefix + "control":
                seq += 1
                lookup = body.get("lookup")
                result = device.lookup(lookup) if lookup else None
                snapshot = device.last()
                # 故障实验：把本次上报的载荷取反，制造“设备快照与调度记录不一致”。
                if conflicts > 0:
                    conflicts -= 1
                    snapshot["loaded"] = not snapshot["loaded"]
                    print("CONFLICT", robot, seq, flush=True)
                send("state", {**snapshot, "robotId": robot, "seq": seq, "nonce": body["nonce"],
                               "missingCommand": lookup if not result else None})
                if seq % 10 == 0:
                    print("STATE", robot, seq, flush=True)
                # lookup 查到旧结果时直接重发，作为对调度端“回查”的答复。
                if result:
                    send("result", result)
            elif (message.topic == prefix + "command" and body["sessionId"] == session
                  and time.time() * 1000 < body["expiresAt"]):
                if args.drop_commands > 0:
                    args.drop_commands -= 1
                    print("DROP_COMMAND", robot, body["command"]["commandId"], flush=True)
                    return
                result = device.execute(body["command"])
                # 仅故障实验：装货和结果已提交，调度端尚未收到回报。
                if args.load_outage > 0 and result["command"]["actionId"] == "A2":
                    resume_after, args.load_outage = args.load_outage, 0
                    conflicts = args.conflict_snapshots
                    print("OFFLINE_AFTER_LOAD", robot, result["command"]["commandId"], flush=True)
                    client.disconnect()
                    return
                if args.drop_results > 0:
                    args.drop_results -= 1
                    print("DROP", robot, result["eventId"], flush=True)
                else:
                    send("result", result)
        except (ValueError, KeyError, TypeError, sqlite3.IntegrityError) as error:
            print("REJECT", robot, type(error).__name__, flush=True)

    # 在连接之前注册回调；之后 connect_async 成功时触发 connected，收到消息时触发 received。
    client.on_connect = connected
    client.on_message = received
    # --stdin-stop：起守护线程读一行标准输入（或 EOF），置位 stop 并断开客户端，让 loop_forever 返回。
    if args.stdin_stop:
        def wait_stop():
            """阻塞读标准输入一行（或 EOF），然后通知主线程停止并断开 MQTT 连接。"""
            sys.stdin.readline()
            stop.set()
            client.disconnect()
        threading.Thread(target=wait_stop, daemon=True).start()
    try:
        # 外层循环只用于 --load-outage 的“断联后等待若干秒再重连”。
        while not stop.is_set():
            # 异步发起连接（不阻塞，实际连接由 loop_forever 驱动）；keepalive=5 秒与后端网关一致。
            client.connect_async("127.0.0.1", int(os.getenv("FLEET_MQTT_PORT", "18883")), keepalive=5)
            # loop_forever 阻塞运行网络循环，直到 disconnect（stdin 停止或 load_outage 主动断开）才返回；
            # retry_first_connection=True 使首次连接失败时也会重试。
            client.loop_forever(retry_first_connection=True)
            # 没有待等待的断联间隔（正常停止）直接结束；否则等待 resume_after 秒，
            # 等待期间收到停止信号（stop.wait 返回 True）也结束，否则清零 resume_after 并重新连接。
            if not resume_after or stop.wait(resume_after):
                break
            resume_after = 0
    finally:
        # 退出前断开 MQTT 并关闭 SQLite 连接。
        client.disconnect()
        device.db.close()


if __name__ == "__main__":
    # 以脚本方式运行时启动模拟车；Ctrl+C（KeyboardInterrupt）视为正常停止，不打印堆栈。
    try:
        main()
    except KeyboardInterrupt:
        pass
