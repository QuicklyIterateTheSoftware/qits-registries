package eu.wohlben.qits.artifacts.control;

/**
 * A Go module path, and the case encoding the GOPROXY protocol puts on the wire.
 *
 * <p>The proxy protocol escapes every upper-case letter as {@code !} plus its lower-case form, so
 * {@code github.com/BurntSushi/toml} travels as {@code github.com/!burnt!sushi/toml}. That keeps the
 * URL safe on case-insensitive file systems. Versions use the same encoding. Rows store the
 * <b>decoded</b> path, because that is the module's identity everywhere else (go.mod, the zip
 * prefix, go.sum).
 *
 * <p>{@link #check} is a port of the rules in {@code golang.org/x/mod/module.CheckPath} that matter
 * here: path elements, the first element (a host name), and the {@code /vN} major suffix.
 */
public final class GoModulePath {

  private GoModulePath() {}

  /** Escapes a decoded path or version for the wire. */
  public static String escape(String decoded) {
    StringBuilder out = new StringBuilder(decoded.length() + 4);
    for (int i = 0; i < decoded.length(); i++) {
      char c = decoded.charAt(i);
      if (c >= 'A' && c <= 'Z') {
        out.append('!').append((char) (c + ('a' - 'A')));
      } else {
        out.append(c);
      }
    }
    return out.toString();
  }

  /**
   * Decodes a wire form. Null when the form is not a valid escape: a bare upper-case letter, a
   * {@code !} not followed by a lower-case letter, or a {@code !} at the end.
   */
  public static String unescape(String escaped) {
    if (escaped == null) {
      return null;
    }
    StringBuilder out = new StringBuilder(escaped.length());
    for (int i = 0; i < escaped.length(); i++) {
      char c = escaped.charAt(i);
      if (c >= 'A' && c <= 'Z') {
        return null;
      }
      if (c == '!') {
        if (i + 1 >= escaped.length()) {
          return null;
        }
        char next = escaped.charAt(++i);
        if (next < 'a' || next > 'z') {
          return null;
        }
        out.append((char) (next - ('a' - 'A')));
      } else {
        out.append(c);
      }
    }
    return out.toString();
  }

  /**
   * Why {@code path} is not a valid module path, or null when it is.
   *
   * <p>A message rather than a boolean, so a refused publish can say what is wrong.
   */
  public static String check(String path) {
    if (path == null || path.isEmpty()) {
      return "empty module path";
    }
    if (path.length() > 1024) {
      return "module path longer than 1024 characters";
    }
    if (path.startsWith("/") || path.endsWith("/")) {
      return "leading or trailing slash";
    }
    String[] elements = path.split("/", -1);
    for (String element : elements) {
      String why = checkElement(element);
      if (why != null) {
        return why + " in element '" + element + "'";
      }
    }
    String first = elements[0];
    if (first.indexOf('.') < 0) {
      return "the first path element '" + first + "' has no dot; it must be a host name";
    }
    if (first.startsWith("-")) {
      return "the first path element '" + first + "' starts with a dash";
    }
    for (int i = 0; i < first.length(); i++) {
      char c = first.charAt(i);
      if (!(c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '.' || c == '-')) {
        return "the first path element '" + first + "' may hold only a-z, 0-9, '.' and '-'";
      }
    }
    if (majorSuffix(path) == -1) {
      return "invalid major version suffix (must be /v2 or higher, no leading zero)";
    }
    return null;
  }

  private static String checkElement(String element) {
    if (element.isEmpty()) {
      return "empty path element";
    }
    if (element.equals(".") || element.equals("..")) {
      return "dot path element";
    }
    if (element.startsWith(".") || element.endsWith(".")) {
      return "leading or trailing dot";
    }
    for (int i = 0; i < element.length(); i++) {
      char c = element.charAt(i);
      boolean ok =
          c >= 'a' && c <= 'z'
              || c >= 'A' && c <= 'Z'
              || c >= '0' && c <= '9'
              || c == '-'
              || c == '.'
              || c == '_'
              || c == '~';
      if (!ok) {
        return "invalid character '" + c + "'";
      }
    }
    return null;
  }

  /**
   * The major version a {@code /vN} suffix names: {@code 0} when there is no suffix, the number
   * {@code N} (2 or more) when there is one, and {@code -1} when the suffix is malformed ({@code
   * /v0}, {@code /v1}, {@code /v02}). {@code golang.org/x/mod/module.SplitPathVersion}.
   */
  public static int majorSuffix(String path) {
    int i = path.length();
    while (i > 0 && Character.isDigit(path.charAt(i - 1))) {
      i--;
    }
    if (i <= 1 || i == path.length() || path.charAt(i - 1) != 'v' || path.charAt(i - 2) != '/') {
      return 0;
    }
    String digits = path.substring(i);
    if (digits.startsWith("0") || digits.equals("1")) {
      return -1;
    }
    try {
      return Integer.parseInt(digits);
    } catch (NumberFormatException tooLong) {
      return -1;
    }
  }

  /**
   * Whether {@code path} lies under {@code prefix}: the prefix itself, or below it at an element
   * boundary. {@code qits.example.org} covers {@code qits.example.org/x} but not {@code
   * qits.example.org.evil/x}.
   */
  public static boolean isUnder(String path, String prefix) {
    if (prefix == null || prefix.isBlank()) {
      return false;
    }
    String trimmed = prefix.endsWith("/") ? prefix.substring(0, prefix.length() - 1) : prefix;
    return path.equals(trimmed) || path.startsWith(trimmed + "/");
  }
}
