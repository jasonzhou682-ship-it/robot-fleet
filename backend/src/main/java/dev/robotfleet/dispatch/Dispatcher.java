package dev.robotfleet.dispatch;

import dev.robotfleet.fleet.Robot;
import java.util.*;
import java.util.stream.Collectors;

public class Dispatcher {
    public Optional<Robot> choose(List<Robot> fleet) {
        return fleet.stream().filter(Robot::available).min(Comparator.comparing(r -> r.id));
    }

    public String waiting(List<Robot> fleet) {
        String reason = fleet.stream().allMatch(r -> r.bound != null) ? "两车均忙" : "无可用车辆";
        return reason + " · " + fleet.stream().map(Robot::exclusion).collect(Collectors.joining("，"));
    }
}