package eu.wohlben.qits.go;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.artifacts.control.GoModulePath;
import eu.wohlben.qits.artifacts.control.GoModulesProfile;
import eu.wohlben.qits.blobstore.control.ArtifactRepositoryService;
import eu.wohlben.qits.registry.ContentHashLedger;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The hosted Go repository, end to end over the wire: publish by PUT, read by the GOPROXY
 * protocol. Absolute paths, because {@code /artifacts/go} is a literal and this suite is what would
 * notice it drift. Every case uses its own module: published versions are immutable.
 */
@QuarkusTest
class GoRegistryTest {

  private static final AtomicInteger UNIQUE = new AtomicInteger();
  private static final String RUN = Long.toHexString(System.nanoTime());
  private static final String REPO = "go";
  private static final String V1 = "v0.20261128.112701";
  private static final String V2 = "v0.20261204.81632";

  @TestHTTPResource("/")
  URL root;

  @Inject ArtifactRepositoryService repositoryService;

  @Inject RecordingContentHashLedger ledger;

  @BeforeEach
  void ensureRepository() {
    repositoryService.ensure(REPO, GoModulesProfile.KEY);
  }

  @Test
  void aVersionPublishesAndResolves() {
    String module = module("round-trip");
    try (GoClient go = client()) {
      publish(go, module, V1);

      String esc = GoModulePath.escape(module);
      assertEquals(V1 + "\n", go.getText(REPO, esc + "/@v/list").body());
      HttpResponse<byte[]> zip = go.get(REPO, esc + "/@v/" + V1 + ".zip");
      assertEquals(200, zip.statusCode());
      assertArrayEquals(TinyModule.zip(module, V1), zip.body());
      assertEquals("application/zip", zip.headers().firstValue("content-type").orElseThrow());
      assertArrayEquals(TinyModule.goMod(module), go.get(REPO, esc + "/@v/" + V1 + ".mod").body());

      String info = go.getText(REPO, esc + "/@v/" + V1 + ".info").body();
      assertTrue(info.contains("\"Version\":\"" + V1 + "\""), info);
      assertTrue(info.contains("\"Time\":\""), info);
      assertEquals(info, go.getText(REPO, esc + "/@v/" + V1 + ".info").body(), "derived, yet stable");

      HttpResponse<Void> head = go.head(REPO, esc + "/@v/" + V1 + ".zip");
      assertEquals(200, head.statusCode());
      assertEquals(
          Long.toString(TinyModule.zip(module, V1).length),
          head.headers().firstValue("content-length").orElseThrow());
    }
  }

  @Test
  void upperCaseModulePathsTravelCaseEncoded() {
    String module = "qits.example.org/" + RUN + "/Mixed" + UNIQUE.incrementAndGet() + "Case";
    try (GoClient go = client()) {
      publish(go, module, V1);
      String esc = GoModulePath.escape(module);
      assertTrue(esc.contains("!mixed"), esc);
      assertEquals(V1 + "\n", go.getText(REPO, esc + "/@v/list").body());
      assertEquals(404, go.getText(REPO, module + "/@v/list").statusCode(), "unescaped is invalid");
    }
  }

  @Test
  void listAndLatestFollowSemverPrecedence() {
    String module = module("ordering");
    String esc = GoModulePath.escape(module);
    try (GoClient go = client()) {
      publish(go, module, V2);
      publish(go, module, V1);
      publish(go, module, "v0.20261205.1-rc.1");
      assertEquals(
          V1 + "\n" + V2 + "\n" + "v0.20261205.1-rc.1\n", go.getText(REPO, esc + "/@v/list").body());
      // A release beats a higher pre-release, as `go get @latest` decides.
      assertTrue(go.getText(REPO, esc + "/@latest").body().contains("\"Version\":\"" + V2 + "\""));
    }
  }

  @Test
  void aPublishedInfoIsServedAsPublished() {
    String module = module("with-info");
    String esc = GoModulePath.escape(module);
    String info = "{\"Version\":\"" + V1 + "\",\"Time\":\"2026-11-28T11:27:01Z\"}";
    try (GoClient go = client()) {
      assertEquals(201, go.put(REPO, esc + "/@v/" + V1 + ".info", bytes(info)).statusCode());
      publish(go, module, V1);
      assertEquals(info, go.getText(REPO, esc + "/@v/" + V1 + ".info").body());
      assertEquals(info, go.getText(REPO, esc + "/@latest").body());
    }
  }

