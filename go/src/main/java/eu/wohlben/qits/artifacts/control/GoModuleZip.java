package eu.wohlben.qits.artifacts.control;

import eu.wohlben.qits.artifacts.error.GoException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.CRC32;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

/**
 * The checks a hosted publish puts on a module zip, after {@code golang.org/x/mod/zip.CheckZip}.
 *
 * <p><b>Read from the central directory, as Go reads it.</b> The go command opens a module zip with
 * {@code archive/zip}, which trusts the central directory and nothing else. Checking the local
 * headers as a stream would check a different list of files than the one the go command extracts.
 * So this reads the central directory over a {@link SeekableByteChannel} (the blob store's random
 * access, no file on disk), and then requires every local header to agree with it.
 *
 * <p>A zip is refused when:
 *
 * <ul>
 *   <li>it has no readable central directory, or the zip itself is larger than {@link
 *       Limits#maxZipFile};
 *   <li>an entry is not under {@code <module>@<version>/}, its name is not clean ({@code ..},
 *       {@code .}, an empty element, an absolute or trailing-slash form), or breaks {@code
 *       module.CheckFilePath} (allowed characters, Windows reserved names, 8.3 short-name tails);
 *   <li>two entries collide when compared without case, or a path is both a file and a directory;
 *   <li>a go.mod sits anywhere but the module root, or the root one is not spelled {@code go.mod};
 *   <li>the declared uncompressed total passes {@link Limits#maxZipFile}, the root go.mod passes
 *       {@link Limits#maxGoMod}, or the root LICENSE passes {@link Limits#maxLicense};
 *   <li>a local header disagrees with its central entry (signature, name, method, and the CRC and
 *       sizes when no data descriptor follows), entries overlap, or an entry's data does not
 *       decompress to exactly its declared size and CRC — the defence against a zip that lies about
 *       its sizes.
 * </ul>
 */
public final class GoModuleZip {

  /** {@code modzip.MaxZipFile}: the zip itself, and its uncompressed total. */
  public static final long MAX_ZIP_FILE = 500L << 20;

  /** {@code modzip.MaxGoMod}. */
  public static final long MAX_GO_MOD = 16L << 20;

  /** {@code modzip.MaxLICENSE}. */
  public static final long MAX_LICENSE = 16L << 20;

  private static final int LOCAL_SIG = 0x04034b50;
  private static final int CENTRAL_SIG = 0x02014b50;
  private static final int EOCD_SIG = 0x06054b50;
  private static final int EOCD64_SIG = 0x06064b50;
  private static final int EOCD64_LOCATOR_SIG = 0x07064b50;
  private static final long MASK32 = 0xFFFFFFFFL;

  /** Windows device names Go refuses as the short name of a path element. */
  private static final Set<String> RESERVED =
      Set.of(
          "con", "prn", "aux", "nul", "com1", "com2", "com3", "com4", "com5", "com6", "com7",
          "com8", "com9", "lpt1", "lpt2", "lpt3", "lpt4", "lpt5", "lpt6", "lpt7", "lpt8", "lpt9");

  private GoModuleZip() {}

  /** Go's three size limits. Tests pass small ones; production uses {@link #GO}. */
  public record Limits(
      long maxZipFile, long maxGoMod, long maxLicense, long maxCentralDirectory) {}

  /**
   * The largest central directory this reads into memory: 64 MiB.
   *
   * <p>Go bounds a module zip's size, not its entry count, so this is a number of our own. A
   * central entry is 46 bytes plus its name, and every name here starts with the {@code
   * <module>@<version>/} prefix, so 64 MiB holds well over half a million entries — far past any
   * real module (the largest on proxy.golang.org hold tens of thousands of files) — while one
   * publish can never make this allocate more than that.
   */
  public static final long MAX_CENTRAL_DIRECTORY = 64L << 20;

  public static final Limits GO =
      new Limits(MAX_ZIP_FILE, MAX_GO_MOD, MAX_LICENSE, MAX_CENTRAL_DIRECTORY);

