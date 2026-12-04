package eu.wohlben.qits.artifacts.control;

import java.math.BigInteger;
import java.util.Comparator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A canonical Go module version: {@code vMAJOR.MINOR.PATCH}, an optional pre-release, and no build
 * metadata except {@code +incompatible}.
 *
 * <p>Numbers carry no leading zeros, as semver requires. That matters for the platform's own
 * versions: calver {@code 2026.1204.81632} is published as {@code v0.20261204.81632}, and {@code
 * v0.20261204.081632} is refused, as proxy.golang.org refuses it.
 *
 * <p>{@link #ORDER} is semver precedence, which is what {@code @v/list} and {@code @latest} sort
 * by.
 */
public record GoVersion(
    String text, BigInteger major, BigInteger minor, BigInteger patch, String prerelease,
    boolean incompatible) {

  private static final String NUMBER = "(0|[1-9][0-9]*)";
  private static final String IDENT = "(?:0|[1-9][0-9]*|[0-9]*[A-Za-z-][0-9A-Za-z-]*)";
  private static final Pattern CANONICAL =
      Pattern.compile(
          "^v"
              + NUMBER
              + "\\."
              + NUMBER
              + "\\."
              + NUMBER
              + "(?:-("
              + IDENT
              + "(?:\\."
              + IDENT
              + ")*))?(\\+incompatible)?$");

  /** {@code golang.org/x/mod/module.pseudoVersionRE}. */
  private static final Pattern PSEUDO =
      Pattern.compile(
          "^v[0-9]+\\.(0\\.0-|\\d+\\.\\d+-([^+]*\\.)?0\\.)\\d{14}-[A-Za-z0-9]+(\\+[0-9A-Za-z-]+(\\.[0-9A-Za-z-]+)*)?$");

  /** Semver precedence: numbers, then a release above its pre-releases, then the identifiers. */
  public static final Comparator<GoVersion> ORDER =
      Comparator.comparing(GoVersion::major)
          .thenComparing(GoVersion::minor)
          .thenComparing(GoVersion::patch)
          .thenComparing(GoVersion::prerelease, GoVersion::comparePrerelease);

  /** The parsed version, or null when {@code text} is not canonical. */
  public static GoVersion parse(String text) {
    if (text == null || text.length() > 128) {
      return null;
    }
    Matcher m = CANONICAL.matcher(text);
    if (!m.matches()) {
      return null;
    }
    return new GoVersion(
        text,
        new BigInteger(m.group(1)),
        new BigInteger(m.group(2)),
        new BigInteger(m.group(3)),
        m.group(4),
        m.group(5) != null);
  }

  /** A pseudo-version ({@code v0.0.0-20191109021931-daa7c04131f5}), which {@code @v/list} leaves out. */
  public boolean isPseudo() {
    return PSEUDO.matcher(text).matches();
  }

  public boolean isPrerelease() {
    return prerelease != null;
  }

  /**
   * Why this version may not be published for {@code modulePath}, or null when it may. The major
   * version must match the path: no suffix allows v0 and v1 (and v2+ only as {@code
   * +incompatible}); a {@code /vN} suffix allows exactly vN.
   */
  public String checkAgainst(String modulePath) {
    int suffix = GoModulePath.majorSuffix(modulePath);
    BigInteger one = BigInteger.ONE;
    if (suffix == 0) {
      if (major.compareTo(one) > 0 && !incompatible) {
        return "version "
            + text
            + " has major version "
            + major
            + " but the module path has no /v"
            + major
            + " suffix";
      }
      if (major.compareTo(one) <= 0 && incompatible) {
        return "+incompatible is only for major version 2 or higher";
      }
      return null;
    }
    if (incompatible) {
      return "+incompatible is not allowed on a module path with a /v" + suffix + " suffix";
    }
    if (!major.equals(BigInteger.valueOf(suffix))) {
      return "version " + text + " does not match the module path's /v" + suffix + " suffix";
    }
    return null;
  }

  private static int comparePrerelease(String a, String b) {
    if (a == null || b == null) {
      return a == null ? (b == null ? 0 : 1) : -1;
    }
    String[] left = a.split("\\.");
    String[] right = b.split("\\.");
    for (int i = 0; i < Math.min(left.length, right.length); i++) {
      int c = compareIdentifier(left[i], right[i]);
      if (c != 0) {
        return c;
      }
    }
    return Integer.compare(left.length, right.length);
  }

  private static int compareIdentifier(String a, String b) {
    boolean numA = a.chars().allMatch(Character::isDigit);
    boolean numB = b.chars().allMatch(Character::isDigit);
    if (numA && numB) {
      return new BigInteger(a).compareTo(new BigInteger(b));
    }
    if (numA != numB) {
      return numA ? -1 : 1;
    }
    return a.compareTo(b);
  }
}
