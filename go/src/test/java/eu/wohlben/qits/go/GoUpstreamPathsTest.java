package eu.wohlben.qits.go;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/** What may be forwarded upstream, and that every upstream URL stays under its base. */
class GoUpstreamPathsTest {

  @Test
  void versionQueriesInGosCharsetPass() {
    for (String query : List.of("master", "latest", "v1.2", "abcdef123456", "release-1.0",
        "feature_x", "v1.0.0+incompatible", "!my!branch", "a~b")) {
      assertTrue(GoUpstreamPaths.isValidQuery(query), query);
    }
  }

  @Test
  void versionQueriesOutsideTheCharsetAreRefused() {
    for (String query : List.of("a/b", "a?b", "a#b", "a%2fb", "a\\b", "..", "a..b", ".hidden",
        "-flag", "a\u0000b", "a\nb", "a b", "Upper", "a!", "x".repeat(256), "")) {
      assertFalse(GoUpstreamPaths.isValidQuery(query), query);
    }
    assertFalse(GoUpstreamPaths.isValidQuery(null));
  }

  @Test
  void theChecksumDatabaseFormsPass() {
    for (String rest : List.of(
        "latest",
        "lookup/golang.org/x/mod@v0.20.0",
        "lookup/github.com/!burnt!sushi/toml@v1.3.2",
        "tile/8/0/000",
        "tile/8/1/x001/234",
        "tile/8/0/x123/456.p/17",
        "tile/8/data/000",
        "tile/8/data/x001/234.p/5")) {
      assertTrue(GoUpstreamPaths.isSumdbPath(rest), rest);
    }
  }

  @Test
  void anythingElseUnderTheChecksumDatabaseIsRefused() {
    for (String rest : List.of(
        "supported",
        "lookup/../../etc@v1.0.0",
        "lookup/golang.org/x/mod",
        "lookup/golang.org/x/mod@master",
        "lookup/golang.org/x/mod@v01.0.0",
        "lookup/Golang.org/x/mod@v1.0.0",
        "lookup/golang.org/x/mod@v1.0.0?x=1",
        "tile/8/0/00",
        "tile/8/0/x01/000",
        "tile/8/0/000/extra",
        "tile/8/0/000.p/",
        "tile/../latest",
        "latest/",
        "admin",
        "")) {
      assertFalse(GoUpstreamPaths.isSumdbPath(rest), rest);
    }
    assertFalse(GoUpstreamPaths.isSumdbPath(null));
  }

  @Test
  void segmentsArePercentEncoded() {
    assertEquals(
        "https://proxy.example/a/b%3Fc/!x@v1.0.0+incompatible",
        GoUpstreamPaths.under("https://proxy.example", "a/b?c/!x@v1.0.0+incompatible").toString());
    assertEquals("%2F%25%23%20", GoUpstreamPaths.encodeSegment("/%# "));
  }

  @Test
  void urlsThatWouldLeaveTheBaseAreRefused() {
    for (String path : List.of("../x", "a/../../x", "a/./b", "a//b", "")) {
      assertThrows(IllegalArgumentException.class,
          () -> GoUpstreamPaths.under("https://sum.example/sumdb", path), path);
    }
    // Encoded, a would-be authority or query stays a path segment under the base.
    assertTrue(
        GoUpstreamPaths.under("https://sum.example/sumdb", "@evil.example/x?y#z")
            .toString()
            .startsWith("https://sum.example/sumdb/@evil.example/x%3Fy%23z"));
  }
}
