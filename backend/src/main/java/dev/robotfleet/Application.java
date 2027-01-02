package dev.robotfleet;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 从根包扫描业务组件，按运行配置启用内存模拟或持久化调度。
 *
 * <p>运行模式由 Spring Profile 决定：
 * <ul>
 *   <li>默认（不激活 profile）：V0 内存模拟，{@code Simulation} + {@code SimulationApi} 等组件生效，不连数据库。</li>
 *   <li>{@code mysql}：V1 持久化派单，{@code DispatchService}/{@code QueueWorker}/{@code DashboardService} 等组件生效，
 *       由 Flyway 在启动时执行 db/migration 下的建表脚本，派单确认靠手动调用模拟确认接口。</li>
 *   <li>{@code mysql,mqtt}：在 mysql 基础上额外启用 {@code MqttGateway}、{@code RobotSessions}、
 *       {@code ReviewService}，命令通过 MQTT 发给模拟车，由设备回报结果。</li>
 * </ul>
 *
 * <p>{@code @EnableScheduling} 打开 Spring 的定时任务支持，供 {@code Simulation.tick()}、
 * {@code QueueWorker.drain()}、{@code MqttGateway.poll()}/{@code deliver()}、
 * {@code DashboardSocket.notifyChanges()} 这些 {@code @Scheduled} 方法运行。
 * 服务地址与端口在 application.properties 中配置（只监听本机 127.0.0.1:18270），同时提供前端静态页面。
 */
@EnableScheduling
@SpringBootApplication
public class Application {
    /** 启动 Spring Boot 应用：拉起 Web 服务、静态前端页面、定时任务线程，并按 profile 装配对应组件。 */
    public static void main(String[] args) {
        SpringApplication.run(Application.class, args);
    }
}
