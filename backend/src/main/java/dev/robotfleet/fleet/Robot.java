package dev.robotfleet.fleet;

import dev.robotfleet.adapter.VirtualRobot;
import dev.robotfleet.task.Order;

public final class Robot {
    public final String id;
    public final int battery;
    public final VirtualRobot device;
    public boolean online = true, cutAfterLoad;
    public Order bound;

    public Robot(String id, int battery, String parking) {
        this.id = id;
        this.battery = battery;
        device = new VirtualRobot(parking);
    }

    public boolean available() {
        var report = device.read();
        return online && bound == null && !report.loaded() && report.running() == null && report.task() == null;
    }

    public String exclusion() {
        return id + (online ? "" : " 离线") + (bound == null ? "" : " 占用 " + bound.id);
    }
}