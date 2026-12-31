package me.sajit.javacompiler;

import java.util.List;
import java.util.Objects;

/** The body of a debug request. {@code breakpoints} are line numbers; none means recording from the start. */
public record DebugRequest(String code, String stdin, List<Integer> breakpoints) {
    private static final int MAX_BREAKPOINTS = 200; // Far more than anyone sets by hand.

    public DebugRequest {
        breakpoints = breakpoints == null ? List.of() : breakpoints.stream().filter(Objects::nonNull).limit(MAX_BREAKPOINTS).toList();
    }
}
