package com.minicloud.api.lambda.runtime;

import com.minicloud.api.domain.Function;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * Picks the runtime for a function. A runtime name nothing supports is an error: it used to
 * fall back to Python, so a Bash or Ruby script was silently run by the Python interpreter.
 */
@Component
@RequiredArgsConstructor
public class LambdaRuntimeFactory {

    private final List<LambdaRuntime> runtimes;

    public Optional<LambdaRuntime> find(String runtimeName) {
        if (runtimeName == null) {
            return Optional.empty();
        }
        return runtimes.stream().filter(r -> r.supports(runtimeName)).findFirst();
    }

    /** @throws IllegalArgumentException when no runtime can run {@code runtimeName} */
    public LambdaRuntime getRuntime(String runtimeName) {
        return find(runtimeName).orElseThrow(() -> new IllegalArgumentException(
                "Runtime " + runtimeName + " is not supported. Supported: " + supportedRuntimes()));
    }

    /** The {@link Function.Runtime} values that can actually run, e.g. [PYTHON, NODE, JAVA, BASH, DOCKER]. */
    public List<String> supportedRuntimes() {
        return Arrays.stream(Function.Runtime.values())
                .map(Enum::name)
                .filter(name -> find(name).isPresent())
                .toList();
    }
}
