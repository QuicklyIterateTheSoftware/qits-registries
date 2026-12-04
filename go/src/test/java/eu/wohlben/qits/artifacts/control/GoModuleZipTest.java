package eu.wohlben.qits.artifacts.control;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.artifacts.error.GoException;
import eu.wohlben.qits.go.TinyModule;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;

/**
 * The zip checks a hosted publish runs, read from the central directory as Go reads it. Each
 * refused case crafts the exact fault, often by patching the bytes a normal zip writer produced.
 */
class GoModuleZipTest {

  private static final String MODULE = "qits.example.org/hello";
  private static final String VERSION = "v0.20261204.81632";
  private static final String PREFIX = MODULE + "@" + VERSION + "/";

  // --- accepted ---------------------------------------------------------------------------------

  @Test
  void aZipInGosLayoutPassesAndYieldsItsGoMod() {
    byte[] zip = TinyModule.zip(MODULE, VERSION);
    assertArrayEquals(TinyModule.goMod(MODULE), check(zip).goMod());
  }

  @Test
  void storedEntriesAndDirectoryEntriesPass() {
    byte[] zip = stored(Map.of(PREFIX + "sub/", new byte[0], PREFIX + "sub/a.go", bytes("package a\n")));
    assertNull(check(zip).goMod());
  }

  @Test
  void aZipWithoutGoModPassesWithNoGoMod() {
    assertNull(check(TinyModule.zip(Map.of(PREFIX + "a.go", bytes("package a\n")))).goMod());
  }

  // --- names ------------------------------------------------------------------------------------

  @Test
  void anEntryOutsideThePrefixIsRefused() {
    assertRefused(TinyModule.zip(Map.of("other@" + VERSION + "/a.go", bytes("x"))), "is not under");
    assertRefused(TinyModule.zip(Map.of(MODULE + "@v1.0.0/a.go", bytes("x"))), "is not under");
  }

  @Test
  void uncleanAndAbsolutePathsAreRefused() {
    assertRefused(TinyModule.zip(Map.of(PREFIX + "../escape.go", bytes("x"))), "not clean");
    assertRefused(TinyModule.zip(Map.of(PREFIX + "a/./b.go", bytes("x"))), "not clean");
    assertRefused(TinyModule.zip(Map.of(PREFIX + "a//b.go", bytes("x"))), "not clean");
    assertRefused(TinyModule.zip(Map.of(PREFIX + "/abs.go", bytes("x"))), "absolute");
    assertRefused(TinyModule.zip(Map.of("/" + PREFIX + "a.go", bytes("x"))), "is not under");
  }

  @Test
  void namesGoRefusesAreRefused() {
    assertRefused(TinyModule.zip(Map.of(PREFIX + "a\\b.go", bytes("x"))), "invalid character");
    assertRefused(TinyModule.zip(Map.of(PREFIX + "a:b.go", bytes("x"))), "invalid character");
    assertRefused(TinyModule.zip(Map.of(PREFIX + "con.go", bytes("x"))), "reserved");
    assertRefused(TinyModule.zip(Map.of(PREFIX + "PROGRA~1/a.go", bytes("x"))), "short name");
    assertRefused(TinyModule.zip(Map.of(PREFIX + "trailing./a.go", bytes("x"))), "trailing dot");
  }

  @Test
  void exactDuplicatesAreRefused() {
    // A zip writer refuses to write the same name twice, so write two and rename one.
    Map<String, byte[]> entries = new LinkedHashMap<>();
    entries.put(PREFIX + "a.go", bytes("package a\n"));
    entries.put(PREFIX + "b.go", bytes("package a\n"));
    byte[] zip = replaceAll(TinyModule.zip(entries), "/b.go", "/a.go");
    assertRefused(zip, "collides");
  }

