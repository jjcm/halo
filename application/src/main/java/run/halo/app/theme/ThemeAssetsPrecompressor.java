package run.halo.app.theme;

import com.aayushatharva.brotli4j.Brotli4jLoader;
import com.aayushatharva.brotli4j.encoder.Encoder;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.Deflater;
import java.util.zip.GZIPOutputStream;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.infra.ThemeRootGetter;

/**
 * Precompresses the static assets of installed themes so they can be served as precompressed (brotli and gzip) variants
 * instead of being compressed on every response.
 *
 * <p>For every compressible file under a theme's {@code templates/assets} directory, a {@code .br} (max quality) and a
 * {@code .gz} (best compression) sibling is written next to the original. The resource resolver picks the densest
 * variant the client accepts, and falls back to the original file (with on-the-fly compression) when a sibling is
 * missing or stale.
 *
 * <p>Compression runs off the request path: at application startup for already-installed themes and after a theme is
 * installed or upgraded.
 */
@Slf4j
@Component
public class ThemeAssetsPrecompressor {

    private static final Set<String> COMPRESSIBLE_EXTENSIONS =
            Set.of("css", "js", "mjs", "svg", "json", "xml", "txt", "map", "html", "htm", "webmanifest", "ico");

    /** Compressing tiny files is not worth the extra file handles. */
    private static final long MIN_SIZE_BYTES = 512;

    private static final boolean BROTLI_AVAILABLE = Brotli4jLoader.isAvailable();

    private final ThemeRootGetter themeRootGetter;

    public ThemeAssetsPrecompressor(ThemeRootGetter themeRootGetter) {
        this.themeRootGetter = themeRootGetter;
    }

    /** Precompresses assets of all installed themes once the application is ready. */
    @EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    public void onApplicationReady() {
        var themeRoot = themeRootGetter.get();
        Mono.fromRunnable(() -> {
                    if (!Files.isDirectory(themeRoot)) {
                        return;
                    }
                    try (Stream<Path> themes = Files.list(themeRoot)) {
                        themes.filter(Files::isDirectory).forEach(this::precompressBlocking);
                    } catch (IOException e) {
                        log.warn("Failed to list themes for precompression", e);
                    }
                })
                .subscribeOn(Schedulers.boundedElastic())
                .subscribe();
    }

    /**
     * Precompresses the assets of the theme at the given path.
     *
     * @param themePath the root directory of an installed theme
     * @return a mono completing when compression is done
     */
    public Mono<Void> precompress(Path themePath) {
        return Mono.<Void>fromRunnable(() -> precompressBlocking(themePath)).subscribeOn(Schedulers.boundedElastic());
    }

    private void precompressBlocking(Path themePath) {
        var assetsPath = themePath.resolve("templates").resolve("assets");
        if (!Files.isDirectory(assetsPath)) {
            return;
        }
        long start = System.currentTimeMillis();
        try (Stream<Path> files = Files.walk(assetsPath)) {
            files.filter(Files::isRegularFile).filter(this::isCompressible).forEach(this::compressFile);
        } catch (IOException e) {
            log.warn("Failed to precompress theme assets at {}", assetsPath, e);
            return;
        }
        if (log.isDebugEnabled()) {
            log.debug(
                    "Precompressed assets of theme {} in {}ms",
                    themePath.getFileName(),
                    System.currentTimeMillis() - start);
        }
    }

    private boolean isCompressible(Path file) {
        var extension = StringUtils.substringAfterLast(file.getFileName().toString(), '.');
        if (!COMPRESSIBLE_EXTENSIONS.contains(extension.toLowerCase(Locale.ROOT))) {
            return false;
        }
        try {
            return Files.size(file) >= MIN_SIZE_BYTES;
        } catch (IOException e) {
            return false;
        }
    }

    private void compressFile(Path file) {
        try {
            var lastModified = Files.getLastModifiedTime(file);
            var gzSibling = file.resolveSibling(file.getFileName() + ".gz");
            var brSibling = file.resolveSibling(file.getFileName() + ".br");
            var gzStale = isStale(gzSibling, lastModified);
            var brStale = BROTLI_AVAILABLE && isStale(brSibling, lastModified);
            if (!gzStale && !brStale) {
                return;
            }
            var content = Files.readAllBytes(file);
            if (gzStale) {
                writeIfSmaller(gzSibling, gzip(content), content.length);
            }
            if (brStale) {
                writeIfSmaller(brSibling, brotli(content), content.length);
            }
        } catch (IOException e) {
            log.warn("Failed to precompress {}", file, e);
        }
    }

    private static boolean isStale(Path sibling, java.nio.file.attribute.FileTime sourceLastModified)
            throws IOException {
        return !Files.exists(sibling) || Files.getLastModifiedTime(sibling).compareTo(sourceLastModified) < 0;
    }

    private static void writeIfSmaller(Path sibling, byte[] compressed, int originalLength) throws IOException {
        if (compressed.length < originalLength) {
            Files.write(sibling, compressed);
        } else {
            // Not worth serving; remove any stale sibling to avoid shadowing the original.
            Files.deleteIfExists(sibling);
        }
    }

    private static byte[] gzip(byte[] content) throws IOException {
        var output = new java.io.ByteArrayOutputStream(content.length / 3 + 64);
        try (var gzipStream = new GZIPOutputStream(output) {
            {
                this.def.setLevel(Deflater.BEST_COMPRESSION);
            }
        }) {
            gzipStream.write(content);
        }
        return output.toByteArray();
    }

    private static byte[] brotli(byte[] content) throws IOException {
        var params = new Encoder.Parameters().setQuality(11);
        return Encoder.compress(content, params);
    }
}
