package eu.wohlben.qits.go;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.artifacts.control.GoModulesProfile;
import eu.wohlben.qits.artifacts.control.GoProxyProfile;
import eu.wohlben.qits.blobstore.control.ArtifactRepositoryService;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The {@code go-proxy} repository against an in-process upstream.
 *
 * <p>{@code document-ttl=PT0S} makes every list and latest expired on arrival, so revalidation and
 * serving stale through an outage are fast assertions. The profile also sets the platform's module
 * prefix, which both sides honour.
 */
@QuarkusTest
@TestProfile(GoProxyTest.StubUpstream.class)
class GoProxyTest {

  private static final AtomicInteger UNIQUE = new AtomicInteger();
  private static final String PROXY = "golang";
  private static final String HOSTED = "go";
  private static final String PREFIX = "qits.example.org";

  public static class StubUpstream implements QuarkusTestProfile {
    @Override
    public Map<String, String> getConfigOverrides() {
      return Map.of(
          "qits.artifacts.go.proxy.upstream", StubGoProxy.INSTANCE.baseUrl(),
          "qits.artifacts.go.sumdb.upstream", StubGoProxy.INSTANCE.sumdbUrl(),
          "qits.artifacts.go.proxy.document-ttl", "PT0S",
          "qits.artifacts.go.internal-module-prefix", PREFIX,
          "qits.registries.go.mirror-mount", "/mirror/go");
    }
  }

  @TestHTTPResource("/")
  URL root;

  @Inject ArtifactRepositoryService repositoryService;

  @BeforeEach
  void ensureRepositories() {
    repositoryService.ensure(PROXY, GoProxyProfile.KEY);
    repositoryService.ensure(HOSTED, GoModulesProfile.KEY);
    StubGoProxy.INSTANCE.reset();
  }

  @Test
  void aVersionsFilesAreFetchedOnceAndCachedForever() {
    String module = "example.com/" + name("cached");
    String version = "v1.2.3";
    String base = module + "/@v/" + version;
    StubGoProxy.INSTANCE.host(base + ".mod", TinyModule.goMod(module));
    StubGoProxy.INSTANCE.host(base + ".zip", TinyModule.zip(module, version));
    StubGoProxy.INSTANCE.host(base + ".info", "{\"Version\":\"v1.2.3\"}");

    try (GoClient go = client()) {
      for (int i = 0; i < 3; i++) {
        assertArrayEquals(TinyModule.zip(module, version), go.get(PROXY, base + ".zip").body());
        assertArrayEquals(TinyModule.goMod(module), go.get(PROXY, base + ".mod").body());
        assertEquals("{\"Version\":\"v1.2.3\"}", go.getText(PROXY, base + ".info").body());
      }
      assertEquals(1, StubGoProxy.INSTANCE.requests(base + ".zip"));
      assertEquals(1, StubGoProxy.INSTANCE.requests(base + ".mod"));
      assertEquals(1, StubGoProxy.INSTANCE.requests(base + ".info"));
    }
  }

  @Test
  void upperCaseModulesAreAskedForCaseEncoded() {
    String suffix = name("toml");
    String escaped = "github.com/!burnt!sushi/" + suffix;
    String module = "github.com/BurntSushi/" + suffix;
    StubGoProxy.INSTANCE.host(escaped + "/@v/v1.0.0.mod", TinyModule.goMod(module));
    try (GoClient go = client()) {
      HttpResponse<String> mod = go.getText(PROXY, escaped + "/@v/v1.0.0.mod");
      assertEquals(200, mod.statusCode(), mod.body());
      assertTrue(mod.body().contains(module));
    }
  }