  /** What a valid zip told us: its root go.mod, or null when it has none. */
  public record Checked(byte[] goMod) {}

  /** One central directory entry. */
  private record Entry(
      String name, int flags, int method, long crc, long compressedSize, long size,
      long localOffset) {}

  /**
   * Checks the zip against Go's limits and returns its go.mod.
   *
   * @throws GoException {@code 400} naming the first rule the zip breaks
   */
  public static Checked check(SeekableByteChannel zip, String modulePath, String version) {
    return check(zip, modulePath, version, GO);
  }

  /** {@link #check} with explicit limits. */
  public static Checked check(
      SeekableByteChannel zip, String modulePath, String version, Limits limits) {
    try {
      long zipSize = zip.size();
      if (zipSize > limits.maxZipFile()) {
        throw bad("the zip is larger than " + limits.maxZipFile() + " bytes");
      }
      List<Entry> entries = centralDirectory(zip, limits.maxCentralDirectory());
      String prefix = modulePath + "@" + version + "/";
      checkNames(entries, prefix, limits);
      checkLocalHeaders(zip, entries);

      byte[] goMod = null;
      for (Entry entry : entries) {
        if (entry.name().endsWith("/")) {
          continue;
        }
        boolean isGoMod = entry.name().equals(prefix + "go.mod");
        byte[] content = readEntry(zip, entry, isGoMod);
        if (isGoMod) {
          goMod = content;
        }
      }
      return new Checked(goMod);
    } catch (GoException e) {
      throw e;
    } catch (IOException | RuntimeException e) {
      throw bad("not a readable zip: " + e.getMessage());
    }
  }

  // --- names ------------------------------------------------------------------------------------

  private static void checkNames(List<Entry> entries, String prefix, Limits limits) {
    if (entries.isEmpty()) {
      throw bad("the zip holds no files");
    }
    // folded path → true when it is a directory
    Map<String, Boolean> seen = new HashMap<>();
    long total = 0;
    for (Entry entry : entries) {
      String full = entry.name();
      if (!full.startsWith(prefix)) {
        throw bad("entry '" + full + "' is not under " + prefix);
      }
      String name = full.substring(prefix.length());
      if (name.isEmpty()) {
        continue;
      }
      boolean isDir = name.endsWith("/");
      if (isDir) {
        name = name.substring(0, name.length() - 1);
      }
      String why = checkFilePath(name);
      if (why != null) {
        throw bad("entry '" + full + "': " + why);
      }
      collide(seen, name, isDir, full);
      if (isDir) {
        continue;
      }
      String base = name.substring(name.lastIndexOf('/') + 1);
      if (base.equalsIgnoreCase("go.mod")) {
        if (!base.equals(name)) {
          throw bad("entry '" + full + "': go.mod file not in module root directory");
        }
        if (!name.equals("go.mod")) {
          throw bad("entry '" + full + "': go.mod file must be spelled go.mod");
        }
      }
      long size = entry.size();
      if (size < 0 || limits.maxZipFile() - total < size) {
        throw bad(
            "total uncompressed size of module contents is larger than "
                + limits.maxZipFile()
                + " bytes");
      }
      total += size;
      if (name.equals("go.mod") && size > limits.maxGoMod()) {
        throw bad("go.mod is larger than " + limits.maxGoMod() + " bytes");
      }
      if (name.equals("LICENSE") && size > limits.maxLicense()) {
        throw bad("LICENSE is larger than " + limits.maxLicense() + " bytes");
      }
    }
  }

