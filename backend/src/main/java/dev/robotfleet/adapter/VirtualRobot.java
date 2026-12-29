package dev.robotfleet.adapter;

import dev.robotfleet.task.Order.Command;

// 模拟端只保存自身所见的进度，不读取调度端订单对象。
public final class VirtualRobot {
    public record Report(String task, int completed, boolean loaded, Command running, String position, int elapsed) {}
    private String task, position;
    private boolean loaded;
    private int completed, elapsed;
    private Command running;

    public VirtualRobot(String parking) { position = parking; }

    public Report read() { return new Report(task, completed, loaded, running, position, elapsed); }

    public void start(Command command) {
        if (command.equals(running)) return;
        if (running != null || command.action().ordinal() != completed ||
                (task != null && !task.equals(command.task()))) throw new IllegalStateException();
        task = command.task();
        running = command;
        elapsed = 0;
    }

    public Command tick() {
        if (running == null || ++elapsed < running.action().ticks) return null;
        switch (running.action()) {
            case A1 -> position = "A";
            case A2 -> loaded = true;
            case A3 -> position = "B";
            case A4 -> loaded = false;
        }
        Command result = running;
        running = null;
        elapsed = 0;
        completed++;
        return result;
    }

    public void release() {
        if (completed != 4 || loaded) throw new IllegalStateException();
        task = null;
        completed = 0;
    }
}