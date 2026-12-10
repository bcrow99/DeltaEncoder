import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.stream.IntStream;

/**
 * Reads the raw sensor values from a Sony ARW file, in plain Java.
 * <p>
 * The values come out as one array of shorts, one per pixel well of the
 * sensor, row by row, exactly as the camera recorded them: 14-bit numbers
 * (0 to 16383) that still include the black level (512 on the A7 IV). Each
 * well sits under one colour filter of the Bayer mosaic; {@link #colorAt}
 * says which.
 * <p>
 * Handles the ARW the A7 IV writes with RAW File Type "Lossless Comp (L)":
 * the mosaic in 512 x 512 tiles, each tile a lossless JPEG (ITU T.81,
 * process 14) whose four components are the four positions of each 2 x 2
 * block of wells. Other ARW types (uncompressed, the older lossy compressed
 * format, and the M and S sizes, which are not mosaics) are refused.
 */
public class ArwReader
{
    /** The colour of the filter over a pixel well. */
    public enum CfaColor
    {
        /** A red filter. */
        RED,
        /** A green filter (half the wells). */
        GREEN,
        /** A blue filter. */
        BLUE
    }

    /** Width of the sensor area the camera recorded, in wells. */
    public final int width;
    /** Height of the sensor area the camera recorded, in wells. */
    public final int height;
    /**
     * The raw values, width * height, row by row: the well at (x, y) is
     * data[y * width + x]. They are 14-bit, so they fit in a short without
     * going negative.
     */
    public final short[] data;
    /** The value a well reads in the dark (subtract it for the light). */
    public final int blackLevel;
    /** The value of a full well. */
    public final int whiteLevel;
    /** The camera's own crop of the image (what JPEGs and converters show). */
    public final int cropLeft, cropTop, cropWidth, cropHeight;

    // The 2 x 2 colour pattern: pattern[(y & 1) * 2 + (x & 1)].
    private final CfaColor[] pattern;

    private ArwReader(int width, int height, short[] data, int blackLevel, int whiteLevel, int[] crop, CfaColor[] pattern)
    {
        this.width = width;
        this.height = height;
        this.data = data;
        this.blackLevel = blackLevel;
        this.whiteLevel = whiteLevel;
        this.cropLeft = crop[0];
        this.cropTop = crop[1];
        this.cropWidth = crop[2];
        this.cropHeight = crop[3];
        this.pattern = pattern;
    }

    /**
     * The colour of the filter over the well at (x, y).
     *
     * @param x the column, 0 to width - 1
     * @param y the row, 0 to height - 1
     * @return RED, GREEN or BLUE
     */
    public CfaColor colorAt(int x, int y)
    {
        return pattern[(y & 1) * 2 + (x & 1)];
    }

    /**
     * The raw value of the well at (x, y).
     *
     * @param x the column, 0 to width - 1
     * @param y the row, 0 to height - 1
     * @return the value, black level included
     */
    public int valueAt(int x, int y)
    {
        return data[y * width + x];
    }

