package dev.robotfleet;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/** 从根包扫描业务组件，按运行配置启用内存模拟或持久化调度。 */
@EnableScheduling
@SpringBootApplication
public class Application {
    /** 启动 Spring Boot 应用（Web 服务、前端静态页面和定时任务线程都从这里拉起）。 */
    public static void main(String[] args) {
        SpringApplication.run(Application.class, args);
    }
}