  @Test
  void aVersionIsInvisibleUntilModAndZipAreBothStored() {
    String module = module("partial");
    String esc = GoModulePath.escape(module);
    try (GoClient go = client()) {
      assertEquals(201, go.put(REPO, esc + "/@v/" + V1 + ".mod", TinyModule.goMod(module)).statusCode());
      assertEquals(404, go.get(REPO, esc + "/@v/" + V1 + ".mod").statusCode());
      assertEquals(404, go.get(REPO, esc + "/@v/list").statusCode());
      assertEquals(404, go.get(REPO, esc + "/@latest").statusCode());
      assertEquals(
          201, go.put(REPO, esc + "/@v/" + V1 + ".zip", TinyModule.zip(module, V1)).statusCode());
      assertEquals(200, go.get(REPO, esc + "/@v/" + V1 + ".mod").statusCode());
    }
  }

  @Test
  void aPublishedFileIsImmutable() {
    String module = module("immutable");
    String esc = GoModulePath.escape(module);
    try (GoClient go = client()) {
      publish(go, module, V1);
      assertEquals(
          201,
          go.put(REPO, esc + "/@v/" + V1 + ".zip", TinyModule.zip(module, V1)).statusCode(),
          "the same bytes again are a no-op");
      byte[] other =
          TinyModule.zip(
              Map.of(module + "@" + V1 + "/go.mod", TinyModule.goMod(module),
                  module + "@" + V1 + "/other.go", bytes("package other\n")));
      HttpResponse<String> refused = go.put(REPO, esc + "/@v/" + V1 + ".zip", other);
      assertEquals(403, refused.statusCode(), refused.body());
      assertTrue(refused.body().contains("immutable"), refused.body());
    }
  }

  @Test
  void invalidPublishesAreRefused() {
    String module = module("refused");
    String esc = GoModulePath.escape(module);
    try (GoClient go = client()) {
      // A leading zero in the time part: semver forbids it, as proxy.golang.org does.
      assertStatus(400, go.put(REPO, esc + "/@v/v0.20261204.081632.mod", TinyModule.goMod(module)));
      assertStatus(400, go.put(REPO, esc + "/@v/1.0.0.mod", TinyModule.goMod(module)));
      assertStatus(400, go.put(REPO, esc + "/@v/v2.0.0.mod", TinyModule.goMod(module)));
      assertStatus(400, go.put(REPO, "nodot/x/@v/" + V1 + ".mod", TinyModule.goMod("nodot/x")));
      // The .mod must name its own module.
      assertStatus(400, go.put(REPO, esc + "/@v/" + V1 + ".mod", TinyModule.goMod("other.org/x")));
      // The zip must sit under <module>@<version>/.
      assertStatus(400, go.put(REPO, esc + "/@v/" + V1 + ".zip", TinyModule.zip(module, V2)));
      assertStatus(400, go.put(REPO, esc + "/@v/" + V1 + ".zip", bytes("not a zip")));
      // The .info must name its version.
      assertStatus(400, go.put(REPO, esc + "/@v/" + V1 + ".info", bytes("{\"Version\":\"" + V2 + "\"}")));
      // Lists are derived, never published.
      assertStatus(405, go.put(REPO, esc + "/@v/list", bytes(V1)));
      assertEquals(404, go.get(REPO, esc + "/@v/list").statusCode(), "nothing was stored");
    }
  }

  @Test
  void theZipsGoModMustBeThePublishedMod() {
    String module = module("mod-mismatch");
    String esc = GoModulePath.escape(module);
    try (GoClient go = client()) {
      byte[] differentMod = (new String(TinyModule.goMod(module), StandardCharsets.UTF_8)
          + "require example.com/x v1.0.0\n").getBytes(StandardCharsets.UTF_8);
      assertStatus(201, go.put(REPO, esc + "/@v/" + V1 + ".mod", differentMod));
      assertStatus(400, go.put(REPO, esc + "/@v/" + V1 + ".zip", TinyModule.zip(module, V1)));
    }
  }

