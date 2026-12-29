package com.example.demo;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** GET /time shows what "now" is through every path, so you can watch the override take effect. */
@RestController
public class TimeController {

    private final TimeService timeService;
    private final ContractRepository repository;
    private final ContractMapper mapper;

    public TimeController(TimeService timeService, ContractRepository repository, ContractMapper mapper) {
        this.timeService = timeService;
        this.repository = repository;
        this.mapper = mapper;
    }

    @GetMapping("/time")
    public Map<String, Object> time() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("LocalDate.now()", timeService.today().toString());
        result.put("LocalDateTime.now()", timeService.localDateTime().toString());
        result.put("Instant.now()", timeService.instant().toString());
        result.put("new Date()", timeService.legacyDate().toInstant().toString());
        result.put("Calendar.getInstance()", timeService.legacyCalendar().toInstant().toString());
        result.put("System.currentTimeMillis()", Instant.ofEpochMilli(timeService.legacyMillis()).toString());
        result.put("LocalDateTime.now(clock bean)", timeService.fromInjectedClock().toString());
        result.put("JdbcTemplate: select now()", timeService.databaseNow().toString());
        result.put("MyBatis: select localtimestamp", mapper.databaseLocalTimestamp().toString());
        result.put("JPA: contracts with expiry_date < current_date", repository.countExpiredJpql());
        return result;
    }
}
