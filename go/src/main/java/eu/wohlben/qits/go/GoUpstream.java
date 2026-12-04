package eu.wohlben.qits.go;

import eu.wohlben.qits.artifacts.control.GoModulePath;
import eu.wohlben.qits.artifacts.control.GoRegistryService;
import eu.wohlben.qits.artifacts.error.GoException;
import eu.wohlben.qits.blobstore.control.BlobStore;
import eu.wohlben.qits.blobstore.error.PayloadTooLargeException;
import eu.wohlben.qits.http.RawHttpClient;
import io.quarkus.runtime.configuration.MemorySize;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * The {@code GO_PROXY} miss path, and the checksum database pass-through: everything the Go wire
 * does that leaves the deployment.
 *
 * <p>{@code MavenUpstream}'s shape:
 *
 * <ul>
 *   <li>{@code @v/list} and {@code @latest} <b>change</b> upstream, so they are cached with a TTL,
 *       revalidated with {@code If-None-Match}/{@code If-Modified-Since}, and served stale when
 *       upstream cannot be reached.
 *   <li>A version's {@code .info}, {@code .mod} and {@code .zip} are <b>immutable</b>: fetched once,
 *       streamed through {@link BlobStore#stage}, and cached forever.
 *   <li>An {@code .info} for a query that is not a canonical version ({@code master}, a commit
 *       hash) is passed through and not cached: its answer moves.
 * </ul>
 *
 * <p>Upstream's {@code 404} and {@code 410} pass through as themselves, because both tell the go
 * command "not here, try the next proxy". Any other failure is a {@code 502}.
 *
 * <p>Nothing here checks module hashes: the go command checks every file against go.sum and the
 * checksum database, end to end, so the proxy cannot corrupt a module unnoticed.
 */
@ApplicationScoped
@RawHttpClient(
    reason =
        "proxy.golang.org and sum.golang.org (or the configured upstreams) are not qits services:"
            + " no platform headers or trace ids belong on a request to them")
public class GoUpstream {

  private static final Logger LOG = Logger.getLogger(GoUpstream.class);

  /** Small text from a CDN. */
  private static final Duration DOCUMENT_TIMEOUT = Duration.ofSeconds(30);

  /** A module zip can be hundreds of megabytes over a slow link. */
  private static final Duration FILE_TIMEOUT = Duration.ofMinutes(10);

  /** Go's own cap on a go.mod ({@code modzip.MaxGoMod}); an .info is far smaller. */
  static final long MAX_MOD_SIZE = 16L << 20;

  static final long MAX_INFO_SIZE = 64L << 10;

  /** Lists, latest documents and checksum database answers are text and tiles: small. */
  private static final int MAX_DOCUMENT_SIZE = 4 << 20;

  /** An instance field, not a static one: see {@code MavenUpstream.http}. */
  private final HttpClient http =
      HttpClient.newBuilder()
          .connectTimeout(Duration.ofSeconds(10))
          .followRedirects(HttpClient.Redirect.NORMAL)
          .build();

  @Inject GoRegistryService registry;
  @Inject BlobStore blobStore;

  @ConfigProperty(name = "qits.artifacts.go.proxy.upstream", defaultValue = "https://proxy.golang.org")
  String upstream;

  @ConfigProperty(name = "qits.artifacts.go.proxy.document-ttl", defaultValue = "PT30M")
  Duration documentTtl;

  @ConfigProperty(name = "qits.artifacts.go.max-zip-size", defaultValue = "500M")
  MemorySize maxZipSize;

  @ConfigProperty(name = "qits.artifacts.go.sumdb.upstream", defaultValue = "https://sum.golang.org")
  String sumdbUpstream;

  /** What a pass-through answered: status, the two headers worth keeping, and the body. */
  record Passed(int status, String contentType, String cacheControl, byte[] body) {}

  /**
   * {@code @v/list} or {@code @latest} of one module, from cache when fresh and from upstream
   * otherwise.
   *
   * @param name {@code list} or {@code latest}
   */
  public String document(String repository, String modulePath, String name) {
    Optional<GoRegistryService.CachedDocument> cached =
        registry.findProxyDocument(repository, modulePath, name);
    if (cached.isPresent() && cached.get().fetchedAt().isAfter(Instant.now().minus(documentTtl))) {
      return cached.get().doc();
    }

    String path =
        GoModulePath.escape(modulePath) + ("list".equals(name) ? "/@v/list" : "/@latest");
    HttpRequest.Builder request =
        HttpRequest.newBuilder(uri(upstream, path)).timeout(DOCUMENT_TIMEOUT).GET();
    cached.ifPresent(
        entry -> {
          if (entry.etag() != null && !entry.etag().isBlank()) {
            request.header("If-None-Match", entry.etag());
          } else if (entry.lastModified() != null && !entry.lastModified().isBlank()) {
            request.header("If-Modified-Since", entry.lastModified());
          }
        });

    HttpResponse<byte[]> response;
    try {
      response = http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return staleOrFail(cached, path, interrupted);
    } catch (Exception unreachable) {
      return staleOrFail(cached, path, unreachable);
    }

    int status = response.statusCode();
    if (status == 304 && cached.isPresent()) {
      registry.touchProxyDocument(
          repository, modulePath, name, etagOf(response), lastModifiedOf(response), Instant.now());
      return cached.get().doc();
    }
    if (status == 200) {
      String doc = new String(response.body(), StandardCharsets.UTF_8);
      // An error page from a CDN must not become a cache entry that serves for the whole TTL.
      if (doc.stripLeading().startsWith("<") || response.body().length > MAX_DOCUMENT_SIZE) {
        return staleOrFail(
            cached, path, new GoException(502, "upstream returned no " + name + " document"));
      }
      registry.storeProxyDocument(
          repository, modulePath, name, doc, etagOf(response), lastModifiedOf(response),
          Instant.now());
      return doc;
    }
    if ((status == 404 || status == 410) && cached.isEmpty()) {
      throw new GoException(status, notFoundMessage(response, path));
    }
    return staleOrFail(cached, path, new GoException(502, "upstream answered " + status));
  }

  /**
   * Pulls one immutable file through, records it, and returns the row the serve path reads.
   *
   * @param kind {@code info}, {@code mod} or {@code zip}
   */
  public GoRegistryService.StoredFile fetchFile(
      String repository, String modulePath, String version, String kind) {
    String path =
        GoModulePath.escape(modulePath) + "/@v/" + GoModulePath.escape(version) + "." + kind;
    long cap = capOf(kind);
    BlobStore.StagedBlob staged;
    try {
      HttpResponse<InputStream> response =
          http.send(
              HttpRequest.newBuilder(uri(upstream, path)).timeout(FILE_TIMEOUT).GET().build(),
              HttpResponse.BodyHandlers.ofInputStream());
      int status = response.statusCode();
      if (status == 404 || status == 410) {
        String message = new String(readBounded(response, 4096), StandardCharsets.UTF_8).strip();
        throw new GoException(
            status, message.isEmpty() ? "not found upstream: " + path : message);
      }
      if (status != 200) {
        drain(response);
        throw new GoException(502, "upstream answered " + status + " for " + path);
      }
      try (InputStream body = response.body()) {
        staged = blobStore.stage(body, cap);
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new GoException(502, "interrupted fetching " + path);
    } catch (GoException already) {
      throw already;
    } catch (PayloadTooLargeException tooLarge) {
      throw new GoException(
          413, path + " is larger than " + cap + " bytes and was not cached");
    } catch (Exception unreachable) {
      LOG.debugf(unreachable, "go proxy: could not fetch %s", path);
      throw new GoException(
          502, "upstream go proxy is unreachable and " + path + " is not cached");
    }
    blobStore.promote(staged);
    registry.recordProxiedFile(
        repository, modulePath, version, kind, staged.sha256(), staged.size());
    return registry
        .findFile(repository, modulePath, version, kind)
        .orElseThrow(() -> new GoException(500, "the file just written is not readable back"));
  }

  /**
   * An {@code .info} for a version query that is not canonical — a branch, a commit, a tag that
   * upstream resolves. Passed through, never cached.
   */
  public byte[] queryInfo(String modulePath, String escapedQuery) {
    if (!GoUpstreamPaths.isValidQuery(escapedQuery)) {
      throw new GoException(404, "invalid version query " + escapedQuery);
    }
    String path = GoModulePath.escape(modulePath) + "/@v/" + escapedQuery + ".info";
    Passed passed = get(upstream, path, "upstream go proxy");
    if (passed.status() == 200) {
      return passed.body();
    }
    if (passed.status() == 404 || passed.status() == 410) {
      String message = new String(passed.body(), StandardCharsets.UTF_8).strip();
      throw new GoException(passed.status(), message.isEmpty() ? "not found: " + path : message);
    }
    throw new GoException(502, "upstream answered " + passed.status() + " for " + path);
  }

  /**
   * One checksum database request, passed through unchanged: same path, same status, same body.
   * Only the protocol's own forms are forwarded ({@link GoUpstreamPaths#isSumdbPath}).
   * Not cached: the go command checks every answer against the database's signed tree head itself.
   */
  public Passed sumdb(String rest) {
    if (!GoUpstreamPaths.isSumdbPath(rest)) {
      throw new GoException(404, "not a checksum database request: " + rest);
    }
    return get(sumdbUpstream, rest, "checksum database");
  }

  private Passed get(String base, String path, String what) {
    try {
      HttpResponse<InputStream> response =
          http.send(
              HttpRequest.newBuilder(uri(base, path)).timeout(DOCUMENT_TIMEOUT).GET().build(),
              HttpResponse.BodyHandlers.ofInputStream());
      byte[] body = readBounded(response, MAX_DOCUMENT_SIZE + 1);
      if (body.length > MAX_DOCUMENT_SIZE) {
        throw new GoException(502, what + " answered more than " + MAX_DOCUMENT_SIZE + " bytes");
      }
      return new Passed(
          response.statusCode(),
          response.headers().firstValue("content-type").orElse(null),
          response.headers().firstValue("cache-control").orElse(null),
          body);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new GoException(502, "interrupted asking the " + what + " for " + path);
    } catch (GoException already) {
      throw already;
    } catch (Exception unreachable) {
      LOG.debugf(unreachable, "go: could not reach the %s for %s", what, path);
      throw new GoException(502, "the " + what + " is unreachable");
    }
  }

  private long capOf(String kind) {
    return switch (kind) {
      case "zip" -> maxZipSize.asLongValue();
      case "mod" -> MAX_MOD_SIZE;
      default -> MAX_INFO_SIZE;
    };
  }

  private String staleOrFail(
      Optional<GoRegistryService.CachedDocument> cached, String path, Throwable why) {
    if (cached.isPresent()) {
      LOG.debugf(why, "go proxy: serving %s stale — upstream unavailable", path);
      return cached.get().doc();
    }
    if (why instanceof GoException go) {
      throw go;
    }
    throw new GoException(502, "upstream go proxy is unreachable and " + path + " is not cached");
  }

  private static String notFoundMessage(HttpResponse<byte[]> response, String path) {
    byte[] body = response.body();
    String message =
        new String(body, 0, Math.min(body.length, 4096), StandardCharsets.UTF_8).strip();
    return message.isEmpty() ? "not found upstream: " + path : message;
  }

  /** Every upstream URL goes through here: encoded per segment, and kept under its base. */
  private static URI uri(String base, String path) {
    try {
      return GoUpstreamPaths.under(base, path);
    } catch (IllegalArgumentException refused) {
      throw new GoException(404, "not a path this proxy forwards: " + path);
    }
  }

  private static String etagOf(HttpResponse<?> response) {
    return response.headers().firstValue("etag").orElse(null);
  }

  private static String lastModifiedOf(HttpResponse<?> response) {
    return response.headers().firstValue("last-modified").orElse(null);
  }

  private static byte[] readBounded(HttpResponse<InputStream> response, int limit)
      throws java.io.IOException {
    try (InputStream body = response.body()) {
      return body.readNBytes(limit);
    }
  }

  private static void drain(HttpResponse<InputStream> response) {
    try (InputStream body = response.body()) {
      body.readAllBytes();
    } catch (Exception ignored) {
      // The status is the answer.
    }
  }
}