  /** Go's collisionChecker: case-folded, and a path may not be both a file and a directory. */
  private static void collide(Map<String, Boolean> seen, String name, boolean isDir, String full) {
    String folded = name.toLowerCase(Locale.ROOT);
    Boolean previous = seen.get(folded);
    if (previous != null && (!previous || !isDir)) {
      throw bad("entry '" + full + "' collides with another entry (names are compared without case)");
    }
    seen.put(folded, isDir);
    for (int slash = folded.lastIndexOf('/'); slash > 0; slash = folded.lastIndexOf('/', slash - 1)) {
      String parent = folded.substring(0, slash);
      Boolean parentSeen = seen.get(parent);
      if (parentSeen != null && !parentSeen) {
        throw bad("entry '" + full + "' sits under a path that is a file");
      }
      seen.put(parent, true);
    }
  }

  /** {@code module.CheckFilePath} and {@code path.Clean(name) == name}, as a reason or null. */
  static String checkFilePath(String name) {
    if (name.isEmpty()) {
      return "empty path";
    }
    if (name.startsWith("/")) {
      return "absolute path";
    }
    if (name.endsWith("/")) {
      return "trailing slash";
    }
    for (String element : name.split("/", -1)) {
      if (element.isEmpty()) {
        return "empty path element (path is not clean)";
      }
      if (element.chars().allMatch(c -> c == '.')) {
        return "'" + element + "' path element (path is not clean)";
      }
      if (element.endsWith(".")) {
        return "trailing dot in path element '" + element + "'";
      }
      for (int i = 0; i < element.length(); ) {
        int c = element.codePointAt(i);
        i += Character.charCount(c);
        if (!fileNameOk(c)) {
          return "invalid character " + String.format("U+%04X", c) + " in '" + element + "'";
        }
      }
      String shortName = element.contains(".") ? element.substring(0, element.indexOf('.')) : element;
      if (RESERVED.contains(shortName.toLowerCase(Locale.ROOT))) {
        return "'" + element + "' is a reserved file name on Windows";
      }
      int tilde = shortName.lastIndexOf('~');
      if (tilde >= 0 && tilde < shortName.length() - 1
          && shortName.substring(tilde + 1).chars().allMatch(c -> c >= '0' && c <= '9')) {
        return "'" + element + "' looks like a Windows short name";
      }
    }
    return null;
  }

  /** {@code module.fileNameOK}. */
  private static boolean fileNameOk(int c) {
    if (c < 0x80) {
      return c >= 'a' && c <= 'z'
          || c >= 'A' && c <= 'Z'
          || c >= '0' && c <= '9'
          || "!#$%&()+,-.=@[]^_{}~ ".indexOf(c) >= 0;
    }
    return Character.isLetter(c);
  }

  // --- the central directory --------------------------------------------------------------------

