package io.pickoff.app.match.controller;

import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.common.web.ApiProblem;
import io.pickoff.app.common.web.PageResponse;
import io.pickoff.app.match.dto.FixtureDetail;
import io.pickoff.app.match.dto.FixtureListQuery;
import io.pickoff.app.match.dto.FixtureSummary;
import io.pickoff.app.match.service.MatchService;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import java.math.BigInteger;
import java.time.LocalDate;
import org.jspecify.annotations.Nullable;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping(path = "/api/v1/fixtures", produces = MediaType.APPLICATION_JSON_VALUE)
@ApiResponse(responseCode = "400", description = "잘못된 날짜·ID·커서·페이지 크기",
        content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
@ApiResponse(responseCode = "404", description = "지정 리그 또는 경기 없음",
        content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
@ApiResponse(responseCode = "503", description = "경기 정보를 읽을 수 없음",
        content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
public class MatchController {
    private static final BigInteger MAX_ID = new BigInteger("18446744073709551615");
    private final MatchService matches;

    public MatchController(MatchService matches) {
        this.matches = matches;
    }

    @GetMapping
    @ResponseStatus(HttpStatus.OK)
    public PageResponse<FixtureSummary> listFixtures(
            @Parameter(description = "한국 시간 단일 날짜. fromDate·toDate와 함께 사용할 수 없음")
            @RequestParam(name = "date", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate date,
            @Parameter(description = "한국 시간 범위의 첫 날. toDate와 함께 지정")
            @RequestParam(name = "fromDate", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate fromDate,
            @Parameter(description = "한국 시간 범위의 마지막 날. 양 끝을 포함해 최대 31일")
            @RequestParam(name = "toDate", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate toDate,
            @RequestParam(name = "leagueId", required = false) @Pattern(regexp = "[0-9]+") @Nullable String leagueId,
            @RequestParam(name = "cursor", required = false) @Nullable String cursor,
            @RequestParam(name = "limit", defaultValue = "20") @Min(1) @Max(100) int limit) {
        var id = leagueId == null ? null : parseId(leagueId);
        if (date != null && fromDate == null && toDate == null) {
            return matches.listFixtures(new FixtureListQuery(date, id, cursor, limit));
        }
        if (date == null && fromDate != null && toDate != null) {
            return matches.listFixtures(new FixtureListQuery(fromDate, toDate, id, cursor, limit));
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
    }

    @GetMapping("/{fixtureId}")
    @ResponseStatus(HttpStatus.OK)
    public FixtureDetail getFixture(@PathVariable(name = "fixtureId") @Pattern(regexp = "[0-9]+") String fixtureId) {
        return matches.getFixture(new FixtureId(parseId(fixtureId)));
    }

    private static BigInteger parseId(String input) {
        if (!input.matches("[0-9]{1,20}")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
        var value = new BigInteger(input);
        if (value.signum() <= 0 || value.compareTo(MAX_ID) > 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
        }
        return value;
    }
}
