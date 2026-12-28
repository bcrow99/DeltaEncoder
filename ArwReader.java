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
 * says which. The camera's white balance for the shot comes with them.
 * ArwDemosaic turns them into red, green and blue images.
 * <p>
 * Handles the three RAW File Types the A7 IV writes at full size:
 * <ul>
 * <li>"Lossless Comp (L)" (compression 7): the mosaic in 512 x 512 tiles,
 * each tile a lossless JPEG (ITU T.81, process 14) whose four components
 * are the four positions of each 2 x 2 block of wells.</li>
 * <li>"Uncompressed" (compression 32767, two bytes a well): the mosaic in
 * one strip, a 16-bit number for each well.</li>
 * <li>"Compressed" (compression 32767, one byte a well): Sony's lossy
 * format, also on older cameras. Each 16 bytes hold 16 wells of one colour
 * from 32 columns of a row: the largest and smallest value (11 bits each),
 * where they are (4 bits each), and the other 14 as 7-bit steps up from the
 * smallest, shifted left 0 to 4 bits depending on the spread. The 11-bit
 * values go through the tone curve in tag 0x7010 to 14 bits, as LibRaw
 * does; they can go a little above the white level, which the demosaic
 * clips.</li>
 * </ul>
 * Lossless Comp (M) and (S) are refused: they are not mosaics.
 */
