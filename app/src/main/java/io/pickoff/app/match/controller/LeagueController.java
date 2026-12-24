package io.pickoff.app.match.controller;

import io.pickoff.app.common.web.ApiProblem;
import io.pickoff.app.match.dto.LeagueList;
import io.pickoff.app.match.service.MatchService;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(path = "/api/v1/leagues", produces = MediaType.APPLICATION_JSON_VALUE)
public class LeagueController {
    private final MatchService matches;

    public LeagueController(MatchService matches) {
        this.matches = matches;
    }

    @GetMapping
    @ResponseStatus(HttpStatus.OK)
    @ApiResponse(responseCode = "503", description = "운영 대회 목록을 읽을 수 없음",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    public LeagueList listLeagues() {
        return matches.listLeagues();
    }
}
