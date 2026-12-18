# Coding style

## Line wrapping

- Keep a Java declaration, invocation, or method chain on one line when it fits within 200 characters, including indentation.
- When a declaration or invocation exceeds 200 characters, put every parameter or argument on its own indented line. Break after the opening parenthesis and put the closing parenthesis on its own line at the original indentation.
- When a method chain exceeds 200 characters, keep the receiver on the first line and put every chained call on its own indented line, starting with the dot. Apply the argument rule to any call that also needs wrapping.

```java
private QueryMonitor(
    ObservationLog diagnostics,
    SqlAnalyzer analyzer,
    ObservationLimits observationLimits,
    EventLimits notableEventLimits,
    @Nullable EventLogger notableExecutionLogger,
    Duration shutdownTimeout,
    int maxRetainedPatterns
) {
    // Constructor body
}
```

```java
var matchingExecutions = snapshots
    .stream()
    .filter(snapshot -> snapshot.runtimeId().equals(requestedRuntimeId))
    .flatMap(snapshot -> snapshot.statistics().values().stream())
    .filter(statistics -> statistics.failures() > 0)
    .toList();
```