  /**
   * Reads the central directory.
   *
   * <p><b>Every bound on a value taken from the zip is written as a subtraction</b> ({@code
   * offset <= end && size <= end - offset}), never as a sum: zip64 fields are 64-bit, and {@code
   * offset + size} can overflow to a negative number that passes a {@code > end} check. And nothing
   * is allocated from a declared size until that size is checked against what the blob holds.
   */
  private static List<Entry> centralDirectory(SeekableByteChannel zip, long maxCentralDirectory)
      throws IOException {
    long size = zip.size();
    if (size < 22) {
      throw bad("no end of central directory record");
    }
    int tail = (int) Math.min(size, 22 + 0xFFFF);
    ByteBuffer end = read(zip, size - tail, tail);
    int eocd = -1;
    for (int i = tail - 22; i >= 0; i--) {
      if (end.getInt(i) == EOCD_SIG && i + 22 + Short.toUnsignedInt(end.getShort(i + 20)) == tail) {
        eocd = i;
        break;
      }
    }
    if (eocd < 0) {
      throw bad("no end of central directory record");
    }
    long count = Short.toUnsignedInt(end.getShort(eocd + 10));
    long cdSize = Integer.toUnsignedLong(end.getInt(eocd + 12));
    long cdOffset = Integer.toUnsignedLong(end.getInt(eocd + 16));
    long eocdPosition = size - tail + eocd;

    if (count == 0xFFFF || cdSize == MASK32 || cdOffset == MASK32) {
      // zip64: the locator sits right before the end record and points at the zip64 record.
      if (eocdPosition < 20) {
        throw bad("a zip64 zip with no zip64 locator");
      }
      ByteBuffer locator = read(zip, eocdPosition - 20, 20);
      if (locator.getInt(0) != EOCD64_LOCATOR_SIG) {
        throw bad("a zip64 zip with no zip64 locator");
      }
      long recordAt = locator.getLong(8);
      if (recordAt < 0 || recordAt > eocdPosition - 56) {
        throw bad("the zip64 end record lies outside the zip");
      }
      ByteBuffer record = read(zip, recordAt, 56);
      if (record.getInt(0) != EOCD64_SIG) {
        throw bad("no zip64 end of central directory record");
      }
      count = record.getLong(32);
      cdSize = record.getLong(40);
      cdOffset = record.getLong(48);
      eocdPosition = recordAt;
    }
    if (cdOffset < 0 || cdSize < 0 || cdOffset > eocdPosition || cdSize > eocdPosition - cdOffset) {
      throw bad("the central directory lies outside the zip");
    }
    if (cdSize > maxCentralDirectory) {
      throw bad("the central directory is larger than " + maxCentralDirectory + " bytes");
    }
    if (count < 0 || count > cdSize / 46) {
      throw bad("the central directory claims more entries than it can hold");
    }

    ByteBuffer cd = read(zip, cdOffset, (int) cdSize);
    List<Entry> entries = new ArrayList<>();
    int at = 0;
    for (long n = 0; n < count; n++) {
      if (at + 46 > cd.limit() || cd.getInt(at) != CENTRAL_SIG) {
        throw bad("central directory entry " + n + " is malformed");
      }
      int flags = Short.toUnsignedInt(cd.getShort(at + 8));
      int method = Short.toUnsignedInt(cd.getShort(at + 10));
      long crc = Integer.toUnsignedLong(cd.getInt(at + 16));
      long compressed = Integer.toUnsignedLong(cd.getInt(at + 20));
      long uncompressed = Integer.toUnsignedLong(cd.getInt(at + 24));
      int nameLength = Short.toUnsignedInt(cd.getShort(at + 28));
      int extraLength = Short.toUnsignedInt(cd.getShort(at + 30));
      int commentLength = Short.toUnsignedInt(cd.getShort(at + 32));
      long localOffset = Integer.toUnsignedLong(cd.getInt(at + 42));
      int next = at + 46 + nameLength + extraLength + commentLength;
      if (next > cd.limit()) {
        throw bad("central directory entry " + n + " runs past the directory");
      }
      String name = utf8(cd, at + 46, nameLength);
      if (uncompressed == MASK32 || compressed == MASK32 || localOffset == MASK32) {
        long[] zip64 = zip64Extra(cd, at + 46 + nameLength, extraLength,
            uncompressed == MASK32, compressed == MASK32, localOffset == MASK32, name);
        uncompressed = zip64[0] >= 0 ? zip64[0] : uncompressed;
        compressed = zip64[1] >= 0 ? zip64[1] : compressed;
        localOffset = zip64[2] >= 0 ? zip64[2] : localOffset;
      }
      if (uncompressed < 0 || compressed < 0 || localOffset < 0) {
        throw bad("entry '" + name + "' declares a negative size or offset");
      }
      entries.add(new Entry(name, flags, method, crc, compressed, uncompressed, localOffset));
      at = next;
    }
    if (at != cd.limit()) {
      throw bad("the central directory holds more than its entry count says");
    }
    return entries;
  }