    /**
     * Reads an ARW file.
     *
     * @param path the file
     * @return its raw values, colour pattern, levels and crop
     * @throws IOException if it can't be read, or isn't an ARW this class handles
     */
    public static ArwReader read(String path) throws IOException
    {
        ByteBuffer file = ByteBuffer.wrap(Files.readAllBytes(Paths.get(path)));
        if (file.get(0) == 'I' && file.get(1) == 'I')
            file.order(ByteOrder.LITTLE_ENDIAN);
        else if (file.get(0) == 'M' && file.get(1) == 'M')
            file.order(ByteOrder.BIG_ENDIAN);
        else
            throw new IOException(path + ": not a TIFF-based raw file");

        Ifd raw = findRawIfd(file, file.getInt(4));
        if (raw == null)
            throw new IOException(path + ": no raw mosaic found");
        int compression = raw.value(259, 0);
        if (compression != 7)
            throw new IOException(path + ": compression " + compression + " not handled (only Lossless Comp L, 7)");
        if (raw.value(258, 0) != 14 && raw.value(258, 0) != 12)
            throw new IOException(path + ": " + raw.value(258, 0) + " bits per sample not handled");

        int storedWidth = raw.value(256, 0);
        int storedHeight = raw.value(257, 0);
        int[] sensorSize = raw.values(0x7038);   // SonyRawImageSize: the wells actually recorded
        int width = sensorSize != null ? sensorSize[0] : storedWidth;
        int height = sensorSize != null ? sensorSize[1] : storedHeight;

        int[] black = raw.values(0x7310);
        int blackLevel = black != null ? black[0] : 0;
        int whiteLevel = raw.value(0xc61d, (1 << raw.value(258, 14)) - 1);
        int[] cropOrigin = raw.values(0x74c7);
        int[] cropSize = raw.values(0x74c8);
        int[] crop = cropOrigin != null && cropSize != null
                ? new int[] {cropOrigin[0], cropOrigin[1], cropSize[0], cropSize[1]}
                : new int[] {0, 0, width, height};

        int[] repeat = raw.values(0x828d);
        int[] cfa = raw.values(0x828e);
        if (repeat == null || cfa == null || repeat[0] != 2 || repeat[1] != 2)
            throw new IOException(path + ": not a 2 x 2 colour mosaic");
        CfaColor[] colors = {CfaColor.RED, CfaColor.GREEN, CfaColor.BLUE};
        CfaColor[] pattern = new CfaColor[4];
        for (int i = 0; i < 4; i++)
            pattern[i] = colors[cfa[i]];

        int tileWidth = raw.value(322, 0);
        int tileHeight = raw.value(323, 0);
        int[] tileOffsets = raw.values(324);
        int[] tileSizes = raw.values(325);
        if (tileWidth == 0 || tileOffsets == null || tileSizes == null)
            throw new IOException(path + ": the mosaic is not in tiles");
        int tilesAcross = (storedWidth + tileWidth - 1) / tileWidth;

        short[] data = new short[width * height];
        IntStream.range(0, tileOffsets.length).parallel().forEach(t -> {
            int left = (t % tilesAcross) * tileWidth;
            int top = (t / tilesAcross) * tileHeight;
            if (left >= width || top >= height)
                return;   // a tile of padding only
            ByteBuffer jpeg = file.duplicate().order(ByteOrder.BIG_ENDIAN);
            jpeg.position(tileOffsets[t]);
            jpeg.limit(tileOffsets[t] + tileSizes[t]);
            decodeTile(jpeg.slice(), data, width, height, left, top, tileWidth, tileHeight);
        });
        return new ArwReader(width, height, data, blackLevel, whiteLevel, crop, pattern);
    }

    // ------------------------------------------------------------------ TIFF

    /** One TIFF directory: its entries, read on demand. */
    private static final class Ifd
    {
        private final ByteBuffer file;
        private final int offset, count;

        Ifd(ByteBuffer file, int offset)
        {
            this.file = file;
            this.offset = offset;
            this.count = file.getShort(offset) & 0xffff;
        }

        /** The values of a tag (BYTE, SHORT or LONG), or null if it's absent. */
        int[] values(int tag)
        {
            for (int i = 0; i < count; i++)
            {
                int entry = offset + 2 + 12 * i;
                if ((file.getShort(entry) & 0xffff) != tag)
                    continue;
                int type = file.getShort(entry + 2) & 0xffff;
                int n = file.getInt(entry + 4);
                int size = type == 3 ? 2 : type == 4 || type == 13 ? 4 : 1;
                int at = size * n <= 4 ? entry + 8 : file.getInt(entry + 8);
                int[] out = new int[n];
                for (int k = 0; k < n; k++)
                    out[k] = size == 2 ? file.getShort(at + 2 * k) & 0xffff
                           : size == 4 ? file.getInt(at + 4 * k)
                           : file.get(at + k) & 0xff;
                return out;
            }
            return null;
        }

        /** The first value of a tag, or a default if it's absent. */
        int value(int tag, int otherwise)
        {
            int[] v = values(tag);
            return v == null || v.length == 0 ? otherwise : v[0];
        }

        int next()
        {
            return file.getInt(offset + 2 + 12 * count);
        }
    }

