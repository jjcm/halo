package run.halo.app.plugin.resources;

import com.aayushatharva.brotli4j.Brotli4jLoader;
import com.aayushatharva.brotli4j.encoder.Encoder;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.zip.Deflater;
import java.util.zip.GZIPOutputStream;
import org.apache.commons.lang3.StringUtils;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;

/**
 * Caches maximum-quality compressed variants of static resources that are served from extension bundles (e.g. plugin
 * jars), where precompressed sibling files cannot exist.
 *
 * <p>Compressing such an asset once and serving the cached bytes is much cheaper than re-compressing it at a low
 * quality level on every response, and produces significantly fewer bytes on the wire for large script bundles.
 */
@Component
public class PrecompressedResourceCache {

    /** Content coding for brotli. */
    public static final String BROTLI = "br";

    /** Content coding for gzip. */
    public static final String GZIP = "gzip";

    private static final Set<String> COMPRESSIBLE_EXTENSIONS =
            Set.of("css", "js", "mjs", "svg", "json", "xml", "txt", "map", "html", "htm", "webmanifest", "ico");

    private static final long MIN_SIZE_BYTES = 512;

    private static final long MAX_SIZE_BYTES = 8 * 1024 * 1024;

    private static final boolean BROTLI_AVAILABLE = Brotli4jLoader.isAvailable();

    /** Sentinel marking resources whose compressed form is not worth serving. */
    private static final byte[] NOT_WORTH_COMPRESSING = new byte[0];

    private final Cache<CacheKey, byte[]> cache = Caffeine.newBuilder()
            .maximumWeight(64 * 1024 * 1024)
            .<CacheKey, byte[]>weigher((key, value) -> value.length)
            .build();

    /**
     * Chooses the densest content coding this cache can produce among the ones the client accepts.
     *
     * @param acceptEncoding the value of the {@code Accept-Encoding} request header
     * @return the chosen coding or empty when none is acceptable
     */
    public Optional<String> chooseCoding(String acceptEncoding) {
        if (StringUtils.isBlank(acceptEncoding)) {
            return Optional.empty();
        }
        var lowerCased = acceptEncoding.toLowerCase(Locale.ROOT);
        if (BROTLI_AVAILABLE && containsCoding(lowerCased, BROTLI)) {
            return Optional.of(BROTLI);
        }
        if (containsCoding(lowerCased, GZIP)) {
            return Optional.of(GZIP);
        }
        return Optional.empty();
    }

    /** Checks whether the given file name looks worth compressing. */
    public boolean isCompressible(String filename) {
        var extension = StringUtils.substringAfterLast(filename, '.');
        return COMPRESSIBLE_EXTENSIONS.contains(extension.toLowerCase(Locale.ROOT));
    }

    /**
     * Returns the compressed variant of the given resource, computing and caching it on first use. This method performs
     * blocking I/O and CPU-bound compression, so callers must invoke it on a scheduler that tolerates blocking.
     *
     * @param cacheKey a key uniquely identifying the resource content (e.g. path and last-modified timestamp)
     * @param resource the original resource
     * @param coding a coding previously returned by {@link #chooseCoding(String)}
     * @return the compressed bytes, or empty when the resource is not worth compressing
     */
    public Optional<byte[]> getCompressed(String cacheKey, Resource resource, String coding) {
        try {
            var compressed = cache.get(new CacheKey(cacheKey, coding), key -> {
                try (var inputStream = resource.getInputStream()) {
                    var content = inputStream.readAllBytes();
                    if (content.length < MIN_SIZE_BYTES || content.length > MAX_SIZE_BYTES) {
                        return NOT_WORTH_COMPRESSING;
                    }
                    var result = BROTLI.equals(coding) ? brotli(content) : gzip(content);
                    return result.length < content.length ? result : NOT_WORTH_COMPRESSING;
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
            return compressed.length == 0 ? Optional.empty() : Optional.of(compressed);
        } catch (UncheckedIOException e) {
            return Optional.empty();
        }
    }

    private static boolean containsCoding(String acceptEncoding, String coding) {
        for (var token : acceptEncoding.split(",")) {
            var idx = token.indexOf(';');
            var name = (idx >= 0 ? token.substring(0, idx) : token).strip();
            if (name.equals(coding)) {
                return true;
            }
        }
        return false;
    }

    private static byte[] gzip(byte[] content) {
        var output = new java.io.ByteArrayOutputStream(content.length / 3 + 64);
        try (var gzipStream = new GZIPOutputStream(output) {
            {
                this.def.setLevel(Deflater.BEST_COMPRESSION);
            }
        }) {
            gzipStream.write(content);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return output.toByteArray();
    }

    private static byte[] brotli(byte[] content) {
        try {
            var params = new Encoder.Parameters().setQuality(11);
            return Encoder.compress(content, params);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private record CacheKey(String key, String coding) {}
}
