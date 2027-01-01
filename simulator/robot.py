"""本机模拟器。一次数据库提交同时表示模拟动作完成和结果落盘。"""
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

ACTIONS = ("A1", "A2", "A3", "A4")


class Device:
    def __init__(self, path, robot):
        self.robot = robot
        self.db = sqlite3.connect(path, isolation_level=None)
        self.db.execute("""CREATE TABLE IF NOT EXISTS results(
            id TEXT PRIMARY KEY, task TEXT, action TEXT, body TEXT NOT NULL,
            UNIQUE(task, action))""")

    def last(self):
        row = self.db.execute("SELECT body FROM results ORDER BY rowid DESC LIMIT 1").fetchone()
        if not row:
            return {"last": None, "position": "P" + self.robot[-1], "loaded": False}
        result = json.loads(row[0])
        return {**{k: result[k] for k in ("position", "loaded")}, "last": result["command"]}

    def lookup(self, command_id):
        row = self.db.execute("SELECT body FROM results WHERE id=?", (command_id,)).fetchone()
        return json.loads(row[0]) if row else None

    def execute(self, cmd):
        if cmd["robotId"] != self.robot or cmd["actionId"] not in ACTIONS:
            raise ValueError("设备或动作不符")
        with self.db:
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
    parser = argparse.ArgumentParser()
    parser.add_argument("robot", choices=("R001", "R002"))
    parser.add_argument("--data", type=Path, required=True)
    parser.add_argument("--drop-results", type=int, default=0)
    parser.add_argument("--drop-commands", type=int, choices=range(5), default=0)
    parser.add_argument("--load-outage", type=int, default=0, help="首次装货落盘后断联秒数")
    parser.add_argument("--conflict-snapshots", type=int, default=0, help="上述重连后反转载荷的快照数")
    parser.add_argument("--stdin-stop", action="store_true")
    args = parser.parse_args()
    args.data.mkdir(parents=True, exist_ok=True)
    robot = args.robot
    device = Device(args.data / (robot + ".sqlite3"), robot)
    prefix = "fleet/local/demo/" + robot + "/"
    client = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id=robot, clean_session=True)
    client.username_pw_set(robot, os.environ["FLEET_KEY_" + robot])
    client.reconnect_delay_set(1, 3)
    session = None
    seq = 0
    resume_after = 0
    conflicts = 0
    stop = threading.Event()

    def connected(client, userdata, flags, reason, properties):
        nonlocal session, seq
        if reason.is_failure:
            raise RuntimeError("代理拒绝设备连接")
        session, seq = str(uuid4()), 0
        client.subscribe([(prefix + "control", 1), (prefix + "command", 1)])
        print("CONNECTED", robot, session, flush=True)

    def send(kind, payload):
        client.publish(prefix + kind, json.dumps({**payload, "sessionId": session}), qos=1, retain=False)

    def received(client, userdata, message):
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
                if conflicts > 0:
                    conflicts -= 1
                    snapshot["loaded"] = not snapshot["loaded"]
                    print("CONFLICT", robot, seq, flush=True)
                send("state", {**snapshot, "robotId": robot, "seq": seq, "nonce": body["nonce"],
                               "missingCommand": lookup if not result else None})
                if seq % 10 == 0:
                    print("STATE", robot, seq, flush=True)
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

    client.on_connect = connected
    client.on_message = received
    if args.stdin_stop:
        def wait_stop():
            sys.stdin.readline()
            stop.set()
            client.disconnect()
        threading.Thread(target=wait_stop, daemon=True).start()
    try:
        while not stop.is_set():
            client.connect_async("127.0.0.1", int(os.getenv("FLEET_MQTT_PORT", "18883")), keepalive=5)
            client.loop_forever(retry_first_connection=True)
            if not resume_after or stop.wait(resume_after):
                break
            resume_after = 0
    finally:
        client.disconnect()
        device.db.close()


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        pass
