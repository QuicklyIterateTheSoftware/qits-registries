package eu.wohlben.qits.blobstore.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.runtime.StartupEvent;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * qits-2788: a {@code blob_segment} with no row. A cache truncate on 2026-11-28 took the row with
 * the cache, every chunk insert then read a NULL segment, and the store refused every write until a
 * person put the row back. Now the store puts it back itself — at boot, or at the next store — onto
 * the highest partition, or onto a fresh {@code blob_chunk_1} when none is left.
 */
@QuarkusTest
@TestProfile(SegmentedProfile.class)
class BlobSegmentHealTest extends SegmentTestSupport {

  @Inject BlobSegments segments;

  private final List<LogRecord> warnings = new CopyOnWriteArrayList<>();

  private final Handler capture =
      new Handler() {
        @Override
        public void publish(LogRecord record) {
          if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
            warnings.add(record);
          }
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}
      };

  @BeforeEach
  void captureWarnings() {
    Logger.getLogger(BlobSegments.class.getName()).addHandler(capture);
  }

  @AfterEach
  void releaseWarnings() {
    Logger.getLogger(BlobSegments.class.getName()).removeHandler(capture);
    // Whatever a case did, the next one starts with a row.
    if (count("select count(*) from blob_segment") == 0) {
      segments.healOpenSegment();
    }
  }

  @Test
  void anEmptyBlobSegmentAtBootIsHealedBeforeTheFirstStore() throws Exception {
    int open = highestPartition();
    execute("delete from blob_segment");

    // What the container does at boot; a second start finds the row and stays quiet.
    segments.healAtStartup(new StartupEvent());
    segments.healAtStartup(new StartupEvent());

    assertEquals(1, count("select count(*) from blob_segment"));
    assertEquals(open, openSegment(), "the highest partition is the segment that was open");
    assertEquals(1, healWarnings(), "one WARN for one heal");

    String blob = store(2 * SegmentedProfile.CHUNK, 9100);
    assertServedIntact(blob);
    assertEquals(open, segmentOfBlob(blob));
    assertEquals(1, healWarnings(), "the store after a boot heal has nothing left to heal");
  }

  @Test
  void aBlobSegmentEmptiedMidRunHealsAtTheNextStore() throws Exception {
    String before = store(2 * SegmentedProfile.CHUNK, 9200);
    int open = openSegment();

    execute("truncate blob_segment");

    String after = store(2 * SegmentedProfile.CHUNK, 9201);
    assertServedIntact(before);
    assertServedIntact(after);
    assertEquals(1, count("select count(*) from blob_segment"));
    assertEquals(open, openSegment());
    assertEquals(open, segmentOfBlob(after));
    assertEquals(1, healWarnings());
  }

  @Test
  void concurrentStoresDuringAHealLeaveOneRowAndFailNone() throws Exception {
    int open = highestPartition();
    execute("truncate blob_segment");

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

    assertEquals(1, count("select count(*) from blob_segment"), "exactly one open-segment row");
    assertEquals(open, openSegment());
    assertEquals(1, healWarnings(), "one writer heals, the others find the row");
  }

  @Test
  void withNoPartitionLeftTheHealCreatesBlobChunk1() throws Exception {
    // reset() emptied the store, so every partition is empty and can go.
    for (String partition : partitions()) {
      execute("drop table " + partition);
    }
    execute("delete from blob_segment");
    assertFalse(partitionExists(1));

    String blob = store(2 * SegmentedProfile.CHUNK, 9400);

    assertTrue(partitionExists(1));
    assertEquals(1, openSegment());
    assertEquals(1, segmentOfBlob(blob));
    assertServedIntact(blob);
    assertEquals(1, healWarnings());
    // And the store goes on as ever: it still rolls out of the segment it created.
    fillUntilClosed(1, 9401);
    assertTrue(openSegment() > 1);
  }

  @Test
  void aStoreWithItsRowInPlaceNeverHeals() throws Exception {
    assertFalse(segments.healOpenSegment());
    store(SegmentedProfile.CHUNK, 9500);
    assertEquals(0, healWarnings());
  }

  private long healWarnings() {
    return warnings.stream()
        .filter(r -> String.valueOf(r.getMessage()).contains("blob_segment held no row"))
        .count();
  }

  private int highestPartition() {
    return (int)
        count(
            "select max(substring(pg_get_expr(c.relpartbound, c.oid) from '\\((-?\\d+)\\)')::int)"
                + " from pg_inherits i join pg_class c on c.oid = i.inhrelid"
                + " where i.inhparent = 'blob_chunk'::regclass");
  }

  private List<String> partitions() throws Exception {
    List<String> names = new ArrayList<>();
    try (Connection connection = blobs.getConnection();
        Statement select = connection.createStatement();
        ResultSet rows =
            select.executeQuery(
                "select c.oid::regclass::text from pg_inherits i join pg_class c"
                    + " on c.oid = i.inhrelid where i.inhparent = 'blob_chunk'::regclass")) {
      while (rows.next()) {
        names.add(rows.getString(1));
      }
    }
    return names;
  }
}