  @Test
  void upstreamNotFoundAndGonePassThroughAsThemselves() {
    String module = "example.com/" + name("missing");
    StubGoProxy.INSTANCE.status(module + "/@v/v1.0.0.zip", 410);
    try (GoClient go = client()) {
      assertEquals(404, go.get(PROXY, module + "/@v/v1.0.0.mod").statusCode());
      assertEquals(410, go.get(PROXY, module + "/@v/v1.0.0.zip").statusCode());
      assertEquals(404, go.get(PROXY, module + "/@v/list").statusCode());
      assertEquals(404, go.get(PROXY, module + "/@v/v1.0.0.mod").statusCode(), "a miss is not cached");
      assertEquals(2, StubGoProxy.INSTANCE.requests(module + "/@v/v1.0.0.mod"));
      // Not a canonical version: a 404 here, without asking upstream.
      assertEquals(404, go.get(PROXY, module + "/@v/v01.0.0.zip").statusCode());
      assertEquals(0, StubGoProxy.INSTANCE.requests(module + "/@v/v01.0.0.zip"));
    }
  }

  @Test
  void anExpiredListIsRevalidatedAndANewVersionAppears() {
    String module = "example.com/" + name("listed");
    StubGoProxy.INSTANCE.host(module + "/@v/list", "v1.0.0\n");
    try (GoClient go = client()) {
      assertEquals("v1.0.0\n", go.getText(PROXY, module + "/@v/list").body());
      assertEquals("v1.0.0\n", go.getText(PROXY, module + "/@v/list").body());
      assertEquals(1, StubGoProxy.INSTANCE.conditionalRequests(), "the second asks with its etag");

      StubGoProxy.INSTANCE.host(module + "/@v/list", "v1.0.0\nv1.1.0\n");
      assertEquals("v1.0.0\nv1.1.0\n", go.getText(PROXY, module + "/@v/list").body());
    }
  }

  @Test
  void anUnreachableUpstreamServesTheStaleListAndLatest() {
    String module = "example.com/" + name("stale");
    StubGoProxy.INSTANCE.host(module + "/@v/list", "v1.0.0\n");
    StubGoProxy.INSTANCE.host(module + "/@latest", "{\"Version\":\"v1.0.0\"}");
    try (GoClient go = client()) {
      go.getText(PROXY, module + "/@v/list");
      go.getText(PROXY, module + "/@latest");

      StubGoProxy.INSTANCE.reachable(false);
      assertEquals("v1.0.0\n", go.getText(PROXY, module + "/@v/list").body());
      assertEquals("{\"Version\":\"v1.0.0\"}", go.getText(PROXY, module + "/@latest").body());
      assertEquals(502, go.get(PROXY, "example.com/never-seen/@v/list").statusCode());
    }
  }

  @Test
  void aVersionQueryIsPassedThroughAndNotCached() {
    String module = "example.com/" + name("query");
    StubGoProxy.INSTANCE.host(
        module + "/@v/master.info", "{\"Version\":\"v0.0.0-20261204081632-abcdefabcdef\"}");
    try (GoClient go = client()) {
      go.getText(PROXY, module + "/@v/master.info");
      HttpResponse<String> again = go.getText(PROXY, module + "/@v/master.info");
      assertEquals(200, again.statusCode());
      assertTrue(again.body().contains("v0.0.0-20261204081632-abcdefabcdef"));
      assertEquals(2, StubGoProxy.INSTANCE.requests(module + "/@v/master.info"));
    }
  }

  @Test
  void theChecksumDatabaseIsPassedThroughUnchanged() {
    String lookup = "lookup/example.com/m@v1.0.0";
    String answer = "1234\nexample.com/m v1.0.0 h1:abc=\n\ngo.sum database tree\n";
    StubGoProxy.INSTANCE.host("sumdb-upstream/" + lookup, answer);
    try (GoClient go = client()) {
      HttpResponse<String> supported = go.getText(PROXY, "sumdb/sum.golang.org/supported");
      assertEquals(200, supported.statusCode());
      go.getText(PROXY, "sumdb/sum.golang.org/" + lookup);
      HttpResponse<String> passed = go.getText(PROXY, "sumdb/sum.golang.org/" + lookup);
      assertEquals(200, passed.statusCode());
      assertEquals(answer, passed.body());
      assertEquals("public, max-age=60", passed.headers().firstValue("cache-control").orElse(null));
      assertEquals(404, go.get(PROXY, "sumdb/sum.golang.org/lookup/example.com/gone@v1.0.0").statusCode());
      assertEquals(404, go.get(PROXY, "sumdb/sum.example.org/supported").statusCode());
      assertEquals(
          2, StubGoProxy.INSTANCE.requests("sumdb-upstream/" + lookup),
          "passed through each time, never cached");
    }
  }