  /** The zip64 extra field's values, in the order the spec writes them; -1 where absent. */
  private static long[] zip64Extra(
      ByteBuffer cd, int start, int length, boolean size, boolean compressed, boolean offset,
      String name) {
    int at = start;
    while (at + 4 <= start + length) {
      int id = Short.toUnsignedInt(cd.getShort(at));
      int dataLength = Short.toUnsignedInt(cd.getShort(at + 2));
      if (dataLength > start + length - (at + 4)) {
        throw bad("entry '" + name + "' has an extra field that runs past its end");
      }
      if (id == 0x0001) {
        long[] values = {-1, -1, -1};
        int field = at + 4;
        boolean[] present = {size, compressed, offset};
        for (int i = 0; i < 3; i++) {
          if (present[i]) {
            if (field + 8 > at + 4 + dataLength) {
              throw bad("entry '" + name + "' has a short zip64 field");
            }
            values[i] = cd.getLong(field);
            field += 8;
          }
        }
        return values;
      }
      at += 4 + dataLength;
    }
    throw bad("entry '" + name + "' needs a zip64 field and has none");
  }

  // --- local headers and data -------------------------------------------------------------------

  /** Every local header agrees with its central entry, and no entry's data overlaps the next. */
  private static void checkLocalHeaders(SeekableByteChannel zip, List<Entry> entries)
      throws IOException {
    List<long[]> ranges = new ArrayList<>(entries.size());
    for (Entry entry : entries) {
      long dataStart = localDataOffset(zip, entry);
      ranges.add(new long[] {entry.localOffset(), dataStart + entry.compressedSize()});
    }
    ranges.sort(Comparator.comparingLong(r -> r[0]));
    for (int i = 1; i < ranges.size(); i++) {
      if (ranges.get(i)[0] < ranges.get(i - 1)[1]) {
        throw bad("two entries' data overlap");
      }
    }
  }

  /** Reads and checks one local header; returns where its data starts. */
  private static long localDataOffset(SeekableByteChannel zip, Entry entry) throws IOException {
    long size = zip.size();
    if (entry.localOffset() < 0 || size < 30 || entry.localOffset() > size - 30) {
      throw bad("entry '" + entry.name() + "' has a local header outside the zip");
    }
    ByteBuffer header = read(zip, entry.localOffset(), 30);
    if (header.getInt(0) != LOCAL_SIG) {
      throw bad("entry '" + entry.name() + "' has no local header where the directory says");
    }
    int flags = Short.toUnsignedInt(header.getShort(6));
    int method = Short.toUnsignedInt(header.getShort(8));
    long crc = Integer.toUnsignedLong(header.getInt(14));
    long compressed = Integer.toUnsignedLong(header.getInt(18));
    long uncompressed = Integer.toUnsignedLong(header.getInt(22));
    int nameLength = Short.toUnsignedInt(header.getShort(26));
    int extraLength = Short.toUnsignedInt(header.getShort(28));
    long nameAt = entry.localOffset() + 30; // cannot overflow: localOffset <= size - 30
    if (nameLength + (long) extraLength > size - nameAt) {
      throw bad("entry '" + entry.name() + "' has a local header that runs past the zip");
    }
    byte[] localName = new byte[nameLength];
    read(zip, nameAt, nameLength).get(localName);
    if (!Arrays.equals(localName, entry.name().getBytes(StandardCharsets.UTF_8))) {
      throw bad("entry '" + entry.name() + "' has a different name in its local header");
    }
    if (method != entry.method()) {
      throw bad("entry '" + entry.name() + "' has a different method in its local header");
    }
    boolean descriptor = (flags & 0x8) != 0 || (entry.flags() & 0x8) != 0;
    if (!descriptor) {
      boolean zip64 = compressed == MASK32 || uncompressed == MASK32;
      if (crc != entry.crc()
          || !zip64 && (compressed != entry.compressedSize() || uncompressed != entry.size())) {
        throw bad("entry '" + entry.name() + "' has different sizes or CRC in its local header");
      }
    }
    long dataStart = nameAt + nameLength + extraLength; // <= size, checked above
    if (entry.compressedSize() < 0 || entry.compressedSize() > size - dataStart) {
      throw bad("entry '" + entry.name() + "' has data past the end of the zip");
    }
    return dataStart;
  }

