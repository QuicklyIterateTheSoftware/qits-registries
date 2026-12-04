package eu.wohlben.qits.go;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** The route and request grammar, as plain JUnit. {@code GoRegistryTest} proves it over the wire. */
class GoPathsTest {

  @Test
  void theRepositoryIsTheFirstSegmentAndThePathIsEverythingAfter() {
    Matcher m =
        Pattern.compile(GoPaths.ARTIFACT)
            .matcher("/artifacts/go/go/github.com/!burnt!sushi/toml/@v/list");
    assertEquals(true, m.matches());
    assertEquals("go", m.group("repository"));
    assertEquals("github.com/!burnt!sushi/toml/@v/list", m.group("path"));
  }

  @Test
  void everyGroupIsNamedOrNonCapturing() {
    for (String regex : new String[] {GoPaths.ARTIFACT, GoPaths.artifactRoute("/mirror/go")}) {
      long named = Pattern.compile("\\(\\?<[a-zA-Z]").matcher(regex).results().count();
      assertEquals(named, Pattern.compile(regex).matcher("").groupCount(), regex);
    }
  }

  @Test
  void theGoproxyFormsParse() {
    assertRequest("github.com/!burnt!sushi/toml/@v/list", GoPaths.Kind.LIST,
        "github.com/!burnt!sushi/toml", null);
    assertRequest("example.com/m/@v/v1.0.0.info", GoPaths.Kind.INFO, "example.com/m", "v1.0.0");
    assertRequest("example.com/m/@v/v1.0.0.mod", GoPaths.Kind.MOD, "example.com/m", "v1.0.0");
    assertRequest("example.com/m/@v/v1.0.0.zip", GoPaths.Kind.ZIP, "example.com/m", "v1.0.0");
    assertRequest("example.com/m/v2/@latest", GoPaths.Kind.LATEST, "example.com/m/v2", null);
    assertRequest("example.com/m/@v/master.info", GoPaths.Kind.INFO, "example.com/m", "master");
    assertRequest("sumdb/sum.golang.org/lookup/example.com/m@v1.0.0", GoPaths.Kind.SUMDB,
        "sum.golang.org", "lookup/example.com/m@v1.0.0");
    assertRequest("sumdb/sum.golang.org/supported", GoPaths.Kind.SUMDB, "sum.golang.org",
        "supported");
  }

  @Test
  void otherTailsNameNoRequest() {
    assertNull(GoPaths.parse("example.com/m"));
    assertNull(GoPaths.parse("example.com/m/@v/"));
    assertNull(GoPaths.parse("example.com/m/@v/.zip"));
    assertNull(GoPaths.parse("example.com/m/@v/v1.0.0.tar"));
    assertNull(GoPaths.parse("@v/list"));
    assertNull(GoPaths.parse("/@latest"));
    assertNull(GoPaths.parse("sumdb/sum.golang.org"));
    assertNull(GoPaths.parse("sumdb/sum.golang.org/"));
  }

  private static void assertRequest(
      String path, GoPaths.Kind kind, String module, String version) {
    GoPaths.Request request = GoPaths.parse(path);
    assertEquals(new GoPaths.Request(kind, module, version), request, path);
  }
}
