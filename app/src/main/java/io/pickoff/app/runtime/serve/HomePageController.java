package io.pickoff.app.runtime.serve;

import io.pickoff.app.identity.OidcProvider;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.util.HtmlUtils;

@Controller
public class HomePageController {
    private static final String GOOGLE_START = "<!-- google-login -->";
    private static final String GOOGLE_END = "<!-- /google-login -->";
    private static final MediaType HTML_UTF8 = new MediaType("text", "html", StandardCharsets.UTF_8);
    private final String html;
    private final String ops;
    private final String myPredictions;
    private final String leaderboard;

    public HomePageController(ClientRegistrationRepository registrations, ServeProperties serve,
                              @Value("${APP_VERSION:}") String version) throws IOException {
        String template = page("index", serve.site(), version);
        ops = page("ops", serve.site(), version);
        myPredictions = page("my-predictions", serve.site(), version);
        leaderboard = page("leaderboard", serve.site(), version);
        html = registrations.findByRegistrationId(OidcProvider.GOOGLE.registrationId()) == null
                ? withoutGoogleLink(template) : template;
    }

    @GetMapping({"/", "/index.html"})
    public ResponseEntity<String> home() {
        return ResponseEntity.ok().contentType(HTML_UTF8).cacheControl(CacheControl.noStore()).body(html);
    }

    @GetMapping("/ops")
    public ResponseEntity<String> operations() {
        return ResponseEntity.ok().contentType(HTML_UTF8).cacheControl(CacheControl.noStore())
                .body(ops);
    }

    @GetMapping("/my-predictions")
    public ResponseEntity<String> myPredictions() {
        return ResponseEntity.ok().contentType(HTML_UTF8).cacheControl(CacheControl.noStore()).body(myPredictions);
    }

    @GetMapping("/leaderboard")
    public ResponseEntity<String> leaderboard() {
        return ResponseEntity.ok().contentType(HTML_UTF8).cacheControl(CacheControl.noStore()).body(leaderboard);
    }

    private static String page(String name, String site, String version) throws IOException {
        String template = new ClassPathResource("static/" + name + ".html").getContentAsString(StandardCharsets.UTF_8);
        return template.replace("<!--app-site-->", HtmlUtils.htmlEscape(site))
                .replace("<!--app-version-->", version.isBlank() ? "미지정" : HtmlUtils.htmlEscape(version));
    }

    private static String withoutGoogleLink(String template) {
        int start = template.indexOf(GOOGLE_START);
        int end = template.indexOf(GOOGLE_END, start + GOOGLE_START.length());
        if (start < 0 || end < 0) {
            throw new IllegalStateException("홈 로그인 링크 표시 범위를 찾을 수 없습니다.");
        }
        return template.substring(0, start) + template.substring(end + GOOGLE_END.length());
    }
}
