"""仅监听本机，三个独立客户端身份。

本地 MQTT 代理进程（基于 amqtt 的异步 Broker），只在 127.0.0.1 上监听（端口取环境变量 FLEET_MQTT_PORT，默认 18883），
只服务于 V1 MQTT 模式的三个客户端：后端调度网关（用户名 dispatch）和两辆模拟车（robot.py，用户名 R001、R002）。
除转发消息外，本模块还通过两个插件约束连接：
- Identity（认证插件）：校验用户名、client_id 与密码，密码取自环境变量 FLEET_KEY_dispatch / FLEET_KEY_R001 / FLEET_KEY_R002；
- Permissions（主题权限插件）：只放行 fleet/local/demo/{车辆编号}/{command|control|state|result} 五段主题，
  并限定调度端只能发布 command/control、订阅 state/result，设备只能订阅 command/control、发布 state/result。

启动完成后在标准输出打印 BROKER_READY（启动脚本据此判断代理已就绪）；
带 --stdin-stop 时，标准输入读到一行（或 EOF）即优雅退出，供验收脚本结束时关闭代理。
"""
import asyncio
import hmac
import os
import sys
import threading

from amqtt.broker import Broker
from amqtt.contexts import Action
from amqtt.plugins.base import BaseAuthPlugin, BaseTopicPlugin

# 允许接入的两台模拟车编号（与后端 MqttGateway.ROBOTS、数据库 robot 表中的车辆一致）。
ROBOTS = ("R001", "R002")
# 全部合法用户名：调度端 dispatch 加上两辆模拟车。
NAMES = ("dispatch", *ROBOTS)


class Identity(BaseAuthPlugin):
    """amqtt 认证插件：决定客户端（CONNECT 报文）能否登录本代理。

    以下四条全部满足才允许连接，任何一条不满足都返回 False 被 amqtt 拒绝：
    1. 用户名必须是 dispatch / R001 / R002 之一；
    2. client_id（MQTT 客户端标识）必须与用户名相同，防止用某个身份的用户名配另一个 client_id 冒用；
    3. 不允许设置遗嘱消息（will_flag 必须为 False）——设备离线由调度端按链路快照超时判定，不靠代理代发遗嘱；
    4. 密码必须等于环境变量 FLEET_KEY_<用户名> 的值，并用 hmac.compare_digest 做常量时间比较，避免时序侧信道。
    """

    async def authenticate(self, *, session):
        """amqtt 收到 CONNECT 报文时调用；返回 True 表示认证通过，False 表示拒绝连接。

        :param session: amqtt 的会话对象，可读取 username / client_id / password / will_flag 等连接参数
        """
        name = session.username
        if name not in NAMES or name != session.client_id or session.will_flag:
            return False
        password = os.environ["FLEET_KEY_" + name]
        return bool(password and session.password and hmac.compare_digest(session.password, password))


class Permissions(BaseTopicPlugin):
    """amqtt 主题权限插件：对每次发布或订阅检查主题是否允许访问。

    主题固定为五段：fleet / local / demo / {robot} / {kind}，其中 robot 只能是 R001 或 R002，
    且调用者必须是 dispatch 或该车本身（session.username == robot），因此：
    - 设备只能访问自己名下的主题，碰不到另一台车的主题；
    - kind 再按消息方向限制：
      * 下行（dispatch 发布，或设备订阅）：只允许 command（下发命令）和 control（状态查询）；
      * 上行（设备发布，或 dispatch 订阅）：只允许 state（状态快照）和 result（动作结果）。
    “是否下行”由一行表达式算出：用户名是否为 dispatch 与 动作是否为 PUBLISH 结果相同，就是下行。
    """

    async def topic_filtering(self, *, session, topic, action):
        """amqtt 在发布或订阅时调用；返回 False 表示拒绝本次操作。

        :param session: 发起操作的客户端会话（用来取 username）
        :param topic:   被访问的主题；订阅时可能带 + 通配符，此时 parts[3] 为 "+"，不在 ROBOTS 中会被拒
        :param action:  amqtt 的动作枚举：Action.PUBLISH 发布、Action.SUBSCRIBE 订阅
        """
        parts = topic.split("/")
        if len(parts) != 5 or parts[:3] != ["fleet", "local", "demo"]:
            return False
        robot, kind = parts[3:]
        if robot not in ROBOTS or session.username not in ("dispatch", robot):
            return False
        downstream = (session.username == "dispatch") == (action == Action.PUBLISH)
        return kind in (("command", "control") if downstream else ("state", "result"))


async def main():
    """启动代理并等待退出信号（阻塞直到 stop 事件被置位）。

    1. 先检查 FLEET_KEY_dispatch / FLEET_KEY_R001 / FLEET_KEY_R002 三个环境变量是否都存在，缺任何一个就抛
       ValueError("缺少本地模拟身份")，避免带着空密码启动；
    2. 读取端口（环境变量 FLEET_MQTT_PORT，默认 18883），创建只绑定 127.0.0.1 的 amqtt Broker，
       并加载本模块的 Identity、Permissions 两个插件（配置名 broker.Identity / broker.Permissions 即对应本文件的类）；
    3. 打印 BROKER_READY，表示可以连接；
    4. 正常情况下一直等待 stop 事件；若命令行带 --stdin-stop，则起一个守护线程读标准输入一行（或 EOF），
       再用 loop.call_soon_threadsafe 把 stop 置位（线程安全地唤醒事件循环）；
    5. 退出时在 finally 里 shutdown 代理；若 shutdown 期间因仍有未收到 PUBACK 的投递而被取消（CancelledError），直接忽略。
    """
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
    # 带 --stdin-stop 时，标准输入的一行（或 EOF）就代表验收结束，通知事件循环退出。
    if "--stdin-stop" in sys.argv:
        def wait_stop():
            """阻塞读标准输入一行（含 EOF 返回空串），然后线程安全地置位 stop。"""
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
    # 以脚本方式运行时启动代理；Ctrl+C（KeyboardInterrupt）视为正常停止，不打印堆栈。
    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        pass