  @Test
  void namesThatDifferOnlyInCaseAreRefused() {
    Map<String, byte[]> entries = new LinkedHashMap<>();
    entries.put(PREFIX + "README", bytes("a"));
    entries.put(PREFIX + "readme", bytes("b"));
    assertRefused(TinyModule.zip(entries), "collides");
  }

  @Test
  void aPathThatIsBothAFileAndADirectoryIsRefused() {
    Map<String, byte[]> entries = new LinkedHashMap<>();
    entries.put(PREFIX + "x", bytes("a"));
    entries.put(PREFIX + "x/y.go", bytes("b"));
    assertRefused(TinyModule.zip(entries), "is a file");
  }

  @Test
  void goModOnlyAtTheRootAndSpelledGoMod() {
    assertRefused(TinyModule.zip(Map.of(PREFIX + "sub/go.mod", bytes("module x\n"))), "root");
    assertRefused(TinyModule.zip(Map.of(PREFIX + "GO.MOD", bytes("module x\n"))), "spelled");
  }

  // --- limits -----------------------------------------------------------------------------------

  @Test
  void goSizeLimitsApply() {
    GoModuleZip.Limits small = new GoModuleZip.Limits(1000, 10, 20, GoModuleZip.MAX_CENTRAL_DIRECTORY);
    byte[] goMod = TinyModule.zip(Map.of(PREFIX + "go.mod", bytes("module " + MODULE + "\n")));
    assertRefused(goMod, small, "go.mod is larger");
    byte[] license = TinyModule.zip(Map.of(PREFIX + "LICENSE", bytes("x".repeat(21))));
    assertRefused(license, small, "LICENSE is larger");
    // A nested LICENSE is an ordinary file, as in Go.
    check(TinyModule.zip(Map.of(PREFIX + "sub/LICENSE", bytes("x".repeat(21)))), small);
    Map<String, byte[]> big = new LinkedHashMap<>();
    big.put(PREFIX + "a.txt", bytes("a".repeat(600)));
    big.put(PREFIX + "b.txt", bytes("b".repeat(600)));
    assertRefused(TinyModule.zip(big), small, "total uncompressed size");
    assertRefused(new byte[1001], small, "larger than 1000");
  }

  // --- structure --------------------------------------------------------------------------------

  @Test
  void bytesThatAreNoZipAreRefused() {
    assertRefused(bytes("not a zip at all, and long enough to look for a record"), "end of central");
    byte[] zip = TinyModule.zip(MODULE, VERSION);
    assertRefused(Arrays.copyOf(zip, zip.length - 22), "end of central");
  }

  @Test
  void aLocalHeaderWhoseNameDiffersFromTheCentralDirectoryIsRefused() {
    // The local header comes first in the file, so the first occurrence is the local name.
    byte[] zip = replaceFirst(TinyModule.zip(MODULE, VERSION), "hello.go", "hellp.go");
    assertRefused(zip, "different name in its local header");
  }

  @Test
  void aLocalHeaderWithOtherSizesOrCrcIsRefused() {
    byte[] zip = stored(Map.of(PREFIX + "a.go", bytes("package a\n")));
    zip[14] ^= 1; // local header CRC, first entry at offset 0
    assertRefused(zip, "different sizes or CRC in its local header");
  }

  @Test
  void anEntryThatLiesAboutItsCrcOrSizeIsRefused() {
    byte[] crc = TinyModule.zip(MODULE, VERSION);
    crc[centralEntry(crc) + 16] ^= 1;
    assertRefused(crc, "declared size and CRC");

    byte[] size = TinyModule.zip(MODULE, VERSION);
    ByteBuffer.wrap(size).order(ByteOrder.LITTLE_ENDIAN).putInt(centralEntry(size) + 24, 3);
    assertRefused(size, "more than its declared size");
  }