public class ArwReader implements MosaicMapper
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
    /**
     * The camera's white balance for the shot: what to multiply the red,
     * green and blue values by (after taking off the black level), green 1.
     * Null if the file doesn't say.
     */
    public final double[] whiteBalance;
    /** The camera model the file names (such as ILCE-7M4), or "" if it doesn't. */
    public final String model;
    /**
     * How the image is turned (the Orientation tag, as in EXIF: 1 as stored,
     * 6 turned a quarter clockwise to be upright, 3 half, 8 a quarter
     * anticlockwise; 2, 4, 5 and 7 mirrored); 1 if the file doesn't say.
     */
    public final int orientation;
    /** How the shot was taken (ISO, exposure time, f-number, focal length; the EXIF tags). */
    public final Exif exif;

    // The 2 x 2 colour pattern: pattern[(y & 1) * 2 + (x & 1)].
    private final CfaColor[] pattern;

    private ArwReader(int width, int height, short[] data, int blackLevel, int whiteLevel, int[] crop,
                      CfaColor[] pattern, double[] whiteBalance, String model, int orientation, Exif exif)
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
        this.whiteBalance = whiteBalance;
        this.model = model;
        this.orientation = orientation >= 1 && orientation <= 8 ? orientation : 1;
        this.exif = exif;
    }

    /**
     * The colour of the filter over the well at (x, y).
     *
     * @param x the column, 0 to width - 1
     * @param y the row, 0 to height - 1
     * @return RED, GREEN or BLUE
     */
    @Override
    public CfaColor colorAt(int x, int y)
    {
        return pattern[(y & 1) * 2 + (x & 1)];
    }

    // MosaicMapper: the fields, for ArwDemosaic.
    @Override public int width() { return width; }
    @Override public int height() { return height; }
    @Override public short[] data() { return data; }
    @Override public int blackLevel() { return blackLevel; }
    @Override public int whiteLevel() { return whiteLevel; }
    @Override public int cropLeft() { return cropLeft; }
    @Override public int cropTop() { return cropTop; }
    @Override public int cropWidth() { return cropWidth; }
    @Override public int cropHeight() { return cropHeight; }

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
        byte[] bytes = Files.readAllBytes(Paths.get(path));
        ByteBuffer file = ByteBuffer.wrap(bytes);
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
        if (compression != 7 && compression != SONY_RAW)
            throw new IOException(path + ": compression " + compression
                    + " not handled (only Lossless Comp L, 7, and Sony's own, 32767)");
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

        short[] data = new short[width * height];
        if (compression == SONY_RAW)
            readStrip(raw, bytes, file.order(), data, width, height, storedWidth, path);
        else
            readTiles(raw, bytes, data, width, height, storedWidth, path);
        Ifd ifd0 = new Ifd(file, file.getInt(4));
        return new ArwReader(width, height, data, blackLevel, whiteLevel, crop, pattern, whiteBalance(file),
                ifd0.text(272), ifd0.value(274, 1), exif(file, ifd0));
    }

    /** The compression value Sony uses for both uncompressed and lossy "Compressed" ARWs. */
    private static final int SONY_RAW = 32767;

    /** Reads a Lossless Comp (L) mosaic: lossless JPEG tiles, decoded in parallel. */
    private static void readTiles(Ifd raw, byte[] bytes, short[] data, int width, int height, int storedWidth,
                                  String path) throws IOException
    {
        int tileWidth = raw.value(322, 0);
        int tileHeight = raw.value(323, 0);
        int[] tileOffsets = raw.values(324);
        int[] tileSizes = raw.values(325);
        if (tileWidth == 0 || tileOffsets == null || tileSizes == null)
            throw new IOException(path + ": the mosaic is not in tiles");
        int tilesAcross = (storedWidth + tileWidth - 1) / tileWidth;

        IntStream.range(0, tileOffsets.length).parallel().forEach(t -> {
            int left = (t % tilesAcross) * tileWidth;
            int top = (t / tilesAcross) * tileHeight;
            if (left >= width || top >= height)
                return;   // a tile of padding only
            decodeTile(bytes, tileOffsets[t], tileOffsets[t] + tileSizes[t], data, width, height,
                       left, top, tileWidth, tileHeight);
        });
    }

    /**
     * Reads a mosaic stored in one strip with compression 32767: uncompressed
     * if the strip has two bytes a well, Sony's lossy Compressed RAW if it has one.
     */
    private static void readStrip(Ifd raw, byte[] bytes, ByteOrder order, short[] data, int width, int height,
                                  int storedWidth, String path) throws IOException
    {
        int[] offsets = raw.values(273);   // StripOffsets
        int[] counts = raw.values(279);    // StripByteCounts
        if (offsets == null || counts == null || offsets.length != 1 || counts.length != 1)
            throw new IOException(path + ": the mosaic is not in one strip");
        long start = offsets[0] & 0xffffffffL;
        long count = counts[0] & 0xffffffffL;
        if (start + count > bytes.length)
            throw new IOException(path + ": the mosaic is cut short");
        long wells = (long) storedWidth * height;
        if (count >= 2 * wells)
        {
            boolean little = order == ByteOrder.LITTLE_ENDIAN;
            IntStream.range(0, height).parallel().forEach(y -> {
                int at = (int) start + 2 * y * storedWidth;
                for (int x = 0; x < width; x++, at += 2)
                {
                    int first = bytes[at] & 0xff, second = bytes[at + 1] & 0xff;
                    data[y * width + x] = (short) (little ? second << 8 | first : first << 8 | second);
                }
            });
        }
        else if (count >= wells)
        {
            int[] curve = toneCurve(raw.values(0x7010));   // SonyToneCurve
            IntStream.range(0, height).parallel().forEach(y ->
                    decodeCompressedRow(bytes, (int) start + y * storedWidth, storedWidth, curve, data, y * width, width));
        }
        else
            throw new IOException(path + ": the strip is too short for a " + storedWidth + " x " + height + " mosaic");
    }

    /**
     * The tone curve of a Compressed RAW, from 11-bit stored values (doubled,
     * so indexes 0 to 4094) to 14-bit ones: slope 1 up to the first of the four
     * knees, then 2, 4, 8 and 16. The knees are tag 0x7010's values / 4.
     */
    private static int[] toneCurve(int[] knees)
    {
        int[] ends = {0, 0, 0, 0, 0, 4095};
        for (int c = 0; knees != null && c < 4 && c < knees.length; c++)
            ends[c + 1] = knees[c] >> 2 & 0xfff;
        int[] curve = new int[4096];
        for (int i = 0; i < curve.length; i++)
            curve[i] = i;
        for (int slope = 0; slope < 5; slope++)
            for (int j = ends[slope] + 1; j <= ends[slope + 1]; j++)
                curve[j] = Math.min(curve[j - 1] + (1 << slope), Short.MAX_VALUE);
        return curve;
    }

    /**
     * Decodes one row of a Compressed RAW. Each 16-byte block holds 16 wells of
     * one colour, every other column over 32 columns; the blocks alternate
     * between the even and the odd columns of the same 32.
     */
    private static void decodeCompressedRow(byte[] bytes, int start, int rowLength, int[] curve,
                                            short[] data, int rowStart, int width)
    {
        int[] pixels = new int[16];
        for (int at = start, column = 0; column < rowLength - 30; at += 16)
        {
            int header = littleInt(bytes, at);
            int max = header & 0x7ff;
            int min = header >>> 11 & 0x7ff;
            int maxAt = header >>> 22 & 0xf;
            int minAt = header >>> 26 & 0xf;
            int shift = 0;
            while (shift < 4 && 0x80 << shift <= max - min)
                shift++;
            for (int i = 0, bit = 30; i < 16; i++)
            {
                if (i == maxAt)
                    pixels[i] = max;
                else if (i == minAt)
                    pixels[i] = min;
                else
                {
                    int next = at + (bit >> 3) + 1;   // the last step's second byte can be past the end of the file
                    int pair = (bytes[next - 1] & 0xff) | (next < bytes.length ? bytes[next] & 0xff : 0) << 8;
                    pixels[i] = Math.min(((pair >> (bit & 7) & 0x7f) << shift) + min, 0x7ff);
                    bit += 7;
                }
            }
            for (int i = 0; i < 16; i++, column += 2)
                if (column < width)
                    data[rowStart + column] = (short) curve[pixels[i] << 1];
            column -= (column & 1) != 0 ? 1 : 31;
        }
    }

    /** Four bytes as a little-endian int. */
    private static int littleInt(byte[] bytes, int at)
    {
        return (bytes[at] & 0xff) | (bytes[at + 1] & 0xff) << 8 | (bytes[at + 2] & 0xff) << 16 | (bytes[at + 3] & 0xff) << 24;
    }

    /** How the shot was taken: the EXIF directory's ISO, exposure time, f-number, focal lengths and lens (LensModel). */
    private static Exif exif(ByteBuffer file, Ifd ifd0)
    {
        int at = ifd0.value(34665, 0);   // ExifIFD
        if (at <= 0 || at + 2 > file.capacity())
            return Exif.NONE;
        Ifd exif = new Ifd(file, at);
        long[] f = exif.rational(33437), focal = exif.rational(37386);
        return new Exif(exif.value(34855, 0), exif.rational(33434),
                f != null ? (double) f[0] / f[1] : 0, focal != null ? (double) focal[0] / focal[1] : 0, exif.value(41989, 0),
                exif.text(42036), "", exif.fractions(42034));   // LensModel, LensSpecification
    }

    // ------------------------------------------------------- white balance

    /**
     * The camera's white balance (red, green, blue multipliers, green 1), from
     * Sony's private SR2 directory, which is encrypted; null if it isn't there.
     */
    private static double[] whiteBalance(ByteBuffer file)
    {
        Ifd ifd0 = new Ifd(file, file.getInt(4));
        int sr2Private = ifd0.number(0xc634);   // DNGPrivateData: where the SR2Private directory is
        if (sr2Private <= 0 || sr2Private >= file.capacity())
            return null;
        Ifd sr2 = new Ifd(file, sr2Private);
        int offset = sr2.number(0x7200);
        int length = sr2.number(0x7201);
        int key = sr2.number(0x7221);
        if (offset <= 0 || length <= 0 || offset + length > file.capacity())
            return null;

        // Decrypt a copy of the SR2 directory (its offsets are the file's, so it's read with that base).
        byte[] block = new byte[length];
        System.arraycopy(file.array(), offset, block, 0, length);
        ByteBuffer copy = ByteBuffer.wrap(block).order(file.order());
        int[] pad = new int[128];
        for (int p = 0; p < 4; p++)
            pad[p] = key = key * 48828125 + 1;
        pad[3] = pad[3] << 1 | (pad[0] ^ pad[2]) >>> 31;
        for (int p = 4; p < 127; p++)
            pad[p] = (pad[p - 4] ^ pad[p - 2]) << 1 | (pad[p - 3] ^ pad[p - 1]) >>> 31;
        for (int i = 0, p = 127; i < length / 4; i++)
        {
            p++;
            pad[(p - 1) & 127] = pad[p & 127] ^ pad[(p + 64) & 127];
            int at = 4 * i;
            int word = (copy.get(at) & 0xff) << 24 | (copy.get(at + 1) & 0xff) << 16
                     | (copy.get(at + 2) & 0xff) << 8 | (copy.get(at + 3) & 0xff);
            word ^= pad[(p - 1) & 127];
            copy.put(at, (byte) (word >>> 24));
            copy.put(at + 1, (byte) (word >>> 16));
            copy.put(at + 2, (byte) (word >>> 8));
            copy.put(at + 3, (byte) word);
        }

        Ifd sr2Sub = new Ifd(copy, 0, offset);
        int[] rggb = sr2Sub.values(0x7313);   // WB_RGGBLevels
        int red, green, blue;
        if (rggb != null && rggb.length == 4)
        {
            red = rggb[0];
            green = rggb[1];
            blue = rggb[3];
        }
        else
        {
            int[] grbg = sr2Sub.values(0x7303);   // WB_GRBGLevels, on older cameras
            if (grbg == null || grbg.length != 4)
                return null;
            green = grbg[0];
            red = grbg[1];
            blue = grbg[2];
        }
        if (red <= 0 || green <= 0 || blue <= 0)
            return null;
        return new double[] {(double) red / green, 1.0, (double) blue / green};
    }

    // ------------------------------------------------------------------ TIFF

    /** One TIFF directory: its entries, read on demand. */
    private static final class Ifd
    {
        private final ByteBuffer file;
        private final int offset, count;
        private final int base;   // where the buffer starts in the file (offsets in entries are the file's)

        Ifd(ByteBuffer file, int offset)
        {
            this(file, offset, 0);
        }

        Ifd(ByteBuffer file, int offset, int base)
        {
            this.file = file;
            this.offset = offset;
            this.base = base;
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
                int size = type == 3 || type == 8 ? 2 : type == 4 || type == 9 || type == 13 ? 4 : 1;
                int at = size * n <= 4 ? entry + 8 : file.getInt(entry + 8) - base;
                int[] out = new int[n];
                for (int k = 0; k < n; k++)
                    out[k] = size == 2 ? file.getShort(at + 2 * k) & 0xffff
                           : size == 4 ? file.getInt(at + 4 * k)
                           : file.get(at + k) & 0xff;
                return out;
            }
            return null;
        }

        /**
         * A tag that holds one 32-bit number, whether written as a LONG or as
         * four bytes (as Sony writes some), or 0 if it's absent.
         */
        int number(int tag)
        {
            int[] v = values(tag);
            if (v == null || v.length == 0)
                return 0;
            if (v.length != 4)
                return v[0];
            return file.order() == ByteOrder.LITTLE_ENDIAN
                    ? v[0] | v[1] << 8 | v[2] << 16 | v[3] << 24
                    : v[0] << 24 | v[1] << 16 | v[2] << 8 | v[3];
        }

        /** A text tag (ASCII), without its ending zero, or "" if it's absent. */
        String text(int tag)
        {
            int[] v = values(tag);
            StringBuilder out = new StringBuilder();
            if (v != null)
                for (int c : v)
                {
                    if (c == 0)
                        break;
                    out.append((char) c);
                }
            return out.toString().trim();
        }

        /**
         * A RATIONAL tag's values, each numerator over denominator (0 for a
         * zero denominator), or null if it's absent or of another type.
         */
        double[] fractions(int tag)
        {
            for (int i = 0; i < count; i++)
            {
                int entry = offset + 2 + 12 * i;
                if ((file.getShort(entry) & 0xffff) != tag)
                    continue;
                int type = file.getShort(entry + 2) & 0xffff;
                int n    = file.getInt(entry + 4);
                if (type != 5 || n < 1 || n > 64)
                    return null;
                int at = file.getInt(entry + 8) - base;
                if (at < 0 || at + 8 * n > file.capacity())
                    return null;
                double[] out = new double[n];
                for (int k = 0; k < n; k++)
                {
                    long top    = file.getInt(at + 8 * k) & 0xffffffffL;
                    long bottom = file.getInt(at + 8 * k + 4) & 0xffffffffL;
                    if (bottom != 0)
                        out[k] = top / (double) bottom;
                }
                return out;
            }
            return null;
        }

        /**
         * A tag's first value as a fraction (RATIONAL, or SRATIONAL),
         * {numerator, denominator}, or null if it's absent, of another type,
         * or has a zero denominator.
         */
        long[] rational(int tag)
        {
            for (int i = 0; i < count; i++)
            {
                int entry = offset + 2 + 12 * i;
                if ((file.getShort(entry) & 0xffff) != tag)
                    continue;
                int type = file.getShort(entry + 2) & 0xffff;
                if ((type != 5 && type != 10) || file.getInt(entry + 4) < 1)
                    return null;
                int at = file.getInt(entry + 8) - base;
                if (at < 0 || at + 8 > file.capacity())
                    return null;
                long n = type == 5 ? file.getInt(at) & 0xffffffffL : file.getInt(at);
                long d = type == 5 ? file.getInt(at + 4) & 0xffffffffL : file.getInt(at + 4);
                return d == 0 ? null : new long[] {n, d};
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
    private static void decodeTile(byte[] file, int start, int end, short[] data, int width, int height,
                                   int left, int top, int tileWidth, int tileHeight)
    {
        ByteBuffer jpeg = ByteBuffer.wrap(file, start, end - start).slice();   // big-endian, for the markers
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

        BitReader bits = new BitReader(file, start + at, end);
        int[] t0 = tables[componentTable[0]], t1 = tables[componentTable[1]];
        int[] t2 = tables[componentTable[2]], t3 = tables[componentTable[3]];
        // The first sample's four values on the line above (each line starts from them), and the
        // initial value for the first line.
        int start0 = 1 << (precision - transform - 1);
        int above0 = start0, above1 = start0, above2 = start0, above3 = start0;
        for (int line = 0; line < lines; line++)
        {
            // Component c of sample s is the well at (2s + (c & 1), 2 line + (c >> 1)) of the tile.
            int y0 = top + 2 * line, y1 = y0 + 1;
            int row0 = y0 < height ? y0 * width : -1;
            int row1 = y1 < height ? y1 * width : -1;
            // Predictor 1: each sample from the one to its left; a line's first from the one above.
            int v0 = above0, v1 = above1, v2 = above2, v3 = above3;
            for (int s = 0; s < samples; s++)
            {
                v0 = (v0 + bits.difference(t0)) & 0xffff;
                v1 = (v1 + bits.difference(t1)) & 0xffff;
                v2 = (v2 + bits.difference(t2)) & 0xffff;
                v3 = (v3 + bits.difference(t3)) & 0xffff;
                if (s == 0)
                {
                    above0 = v0;
                    above1 = v1;
                    above2 = v2;
                    above3 = v3;
                }
                int x = left + 2 * s;
                if (x + 1 < width)
                {
                    if (row0 >= 0)
                    {
                        data[row0 + x] = (short) v0;
                        data[row0 + x + 1] = (short) v1;
                    }
                    if (row1 >= 0)
                    {
                        data[row1 + x] = (short) v2;
                        data[row1 + x + 1] = (short) v3;
                    }
                }
                else if (x < width)
                {
                    if (row0 >= 0)
                        data[row0 + x] = (short) v0;
                    if (row1 >= 0)
                        data[row1 + x] = (short) v2;
                }
            }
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

    /** Reads a JPEG scan's bits, removing the 0x00 stuffed after each 0xff. */
    private static final class BitReader
    {
        private final byte[] file;
        private final int end;
        private int at;
        private long buffer;   // the next bits, from the top
        private int count;     // how many of them are real

        BitReader(byte[] file, int at, int end)
        {
            this.file = file;
            this.at = at;
            this.end = end;
        }

        /** Tops the buffer up to at least 57 bits (zeros past the scan's end). */
        private void fill()
        {
            while (count <= 56)
            {
                int b = 0;
                if (at < end)
                {
                    b = file[at] & 0xff;
                    if (b == 0xff)
                    {
                        int next = at + 1 < end ? file[at + 1] & 0xff : 0;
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

        /** The next difference: a Huffman-coded size, then that many bits, sign-extended. */
        int difference(int[] table)
        {
            if (count < 32)   // a code (up to 16 bits) and its value (up to 15)
                fill();
            int entry = table[(int) (buffer >>> 48)];
            int length = entry & 0xff;
            buffer <<= length;
            count -= length;
            int size = entry >>> 8;
            if (size == 0)
                return 0;
            if (size == 16)
                return 32768;
            int v = (int) (buffer >>> (64 - size));
            buffer <<= size;
            count -= size;
            return v < 1 << (size - 1) ? v - (1 << size) + 1 : v;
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
        System.out.println("model: " + arw.model);
        System.out.println("orientation: " + arw.orientation);
        java.util.Map<String, String> shot = new java.util.LinkedHashMap<>();
        arw.exif.putText(shot);
        System.out.println("shot: " + shot);
        if (arw.whiteBalance != null)
            System.out.printf("white balance: red %.4f, green 1, blue %.4f%n", arw.whiteBalance[0], arw.whiteBalance[2]);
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
