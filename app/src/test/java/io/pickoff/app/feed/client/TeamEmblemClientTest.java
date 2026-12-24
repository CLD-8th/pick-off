package io.pickoff.app.feed.client;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.headerDoesNotExist;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import io.pickoff.app.feed.client.TeamEmblemClient.Image;
import io.pickoff.app.feed.client.TeamEmblemClient.Reason;
import io.pickoff.app.feed.client.TeamEmblemClient.Throttled;
import io.pickoff.app.feed.client.TeamEmblemClient.Unavailable;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class TeamEmblemClientTest {
    private static final String PROVIDER = "https://statpal.io/api/v2/soccer/images/?type=team&id=2344156";
    private static final String MEDIA = "https://media.statpal.io/team.png?token=signed-test&expires=123";

    private final RestClient.Builder providerBuilder = RestClient.builder().baseUrl("https://statpal.io");
    private final RestClient.Builder mediaBuilder = RestClient.builder();
    private final MockRestServiceServer provider = MockRestServiceServer.bindTo(providerBuilder).build();
    private final MockRestServiceServer media = MockRestServiceServer.bindTo(mediaBuilder).build();
    private final TeamEmblemClient client = new TeamEmblemClient(providerBuilder.build(), mediaBuilder.build());

    @AfterEach
    void verifyRequests() {
        provider.verify();
        media.verify();
    }

    @Test
    void fetchesCanonicalRouteThenOnlyTheSignedImage() throws Exception {
        redirect(MEDIA);
        byte[] png = png(8);
        media.expect(requestTo(MEDIA)).andRespond(withSuccess(png, MediaType.IMAGE_PNG));
        assertArrayEquals(png, assertInstanceOf(Image.class, client.fetchSoccer("2344156")).png());
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://media.statpal.io/team.png", "https://media.statpal.io.example/team.png",
            "https://media.statpal.io:8443/team.png", "https://media.statpal.io/team.png?%61ccess_key=secret",
            "https://someone@media.statpal.io/team.png"})
    void refusesUnsafeImageLocations(String location) {
        redirect(location);
        assertEquals(new Unavailable(Reason.RETRY), client.fetchSoccer("2344156"));
    }

    @Test
    void refusesASecondRedirectFromTheImageHost() {
        redirect(MEDIA);
        media.expect(requestTo(MEDIA)).andRespond(withStatus(HttpStatus.FOUND).header(HttpHeaders.LOCATION, MEDIA + "4"));
        assertEquals(new Unavailable(Reason.RETRY), client.fetchSoccer("2344156"));
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 404})
    void missingImagesDoNotProduceABlob(int status) {
        provider.expect(requestTo(PROVIDER)).andRespond(withStatus(HttpStatus.valueOf(status)));
        assertEquals(new Unavailable(Reason.MISSING), client.fetchSoccer("2344156"));
    }

    @Test
    void passesRetryAfterFromMediaToTheWorker() {
        redirect(MEDIA);
        media.expect(requestTo(MEDIA)).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS).header(HttpHeaders.RETRY_AFTER, "180"));
        assertEquals(new Throttled("180"), client.fetchSoccer("2344156"));
    }

    @Test
    void rejectsTruncatedPngWithAValidSignature() {
        redirect(MEDIA);
        byte[] malformed = {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10, 0};
        media.expect(requestTo(MEDIA)).andRespond(withSuccess(malformed, MediaType.IMAGE_PNG));
        assertEquals(new Unavailable(Reason.RETRY), client.fetchSoccer("2344156"));
    }

    @Test
    void rejectsOversizedImagesBeforeDecoding() throws Exception {
        redirect(MEDIA);
        media.expect(requestTo(MEDIA)).andRespond(withSuccess(png(1025), MediaType.IMAGE_PNG));
        assertEquals(new Unavailable(Reason.RETRY), client.fetchSoccer("2344156"));
    }

    @Test
    void mapsStatPalTeamToNbaPngWithoutUsingStatPalCredentials() throws Exception {
        byte[] png = png(16);
        media.expect(requestTo("https://a.espncdn.com/i/teamlogos/nba/500/bos.png"))
                .andExpect(headerDoesNotExist(HttpHeaders.AUTHORIZATION))
                .andRespond(withSuccess(png, MediaType.IMAGE_PNG));
        assertArrayEquals(png, assertInstanceOf(Image.class, client.fetchLeagueLogo("nba", "2566")).png());
    }

    @Test
    void nflUsesItsOwnLogoDirectoryAndTeamIds() throws Exception {
        byte[] png = png(16);
        media.expect(requestTo("https://a.espncdn.com/combiner/i?img=/i/teamlogos/nfl/500/nyj.png&w=256&h=256"))
                .andRespond(withSuccess(png, MediaType.IMAGE_PNG));
        assertArrayEquals(png, assertInstanceOf(Image.class, client.fetchLeagueLogo("nfl", "3208")).png());
        assertEquals(new Unavailable(Reason.MISSING), client.fetchLeagueLogo("nfl", "2566"));
    }

    @ParameterizedTest
    @CsvSource({"2659,bos", "10903,utah"})
    void downloadsNhlTeamPngsFromTheNhlDirectory(String sourceId, String code) throws Exception {
        byte[] png = png(16);
        media.expect(requestTo("https://a.espncdn.com/i/teamlogos/nhl/500/" + code + ".png"))
                .andExpect(headerDoesNotExist(HttpHeaders.AUTHORIZATION))
                .andRespond(withSuccess(png, MediaType.IMAGE_PNG));
        assertArrayEquals(png, assertInstanceOf(Image.class, client.fetchLeagueLogo("nhl", sourceId)).png());
    }

    @Test
    void unknownNbaTeamDoesNotCallTheSoccerEndpoint() {
        assertEquals(new Unavailable(Reason.MISSING), client.fetchLeagueLogo("nba", "2344156"));
    }

    private void redirect(String location) {
        provider.expect(requestTo(PROVIDER)).andRespond(withStatus(HttpStatus.FOUND).header(HttpHeaders.LOCATION, location));
    }

    private static byte[] png(int width) throws Exception {
        var image = new BufferedImage(width, 8, BufferedImage.TYPE_INT_ARGB);
        try (var bytes = new ByteArrayOutputStream()) {
            ImageIO.write(image, "png", bytes);
            return bytes.toByteArray();
        }
    }
}
