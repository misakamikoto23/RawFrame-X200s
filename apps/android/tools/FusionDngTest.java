package lab.x200s.raw;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;

/** Small in-memory Camera2 strip fixtures and an actual ShiftDng output. No SDK or photos. */
public final class FusionDngTest {
    private static final int HEADER = 256;
    private static final int WIDTH = 8, HEIGHT = 6;
    private static final int OFFSETS = 208, LENGTHS = 220;

    private static void tag(ByteBuffer buffer, int id, int type, int count, int value) {
        buffer.putShort((short)id).putShort((short)type).putInt(count).putInt(value);
    }

    private static ByteBuffer input(int cfa) {
        ByteBuffer b = ByteBuffer.allocate(HEADER + WIDTH * HEIGHT * 2).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(0x002a4949).putInt(8).putShort((short)14);
        tag(b, 254, 4, 1, 0);
        tag(b, 256, 4, 1, WIDTH);
        tag(b, 257, 4, 1, HEIGHT);
        tag(b, 258, 3, 1, 16);
        tag(b, 259, 3, 1, 1);
        tag(b, 262, 3, 1, 32803);
        tag(b, 273, 4, 3, OFFSETS);
        tag(b, 277, 3, 1, 1);
        tag(b, 278, 4, 1, 2);
        tag(b, 279, 4, 3, LENGTHS);
        tag(b, 284, 3, 1, 1);
        tag(b, 33421, 3, 2, 0x00020002);
        int pattern = 0;
        for (int i = 0; i < 4; i++) {
            int site = i == cfa ? 0 : i == (cfa ^ 3) ? 2 : 1;
            pattern |= site << (8 * i);
        }
        tag(b, 33422, 1, 4, pattern);
        tag(b, 50706, 1, 4, 0x401);
        b.putInt(0);
        for (int i = 0; i < 3; i++) {
            b.putInt(OFFSETS + 4 * i, HEADER + 4 * i * WIDTH);
            b.putInt(LENGTHS + 4 * i, WIDTH * 4);
        }
        for (int i = 0; i < WIDTH * HEIGHT; i++) b.putShort(HEADER + 2 * i, (short)(i * 257));
        return b;
    }

    private static void require(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }

    private static void reject(Path file, byte[] data, String reason) throws IOException {
        Files.write(file, data);
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
            new BayerDng(ch, WIDTH, HEIGHT, 0);
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("Accepted invalid Bayer input: " + reason);
    }

    private static void bayer(Path dir) throws IOException {
        for (int cfa = 0; cfa < 4; cfa++) {
            Path file = Files.write(dir.resolve("source" + cfa), input(cfa).array());
            try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
                ByteBuffer data = new BayerDng(ch, WIDTH, HEIGHT, cfa).samples(ch);
                require(data.isReadOnly() && data.isDirect(), "Read-only mapped input");
                require(data.remaining() == 2 * WIDTH * HEIGHT, "Exact pixel extent");
                for (int i = 0; i < WIDTH * HEIGHT; i++)
                    require((data.getShort() & 65535) == 257 * i, "Strip order and byte order");
            }
        }
        Path bad = dir.resolve("bad");
        byte[] bytes = input(0).array();
        reject(bad, Arrays.copyOf(bytes, bytes.length - 1), "truncated");
        reject(bad, Arrays.copyOf(bytes, bytes.length + 2), "trailing data");
        reject(bad, input(3).array(), "CFA mismatch");
        reject(bad, input(0).putInt(4, Integer.MAX_VALUE).array(), "IFD overflow");
        reject(bad, input(0).putInt(10 + 12 * 5 + 8, 34892).array(), "linear RGB");
        reject(bad, input(0).putInt(10 + 12 * 4 + 8, 7).array(), "compressed");
        reject(bad, input(0).putInt(10 + 12 * 6 + 8, 8).array(), "array aliases directory");
        reject(bad, input(0).putInt(10 + 12 * 9 + 8, HEADER - 4).array(), "array out of bounds");
        reject(bad, input(0).putInt(10 + 12 * 14, 8).array(), "chained IFD");
        reject(bad, input(0).putInt(OFFSETS + 4, HEADER).array(), "duplicate strip");
        reject(bad, input(0).putInt(LENGTHS + 8, 1).array(), "short last strip");
        reject(bad, input(0).putInt(10 + 12 * 8 + 8, 0).array(), "zero rows");
    }

    private static void recovery(Path dir) throws IOException {
        String name = "PORT_20261223_120000_001_Linear.dng";
        Path path = dir.resolve(name);
        try (ShiftDng dng = new ShiftDng(dir.toFile(), name, 64, 48, 6, "", 16, false,
                1000, 8_000_000, 100, "Synthetic", "Fixture", 3)) {
            dng.write(0, 48, ByteBuffer.allocateDirect(64 * 48 * 6));
            dng.finish();
        }
        require(HistoryDng.matchesLinear(path, 64, 48, 6, 3), "Recover intact Linear DNG");
        require(!HistoryDng.matchesLinear(path, 48, 64, 6, 3), "Reject transposed dimensions");
        require(!HistoryDng.matchesLinear(path, 64, 48, 1, 3), "Reject wrong orientation");
        require(!HistoryDng.matchesLinear(path, 64, 48, 6, 4), "Reject wrong linear scale");
        byte[] saved = Files.readAllBytes(path);
        try (ShiftDng ignored = new ShiftDng(dir.toFile(), name, 64, 48, 6, "", 16, false,
                1000, 8_000_000, 100, "Synthetic", "Fixture", 3)) {
            throw new AssertionError("Retry would overwrite an existing DNG");
        } catch (IOException expected) {
            require(Arrays.equals(saved, Files.readAllBytes(path)), "Existing DNG changed");
        }
        Files.write(path, Arrays.copyOf(saved, saved.length - 2));
        require(!HistoryDng.matchesLinear(path, 64, 48, 6, 3), "Truncated Linear DNG");
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("rawframe-test-");
        try {
            bayer(dir);
            recovery(dir);
            System.out.println("Fusion DNG: 4 CFA patterns, malformed strips and publication recovery passed");
        } finally {
            try (java.nio.file.DirectoryStream<Path> entries = Files.newDirectoryStream(dir)) {
                for (Path path : entries) Files.deleteIfExists(path);
            }
            Files.delete(dir);
        }
    }
}
