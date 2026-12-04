package eu.wohlben.qits.artifacts.control;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.zip.CRC32;

/**
 * Writes STORED zips field by field, so a test can set any zip64 value — including the ones no zip
 * writer would produce, which is the point.
 */
final class RawZip {

  private RawZip() {}

  /**
   * One entry. A non-null zip64 value replaces that central field with {@code 0xFFFFFFFF} and puts
   * the value into the entry's zip64 extra field instead.
   */
  record Entry(String name, byte[] data, Long zip64Size, Long zip64Compressed, Long zip64Offset) {
    static Entry of(String name, String data) {
      return new Entry(name, data.getBytes(StandardCharsets.UTF_8), null, null, null);
    }
  }

  /**
   * The end of the zip. With {@code zip64}, a zip64 end record and locator are written and the
   * classic record carries the escape values; each non-null override replaces the true value.
   */
  record Tail(boolean zip64, Long count, Long cdSize, Long cdOffset, Long recordAt) {
    static final Tail CLASSIC = new Tail(false, null, null, null, null);
    static final Tail ZIP64 = new Tail(true, null, null, null, null);
  }

  static byte[] build(List<Entry> entries, Tail tail) {
    Out out = new Out();
    long[] offsets = new long[entries.size()];
    for (int i = 0; i < entries.size(); i++) {
      Entry e = entries.get(i);
      offsets[i] = out.size();
      boolean zip64Sizes = e.zip64Size() != null || e.zip64Compressed() != null;
      byte[] name = e.name().getBytes(StandardCharsets.UTF_8);
      out.i32(0x04034b50).i16(45).i16(0x800).i16(0).i16(0).i16(0x21).i32((int) crc(e.data()));
      out.i32(zip64Sizes ? -1 : e.data().length).i32(zip64Sizes ? -1 : e.data().length);
      out.i16(name.length).i16(0).bytes(name).bytes(e.data());
    }
    long cdStart = out.size();
    for (int i = 0; i < entries.size(); i++) {
      Entry e = entries.get(i);
      byte[] name = e.name().getBytes(StandardCharsets.UTF_8);
      Out extra = new Out();
      if (e.zip64Size() != null || e.zip64Compressed() != null || e.zip64Offset() != null) {
        Out values = new Out();
        if (e.zip64Size() != null) values.i64(e.zip64Size());
        if (e.zip64Compressed() != null) values.i64(e.zip64Compressed());
        if (e.zip64Offset() != null) values.i64(e.zip64Offset());
        extra.i16(0x0001).i16(values.size()).bytes(values.toByteArray());
      }
      out.i32(0x02014b50).i16(45).i16(45).i16(0x800).i16(0).i16(0).i16(0x21);
      out.i32((int) crc(e.data()));
      out.i32(e.zip64Compressed() != null ? -1 : e.data().length);
      out.i32(e.zip64Size() != null ? -1 : e.data().length);
      out.i16(name.length).i16(extra.size()).i16(0).i16(0).i16(0).i32(0);
      out.i32(e.zip64Offset() != null ? -1 : (int) offsets[i]);
      out.bytes(name).bytes(extra.toByteArray());
    }
    long cdSize = out.size() - cdStart;
    long count = or(tail.count(), entries.size());
    long size = or(tail.cdSize(), cdSize);
    long offset = or(tail.cdOffset(), cdStart);
    if (tail.zip64()) {
      long recordAt = out.size();
      out.i32(0x06064b50).i64(44).i16(45).i16(45).i32(0).i32(0).i64(count).i64(count);
      out.i64(size).i64(offset);
      out.i32(0x07064b50).i32(0).i64(or(tail.recordAt(), recordAt)).i32(1);
      out.i32(0x06054b50).i16(0).i16(0).i16(0xFFFF).i16(0xFFFF).i32(-1).i32(-1).i16(0);
    } else {
      out.i32(0x06054b50).i16(0).i16(0).i16((int) count).i16((int) count);
      out.i32((int) size).i32((int) offset).i16(0);
    }
    return out.toByteArray();
  }

  private static long or(Long override, long value) {
    return override == null ? value : override;
  }

  private static long crc(byte[] data) {
    CRC32 crc = new CRC32();
    crc.update(data);
    return crc.getValue();
  }

  /** Little-endian writes. */
  private static final class Out extends ByteArrayOutputStream {
    Out i16(int v) {
      write(v & 0xFF);
      write((v >> 8) & 0xFF);
      return this;
    }

    Out i32(int v) {
      write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array(), 0, 4);
      return this;
    }

    Out i64(long v) {
      write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array(), 0, 8);
      return this;
    }

    Out bytes(byte[] b) {
      write(b, 0, b.length);
      return this;
    }
  }
}
