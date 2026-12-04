package eu.wohlben.qits.artifacts.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** Module paths, their wire encoding, and versions — plain JUnit, no Quarkus. */
class GoValueTypesTest {

  // --- case encoding ----------------------------------------------------------------------------

  @Test
  void upperCaseLettersTravelAsBangAndLowerCase() {
    assertEquals("github.com/!burnt!sushi/toml", GoModulePath.escape("github.com/BurntSushi/toml"));
    assertEquals("github.com/BurntSushi/toml", GoModulePath.unescape("github.com/!burnt!sushi/toml"));
    assertEquals("v1.0.0-!r!c1", GoModulePath.escape("v1.0.0-RC1"));
    assertEquals("v1.0.0-RC1", GoModulePath.unescape("v1.0.0-!r!c1"));
  }

  @Test
  void anInvalidEscapeDecodesToNothing() {
    assertNull(GoModulePath.unescape("github.com/BurntSushi/toml"), "a bare upper-case letter");
    assertNull(GoModulePath.unescape("github.com/!/toml"), "a bang before a non-letter");
    assertNull(GoModulePath.unescape("github.com/x!"), "a bang at the end");
    assertNull(GoModulePath.unescape("github.com/!Burnt"), "a bang before an upper-case letter");
  }

  // --- module paths -----------------------------------------------------------------------------

  @Test
  void validModulePathsPass() {
    for (String path :
        List.of(
            "qits.example.org/access-client",
            "github.com/BurntSushi/toml",
            "golang.org/x/mod",
            "example.com/m/v2",
            "example.com/a_b~c/d.e")) {
      assertNull(GoModulePath.check(path), path);
    }
  }

  @Test
  void invalidModulePathsAreRefusedWithAReason() {
    for (String path :
        List.of(
            "",
            "/example.com/m",
            "example.com/m/",
            "example.com//m",
            "examplecom/m",
            "Example.com/m",
            "-example.com/m",
            "example.com/../m",
            "example.com/.m",
            "example.com/m@x",
            "example.com/m/v1",
            "example.com/m/v0",
            "example.com/m/v02")) {
      assertNotNull(GoModulePath.check(path), path);
    }
  }

  @Test
  void theMajorSuffixIsReadOffThePath() {
    assertEquals(0, GoModulePath.majorSuffix("example.com/m"));
    assertEquals(2, GoModulePath.majorSuffix("example.com/m/v2"));
    assertEquals(17, GoModulePath.majorSuffix("example.com/m/v17"));
    assertEquals(0, GoModulePath.majorSuffix("example.com/mv2"), "no slash before the v");
    assertEquals(-1, GoModulePath.majorSuffix("example.com/m/v1"));
  }

  @Test
  void aPrefixCoversItselfAndWhatIsBelowItAtAnElementBoundary() {
    assertTrue(GoModulePath.isUnder("qits.example.org/x", "qits.example.org"));
    assertTrue(GoModulePath.isUnder("qits.example.org/x/y", "qits.example.org/"));
    assertTrue(GoModulePath.isUnder("qits.example.org", "qits.example.org"));
    assertFalse(GoModulePath.isUnder("qits.example.org.evil/x", "qits.example.org"));
    assertFalse(GoModulePath.isUnder("qits.example.org/x", ""));
    assertFalse(GoModulePath.isUnder("qits.example.org/x", null));
  }

  // --- versions ---------------------------------------------------------------------------------

  @Test
  void thePlatformsCalverVersionsAreCanonical() {
    // calver 2026.1204.81632 → v0.20261204.81632: the time part stays unpadded.
    assertNotNull(GoVersion.parse("v0.20261204.81632"));
    assertNotNull(GoVersion.parse("v0.20261128.112701"));
    assertNotNull(GoVersion.parse("v0.20261106.507"));
  }

  @Test
  void aLeadingZeroIsRefusedAsSemverRequires() {
    assertNull(GoVersion.parse("v0.20261204.081632"));
    assertNull(GoVersion.parse("v01.0.0"));
    assertNull(GoVersion.parse("v1.0.0-01"), "numeric pre-release identifier with a leading zero");
  }

  @Test
  void nonCanonicalFormsAreRefused() {
    for (String text :
        Stream.of("1.0.0", "v1.0", "v1", "v1.0.0+build", "v1.0.0-", "master", "v1.0.0-rc..1", "")
            .toList()) {
      assertNull(GoVersion.parse(text), text);
    }
    assertNull(GoVersion.parse(null));
    assertNotNull(GoVersion.parse("v2.0.0+incompatible"));
    assertNotNull(GoVersion.parse("v1.0.0-rc.1"));
  }

  @Test
  void versionsSortBySemverPrecedence() {
    List<String> sorted =
        Stream.of(
                "v1.0.0", "v1.0.0-rc.1", "v1.0.0-alpha", "v0.20261204.81632", "v1.10.0", "v1.2.0",
                "v1.0.0-alpha.1", "v1.0.0-rc.11", "v1.0.0-rc.2", "v0.20261128.112701")
            .map(GoVersion::parse)
            .sorted(GoVersion.ORDER)
            .map(GoVersion::text)
            .toList();
    assertEquals(
        List.of(
            "v0.20261128.112701", "v0.20261204.81632", "v1.0.0-alpha", "v1.0.0-alpha.1",
            "v1.0.0-rc.1", "v1.0.0-rc.2", "v1.0.0-rc.11", "v1.0.0", "v1.2.0", "v1.10.0"),
        sorted);
  }

  @Test
  void pseudoVersionsAreRecognised() {
    assertTrue(GoVersion.parse("v0.0.0-20191109021931-daa7c04131f5").isPseudo());
    assertTrue(GoVersion.parse("v1.2.4-0.20191109021931-daa7c04131f5").isPseudo());
    assertFalse(GoVersion.parse("v0.20261204.81632").isPseudo());
    assertFalse(GoVersion.parse("v1.0.0-rc.1").isPseudo());
  }

  @Test
  void theMajorVersionMustMatchThePath() {
    assertNull(GoVersion.parse("v0.20261204.81632").checkAgainst("qits.example.org/x"));
    assertNull(GoVersion.parse("v1.2.3").checkAgainst("example.com/m"));
    assertNotNull(GoVersion.parse("v2.0.0").checkAgainst("example.com/m"));
    assertNull(GoVersion.parse("v2.0.0+incompatible").checkAgainst("example.com/m"));
    assertNotNull(GoVersion.parse("v1.0.0+incompatible").checkAgainst("example.com/m"));
    assertNull(GoVersion.parse("v2.1.0").checkAgainst("example.com/m/v2"));
    assertNotNull(GoVersion.parse("v3.0.0").checkAgainst("example.com/m/v2"));
    assertNotNull(GoVersion.parse("v1.0.0").checkAgainst("example.com/m/v2"));
  }
}