    /** Searches IFD0, its sub-IFDs and the IFDs after it for the colour mosaic. */
    private static Ifd findRawIfd(ByteBuffer file, int first)
    {
        java.util.ArrayDeque<Integer> todo = new java.util.ArrayDeque<>();
        java.util.HashSet<Integer> seen = new java.util.HashSet<>();
        todo.add(first);
        while (!todo.isEmpty())
        {
            int offset = todo.poll();
            if (offset <= 0 || offset + 2 > file.capacity() || !seen.add(offset))
                continue;
            Ifd ifd = new Ifd(file, offset);
            if (ifd.value(262, 0) == 32803)   // PhotometricInterpretation: CFA
                return ifd;
            int[] subIfds = ifd.values(330);
            if (subIfds != null)
                for (int s : subIfds)
                    todo.add(s);
            todo.add(ifd.next());
        }
        return null;
    }

    // ------------------------------------------------------- lossless JPEG

    /**
     * Decodes one tile: a lossless JPEG of tileHeight / 2 lines of
     * tileWidth / 2 samples, each sample four components, the wells at
     * (0, 0), (1, 0), (0, 1) and (1, 1) of a 2 x 2 block. Writes the wells
     * that fall inside the sensor area.
     */
    private static void decodeTile(ByteBuffer jpeg, short[] data, int width, int height,
                                   int left, int top, int tileWidth, int tileHeight)
    {
        int precision = 0, lines = 0, samples = 0, components = 0, predictor = 0, transform = 0;
        int[][] tables = new int[4][];
        int[] componentTable = new int[4];
        int[] componentId = new int[4];

        // The markers up to the start of the scan.
        int at = 2;   // after SOI
        while (true)
        {
            int marker = jpeg.getShort(at) & 0xffff;
            int length = jpeg.getShort(at + 2) & 0xffff;
            if (marker == 0xffc3)   // SOF3: lossless, Huffman
            {
                precision = jpeg.get(at + 4) & 0xff;
                lines = jpeg.getShort(at + 5) & 0xffff;
                samples = jpeg.getShort(at + 7) & 0xffff;
                components = jpeg.get(at + 9) & 0xff;
                for (int c = 0; c < components; c++)
                    componentId[c] = jpeg.get(at + 10 + 3 * c) & 0xff;
            }
            else if (marker == 0xffc4)   // DHT: one or more Huffman tables
            {
                int p = at + 4;
                while (p < at + 2 + length)
                {
                    int id = jpeg.get(p) & 0x0f;
                    int[] counts = new int[17];
                    int total = 0;
                    for (int i = 1; i <= 16; i++)
                    {
                        counts[i] = jpeg.get(p + i) & 0xff;
                        total += counts[i];
                    }
                    int[] symbols = new int[total];
                    for (int i = 0; i < total; i++)
                        symbols[i] = jpeg.get(p + 17 + i) & 0xff;
                    tables[id] = huffmanLookup(counts, symbols);
                    p += 17 + total;
                }
            }
            else if (marker == 0xffda)   // SOS: the scan starts after this
            {
                int n = jpeg.get(at + 4) & 0xff;
                for (int i = 0; i < n; i++)
                {
                    int id = jpeg.get(at + 5 + 2 * i) & 0xff;
                    int table = (jpeg.get(at + 6 + 2 * i) & 0xff) >> 4;
                    for (int c = 0; c < components; c++)
                        if (componentId[c] == id)
                            componentTable[c] = table;
                }
                predictor = jpeg.get(at + 5 + 2 * n) & 0xff;
                transform = jpeg.get(at + 7 + 2 * n) & 0x0f;
                at += 2 + length;
                break;
            }
            at += 2 + length;
        }
        if (components != 4 || predictor != 1 || 2 * samples != tileWidth || 2 * lines != tileHeight)
            throw new IllegalStateException("tile layout not handled: " + components + " components, predictor "
                    + predictor + ", " + samples + " x " + lines);

        BitReader bits = new BitReader(jpeg, at);
        int[] previous = new int[samples * 4];   // the line above, for the first sample of each line
        int[] current = new int[samples * 4];
        for (int line = 0; line < lines; line++)
        {
            for (int s = 0; s < samples; s++)
            {
                for (int c = 0; c < 4; c++)
                {
                    int prediction;
                    if (s > 0)
                        prediction = current[(s - 1) * 4 + c];   // predictor 1: the sample to the left
                    else if (line > 0)
                        prediction = previous[c];                // first in a line: the one above
                    else
                        prediction = 1 << (precision - transform - 1);
                    current[s * 4 + c] = (prediction + difference(bits, tables[componentTable[c]])) & 0xffff;
                }
            }
            // Component c of sample s is the well at (2s + (c & 1), 2 line + (c >> 1)) of the tile.
            for (int c = 0; c < 4; c++)
            {
                int y = top + 2 * line + (c >> 1);
                if (y >= height)
                    continue;
                for (int s = 0; s < samples; s++)
                {
                    int x = left + 2 * s + (c & 1);
                    if (x < width)
                        data[y * width + x] = (short) current[s * 4 + c];
                }
            }
            int[] swap = previous;
            previous = current;
            current = swap;
        }
    }