  @Test
  void aModAndAMismatchedZipPutAtOnceNeverBothLand() throws Exception {
    // Each round PUTs a .mod and a .zip whose go.mod differs, at the same moment. Whichever lands
    // second must see the first under the version lock and be refused: exactly one 201, one 400.
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try (GoClient go = client()) {
      for (int round = 0; round < 15; round++) {
        String module = module("race");
        String esc = GoModulePath.escape(module) + "/@v/" + V1;
        byte[] otherMod =
            (new String(TinyModule.goMod(module), StandardCharsets.UTF_8) + "// other\n")
                .getBytes(StandardCharsets.UTF_8);
        CyclicBarrier start = new CyclicBarrier(2);
        Future<Integer> mod =
            pool.submit(() -> { start.await(); return go.put(REPO, esc + ".mod", otherMod).statusCode(); });
        Future<Integer> zip =
            pool.submit(
                () -> {
                  start.await();
                  return go.put(REPO, esc + ".zip", TinyModule.zip(module, V1)).statusCode();
                });
        List<Integer> statuses =
            List.of(mod.get(30, TimeUnit.SECONDS), zip.get(30, TimeUnit.SECONDS)).stream()
                .sorted()
                .toList();
        assertEquals(List.of(201, 400), statuses, "round " + round);
      }
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void theContentHashIsRecordedOnTheZip() {
    String module = module("content-hash");
    String esc = GoModulePath.escape(module);
    String hash = "v1:sha256:" + "ab".repeat(32);
    try (GoClient go = client()) {
      assertStatus(
          400,
          go.put(REPO, esc + "/@v/" + V1 + ".zip", TinyModule.zip(module, V1),
              ContentHashLedger.HEADER, "not-a-hash"));
      assertStatus(201, go.put(REPO, esc + "/@v/" + V1 + ".mod", TinyModule.goMod(module),
          ContentHashLedger.HEADER, hash));
      assertEquals(0, ledger.callCountFor(module, V1), "only the zip records it");
      assertStatus(201, go.put(REPO, esc + "/@v/" + V1 + ".zip", TinyModule.zip(module, V1),
          ContentHashLedger.HEADER, hash));
      assertEquals(hash, ledger.valueFor(module, V1));
    }
  }

  @Test
  void missesAreNotFoundAndHostedHasNoChecksumDatabase() {
    try (GoClient go = client()) {
      assertEquals(404, go.get(REPO, "example.com/nothing/@v/list").statusCode());
      assertEquals(404, go.get(REPO, "example.com/nothing/@v/" + V1 + ".zip").statusCode());
      assertEquals(404, go.get(REPO, "example.com/nothing/@latest").statusCode());
      assertEquals(404, go.get(REPO, "example.com/nothing/@v/master.info").statusCode());
      assertEquals(404, go.get(REPO, "sumdb/sum.golang.org/supported").statusCode());
      assertEquals(404, go.get(REPO, "example.com/nothing").statusCode());
      assertEquals(404, go.get("no-such-repo", "example.com/x/@v/list").statusCode());
      assertEquals(405, go.delete(REPO, "example.com/x/@v/" + V1 + ".zip").statusCode());
    }
  }

  private void publish(GoClient go, String module, String version) {
    String esc = GoModulePath.escape(module) + "/@v/" + GoModulePath.escape(version);
    assertStatus(201, go.put(REPO, esc + ".mod", TinyModule.goMod(module)));
    assertStatus(201, go.put(REPO, esc + ".zip", TinyModule.zip(module, version)));
  }

  private static void assertStatus(int expected, HttpResponse<String> response) {
    assertEquals(expected, response.statusCode(), response.body());
  }

  private static String module(String name) {
    return "qits.example.org/" + RUN + "/" + name + "-" + UNIQUE.incrementAndGet();
  }

  private static byte[] bytes(String text) {
    return text.getBytes(StandardCharsets.UTF_8);
  }

  private GoClient client() {
    return new GoClient(URI.create(root.toString()));
  }
}