  @Test
  void queriesAndChecksumPathsOutsideTheProtocolNeverLeave() {
    String module = "example.com/" + name("refused");
    try (GoClient go = client()) {
      for (String query : List.of("a..b", ".hidden", "-flag", "a%3Fb", "a%2Fb", "a%23b", "a%00b")) {
        HttpResponse<String> refused = go.getText(PROXY, module + "/@v/" + query + ".info");
        assertEquals(404, refused.statusCode(), query + ": " + refused.body());
      }
      for (String rest : List.of(
          "admin",
          "lookup/golang.org/x/mod@master",
          "lookup/golang.org/x/mod",
          "tile/8/0/00",
          "tile/8/0/000/extra",
          "latest%3Fx=1",
          "lookup/..%2F..%2Fetc@v1.0.0")) {
        HttpResponse<String> refused = go.getText(PROXY, "sumdb/sum.golang.org/" + rest);
        assertEquals(404, refused.statusCode(), rest + ": " + refused.body());
      }
      assertEquals(0, StubGoProxy.INSTANCE.totalRequests(), "nothing reached upstream");
    }
  }

  @Test
  void aProxyAcceptsNoPublishes() {
    try (GoClient go = client()) {
      HttpResponse<String> refused =
          go.put(PROXY, "example.com/m/@v/v1.0.0.mod", TinyModule.goMod("example.com/m"));
      assertEquals(405, refused.statusCode(), refused.body());
    }
  }

  @Test
  void platformModulesNeverLeaveForUpstreamAndOnlyTheyArePublished() {
    String module = PREFIX + "/" + name("internal");
    String version = "v0.20261204.81632";
    try (GoClient go = client()) {
      assertEquals(404, go.get(PROXY, module + "/@v/list").statusCode());
      assertEquals(404, go.get(PROXY, module + "/@v/" + version + ".zip").statusCode());
      assertEquals(0, StubGoProxy.INSTANCE.requests(module + "/@v/list"));
      assertEquals(0, StubGoProxy.INSTANCE.requests(module + "/@v/" + version + ".zip"));

      assertEquals(
          201,
          go.put(HOSTED, module + "/@v/" + version + ".mod", TinyModule.goMod(module)).statusCode());
      HttpResponse<String> outside =
          go.put(HOSTED, "example.com/m/@v/v1.0.0.mod", TinyModule.goMod("example.com/m"));
      assertEquals(403, outside.statusCode(), outside.body());
    }
  }

  @Test
  void theMirrorMountServesTheSameRoutes() throws Exception {
    String module = "example.com/" + name("mounted");
    StubGoProxy.INSTANCE.host(module + "/@v/list", "v1.0.0\n");
    try (var http = java.net.http.HttpClient.newHttpClient()) {
      HttpResponse<String> list =
          http.send(
              java.net.http.HttpRequest.newBuilder(
                      URI.create(root + "mirror/go/" + PROXY + "/" + module + "/@v/list"))
                  .build(),
              HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
      assertEquals(200, list.statusCode(), list.body());
      assertEquals("v1.0.0\n", list.body());
    }
  }

  private static String name(String base) {
    return base + "-" + Long.toHexString(System.nanoTime()) + "-" + UNIQUE.incrementAndGet();
  }

  private GoClient client() {
    return new GoClient(URI.create(root.toString()));
  }
}