  /**
   * Decompresses one entry and requires exactly its declared size and CRC. Reads at most one byte
   * past the declared size, so a zip that lies about a size cannot make this inflate more.
   *
   * @return the content when {@code keep}, else null
   */
  private static byte[] readEntry(SeekableByteChannel zip, Entry entry, boolean keep)
      throws IOException {
    if (entry.method() != 0 && entry.method() != 8) {
      throw bad("entry '" + entry.name() + "' uses compression method " + entry.method()
          + "; only stored and deflate are allowed");
    }
    long dataStart = localDataOffset(zip, entry);
    InputStream raw = new RangeStream(zip, dataStart, entry.compressedSize());
    Inflater inflater = entry.method() == 8 ? new Inflater(true) : null;
    try (InputStream in = inflater == null ? raw : new InflaterInputStream(raw, inflater, 65536)) {
      CRC32 crc = new CRC32();
      java.io.ByteArrayOutputStream kept =
          keep ? new java.io.ByteArrayOutputStream((int) Math.min(entry.size(), 1 << 16)) : null;
      byte[] buffer = new byte[65536];
      long total = 0;
      int n;
      // At most one byte past the declared size. Written so that no sum can overflow: total never
      // passes entry.size(), which is checked non-negative at parse.
      while ((n = in.read(buffer, 0, (int) Math.min(buffer.length - 1, entry.size() - total) + 1))
          > 0) {
        total += n;
        if (total > entry.size()) {
          throw bad("entry '" + entry.name() + "' holds more than its declared size");
        }
        crc.update(buffer, 0, n);
        if (kept != null) {
          kept.write(buffer, 0, n);
        }
      }
      if (total != entry.size() || crc.getValue() != entry.crc()) {
        throw bad("entry '" + entry.name() + "' does not match its declared size and CRC");
      }
      return kept == null ? null : kept.toByteArray();
    } catch (java.util.zip.ZipException corrupt) {
      throw bad("entry '" + entry.name() + "' is corrupt: " + corrupt.getMessage());
    } finally {
      if (inflater != null) {
        inflater.end();
      }
    }
  }

  private static ByteBuffer read(SeekableByteChannel zip, long position, int length)
      throws IOException {
    // The one place this class allocates for zip bytes: never more than the blob still holds.
    long size = zip.size();
    if (position < 0 || length < 0 || position > size || length > size - position) {
      throw bad("a read past the end of the zip");
    }
    ByteBuffer buffer = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN);
    zip.position(position);
    while (buffer.hasRemaining()) {
      if (zip.read(buffer) < 0) {
        throw bad("the zip ends early");
      }
    }
    return buffer.flip();
  }

  private static String utf8(ByteBuffer buffer, int start, int length) {
    byte[] bytes = new byte[length];
    buffer.get(start, bytes);
    try {
      return StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(bytes))
          .toString();
    } catch (CharacterCodingException e) {
      throw bad("an entry name is not valid UTF-8");
    }
  }

  /** A bounded window of the channel, as a stream. */
  private static final class RangeStream extends InputStream {
    private final SeekableByteChannel channel;
    private long position;
    private long remaining;

    RangeStream(SeekableByteChannel channel, long start, long length) {
      this.channel = channel;
      this.position = start;
      this.remaining = length;
    }

    @Override
    public int read() throws IOException {
      byte[] one = new byte[1];
      return read(one, 0, 1) < 0 ? -1 : one[0] & 0xFF;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      if (remaining <= 0) {
        return -1;
      }
      int want = (int) Math.min(len, remaining);
      channel.position(position);
      int n = channel.read(ByteBuffer.wrap(b, off, want));
      if (n < 0) {
        throw new IOException("the zip ends early");
      }
      position += n;
      remaining -= n;
      return n;
    }
  }

  // --- go.mod -----------------------------------------------------------------------------------

  /**
   * The path the {@code module} directive of a go.mod names, or null when there is none. Reads
   * {@code module path}, {@code module "path"} and the one-line block form; comments are dropped.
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
