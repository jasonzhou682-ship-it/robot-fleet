"""仅监听本机，三个独立客户端身份。"""
import asyncio
import hmac
import os
import sys
import threading

from amqtt.broker import Broker
from amqtt.contexts import Action
from amqtt.plugins.base import BaseAuthPlugin, BaseTopicPlugin

ROBOTS = ("R001", "R002")
NAMES = ("dispatch", *ROBOTS)


class Identity(BaseAuthPlugin):
    async def authenticate(self, *, session):
        name = session.username
        if name not in NAMES or name != session.client_id or session.will_flag:
            return False
        password = os.environ["FLEET_KEY_" + name]
        return bool(password and session.password and hmac.compare_digest(session.password, password))


class Permissions(BaseTopicPlugin):
    async def topic_filtering(self, *, session, topic, action):
        parts = topic.split("/")
        if len(parts) != 5 or parts[:3] != ["fleet", "local", "demo"]:
            return False
        robot, kind = parts[3:]
        if robot not in ROBOTS or session.username not in ("dispatch", robot):
            return False
        downstream = (session.username == "dispatch") == (action == Action.PUBLISH)
        return kind in (("command", "control") if downstream else ("state", "result"))


async def main():
    for name in NAMES:
        if not os.environ.get("FLEET_KEY_" + name):
            raise ValueError("缺少本地模拟身份")
    port = int(os.getenv("FLEET_MQTT_PORT", "18883"))
    broker = Broker({
        "listeners": {"default": {"type": "tcp", "bind": f"127.0.0.1:{port}"}},
        "plugins": {"broker.Identity": {}, "broker.Permissions": {}},
    })
    await broker.start()
    print("BROKER_READY", flush=True)
    loop = asyncio.get_running_loop()
    stop = asyncio.Event()
    if "--stdin-stop" in sys.argv:
        def wait_stop():
            sys.stdin.readline()
            loop.call_soon_threadsafe(stop.set)
        threading.Thread(target=wait_stop, daemon=True).start()
    try:
        await stop.wait()
    finally:
        try:
            await broker.shutdown()
        except asyncio.CancelledError:
            # 中断验收时可能仍有未收到 PUBACK 的投递。
            pass


if __name__ == "__main__":
    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        pass
