package eu.wohlben.qits.artifacts.control;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.artifacts.error.GoException;
import eu.wohlben.qits.go.TinyModule;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The zip layout and go.mod checks a hosted publish runs. */
class GoModuleZipTest {

  private static final String MODULE = "qits.example.org/hello";
  private static final String VERSION = "v0.20261204.81632";
  private static final String PREFIX = MODULE + "@" + VERSION + "/";

  @Test
  void aZipInGosLayoutPassesAndYieldsItsGoMod() {
    GoModuleZip.Checked checked =
        GoModuleZip.check(
            new ByteArrayInputStream(TinyModule.zip(MODULE, VERSION)), MODULE, VERSION);
    assertArrayEquals(TinyModule.goMod(MODULE), checked.goMod());
  }

  @Test
  void aZipWithoutGoModPassesWithNoGoMod() {
    byte[] zip = TinyModule.zip(Map.of(PREFIX + "a.go", bytes("package a\n")));
    assertNull(GoModuleZip.check(new ByteArrayInputStream(zip), MODULE, VERSION).goMod());
  }

  @Test
  void anEntryOutsideThePrefixIsRefused() {
    assertRefused(Map.of("other@" + VERSION + "/a.go", bytes("x")), "is not under");
    assertRefused(Map.of(MODULE + "@v1.0.0/a.go", bytes("x")), "is not under");
  }

  @Test
  void aDotDotElementIsRefused() {
    assertRefused(Map.of(PREFIX + "../escape.go", bytes("x")), "'..'");
  }

  @Test
  void namesThatDifferOnlyInCaseAreRefused() {
    Map<String, byte[]> entries = new LinkedHashMap<>();
    entries.put(PREFIX + "README", bytes("a"));
    entries.put(PREFIX + "readme", bytes("b"));
    assertRefused(entries, "repeats");
  }

  @Test
  void bytesThatAreNoZipAreRefused() {
    GoException refused =
        assertThrows(
            GoException.class,
            () ->
                GoModuleZip.check(
                    new ByteArrayInputStream(bytes("not a zip")), MODULE, VERSION));
    assertEquals(400, refused.statusCode());
  }

  @Test
  void theModuleDirectiveIsReadInItsForms() {
    assertEquals("a.b/c", GoModuleZip.moduleDirective(bytes("// x\nmodule a.b/c // trailing\n")));
    assertEquals("a.b/c", GoModuleZip.moduleDirective(bytes("module \"a.b/c\"\n")));
    assertEquals("a.b/c", GoModuleZip.moduleDirective(bytes("module (\n  a.b/c\n)\n")));
    assertNull(GoModuleZip.moduleDirective(bytes("go 1.24\n")));
  }

  private static void assertRefused(Map<String, byte[]> entries, String reason) {
    GoException refused =
        assertThrows(
            GoException.class,
            () ->
                GoModuleZip.check(
                    new ByteArrayInputStream(TinyModule.zip(entries)), MODULE, VERSION));
    assertEquals(400, refused.statusCode());
    assertTrue(refused.getMessage().contains(reason), refused.getMessage());
  }

  private static byte[] bytes(String text) {
    return text.getBytes(StandardCharsets.UTF_8);
  }
}
