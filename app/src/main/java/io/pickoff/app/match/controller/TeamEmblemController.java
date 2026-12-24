package io.pickoff.app.match.controller;

import io.pickoff.app.common.web.ApiProblem;
import io.pickoff.app.match.repository.TeamEmblemRepository;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import java.math.BigInteger;
import java.time.Duration;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class TeamEmblemController {
    private final TeamEmblemRepository emblems;

    public TeamEmblemController(TeamEmblemRepository emblems) {
        this.emblems = emblems;
    }

    @GetMapping(path = "/api/v1/teams/{teamId}/emblem", produces = MediaType.IMAGE_PNG_VALUE)
    @ApiResponse(responseCode = "200", description = "저장된 팀 엠블럼",
            content = @Content(mediaType = MediaType.IMAGE_PNG_VALUE, schema = @Schema(type = "string", format = "binary")),
            headers = {
                @Header(name = HttpHeaders.ETAG, required = true, schema = @Schema(type = "string")),
                @Header(name = HttpHeaders.CACHE_CONTROL, required = true, schema = @Schema(type = "string"))
            })
    @ApiResponse(responseCode = "304", description = "If-None-Match와 일치하는 이미지", content = @Content,
            headers = {
                @Header(name = HttpHeaders.ETAG, required = true, schema = @Schema(type = "string")),
                @Header(name = HttpHeaders.CACHE_CONTROL, required = true, schema = @Schema(type = "string"))
            })
    @ApiResponse(responseCode = "400", description = "잘못된 팀 ID",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "저장된 엠블럼 없음",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "503", description = "저장소 사용 불가",
            content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<byte[]> get(@PathVariable("teamId") String teamId) {
        if (!teamId.matches("[0-9]{1,20}")) throw invalidId();
        var id = new BigInteger(teamId);
        if (id.signum() <= 0 || id.bitLength() > 64) throw invalidId();
        var image = emblems.find(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "TEAM_EMBLEM_NOT_FOUND"));
        return ResponseEntity.ok().contentType(MediaType.IMAGE_PNG)
                .cacheControl(CacheControl.maxAge(Duration.ofHours(1)).cachePublic())
                .eTag(image.etag()).body(image.png());
    }

    private static ResponseStatusException invalidId() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
    }
}
