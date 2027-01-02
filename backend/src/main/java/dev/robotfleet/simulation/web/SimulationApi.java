package dev.robotfleet.simulation.web;

import dev.robotfleet.simulation.Simulation;
import dev.robotfleet.simulation.Simulation.Event;
import dev.robotfleet.simulation.Simulation.Input;
import dev.robotfleet.simulation.Simulation.Snapshot;
import dev.robotfleet.simulation.Simulation.Ticket;
import dev.robotfleet.simulation.Simulation.Vehicle;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

import static org.springframework.http.HttpStatus.NOT_FOUND;

/**
 * V0 内存模拟的 REST 接口层（统一前缀 {@code /api/v1}，由原 {@code Api} 更名并迁入 {@code simulation.web}，路径不变）。
 *
 * <p>职责很薄：把 HTTP 请求转交给单例的 {@link Simulation}，再把 Simulation 生成的
 * 不可变快照或视图对象交给 Spring 序列化成 JSON，本身不保存任何业务状态。
 * 即使启用了 mysql 持久化模式，这些接口也只读写内存模拟场景，不影响数据库。
 *
 * <p>接口分两类：
 * <ul>
 *   <li>GET 读接口：无副作用，直接读取当前内存快照。</li>
 *   <li>POST 写接口：请求体为 {@link Input}，必须携带 {@code run}、{@code version}、
 *       {@code requestId}、{@code operation}；由 Simulation 统一做幂等（同一 requestId 至多生效一次）
 *       和乐观并发校验（version 必须是客户端看到的最新版本）。</li>
 * </ul>
 *
 * <p>各方法没有写访问修饰符（包级私有）不影响 Spring MVC 映射。
 */
@RestController
@RequestMapping("/api/v1")
public class SimulationApi {
    /** Spring 注入的唯一 Simulation 单例，整个内存模拟场景的全部状态都在它里面。 */
    private final Simulation sim;
    /** 由 Spring 构造注入 Simulation 单例。 */
    public SimulationApi(Simulation sim) { this.sim = sim; }

    /** {@code GET /api/v1/snapshot}：返回当前完整内存快照（运行标识、版本号、暂停标志、车辆、任务、事件）。 */
    @GetMapping("/snapshot")
    public Snapshot snapshot() { return sim.snapshot(); }

    /** {@code GET /api/v1/robots}：只返回车辆列表（内部仍先取完整快照，再取出 robots 部分）。 */
    @GetMapping("/robots")
    List<Vehicle> robots() { return snapshot().robots(); }

    /**
     * {@code GET /api/v1/tasks/{id}}：按任务号查询单个任务。
     * 找不到该任务时返回 404。
     */
    @GetMapping("/tasks/{id}")
    Ticket task(@PathVariable String id) {
        return snapshot().tasks().stream().filter(t -> t.id().equals(id)).findFirst()
            .orElseThrow(() -> new ResponseStatusException(NOT_FOUND));
    }

    /**
     * {@code GET /api/v1/tasks/{id}/events}：返回该任务相关的事件列表（按发生顺序）。
     * 任务号不存在时返回空列表，而不是 404。
     */
    @GetMapping("/tasks/{id}/events")
    List<Event> events(@PathVariable String id) {
        return snapshot().events().stream().filter(e -> id.equals(e.task())).toList();
    }

    /**
     * {@code POST /api/v1/tasks}：受理一张新任务（取送单）。
     *
     * <p>请求体必须声明 {@code application/json}。这里会强制把 operation 设为 "create"、robot 置空，
     * 忽略请求体里的这两个字段，避免借创建接口夹带车辆控制操作；
     * run、version、requestId 原样透传，用于运行校验、乐观锁和幂等判断。
     *
     * @return 受理并尝试派单后的最新快照
     */
    @PostMapping(value="/tasks", consumes="application/json")
    Snapshot create(@RequestBody Input input) {
        return sim.apply(new Input(input.run(), input.version(), input.requestId(), "create", null));
    }

    /**
     * {@code POST /api/v1/simulation/runs}：写操作总入口，把请求体原样交给 {@link Simulation#apply(Input)}。
     *
     * <p>支持的 operation：{@code reset}（重开场景）、{@code pause}/{@code resume}（暂停/恢复新派单）、
     * {@code arm}/{@code disarm}（开关“装货后断联”故障注入）、{@code offline}/{@code online}
     * （手动断联/恢复核对）、{@code conflict}（在恢复核对时模拟一次设备快照冲突）。
     * 车辆类操作需要在 {@code robot} 字段指明车辆编号；{@code create} 也会被这里接受而创建任务。
     *
     * @return 处理后的最新快照；缺少必填参数或车辆不存在返回 400，运行/版本不匹配或
     *         requestId 被不同内容复用返回 409
     */
    @PostMapping(value="/simulation/runs", consumes="application/json")
    Snapshot control(@RequestBody Input input) { return sim.apply(input); }
}
