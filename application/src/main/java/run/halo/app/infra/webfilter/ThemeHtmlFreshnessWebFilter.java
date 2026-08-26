package run.halo.app.infra.webfilter;

import java.time.Duration;
import java.util.Set;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.web.server.util.matcher.AndServerWebExchangeMatcher;
import org.springframework.security.web.server.util.matcher.MediaTypeServerWebExchangeMatcher;
import org.springframework.security.web.server.util.matcher.NegatedServerWebExchangeMatcher;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatcher;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatcher.MatchResult;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatchers;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/**
 * Serves anonymous, public theme pages with a short freshness window instead of the {@code no-store} directives Spring
 * Security applies by default.
 *
 * <p>Without any freshness the browser must re-download the HTML document on every visit, which puts a full network
 * round trip ahead of first paint even when every sub-resource is cached. A short private {@code max-age} lets a
 * returning visitor render instantly while bounding staleness to one minute.
 *
 * <p>The window is only applied when the request carries no session cookie — signed-in visitors keep the default
 * {@code no-store} — and the response varies on {@code Cookie} so that a cached anonymous page is not reused once a
 * session or different cookies are present.
 */
@Component
@Order(Ordered.LOWEST_PRECEDENCE)
public class ThemeHtmlFreshnessWebFilter implements WebFilter {

    static final String SESSION_COOKIE_NAME = "SESSION";

    private static final Duration FRESHNESS_WINDOW = Duration.ofSeconds(60);

    /** Paths that never represent public theme pages. */
    private static final String[] EXCLUDED_PATTERNS = {
        "/console/**",
        "/uc/**",
        "/api/**",
        "/apis/**",
        "/actuator/**",
        "/system/**",
        "/login/**",
        "/login",
        "/logout",
        "/signup",
        "/password-reset/**",
        "/challenges/**",
        "/upload/**"
    };

    private final ServerWebExchangeMatcher matcher;

    public ThemeHtmlFreshnessWebFilter() {
        var pathMatcher = ServerWebExchangeMatchers.pathMatchers(HttpMethod.GET, "/**");
        var excludedMatcher =
                new NegatedServerWebExchangeMatcher(ServerWebExchangeMatchers.pathMatchers(EXCLUDED_PATTERNS));
        var textHtmlMatcher = new MediaTypeServerWebExchangeMatcher(MediaType.TEXT_HTML);
        textHtmlMatcher.setIgnoredMediaTypes(Set.of(MediaType.ALL));
        this.matcher = new AndServerWebExchangeMatcher(pathMatcher, excludedMatcher, textHtmlMatcher);
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        if (hasSession(exchange)) {
            return chain.filter(exchange);
        }
        return matcher.matches(exchange)
                .filter(MatchResult::isMatch)
                .doOnNext(result -> exchange.getResponse().beforeCommit(() -> {
                    applyFreshnessWindow(exchange);
                    return Mono.empty();
                }))
                .then(Mono.defer(() -> chain.filter(exchange)));
    }

    private static boolean hasSession(ServerWebExchange exchange) {
        return exchange.getRequest().getCookies().containsKey(SESSION_COOKIE_NAME);
    }

    private static void applyFreshnessWindow(ServerWebExchange exchange) {
        var response = exchange.getResponse();
        if (response.getStatusCode() != HttpStatus.OK) {
            return;
        }
        var headers = response.getHeaders();
        var contentType = headers.getContentType();
        if (contentType == null || !MediaType.TEXT_HTML.isCompatibleWith(contentType)) {
            return;
        }
        // A session created while rendering means the page is not anonymous after all.
        if (response.getCookies().containsKey(SESSION_COOKIE_NAME)) {
            return;
        }
        headers.setCacheControl(
                CacheControl.maxAge(FRESHNESS_WINDOW).cachePrivate().getHeaderValue());
        headers.remove(HttpHeaders.PRAGMA);
        headers.remove(HttpHeaders.EXPIRES);
        headers.add(HttpHeaders.VARY, HttpHeaders.COOKIE);
    }
}
