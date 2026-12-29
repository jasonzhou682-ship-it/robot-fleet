package dev.robotfleet.task;

public final class Order {
    public enum State { QUEUED, ASSIGNED, RUNNING, RECONCILING, SUCCEEDED }
    public enum Action {
        A1("L1", "前往 A", 6), A2("L1", "装货", 4),
        A3("L2", "前往 B", 8), A4("L2", "卸货", 4);

        public final String leg, label;
        public final int ticks;
        Action(String leg, String label, int ticks) {
            this.leg = leg;
            this.label = label;
            this.ticks = ticks;
        }
    }
    public record Command(String id, String task, Action action) {}
    public final String id;
    public State state = State.QUEUED;
    public String robot, assignment, reason = "";
    public int completed;
    public Command current;

    public Order(String id) { this.id = id; }
    public Action next() { return Action.values()[completed]; }
}