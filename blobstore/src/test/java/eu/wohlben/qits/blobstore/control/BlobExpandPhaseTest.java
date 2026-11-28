package eu.wohlben.qits.blobstore.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.blobstore.testdb.BlobTables;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.UUID;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * qits-2791's expand phase: this library on a consumer that still has the qits-2248 shape, and then
 * that consumer's contract migration.
 *
 * <p>The blob datasource points at a database built from the FROZEN qits-2248 DDL ({@link
 * Qits2248Profile}): a one-row {@code blob_segment} and a {@code blob_open_segment()} that reads it.
 * Ordered, because the story is: the library bump ships first and must not depend on the row; an
 * older library still serving beside it (start-first deploy) must keep reading a true number; then
 * the consumer runs {@code db/blobstore-derived-open-segment-upgrade.sql} under the running store,
 * and the table is gone.
 */
@QuarkusTest
@TestProfile(Qits2248Profile.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class BlobExpandPhaseTest extends SegmentTestSupport {

  /** What a qits-2248 to qits-2788 library sends for every chunk: the row, read in VALUES. */
  static final String QITS_2248_INSERT =
      "insert into blob_chunk (content_id, seq, bytes, segment)"
          + " values (?, ?, ?, (select segment from blob_segment))";

  /** What a pre-qits-2248 library sends: no segment, so the column default picks it. */
  static final String NO_SEGMENT_INSERT =
      "insert into blob_chunk (content_id, seq, bytes) values (?, ?, ?)";

  @Inject BlobSegments segments;

  @Test
  @Order(1)
  void aRollStillMovesTheRowForAnOlderLibraryBesideThisOne() throws Exception {
    assertEquals(1, count("select count(*) from blob_segment"));
    int open = openSegment();
    assertEquals(open, count("select segment from blob_segment"));

    assertTrue(segments.roll(open));

    assertEquals(open + 1, openSegment());
    assertEquals(open + 1, count("select segment from blob_segment"), "the row follows the roll");
    UUID older = stagingContent();
    insertChunk(QITS_2248_INSERT, older, 0);
    assertEquals(open + 1, segmentOf(older), "an older library writes into the open segment");
    UUID oldest = stagingContent();
    insertChunk(NO_SEGMENT_INSERT, oldest, 0);
    assertEquals(open + 1, segmentOf(oldest), "and so does the qits-2248 default");
  }

  @Test
  @Order(2)
  void anEmptiedRowStopsNothingInThisLibrary() throws Exception {
    store(2 * SegmentedProfile.CHUNK, 9600);
    int open = openSegment();

    // qits-2789's truncate, which took the row with the cache.
    execute("truncate blob, blob_content, blob_chunk, blob_segment");

    String after = store(2 * SegmentedProfile.CHUNK, 9601);
    assertServedIntact(after);
    assertEquals(open, segmentOfBlob(after));
    fillUntilClosed(open, 9602);
    assertTrue(openSegment() > open, "it rolls with no row to move");
    assertEquals(0, count("select count(*) from blob_segment"), "and puts no row back");
  }

  @Test
  @Order(3)
  void theContractMigrationDropsTheTableUnderTheRunningStore() throws Exception {
    // The row back, as the consumer's database will have it when the migration runs.
    execute("insert into blob_segment (segment) values (" + openSegment() + ")");
    String before = store(2 * SegmentedProfile.CHUNK, 9700);

    // The consumer's migration, as Flyway would run it: the shipped file, one transaction.
    try (Connection connection = blobs.getConnection()) {
      connection.setAutoCommit(false);
      try (Statement sql = connection.createStatement()) {
        for (String statement : BlobTables.statements(BlobTables.DERIVED_OPEN_SEGMENT_UPGRADE)) {
          sql.execute(statement);
        }
      }
      connection.commit();
    }

    assertEquals(0, count("select count(*) from pg_class where relname = 'blob_segment'"));
    int open = openSegment();
    assertEquals(open, count("select blob_open_segment()"), "the default derives it now");
    assertServedIntact(before);

    String after = store(2 * SegmentedProfile.CHUNK, 9701);
    assertServedIntact(after);
    assertEquals(open, segmentOfBlob(after));
    fillUntilClosed(open, 9702);
    int rolled = openSegment();
    assertTrue(rolled > open, "a roll needs no table");
    UUID oldest = stagingContent();
    insertChunk(NO_SEGMENT_INSERT, oldest, 0);
    assertEquals(rolled, segmentOf(oldest), "a writer naming no segment follows the partitions");

    execute("truncate blob, blob_content, blob_chunk");
    String afterTruncate = store(2 * SegmentedProfile.CHUNK, 9750);
    assertServedIntact(afterTruncate);
    assertEquals(rolled, segmentOfBlob(afterTruncate));
  }

  /** A STAGING content for raw chunks to hang off — the foreign key wants one. */
  private UUID stagingContent() {
    UUID content = UUID.randomUUID();
    update(
        "insert into blob_content (content_id, state, started_at) values (?, 'STAGING', now())",
        statement -> statement.setObject(1, content));
    return content;
  }

  private void insertChunk(String sql, UUID content, int seq) throws Exception {
    try (Connection connection = blobs.getConnection();
        PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setObject(1, content);
      statement.setInt(2, seq);
      statement.setBytes(3, BlobStoreTest.noise(1024, seq));
      statement.executeUpdate();
    }
  }
}
