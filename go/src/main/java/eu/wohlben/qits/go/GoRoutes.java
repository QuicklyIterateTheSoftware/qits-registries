package eu.wohlben.qits.go;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.artifacts.control.GoModulePath;
import eu.wohlben.qits.artifacts.control.GoModuleZip;
import eu.wohlben.qits.artifacts.control.GoModulesProfile;
import eu.wohlben.qits.artifacts.control.GoProxyProfile;
import eu.wohlben.qits.artifacts.control.GoRegistryService;
import eu.wohlben.qits.artifacts.control.GoVersion;
import eu.wohlben.qits.artifacts.entity.GoModuleFile;
import eu.wohlben.qits.artifacts.entity.GoProxyDocument;
import eu.wohlben.qits.artifacts.error.GoException;
import eu.wohlben.qits.blobstore.control.BlobStore;
import eu.wohlben.qits.registry.BlobSender;
import eu.wohlben.qits.registry.ContentHashLedger;
import eu.wohlben.qits.registry.OciRequestBody;
import io.quarkus.runtime.configuration.MemorySize;
import io.vertx.core.Handler;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpHeaders;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * The Go module proxy wire (the GOPROXY protocol), at {@code /artifacts/go/<repository>/…}.
 *
 * <p>A client points {@code GOPROXY} at {@code https://<host>/artifacts/go/<repository>}. The
 * repository row's type decides what answers:
 *
 * <ul>
 *   <li>A {@code go-modules} (hosted) repository serves what was published to it. A version is
 *       published by PUTs of its {@code .mod} and {@code .zip} (and optionally its {@code .info}) at
 *       the same paths it is read from, and is visible once {@code .mod} and {@code .zip} are both
 *       stored. Without a published {@code .info}, one is derived from the version and the time the
 *       zip landed. {@code @v/list} and {@code @latest} are derived from the rows. A miss is a
 *       {@code 404}, so a GOPROXY list falls through to its next entry.
 *   <li>A {@code go-proxy} repository is a pull-through cache of an upstream proxy (see {@link
 *       GoUpstream}), and passes {@code /sumdb/<name>/…} through to the checksum database. It
 *       refuses PUTs ({@code 405}) and never asks upstream for a module under the platform's own
 *       module prefix ({@code qits.artifacts.go.internal-module-prefix}): those exist only here.
 * </ul>
 *
 * <p>Like the maven and npm wires there is no authentication here; producers and consumers are
 * internal, and the edge decides who reaches the routes.
 */
@ApplicationScoped
public class GoRoutes {

  private static final Duration UPLOAD_IDLE_TIMEOUT = Duration.ofMinutes(1);

  private static final ObjectMapper JSON = new ObjectMapper();

  private static final String TEXT = "text/plain; charset=utf-8";
  private static final String JSON_TYPE = "application/json";

  @Inject GoRegistryService registry;
  @Inject GoUpstream upstream;
  @Inject BlobStore blobStore;
  @Inject BlobSender blobSender;
  @Inject ContentHashLedger contentHashLedger;

  @ConfigProperty(name = "qits.artifacts.go.max-zip-size", defaultValue = "500M")
  MemorySize maxZipSize;

  /**
   * The platform's own module prefix, {@code qits.<QITS_DOMAIN>}. It holds the platform domain, so
   * it is never written into this library: the consuming service sets it from the domain the
   * platform was bootstrapped with. When set, a hosted repository accepts only modules under it,
   * and a proxy never fetches one from upstream. Unset, neither rule applies.
   */
  @ConfigProperty(name = "qits.artifacts.go.internal-module-prefix")
  Optional<String> internalModulePrefix;

  /** The checksum database a proxy passes through. Requests for any other name are a 404. */
  @ConfigProperty(name = "qits.artifacts.go.sumdb.name", defaultValue = "sum.golang.org")
  String sumdbName;

  /** A second mount beside {@link GoPaths#BASE} — see {@code MavenRoutes.mirrorMount}. */
  @ConfigProperty(name = "qits.registries.go.mirror-mount")
  Optional<String> mirrorMount;

  void init(@Observes Router router) {
    registerMount(router, GoPaths.BASE, GoPaths.ARTIFACT);
    mirrorMount
        .map(String::trim)
        .filter(mount -> !mount.isEmpty())
        .ifPresent(mount -> registerMount(router, mount, GoPaths.artifactRoute(mount)));
  }

  private void registerMount(Router router, String base, String artifact) {
    // HEAD needs its own route; reads are unordered so one slow zip download does not stall the
    // event loop's other reads (qits-1510).
    router.headWithRegex(artifact).blockingHandler(guarded("head", rc -> serve(rc, false)), false);
    router.getWithRegex(artifact).blockingHandler(guarded("get", rc -> serve(rc, true)), false);
    router
        .putWithRegex(artifact)
        .handler(OciRequestBody::pauseForWorker)
        .blockingHandler(guarded("publish", this::publish));
    router
        .route(HttpMethod.DELETE, base + "/*")
        .handler(rc -> GoErrors.send(rc, 405, "this go repository does not implement delete"));
    router.route(base).handler(this::notFound);
    router.route(base + "/*").handler(this::notFound);
  }

  private void notFound(RoutingContext rc) {
    GoErrors.send(rc, 404, "not a route this go repository serves: " + rc.normalizedPath());
  }

  // --- GET / HEAD -------------------------------------------------------------------------------

  private void serve(RoutingContext rc, boolean withBody) {
    String repository = rc.pathParam("repository");
    String type = registry.requireGoRepository(repository);
    GoPaths.Request request = GoPaths.parse(rc.pathParam("path"));
    if (request == null) {
      throw new GoException(404, "not a GOPROXY path: " + rc.pathParam("path"));
    }
    boolean proxy = GoProxyProfile.KEY.equals(type);

    if (request.kind() == GoPaths.Kind.SUMDB) {
      serveSumdb(rc, proxy, request, withBody);
      return;
    }

    String module = GoModulePath.unescape(request.module());
    String invalid = module == null ? "invalid escaping" : GoModulePath.check(module);
    if (invalid != null) {
      throw new GoException(404, "invalid module path " + request.module() + ": " + invalid);
    }
    if (proxy && internalModulePrefix.isPresent()
        && GoModulePath.isUnder(module, internalModulePrefix.get())) {
      throw new GoException(
          404,
          module + " is a platform module; it is served by the hosted repository, not fetched"
              + " from upstream");
    }

    switch (request.kind()) {
      case LIST -> {
        String list = proxy
            ? upstream.document(repository, module, GoProxyDocument.LIST)
            : hostedList(repository, module);
        respond(rc, 200, TEXT, "no-cache", list.getBytes(StandardCharsets.UTF_8), withBody);
      }
      case LATEST -> {
        String latest = proxy
            ? upstream.document(repository, module, GoProxyDocument.LATEST)
            : hostedLatest(repository, module);
        respond(rc, 200, JSON_TYPE, "no-cache", latest.getBytes(StandardCharsets.UTF_8), withBody);
      }
      default -> serveFile(rc, repository, proxy, module, request, withBody);
    }
  }

  private void serveFile(
      RoutingContext rc, String repository, boolean proxy, String module,
      GoPaths.Request request, boolean withBody) {
    String version = GoModulePath.unescape(request.version());
    GoVersion parsed = GoVersion.parse(version);
    if (parsed == null) {
      if (proxy && request.kind() == GoPaths.Kind.INFO && version != null) {
        // A query (a branch, a commit) that upstream resolves. Its answer moves: never cached.
        respond(rc, 200, JSON_TYPE, "no-cache", upstream.queryInfo(module, request.version()),
            withBody);
        return;
      }
      throw new GoException(
          404, "invalid version " + request.version() + ": not a canonical semantic version");
    }
    String kind = request.fileKind();

    if (proxy) {
      serveProxied(rc, repository, module, version, kind, withBody);
      return;
    }

    Map<String, GoRegistryService.FileRef> files = filesOf(repository, module, version);
    if (!files.containsKey(GoModuleFile.MOD) || !files.containsKey(GoModuleFile.ZIP)) {
      throw new GoException(404, "not found: " + module + "@" + version);
    }
    if (GoModuleFile.INFO.equals(kind) && !files.containsKey(GoModuleFile.INFO)) {
      byte[] info = derivedInfo(version, files.get(GoModuleFile.ZIP).createdAt());
      respond(rc, 200, JSON_TYPE, IMMUTABLE, info, withBody);
      return;
    }
    GoRegistryService.StoredFile stored =
        registry
            .findFile(repository, module, version, kind)
            .orElseThrow(() -> new GoException(404, "not found: " + module + "@" + version));
    serveStored(rc, repository, module, version, kind, stored, withBody, false);
  }

  /** The cache's read: the stored copy, or one pull through upstream. A broken entry is fetched once more. */
  private void serveProxied(
      RoutingContext rc, String repository, String module, String version, String kind,
      boolean withBody) {
    Optional<GoRegistryService.StoredFile> cached =
        registry.findFile(repository, module, version, kind);
    if (cached.isPresent()) {
      try {
        serveStored(rc, repository, module, version, kind, cached.get(), withBody, true);
        return;
      } catch (UnservableEntry broken) {
        // Before a byte was written: drop the row and pull it through again, once, in this request.
        registry.dropUnservableCachedFile(repository, module, version, kind);
      }
    }
    serveStored(
        rc, repository, module, version, kind,
        upstream.fetchFile(repository, module, version, kind), withBody, false);
  }

  private static final String IMMUTABLE = "public, max-age=31536000, immutable";

  private void serveStored(
      RoutingContext rc, String repository, String module, String version, String kind,
      GoRegistryService.StoredFile stored, boolean withBody, boolean healable) {
    long size;
    try {
      size = blobStore.size(stored.blobId());
    } catch (Exception missing) {
      if (healable) {
        throw new UnservableEntry(missing);
      }
      throw new GoException(404, "the bytes of " + module + "@" + version + "." + kind
          + " are not stored");
    }
    try {
      registry.touchFile(repository, module, version, kind);
    } catch (RuntimeException bookkeeping) {
      // An access timestamp is bookkeeping and must never stop a client from getting its bytes.
      if (healable) {
        throw new UnservableEntry(bookkeeping);
      }
      throw bookkeeping;
    }
    HttpServerResponse response =
        rc.response()
            .putHeader(HttpHeaders.CONTENT_TYPE, contentTypeOf(kind))
            .putHeader(HttpHeaders.CONTENT_LENGTH, Long.toString(size))
            .putHeader(HttpHeaders.ETAG, "\"" + stored.blobId() + "\"")
            .putHeader(HttpHeaders.CACHE_CONTROL, IMMUTABLE);
    if (!withBody) {
      response.end();
      return;
    }
    blobSender.send(response, stored.blobId(), "go " + module + "@" + version + "." + kind);
  }

  private static String contentTypeOf(String kind) {
    return switch (kind) {
      case "zip" -> "application/zip";
      case "info" -> JSON_TYPE;
      default -> TEXT;
    };
  }

  private void serveSumdb(
      RoutingContext rc, boolean proxy, GoPaths.Request request, boolean withBody) {
    if (!proxy) {
      throw new GoException(404, "this repository does not proxy a checksum database");
    }
    if (!sumdbName.equals(request.module())) {
      throw new GoException(404, "this proxy does not proxy the checksum database "
          + request.module());
    }
    if (request.version().equals("supported")) {
      // The go command's probe: 200 means "send the checksum database requests through me".
      respond(rc, 200, TEXT, null, new byte[0], withBody);
      return;
    }
    GoUpstream.Passed passed = upstream.sumdb(request.version());
    respond(
        rc,
        passed.status(),
        passed.contentType() == null ? TEXT : passed.contentType(),
        passed.cacheControl(),
        passed.body(),
        withBody);
  }

  // --- hosted derivations -----------------------------------------------------------------------

  /** The published versions of a module: those with both a .mod and a .zip. */
  private List<GoVersion> publishedVersions(String repository, String module) {
    Map<String, Set<String>> kinds =
        registry.listFiles(repository, module).stream()
            .collect(
                Collectors.groupingBy(
                    GoRegistryService.FileRef::version,
                    Collectors.mapping(GoRegistryService.FileRef::kind, Collectors.toSet())));
    return kinds.entrySet().stream()
        .filter(e -> e.getValue().contains(GoModuleFile.MOD))
        .filter(e -> e.getValue().contains(GoModuleFile.ZIP))
        .map(e -> GoVersion.parse(e.getKey()))
        .filter(v -> v != null)
        .sorted(GoVersion.ORDER)
        .toList();
  }

  /** {@code @v/list}: one published version per line, pseudo-versions left out, as the protocol says. */
  private String hostedList(String repository, String module) {
    List<GoVersion> versions = publishedVersions(repository, module);
    if (versions.isEmpty()) {
      throw new GoException(404, "not found: no published versions of " + module);
    }
    StringBuilder list = new StringBuilder();
    for (GoVersion v : versions) {
      if (!v.isPseudo()) {
        list.append(v.text()).append('\n');
      }
    }
    return list.toString();
  }

  /**
   * {@code @latest}: the .info of the highest release, else of the highest pre-release, else of the
   * highest pseudo-version — the order the go command itself applies to {@code @latest}.
   */
  private String hostedLatest(String repository, String module) {
    List<GoVersion> versions = publishedVersions(repository, module);
    Comparator<GoVersion> order = GoVersion.ORDER;
    GoVersion latest =
        versions.stream()
            .filter(v -> !v.isPseudo() && !v.isPrerelease())
            .max(order)
            .or(() -> versions.stream().filter(v -> !v.isPseudo()).max(order))
            .or(() -> versions.stream().max(order))
            .orElseThrow(
                () -> new GoException(404, "not found: no published versions of " + module));
    Map<String, GoRegistryService.FileRef> files = filesOf(repository, module, latest.text());
    if (files.containsKey(GoModuleFile.INFO)) {
      GoRegistryService.StoredFile info =
          registry.findFile(repository, module, latest.text(), GoModuleFile.INFO).orElseThrow();
      try (InputStream in = blobStore.open(info.blobId())) {
        return new String(in.readAllBytes(), StandardCharsets.UTF_8);
      } catch (IOException e) {
        throw new GoException(500, "could not read the .info of " + module + "@" + latest.text());
      }
    }
    return new String(
        derivedInfo(latest.text(), files.get(GoModuleFile.ZIP).createdAt()),
        StandardCharsets.UTF_8);
  }

  private Map<String, GoRegistryService.FileRef> filesOf(
      String repository, String module, String version) {
    Map<String, GoRegistryService.FileRef> byKind = new HashMap<>();
    for (GoRegistryService.FileRef ref : registry.listFiles(repository, module)) {
      if (ref.version().equals(version)) {
        byKind.put(ref.kind(), ref);
      }
    }
    return byKind;
  }

  /** {@code {"Version":…,"Time":…}}, with the time the zip landed. Stable: that time never moves. */
  static byte[] derivedInfo(String version, Instant published) {
    String time = published.truncatedTo(ChronoUnit.SECONDS).toString();
    return ("{\"Version\":\"" + version + "\",\"Time\":\"" + time + "\"}\n")
        .getBytes(StandardCharsets.UTF_8);
  }

  // --- PUT --------------------------------------------------------------------------------------

  /**
   * {@code PUT /artifacts/go/<repo>/<module>/@v/<version>.(mod|zip|info)} — one file of a version.
   *
   * <p>Checked before it is recorded: the module path and version are canonical and agree on the
   * major version; the module is under the platform prefix when one is set; a {@code .mod} names its
   * module; a {@code .zip} has the {@code <module>@<version>/} layout, and its go.mod (if any) is
   * the published {@code .mod}; an {@code .info} names its version. A refused file leaves no row;
   * its staged blob is unreferenced and the blob sweep collects it.
   *
   * <p>The zip is checked from its central directory, as the go command reads it ({@link
   * GoModuleZip}). The cross-file check runs under the version's lock ({@link
   * GoRegistryService#publish}), so a {@code .mod} and a {@code .zip} PUT at the same time cannot
   * both miss each other.
   */
  private void publish(RoutingContext rc) {
    String repository = rc.pathParam("repository");
    String type = registry.requireGoRepository(repository);
    if (!GoModulesProfile.KEY.equals(type)) {
      throw new GoException(
          405,
          "'" + repository + "' is a pull-through cache of an upstream go proxy and accepts no"
              + " publishes; publish to a go-modules repository instead");
    }
    GoPaths.Request request = GoPaths.parse(rc.pathParam("path"));
    if (request == null || !request.isFile()) {
      throw new GoException(
          405, "only <module>/@v/<version>.mod, .zip and .info can be published");
    }
    String module = GoModulePath.unescape(request.module());
    String invalid = module == null ? "invalid escaping" : GoModulePath.check(module);
    if (invalid != null) {
      throw new GoException(400, "invalid module path " + request.module() + ": " + invalid);
    }
    if (internalModulePrefix.isPresent()
        && !GoModulePath.isUnder(module, internalModulePrefix.get())) {
      throw new GoException(
          403, module + " is not under the platform's module prefix " + internalModulePrefix.get());
    }
    String version = GoModulePath.unescape(request.version());
    GoVersion parsed = GoVersion.parse(version);
    if (parsed == null) {
      throw new GoException(
          400,
          "invalid version " + request.version()
              + ": not a canonical semantic version (vMAJOR.MINOR.PATCH, no leading zeros)");
    }
    String mismatch = parsed.checkAgainst(module);
    if (mismatch != null) {
      throw new GoException(400, mismatch);
    }
    String contentHash = requireValidContentHash(rc);
    String kind = request.fileKind();

    BlobStore.StagedBlob staged;
    try (InputStream body = OciRequestBody.open(rc, UPLOAD_IDLE_TIMEOUT.toMillis())) {
      staged = blobStore.stage(body, capOf(kind));
    } catch (IOException e) {
      throw new GoException(400, "the upload stream failed: " + e.getMessage());
    }
    blobStore.promote(staged);

    // The file's own checks first, OUTSIDE the version lock: a zip check reads and inflates the
    // whole zip. Only the cross-file check runs under the lock, where it cannot be raced.
    // Under the lock only rows are compared, never blobs: a .mod row's blob id is the sha256 of
    // its bytes, and a .zip row records the sha256 of its go.mod.
    String goModSha256 = null;
    GoRegistryService.UnderLock crossCheck;
    switch (kind) {
      case GoModuleFile.MOD -> {
        checkMod(module, staged.sha256());
        String modSha256 = staged.sha256();
        crossCheck =
            () ->
                registry
                    .findFile(repository, module, version, GoModuleFile.ZIP)
                    .ifPresent(zip -> requireSameGoMod(modSha256, zip.goModSha256()));
      }
      case GoModuleFile.ZIP -> {
        byte[] goMod = checkZip(module, version, staged.sha256());
        goModSha256 = goMod == null ? null : sha256(goMod);
        String inZip = goModSha256;
        crossCheck =
            () ->
                registry
                    .findFile(repository, module, version, GoModuleFile.MOD)
                    .ifPresent(mod -> requireSameGoMod(mod.blobId(), inZip));
      }
      default -> {
        checkInfo(version, staged.sha256());
        crossCheck = () -> {};
      }
    }

    registry.publish(
        repository, module, version, kind, staged.sha256(), staged.size(), goModSha256,
        crossCheck);

    if (contentHash != null && GoModuleFile.ZIP.equals(kind)) {
      contentHashLedger.record("go", repository, module, version, contentHash);
    }
    respond(rc, 201, TEXT, null, "stored\n".getBytes(StandardCharsets.UTF_8), true);
  }

  private long capOf(String kind) {
    return switch (kind) {
      case GoModuleFile.ZIP -> maxZipSize.asLongValue();
      case GoModuleFile.MOD -> GoUpstream.MAX_MOD_SIZE;
      default -> GoUpstream.MAX_INFO_SIZE;
    };
  }

  /** The .mod names its own module. */
  private void checkMod(String module, String blobId) {
    String declared = GoModuleZip.moduleDirective(readBlob(blobId));
    if (!module.equals(declared)) {
      throw new GoException(400, "the .mod declares module " + declared + ", not " + module);
    }
  }

  /** The zip passes Go's checks, read from its central directory. Returns its root go.mod. */
  private byte[] checkZip(String module, String version, String blobId) {
    try (SeekableByteChannel zip = blobStore.openChannel(blobId)) {
      return GoModuleZip.check(zip, module, version).goMod();
    } catch (IOException e) {
      throw new GoException(500, "could not read the uploaded zip: " + e.getMessage());
    }
  }

  /**
   * A zip without go.mod ({@code inZipSha256} null) pairs with any .mod; a zip with one must carry
   * the published .mod, byte for byte.
   */
  private static void requireSameGoMod(String modSha256, String inZipSha256) {
    if (inZipSha256 != null && !inZipSha256.equals(modSha256)) {
      throw new GoException(400, "the zip's go.mod differs from the published .mod");
    }
  }

  private static String sha256(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private void checkInfo(String version, String blobId) {
    JsonNode info;
    try {
      info = JSON.readTree(readBlob(blobId));
    } catch (IOException e) {
      throw new GoException(400, "the .info is not JSON: " + e.getMessage());
    }
    if (info == null || !info.isObject() || !version.equals(info.path("Version").asText(null))) {
      throw new GoException(400, "the .info must be a JSON object with \"Version\": \"" + version
          + "\"");
    }
    JsonNode time = info.get("Time");
    if (time != null) {
      try {
        OffsetDateTime.parse(time.asText());
      } catch (RuntimeException e) {
        throw new GoException(400, "the .info's Time is not an RFC 3339 time: " + time.asText());
      }
    }
  }

  private byte[] readBlob(String blobId) {
    try (InputStream in = blobStore.open(blobId)) {
      return in.readAllBytes();
    } catch (IOException e) {
      throw new GoException(500, "could not read a stored file back: " + e.getMessage());
    }
  }

  private String requireValidContentHash(RoutingContext rc) {
    String value = rc.request().getHeader(ContentHashLedger.HEADER);
    if (value == null) {
      return null;
    }
    if (!ContentHashLedger.FORMAT.matcher(value).matches()) {
      throw new GoException(
          400, ContentHashLedger.HEADER + " '" + value + "' is not v<n>:<alg>:<hex>");
    }
    return value;
  }

  // --- plumbing ---------------------------------------------------------------------------------

  private static void respond(
      RoutingContext rc, int status, String contentType, String cacheControl, byte[] body,
      boolean withBody) {
    HttpServerResponse response =
        rc.response()
            .setStatusCode(status)
            .putHeader(HttpHeaders.CONTENT_TYPE, contentType)
            .putHeader(HttpHeaders.CONTENT_LENGTH, Integer.toString(body.length));
    if (cacheControl != null) {
      response.putHeader(HttpHeaders.CACHE_CONTROL, cacheControl);
    }
    if (!withBody) {
      response.end();
      return;
    }
    response.end(Buffer.buffer(body));
  }

  private Handler<RoutingContext> guarded(String what, Handler<RoutingContext> handler) {
    return rc -> {
      try {
        handler.handle(rc);
      } catch (Throwable thrown) {
        GoErrors.fail(rc, what, thrown);
      }
    };
  }

  /** A cached entry a fresh copy would fix; raised only before the response head is written. */
  private static final class UnservableEntry extends RuntimeException {

    UnservableEntry(Throwable cause) {
      super("a cached go file could not be served", cause);
    }
  }
}