    /**
     * A Huffman table as a lookup on the next 16 bits: entry = symbol << 8 | code length.
     * Codes are assigned in the canonical JPEG order.
     */
    private static int[] huffmanLookup(int[] counts, int[] symbols)
    {
        int[] lookup = new int[1 << 16];
        int code = 0, k = 0;
        for (int length = 1; length <= 16; length++)
        {
            for (int i = 0; i < counts[length]; i++, k++)
            {
                int first = code << (16 - length);
                int last = first + (1 << (16 - length));
                for (int v = first; v < last; v++)
                    lookup[v] = symbols[k] << 8 | length;
                code++;
            }
            code <<= 1;
        }
        return lookup;
    }

    /** The next difference: a Huffman-coded size, then that many bits, sign-extended. */
    private static int difference(BitReader bits, int[] table)
    {
        int entry = table[bits.peek16()];
        bits.skip(entry & 0xff);
        int size = entry >> 8;
        if (size == 0)
            return 0;
        if (size == 16)
            return 32768;
        int v = bits.read(size);
        return v < 1 << (size - 1) ? v - (1 << size) + 1 : v;
    }

    /** Reads a JPEG scan's bits, removing the 0x00 stuffed after each 0xff. */
    private static final class BitReader
    {
        private final ByteBuffer jpeg;
        private int at;
        private long buffer;
        private int count;

        BitReader(ByteBuffer jpeg, int at)
        {
            this.jpeg = jpeg;
            this.at = at;
        }

        private void fill()
        {
            while (count <= 56)
            {
                int b = 0;
                if (at < jpeg.limit())
                {
                    b = jpeg.get(at) & 0xff;
                    if (b == 0xff)
                    {
                        int next = at + 1 < jpeg.limit() ? jpeg.get(at + 1) & 0xff : 0;
                        if (next == 0)
                            at += 2;   // stuffed zero
                        else
                            b = 0;     // a marker: the scan's data has ended
                    }
                    else
                        at++;
                }
                buffer |= (long) b << (56 - count);
                count += 8;
            }
        }

        int peek16()
        {
            fill();
            return (int) (buffer >>> 48) & 0xffff;
        }

        void skip(int n)
        {
            buffer <<= n;
            count -= n;
        }

        int read(int n)
        {
            fill();
            int v = (int) (buffer >>> (64 - n));
            skip(n);
            return v;
        }
    }

    // ---------------------------------------------------------------- test

    /**
     * java ArwReader file.ARW [out.raw]: prints what was read; with out.raw,
     * also writes the values as little-endian 16-bit words, row by row.
     *
     * @param args the ARW file, and optionally the file to write the values to
     * @throws IOException if a file can't be read or written
     */
    public static void main(String[] args) throws IOException
    {
        if (args.length < 1)
        {
            System.out.println("Usage: java ArwReader file.ARW [out.raw]");
            return;
        }
        long start = System.nanoTime();
        ArwReader arw = read(args[0]);
        double seconds = (System.nanoTime() - start) / 1e9;
        System.out.printf("%s: %d x %d wells, black %d, white %d, crop %d,%d %d x %d, read in %.2f s%n",
                args[0], arw.width, arw.height, arw.blackLevel, arw.whiteLevel,
                arw.cropLeft, arw.cropTop, arw.cropWidth, arw.cropHeight, seconds);
        System.out.println("pattern: " + arw.colorAt(0, 0) + " " + arw.colorAt(1, 0) + " / "
                + arw.colorAt(0, 1) + " " + arw.colorAt(1, 1));
        if (args.length > 1)
        {
            ByteBuffer out = ByteBuffer.allocate(arw.data.length * 2).order(ByteOrder.LITTLE_ENDIAN);
            out.asShortBuffer().put(arw.data);
            try (OutputStream stream = new FileOutputStream(args[1]))
            {
                stream.write(out.array());
            }
        }
    }
}
