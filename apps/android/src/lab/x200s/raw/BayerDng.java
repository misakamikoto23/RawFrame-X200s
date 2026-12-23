package lab.x200s.raw;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.util.HashMap;
import java.util.Map;

/** The uncompressed, single-plane CFA layout emitted by PortableRaw's DngCreator.
 * Not a general TIFF decoder: never treat a preview, linear RGB or tiled file as Bayer. */
final class BayerDng {
    private final Map<Integer, Integer> entries = new HashMap<>();
    private final ByteBuffer header;
    private final int offset;
    private final int length;
    private final int directoryEnd;

    BayerDng(FileChannel file, int width, int height, int cfa) throws IOException {
        long bytes = 2L * width * height;
        long headerBytes = file.size() - bytes;
        if (width < 1 || height < 1 || ((width | height) & 1) != 0 || bytes <= 0 || bytes > Integer.MAX_VALUE ||
                headerBytes < 8 || headerBytes > (8L << 20)) throw invalid();
        length = (int)bytes;
        header = ByteBuffer.allocate((int) headerBytes).order(ByteOrder.LITTLE_ENDIAN);
        file.position(0);
        while (header.hasRemaining()) if (file.read(header) <= 0) throw invalid();
        if (header.getInt(0) != 0x002a4949) throw invalid();
        int ifd = header.getInt(4);
        if (ifd < 8 || ifd > header.capacity() - 2) throw invalid();
        int count = header.getShort(ifd) & 65535;
        directoryEnd = ifd + 6 + count * 12;
        if (count > 1024 || directoryEnd > header.capacity() || header.getInt(directoryEnd - 4) != 0)
            throw invalid();
        for (int i = 0; i < count; i++) {
            int entry = ifd + 2 + 12 * i;
            int tag = header.getShort(entry) & 65535;
            if (entries.put(tag, entry) != null) throw invalid();
        }
        if (integer(256) != width || integer(257) != height || integer(258) != 16 ||
                integer(259) != 1 || integer(262) != 32803 || integer(277) != 1 ||
                integer(284) != 1 || header.get(position(50706, 1, 4, 1)) != 1 ||
                header.getInt(position(33421, 3, 2, 2)) != 0x00020002 || cfa < 0 || cfa > 3 ||
                entries.containsKey(339) && integer(339) != 1 ||
                entries.containsKey(254) && integer(254) != 0) throw invalid();
        int pattern = position(33422, 1, 4, 1);
        for (int i = 0; i < 4; i++) {
            int expected = i == cfa ? 0 : i == (cfa ^ 3) ? 2 : 1;
            if (header.get(pattern + i) != expected) throw invalid();
        }
        int rows = integer(278);
        if (rows <= 0) throw invalid();
        int strips = 1 + (height - 1) / rows;
        int offsets = position(273, 4, strips, 4);
        int lengths = position(279, 4, strips, 4);
        offset = header.getInt(offsets);
        if (offset != headerBytes || (offset & 1) != 0) throw invalid();
        for (int i = 0; i < strips; i++) {
            int y = rows * i;
            if (header.getInt(offsets + 4 * i) != offset + 2L * width * y ||
                    header.getInt(lengths + 4 * i) != 2L * width * Math.min(rows, height - y))
                throw invalid();
        }
    }

    ByteBuffer samples(FileChannel file) throws IOException {
        if (file.size() != offset + (long)length) throw invalid();
        return file.map(FileChannel.MapMode.READ_ONLY, offset, length)
                .order(ByteOrder.LITTLE_ENDIAN);
    }

    private static IOException invalid() {
        return new IOException("DNG 非预期的未压缩 Bayer 原片，或帧数据已截断");
    }

    private int position(int tag, int type, int count, int size) throws IOException {
        Integer entry = entries.get(tag);
        if (entry == null || header.getShort(entry + 2) != type || header.getInt(entry + 4) != count)
            throw invalid();
        long bytes = (long) count * size;
        int at = bytes <= 4 ? entry + 8 : header.getInt(entry + 8);
        if (at < 8 || at > header.capacity() - bytes || bytes > 4 && at < directoryEnd) throw invalid();
        return at;
    }

    int integer(int tag) throws IOException {
        Integer entry = entries.get(tag);
        if (entry != null && header.getShort(entry + 2) == 3)
            return header.getShort(position(tag, 3, 1, 2)) & 65535;
        return header.getInt(position(tag, 4, 1, 4));
    }

    /** Only used for old groups without persisted Camera2 calibration. */
    float[] rationals(int tag, int count, boolean signed) throws IOException {
        int at = position(tag, signed ? 10 : 5, count, 8);
        float[] values = new float[count];
        for (int i = 0; i < count; i++) {
            int n = header.getInt(at + 8 * i);
            int d = header.getInt(at + 8 * i + 4);
            if (d == 0) throw invalid();
            values[i] = signed ? (float)n / d : (float)(n & 0xffffffffL) / (d & 0xffffffffL);
        }
        return values;
    }
}
