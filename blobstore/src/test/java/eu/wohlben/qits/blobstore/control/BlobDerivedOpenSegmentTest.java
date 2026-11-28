package eu.wohlben.qits.blobstore.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * qits-2791: the open segment is the highest attached {@code blob_chunk} partition, derived from the
 * catalog and stored nowhere.
 *
 * <p>It replaced the one-row {@code blob_segment}. On 2026-11-28 a truncate of qits_mirror's cache
 * took that row with the cache, and every chunk insert failed for about 1.5 h (qits-2789). On the
 * fresh-install shape there is no such row to take: these cases truncate every cache table the way
 * the mirror's README tells an operator to, and the store goes on storing and rolling.
 */
@QuarkusTest
@TestProfile(SegmentedProfile.class)
class BlobDerivedOpenSegmentTest extends SegmentTestSupport {

  /** Every blob-store table an operator may truncate as cache, as one statement, no cascade. */
  static final String TRUNCATE_THE_CACHE = "truncate blob, blob_content, blob_chunk";

  @Inject BlobSegments segments;

  @Test
  void theFreshInstallShapeHasNoBlobSegmentTable() {
    assertEquals(0, count("select count(*) from pg_class where relname = 'blob_segment'"));
    assertTrue(segments.segmented(), "a partitioned blob_chunk is what makes the store segmented");
  }

  @Test
  void theOpenSegmentIsTheHighestPartitionAndTheDefaultAgrees() throws Exception {
    int open = openSegment();
    assertEquals(highestPartition(), open);
    assertEquals(open, segments.openSegment().segment(), "the store derives the same number");
    assertEquals(open, count("select blob_open_segment()"), "the column default derives the same");

    fillUntilClosed(open, 9000);

    int rolled = openSegment();
    assertTrue(rolled > open);
    assertEquals(highestPartition(), rolled);
    assertEquals(rolled, segments.openSegment().segment());
    assertEquals(rolled, count("select blob_open_segment()"));
  }

  @Test
  void aRollFromASegmentThatIsNoLongerTheHighestDoesNothing() {
    int open = openSegment();
    assertTrue(segments.roll(open));
    assertFalse(segments.roll(open), "the highest partition is open + 1 now, so a second roll waits");
    assertEquals(open + 1, openSegment());
    assertFalse(partitionExists(open + 2));
  }

  @Test
  void truncatingEveryCacheTableLeavesTheStoreAbleToStoreAndRoll() throws Exception {
    String before = store(2 * SegmentedProfile.CHUNK, 9100);
    int open = openSegment();

    execute(TRUNCATE_THE_CACHE);

    assertEquals(0, chunkCount());
    assertEquals(open, openSegment(), "a truncate empties partitions, it never detaches one");
    assertFalse(blobStore.exists(before));
    String after = store(2 * SegmentedProfile.CHUNK, 9101);
    assertServedIntact(after);
    assertEquals(open, segmentOfBlob(after));

    // And it still rolls out of that segment, exactly as before the truncate.
    fillUntilClosed(open, 9102);
    assertTrue(openSegment() > open);
    String rolled = store(2 * SegmentedProfile.CHUNK, 9150);
    assertServedIntact(rolled);
    assertEquals(openSegment(), segmentOfBlob(rolled));
  }

  @Test
  void concurrentStoresRightAfterATruncateAllSucceed() throws Exception {
    store(SegmentedProfile.CHUNK, 9200);
    int open = openSegment();
    execute(TRUNCATE_THE_CACHE);

    int writers = 8;
    ExecutorService pool = Executors.newFixedThreadPool(writers);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<String>> stores = new ArrayList<>();
    try {
      for (int i = 0; i < writers; i++) {
        int seed = 9300 + i;
        stores.add(
            pool.submit(
                () -> {
                  start.await();
                  return store(SegmentedProfile.CHUNK / 2, seed);
                }));
      }
      start.countDown();
      for (Future<String> stored : stores) {
        assertServedIntact(stored.get(60, TimeUnit.SECONDS));
      }
    } finally {
      pool.shutdownNow();
    }
    assertEquals(open, openSegment());
  }
}