  @Test
  void overlappingEntriesAreRefused() {
    Map<String, byte[]> entries = new LinkedHashMap<>();
    entries.put(PREFIX + "a.go", bytes("package a\n"));
    entries.put(PREFIX + "b.go", bytes("package a\n"));
    byte[] zip = TinyModule.zip(entries);
    // Point the second central entry at the first local header: same data, two names.
    int first = centralEntry(zip);
    int second = indexOf(zip, new byte[] {0x50, 0x4b, 0x01, 0x02}, first + 4);
    ByteBuffer.wrap(zip).order(ByteOrder.LITTLE_ENDIAN).putInt(second + 42, 0);
    assertRefused(zip, "local header");
  }

  // --- go.mod -----------------------------------------------------------------------------------

  @Test
  void theModuleDirectiveIsReadInItsForms() {
    assertEquals("a.b/c", GoModuleZip.moduleDirective(bytes("// x\nmodule a.b/c // trailing\n")));
    assertEquals("a.b/c", GoModuleZip.moduleDirective(bytes("module \"a.b/c\"\n")));
    assertEquals("a.b/c", GoModuleZip.moduleDirective(bytes("module (\n  a.b/c\n)\n")));
    assertNull(GoModuleZip.moduleDirective(bytes("go 1.24\n")));
  }

  // --- helpers ----------------------------------------------------------------------------------

  private static GoModuleZip.Checked check(byte[] zip) {
    return check(zip, GoModuleZip.GO);
  }

  private static GoModuleZip.Checked check(byte[] zip, GoModuleZip.Limits limits) {
    return GoModuleZip.check(new BytesChannel(zip), MODULE, VERSION, limits);
  }

  private static void assertRefused(byte[] zip, String reason) {
    assertRefused(zip, GoModuleZip.GO, reason);
  }

  private static void assertRefused(byte[] zip, GoModuleZip.Limits limits, String reason) {
    GoException refused = assertThrows(GoException.class, () -> check(zip, limits));
    assertEquals(400, refused.statusCode());
    assertTrue(refused.getMessage().contains(reason), refused.getMessage());
  }

  /** A zip of STORED entries: sizes and CRC in the local header, no data descriptor. */
  private static byte[] stored(Map<String, byte[]> entries) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (ZipOutputStream zip = new ZipOutputStream(out)) {
      for (Map.Entry<String, byte[]> e : new java.util.TreeMap<>(entries).entrySet()) {
        ZipEntry entry = new ZipEntry(e.getKey());
        entry.setMethod(ZipEntry.STORED);
        entry.setSize(e.getValue().length);
        CRC32 crc = new CRC32();
        crc.update(e.getValue());
        entry.setCrc(crc.getValue());
        zip.putNextEntry(entry);
        zip.write(e.getValue());
        zip.closeEntry();
      }
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
    return out.toByteArray();
  }

  /** Where the first central directory entry starts. */
  private static int centralEntry(byte[] zip) {
    return indexOf(zip, new byte[] {0x50, 0x4b, 0x01, 0x02}, 0);
  }

  private static int indexOf(byte[] haystack, byte[] needle, int from) {
    outer:
    for (int i = from; i <= haystack.length - needle.length; i++) {
      for (int j = 0; j < needle.length; j++) {
        if (haystack[i + j] != needle[j]) {
          continue outer;
        }
      }
      return i;
    }
    throw new IllegalStateException("not found");
  }

  private static byte[] replaceFirst(byte[] zip, String from, String to) {
    byte[] copy = zip.clone();
    int at = indexOf(copy, bytes(from), 0);
    System.arraycopy(bytes(to), 0, copy, at, from.length());
    return copy;
  }

  private static byte[] replaceAll(byte[] zip, String from, String to) {
    byte[] copy = zip.clone();
    int at = 0;
    while (true) {
      try {
        at = indexOf(copy, bytes(from), at);
      } catch (IllegalStateException done) {
        return copy;
      }
      System.arraycopy(bytes(to), 0, copy, at, from.length());
    }
  }

  private static byte[] bytes(String text) {
    return text.getBytes(StandardCharsets.UTF_8);
  }
}
