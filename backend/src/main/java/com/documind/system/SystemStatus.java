package com.documind.system;

public record SystemStatus(State status, Components components) {
    public enum State { UP, DEGRADED, DOWN }

    public record Components(State backend, State database, State aiService) {}
}
