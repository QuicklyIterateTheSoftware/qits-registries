package eu.wohlben.qits.artifacts.control;

import eu.wohlben.qits.artifacts.error.GoException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * The checks a hosted publish puts on a module zip and its {@code .mod}, after {@code
 * golang.org/x/mod/zip.CheckZip} and {@code modfile}'s module directive.
 *
 * <p>A zip is valid when every entry sits under {@code <module>@<version>/}, no name repeats (also
 * not when compared without case), no name climbs out with {@code ..}, and the uncompressed content
 * stays inside Go's own limits. It reads the local headers as a stream, so it needs no file on disk.
 */
public final class GoModuleZip {

  /** {@code modzip.MaxZipFile}: the uncompressed total Go accepts. */
  public static final long MAX_UNCOMPRESSED = 500L << 20;

  /** {@code modzip.MaxGoMod}: the largest go.mod Go accepts. */
  public static final int MAX_GO_MOD = 16 << 20;

  private GoModuleZip() {}

  /** What a valid zip told us: its go.mod, or null when it has none. */
  public record Checked(byte[] goMod) {}

  /**
   * Checks the zip and returns its go.mod.
   *
   * @throws GoException {@code 400} naming the first rule the zip breaks
   */
  public static Checked check(InputStream zip, String modulePath, String version) {
    String prefix = modulePath + "@" + version + "/";
    Set<String> seen = new HashSet<>();
    long total = 0;
    byte[] goMod = null;
    int entries = 0;
    try (ZipInputStream in = new ZipInputStream(zip, StandardCharsets.UTF_8)) {
      ZipEntry entry;
      while ((entry = in.getNextEntry()) != null) {
        entries++;
        String name = entry.getName();
        if (!name.startsWith(prefix)) {
          throw bad("entry '" + name + "' is not under " + prefix);
        }
        String rest = name.substring(prefix.length());
        if (rest.isEmpty() || rest.startsWith("/") || rest.contains("\\")) {
          throw bad("entry '" + name + "' has an invalid name");
        }
        for (String part : rest.split("/", -1)) {
          if (part.equals("..") || part.equals(".")) {
            throw bad("entry '" + name + "' has a '" + part + "' element");
          }
        }
        if (!seen.add(name.toLowerCase(Locale.ROOT))) {
          throw bad("entry '" + name + "' repeats (names are compared without case)");
        }
        boolean isGoMod = rest.equals("go.mod");
        long size = 0;
        byte[] buffer = new byte[8192];
        java.io.ByteArrayOutputStream captured =
            isGoMod ? new java.io.ByteArrayOutputStream() : null;
        int n;
        while ((n = in.read(buffer)) != -1) {
          size += n;
          total += n;
          if (total > MAX_UNCOMPRESSED) {
            throw bad("uncompressed content is larger than " + MAX_UNCOMPRESSED + " bytes");
          }
          if (captured != null) {
            if (size > MAX_GO_MOD) {
              throw bad("go.mod is larger than " + MAX_GO_MOD + " bytes");
            }
            captured.write(buffer, 0, n);
          }
        }
        if (captured != null) {
          goMod = captured.toByteArray();
        }
      }
    } catch (GoException e) {
      throw e;
    } catch (IOException | RuntimeException e) {
      throw bad("not a readable zip: " + e.getMessage());
    }
    if (entries == 0) {
      throw bad("the zip holds no files");
    }
    return new Checked(goMod);
  }

  /**
   * The path the {@code module} directive of a go.mod names, or null when there is none.
   *
   * <p>Reads {@code module path}, {@code module "path"} and the one-line block form; comments are
   * dropped. Enough to check a published {@code .mod} names its own module.
   */
  public static String moduleDirective(byte[] goMod) {
    String text = new String(goMod, StandardCharsets.UTF_8);
    boolean inBlock = false;
    for (String raw : text.split("\n")) {
      String line = raw;
      int comment = line.indexOf("//");
      if (comment >= 0) {
        line = line.substring(0, comment);
      }
      line = line.strip();
      if (line.isEmpty()) {
        continue;
      }
      if (inBlock) {
        if (line.equals(")")) {
          inBlock = false;
          continue;
        }
        return unquote(line);
      }
      if (line.equals("module (")) {
        inBlock = true;
        continue;
      }
      if (line.startsWith("module ") || line.startsWith("module\t")) {
        return unquote(line.substring("module".length()).strip());
      }
    }
    return null;
  }

  private static String unquote(String token) {
    if (token.length() >= 2
        && (token.startsWith("\"") && token.endsWith("\"")
            || token.startsWith("`") && token.endsWith("`"))) {
      return token.substring(1, token.length() - 1);
    }
    return token;
  }

  private static GoException bad(String why) {
    return new GoException(400, "invalid module zip: " + why);
  }
}
