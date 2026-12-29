package io.github.ngquangdat.timetravel;

import java.time.Instant;

/** Where the time override is stored. */
public interface OverrideSource {

    /**
     * @param api    what asked for the time, e.g. {@code LocalDate.now()} or {@code SQL}; used for the call trace
     * @param caller where it was asked from, e.g. {@code com.acme.OrderService.close:42}; may be {@code null}
     * @return the current fake instant, or {@code null} when no override is active
     */
    Instant currentFakeInstant(String api, String caller);
}
