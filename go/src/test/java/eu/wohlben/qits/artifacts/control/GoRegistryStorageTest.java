package eu.wohlben.qits.artifacts.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.artifacts.entity.GoModuleFile;
import eu.wohlben.qits.artifacts.entity.GoProxyDocument;
import eu.wohlben.qits.artifacts.error.GoException;
import eu.wohlben.qits.blobstore.control.ArtifactRepositoryService;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The store-side half: publish immutability, the collection door, the type checks that keep a cache
 * eviction away from published modules, and access tracking.
 */
@QuarkusTest
class GoRegistryStorageTest extends ArtifactsTestSupport {

  private static final String HOSTED = "go";
  private static final String PROXY = "golang";
  private static final String MODULE = "qits.example.org/storage";
  private static final String VERSION = "v0.20261204.81632";
  private static final String BLOB_A = "a".repeat(64);
  private static final String BLOB_B = "b".repeat(64);
  private static final GoRegistryService.UnderLock NONE = () -> {};

  @Inject GoRegistryService go;
  @Inject GoRegistryCollection collection;
  @Inject ArtifactRepositoryService repositoryService;

  @BeforeEach
  void repositories() {
    repositoryService.ensure(HOSTED, GoModulesProfile.KEY);
    repositoryService.ensure(PROXY, GoProxyProfile.KEY);
  }

  @Test
  void aRepublishOfTheSameBytesIsANoOpAndOfOtherBytesARefusal() {
    assertTrue(go.publish(HOSTED, MODULE, VERSION, GoModuleFile.MOD, BLOB_A, 10, null, NONE));
    assertFalse(go.publish(HOSTED, MODULE, VERSION, GoModuleFile.MOD, BLOB_A, 10, null, NONE));
    GoException refused =
        assertThrows(
            GoException.class,
            () -> go.publish(HOSTED, MODULE, VERSION, GoModuleFile.MOD, BLOB_B, 10, null, NONE));
    assertEquals(403, refused.statusCode());
  }

  @Test
  void publishesOfOneVersionAreSerialized() throws Exception {
    // The first publish holds the version lock while its check runs; the second starts inside that
    // window. Serialized, the second's check runs after the first committed and sees its .mod.
    // Unserialized, it would run at once and see nothing — the race the lock closes.
    CountDownLatch inside = new CountDownLatch(1);
    AtomicBoolean secondSawMod = new AtomicBoolean();
    AtomicLong secondCheckedAt = new AtomicLong();
    AtomicLong firstDoneAt = new AtomicLong();
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<Boolean> first =
          pool.submit(
              () -> {
                boolean stored =
                    go.publish(HOSTED, MODULE, VERSION, GoModuleFile.MOD, BLOB_A, 10, null,
                        () -> {
                          inside.countDown();
                          sleep(600);
                        });
                firstDoneAt.set(System.nanoTime());
                return stored;
              });
      assertTrue(inside.await(10, TimeUnit.SECONDS));
      Future<Boolean> second =
          pool.submit(
              () ->
                  go.publish(HOSTED, MODULE, VERSION, GoModuleFile.ZIP, BLOB_B, 20, null,
                      () -> {
                        secondCheckedAt.set(System.nanoTime());
                        secondSawMod.set(
                            go.findFile(HOSTED, MODULE, VERSION, GoModuleFile.MOD).isPresent());
                      }));
      assertTrue(first.get(30, TimeUnit.SECONDS));
      assertTrue(second.get(30, TimeUnit.SECONDS));
    } finally {
      pool.shutdownNow();
    }
    assertTrue(secondSawMod.get(), "the second publish waited for the first and saw its .mod");
    assertTrue(secondCheckedAt.get() >= firstDoneAt.get() - 50_000_000L, "it ran after the first");
  }

  @Test
  void aFailedCheckUnderTheLockWritesNothing() {
    GoException refused =
        assertThrows(
            GoException.class,
            () ->
                go.publish(HOSTED, MODULE, VERSION, GoModuleFile.ZIP, BLOB_A, 10, null,
                    () -> {
                      throw new GoException(400, "mismatch");
                    }));
    assertEquals(400, refused.statusCode());
    assertTrue(go.findFile(HOSTED, MODULE, VERSION, GoModuleFile.ZIP).isEmpty());
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  @Test
  void collectingAVersionRemovesAllItsFiles() {
    go.publish(HOSTED, MODULE, VERSION, GoModuleFile.MOD, BLOB_A, 10, null, NONE);
    go.publish(HOSTED, MODULE, VERSION, GoModuleFile.ZIP, BLOB_B, 20, null, NONE);
    go.publish(HOSTED, MODULE, "v1.0.0", GoModuleFile.MOD, BLOB_A, 10, null, NONE);

    collection.collect(HOSTED, MODULE, VERSION);

    assertEquals(1, goFiles.countByRepository(HOSTED));
    assertThrows(IllegalStateException.class, () -> collection.collect(HOSTED, MODULE, VERSION));
  }

  @Test
  void evictionReachesCachedFilesAndDocumentsButNeverAHostedRepository() {
    go.recordProxiedFile(PROXY, MODULE, VERSION, GoModuleFile.ZIP, BLOB_A, 10);
    go.recordProxiedFile(PROXY, MODULE, VERSION, GoModuleFile.ZIP, BLOB_A, 10); // a concurrent pull
    go.storeProxyDocument(PROXY, MODULE, GoProxyDocument.LIST, VERSION + "\n", null, null, Instant.now());
    go.publish(HOSTED, MODULE, VERSION, GoModuleFile.ZIP, BLOB_A, 10, null, NONE);

    collection.evictProxiedFile(PROXY, MODULE, VERSION, GoModuleFile.ZIP);
    collection.evictProxiedDocument(PROXY, MODULE, GoProxyDocument.LIST);
    assertEquals(0, goFiles.countByRepository(PROXY));
    assertTrue(go.findProxyDocument(PROXY, MODULE, GoProxyDocument.LIST).isEmpty());

    GoException refused =
        assertThrows(
            GoException.class,
            () -> collection.evictProxiedFile(HOSTED, MODULE, VERSION, GoModuleFile.ZIP));
    assertEquals(409, refused.statusCode());
    assertEquals(0, go.dropUnservableCachedFile(HOSTED, MODULE, VERSION, GoModuleFile.ZIP));
    assertEquals(1, goFiles.countByRepository(HOSTED), "a published file stays");
  }

  @Test
  void aReadRecordsAnAccess() {
    go.publish(HOSTED, MODULE, VERSION, GoModuleFile.ZIP, BLOB_A, 10, null, NONE);
    go.touchFile(HOSTED, MODULE, VERSION, GoModuleFile.ZIP);
    Object[] row = goFiles.listAll(HOSTED).getFirst();
    assertNotNull(row[3], "accessed_at");
  }

  @Test
  void anUnknownOrForeignRepositoryIsANotFound() {
    repositoryService.ensure("other", GoModulesProfile.KEY);
    assertEquals(GoModulesProfile.KEY, go.requireGoRepository("other"));
    GoException missing =
        assertThrows(GoException.class, () -> go.requireGoRepository("no-such-repository"));
    assertEquals(404, missing.statusCode());
  }
}
