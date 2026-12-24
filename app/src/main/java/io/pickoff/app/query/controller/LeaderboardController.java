package io.pickoff.app.query.controller;

import io.pickoff.app.common.web.ApiProblem;
import io.pickoff.app.query.dto.LeaderboardView;
import io.pickoff.app.query.service.LeaderboardService;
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
@RequestMapping(path = "/api/v1/leaderboard", produces = MediaType.APPLICATION_JSON_VALUE)
public class LeaderboardController {
    private final LeaderboardService leaderboard;

    public LeaderboardController(LeaderboardService leaderboard) {
        this.leaderboard = leaderboard;
    }

    @GetMapping
    @ResponseStatus(HttpStatus.OK)
    @ApiResponse(responseCode = "200", description = "생성 시각과 공개 점수 상위 100명", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "503", description = "공개 순위를 읽을 수 없음",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    public LeaderboardView top100() {
        return leaderboard.top100();
    }
}
