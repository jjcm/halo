package run.halo.app.infra.config;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URL;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.springframework.core.io.AbstractResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.web.reactive.resource.AbstractResourceResolver;
import org.springframework.web.reactive.resource.HttpResource;
import org.springframework.web.reactive.resource.ResourceResolverChain;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * A resource resolver that serves precompressed sibling files (e.g. {@code file.css.br} or {@code file.css.gz}) using
 * the <b>server's</b> preferred coding order instead of the client's {@code Accept-Encoding} header order.
 *
 * <p>{@link org.springframework.web.reactive.resource.EncodedResourceResolver} iterates the codings in the order the
 * client listed them, and mainstream browsers send {@code Accept-Encoding: gzip, deflate, br, zstd}, so a denser brotli
 * variant would never be picked even when it exists. This resolver prefers brotli over gzip whenever the client accepts
 * it.
 *
 * <p>It also ignores a sibling that is older than the original file, so a manually edited asset is never shadowed by a
 * stale precompressed variant.
 */
public class PreferredEncodedResourceResolver extends AbstractResourceResolver {

    /** Server-side preference order: densest codec first. */
    private static final List<String> PREFERRED_CODINGS = List.of("br", "gzip");

    private static final Map<String, String> EXTENSIONS = Map.of("br", ".br", "gzip", ".gz");

    @Override
    protected Mono<Resource> resolveResourceInternal(
            @Nullable ServerWebExchange exchange,
            String requestPath,
            List<? extends Resource> locations,
            ResourceResolverChain chain) {
        return chain.resolveResource(exchange, requestPath, locations).map(resource -> {
            if (exchange == null) {
                return resource;
            }
            var acceptedCodings = parseAcceptEncoding(exchange);
            if (acceptedCodings.isEmpty()) {
                return resource;
            }
            for (var coding : PREFERRED_CODINGS) {
                if (!acceptedCodings.contains(coding)) {
                    continue;
                }
                try {
                    var encoded = new EncodedResource(resource, coding, EXTENSIONS.get(coding));
                    if (encoded.exists() && isFresh(encoded, resource)) {
                        return encoded;
                    }
                } catch (IOException e) {
                    // Cannot derive the sibling resource; fall back to the original.
                }
            }
            return resource;
        });
    }

    @Override
    protected Mono<String> resolveUrlPathInternal(
            String resourceUrlPath, List<? extends Resource> locations, ResourceResolverChain chain) {
        return chain.resolveUrlPath(resourceUrlPath, locations);
    }

    private static List<String> parseAcceptEncoding(ServerWebExchange exchange) {
        var header = exchange.getRequest().getHeaders().getFirst(HttpHeaders.ACCEPT_ENCODING);
        if (header == null || header.isBlank()) {
            return List.of();
        }
        return List.of(header.toLowerCase(Locale.ROOT).split(",")).stream()
                .map(token -> {
                    int idx = token.indexOf(';');
                    return (idx >= 0 ? token.substring(0, idx) : token).strip();
                })
                .toList();
    }

    private static boolean isFresh(Resource encoded, Resource original) {
        try {
            return encoded.lastModified() >= original.lastModified();
        } catch (IOException e) {
            // The last-modified timestamp is not available (e.g. classpath resource in a jar);
            // assume the precompressed variant is up-to-date.
            return true;
        }
    }

    private static final class EncodedResource extends AbstractResource implements HttpResource {

        private final Resource original;

        private final String coding;

        private final Resource encoded;

        EncodedResource(Resource original, String coding, String extension) throws IOException {
            this.original = original;
            this.coding = coding;
            this.encoded = original.createRelative(original.getFilename() + extension);
        }

        @Override
        public InputStream getInputStream() throws IOException {
            return this.encoded.getInputStream();
        }

        @Override
        public boolean exists() {
            return this.encoded.exists();
        }

        @Override
        public boolean isReadable() {
            return this.encoded.isReadable();
        }

        @Override
        public boolean isOpen() {
            return this.encoded.isOpen();
        }

        @Override
        public boolean isFile() {
            return this.encoded.isFile();
        }

        @Override
        public URL getURL() throws IOException {
            return this.encoded.getURL();
        }

        @Override
        public URI getURI() throws IOException {
            return this.encoded.getURI();
        }

        @Override
        public java.io.File getFile() throws IOException {
            return this.encoded.getFile();
        }

        @Override
        public long contentLength() throws IOException {
            return this.encoded.contentLength();
        }

        @Override
        public long lastModified() throws IOException {
            return this.encoded.lastModified();
        }

        @Override
        public Resource createRelative(String relativePath) throws IOException {
            return this.encoded.createRelative(relativePath);
        }

        @Override
        public @Nullable String getFilename() {
            return this.original.getFilename();
        }

        @Override
        public String getDescription() {
            return this.encoded.getDescription();
        }

        @Override
        public HttpHeaders getResponseHeaders() {
            var headers = new HttpHeaders();
            headers.add(HttpHeaders.CONTENT_ENCODING, this.coding);
            headers.add(HttpHeaders.VARY, HttpHeaders.ACCEPT_ENCODING);
            return headers;
        }
    }
}
