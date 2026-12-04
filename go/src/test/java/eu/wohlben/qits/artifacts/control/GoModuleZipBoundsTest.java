package eu.wohlben.qits.artifacts.control;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.artifacts.error.GoException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Crafted zip64 values whose sums overflow, and declared sizes far past the blob. Each must be a
 * fast {@code 400}: never an overflow that passes a bound, never an allocation from a declared size.
 */
class GoModuleZipBoundsTest {

  private static final String MODULE = "qits.example.org/bounds";
  private static final String VERSION = "v0.20261204.81632";
  private static final String PREFIX = MODULE + "@" + VERSION + "/";
  private static final RawZip.Entry GO_MOD = RawZip.Entry.of(PREFIX + "go.mod", "module " + MODULE + "\n");
  private static final RawZip.Entry SOURCE = RawZip.Entry.of(PREFIX + "a.go", "package a\n");

  @Test
  void theRawWriterMakesZipsThatPassClassicAndZip64() {
    // The baseline: without it, every refusal below could be the writer's fault.
    byte[] goMod = ("module " + MODULE + "\n").getBytes(StandardCharsets.UTF_8);
    assertArrayEquals(goMod, check(RawZip.build(List.of(GO_MOD, SOURCE), RawZip.Tail.CLASSIC)));
    assertArrayEquals(goMod, check(RawZip.build(List.of(GO_MOD, SOURCE), RawZip.Tail.ZIP64)));
    // A real zip64 extra field on the entry, with true values, passes too.
    RawZip.Entry zip64 =
        new RawZip.Entry(PREFIX + "b.go", "package a\n".getBytes(StandardCharsets.UTF_8),
            10L, 10L, null);
    check(RawZip.build(List.of(zip64), RawZip.Tail.ZIP64));
  }

  @Test
  void aCentralDirectoryWhoseOffsetPlusSizeOverflowsIsRefused() {
    // Long.MAX_VALUE - 8 + 64 wraps negative and would pass "offset + size > end".
    assertRefused(tail(Long.MAX_VALUE - 8, 64L), "outside the zip");
    assertRefused(tail(64L, Long.MAX_VALUE - 8), "outside the zip");
    assertRefused(tail(Long.MAX_VALUE, Long.MAX_VALUE), "outside the zip");
    assertRefused(tail(-1L, 64L), "outside the zip");
    assertRefused(tail(0L, -1L), "outside the zip");
  }

  @Test
  void aHugeDeclaredCentralDirectoryIsRefusedWithoutAllocatingIt() {
    // 2 GiB and 1 TiB declared, a few hundred bytes present.
    assertRefused(tail(0L, (long) Integer.MAX_VALUE), "outside the zip");
    assertRefused(tail(0L, 1L << 40), "outside the zip");
    byte[] classic =
        RawZip.build(List.of(GO_MOD), new RawZip.Tail(false, null, 0x7FFFFFF0L, 0L, null));
    assertRefused(classic, "outside the zip");
  }

  @Test
  void aCentralDirectoryOverTheCapIsRefusedEvenWhenItIsReallyThere() {
    byte[] zip = RawZip.build(List.of(GO_MOD, SOURCE), RawZip.Tail.CLASSIC);
    GoModuleZip.Limits tight = new GoModuleZip.Limits(1 << 20, 1 << 20, 1 << 20, 64);
    GoException refused =
        assertThrows(GoException.class,
            () -> GoModuleZip.check(new BytesChannel(zip), MODULE, VERSION, tight));
    assertTrue(refused.getMessage().contains("central directory is larger than 64"),
        refused.getMessage());
  }

  @Test
  void aZip64RecordPositionThatOverflowsIsRefused() {
    assertRefused(RawZip.build(List.of(GO_MOD), new RawZip.Tail(true, null, null, null,
        Long.MAX_VALUE - 10)), "zip64 end record lies outside");
    assertRefused(RawZip.build(List.of(GO_MOD), new RawZip.Tail(true, null, null, null, -5L)),
        "zip64 end record lies outside");
  }

  @Test
  void aNegativeOrImpossibleEntryCountIsRefused() {
    assertRefused(RawZip.build(List.of(GO_MOD), new RawZip.Tail(true, -1L, null, null, null)),
        "more entries");
    assertRefused(RawZip.build(List.of(GO_MOD), new RawZip.Tail(true, Long.MAX_VALUE, null, null,
        null)), "more entries");
  }

  @Test
  void anEntryWhoseLocalOffsetOverflowsIsRefused() {
    for (long offset : new long[] {Long.MAX_VALUE - 10, Long.MAX_VALUE, -2L}) {
      RawZip.Entry entry = new RawZip.Entry(PREFIX + "a.go",
          "package a\n".getBytes(StandardCharsets.UTF_8), null, null, offset);
      assertRefused(RawZip.build(List.of(entry), RawZip.Tail.ZIP64), "");
    }
  }

  @Test
  void anEntryWhoseCompressedSizeOverflowsTheDataBoundIsRefused() {
    for (long compressed : new long[] {Long.MAX_VALUE - 10, Long.MAX_VALUE, -2L}) {
      RawZip.Entry entry = new RawZip.Entry(PREFIX + "a.go",
          "package a\n".getBytes(StandardCharsets.UTF_8), 10L, compressed, null);
      assertRefused(RawZip.build(List.of(entry), RawZip.Tail.ZIP64), "");
    }
  }

  @Test
  void anEntryWhoseDeclaredSizeOverflowsIsRefused() {
    for (long size : new long[] {Long.MAX_VALUE, -2L}) {
      RawZip.Entry entry = new RawZip.Entry(PREFIX + "a.go",
          "package a\n".getBytes(StandardCharsets.UTF_8), size, 10L, null);
      assertRefused(RawZip.build(List.of(entry), RawZip.Tail.ZIP64), "");
    }
  }

  private static byte[] tail(Long cdOffset, Long cdSize) {
    return RawZip.build(List.of(GO_MOD, SOURCE), new RawZip.Tail(true, null, cdSize, cdOffset, null));
  }

  private static byte[] check(byte[] zip) {
    return GoModuleZip.check(new BytesChannel(zip), MODULE, VERSION).goMod();
  }

  /** A 400 naming the reason, and fast: an allocation from a declared size would not be. */
  private static void assertRefused(byte[] zip, String reason) {
    GoException refused =
        assertTimeoutPreemptively(
            Duration.ofSeconds(5),
            () -> assertThrows(GoException.class, () -> check(zip)));
    assertEquals(400, refused.statusCode());
    assertTrue(refused.getMessage().contains(reason), refused.getMessage());
  }
}
