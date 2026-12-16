package com.minicloud.api.compute.runtime;

import java.util.Optional;

/**
 * Where an EC2 instance actually runs. MiniCloud has a local-process runtime, a Docker runtime
 * and a mock; {@link RuntimeFactory} picks one per instance and remembers the choice.
 */
public interface ComputeRuntime {
    RuntimeHandle launch(LaunchSpec spec);
    RuntimeStatus status(RuntimeHandle handle);
    void stop(RuntimeHandle handle);
    void terminate(RuntimeHandle handle);
    CommandResult exec(RuntimeHandle handle, CommandSpec command);
    String getRuntimeType();

    /** Kills the instance abruptly, as a crash would (chaos experiments). Defaults to terminate. */
    default void kill(RuntimeHandle handle) {
        terminate(handle);
    }

    /** CPU use since the last sample, as a percentage of one core, when the runtime can measure it. */
    default Optional<Double> cpuPercent(RuntimeHandle handle) {
        return Optional.empty();
    }
}
