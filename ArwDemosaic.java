import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.stream.IntStream;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

/**
 * Turns an ARW's raw sensor values (ArwReader) into red, green and blue
 * images, in plain Java, keeping the sensor's precision.
 * <p>
 * The steps: take off the black level, apply the camera's white balance,
 * clip at the full-well value, and fill in each well's two missing colours
 * by Malvar, He and Cutler's gradient-corrected interpolation (2004): the
 * neighbours of the colour wanted, corrected by how the well's own colour
 * changes around it, with fixed 5 x 5 weights. The result of
 * {@link #demosaic} is the camera's own linear colours, over the camera's
 * crop, as three arrays of shorts holding 0 to whiteLevel - blackLevel
 * (15871 on the A7 IV, so about 14 bits).
 * <p>
 * {@link #toSrgb} then makes them standard: the camera's colour matrix turns
 * its colours into sRGB's (the same red, green, blue and white as BT.709),
 * and the sRGB curve encodes them, into 16-bit values (0 to 65535, kept in
 * shorts: read them with {@code & 0xffff}). Sixteen bits keep every step of
 * the 14-bit data: the curve stretches the shadows (one raw step there is
 * about 50 output steps) and compresses the highlights (about 2).
 * <p>
 * {@link #writePng} saves either as a 16-bit-per-channel PNG (PNG allows 16
 * bits a channel), marked sRGB, or for the linear colours (times 4) marked
 * gamma 1.
 */
public class ArwDemosaic
{
    private ArwDemosaic()
    {
    }

    /**
     * Demosaics an ARW's raw values into the camera's linear colours.
     *
     * @param arw the raw values, as read
     * @param whiteBalance red, green and blue multipliers (green 1), or null
     *                     for none; arw.whiteBalance is the camera's
     * @return {red, green, blue}, each arw.cropWidth * arw.cropHeight, row by
     *         row, 0 to arw.whiteLevel - arw.blackLevel
     */
    public static short[][] demosaic(ArwReader arw, double[] whiteBalance)
    {
        return demosaic(arw, whiteBalance, null);
    }

    /**
     * Demosaics an ARW's raw values, and if given a colour matrix turns them
     * into sRGB in the same pass (as {@link #toSrgb} would).
     *
     * @param arw the raw values, as read
     * @param whiteBalance red, green and blue multipliers (green 1), or null for none
     * @param srgbFromCamera the matrix from {@link #srgbFromCamera}, or null for
     *                       the camera's linear colours
     * @return {red, green, blue}, each arw.cropWidth * arw.cropHeight, row by
     *         row: linear 0 to arw.whiteLevel - arw.blackLevel, or sRGB 0 to
     *         65535 kept in shorts (read with &amp; 0xffff)
     */
    public static short[][] demosaic(ArwReader arw, double[] whiteBalance, double[][] srgbFromCamera)
    {
        int width = arw.width, height = arw.height;
        int top = arw.whiteLevel - arw.blackLevel;
        short[] mosaic = balancedMosaic(arw, whiteBalance);
        SrgbConverter converter = srgbFromCamera != null ? new SrgbConverter(srgbFromCamera, top) : null;

        // What each of the four positions of the 2 x 2 pattern has, and how to get the others.
        int[] own = new int[4];
        int[] redKernel = new int[4], greenKernel = new int[4], blueKernel = new int[4];
        for (int p = 0; p < 4; p++)
        {
            int x = p & 1, y = p >> 1;
            own[p] = arw.colorAt(x, y).ordinal();
            redKernel[p] = kernel(arw, x, y, ArwReader.CfaColor.RED);
            greenKernel[p] = kernel(arw, x, y, ArwReader.CfaColor.GREEN);
            blueKernel[p] = kernel(arw, x, y, ArwReader.CfaColor.BLUE);
        }

        int outWidth = arw.cropWidth, outHeight = arw.cropHeight;
        short[][] rgb = new short[3][outWidth * outHeight];
        IntStream.range(0, outHeight).parallel().forEach(row -> {
            int y = arw.cropTop + row;
            boolean rowInside = y >= 2 && y < height - 2;
            for (int col = 0; col < outWidth; col++)
            {
                int x = arw.cropLeft + col;
                int p = (y & 1) * 2 + (x & 1);
                int i = y * width + x;
                int r, g, b;
                if (rowInside && x >= 2 && x < width - 2)
                {
                    r = weighted(mosaic, i, width, redKernel[p]);
                    g = weighted(mosaic, i, width, greenKernel[p]);
                    b = weighted(mosaic, i, width, blueKernel[p]);
                }
                else
                {
                    r = weightedAtEdge(arw, mosaic, x, y, redKernel[p]);
                    g = weightedAtEdge(arw, mosaic, x, y, greenKernel[p]);
                    b = weightedAtEdge(arw, mosaic, x, y, blueKernel[p]);
                }
                r = r < 0 ? 0 : r > top ? top : r;
                g = g < 0 ? 0 : g > top ? top : g;
                b = b < 0 ? 0 : b > top ? top : b;
                int at = row * outWidth + col;
                if (converter == null)
                {
                    rgb[0][at] = (short) r;
                    rgb[1][at] = (short) g;
                    rgb[2][at] = (short) b;
                }
                else
                    converter.convert(r, g, b, rgb, at);
            }
        });
        return rgb;
    }

    /** Black level off, white balance on (in fixed point), clipped: the mosaic the interpolation works on. */
    private static short[] balancedMosaic(ArwReader arw, double[] whiteBalance)
    {
        int width = arw.width, height = arw.height;
        int top = arw.whiteLevel - arw.blackLevel;
        int[] multiplier = new int[4];   // times 4096, for each position of the 2 x 2 pattern
        for (int p = 0; p < 4; p++)
        {
            double m = whiteBalance != null ? whiteBalance[arw.colorAt(p & 1, p >> 1).ordinal()] : 1;
            multiplier[p] = (int) Math.round(m * 4096);
        }
        short[] mosaic = new short[width * height];
        IntStream.range(0, height).parallel().forEach(y -> {
            int m0 = multiplier[(y & 1) * 2], m1 = multiplier[(y & 1) * 2 + 1];
            int black = arw.blackLevel;
            for (int x = 0, i = y * width; x < width; x++, i++)
            {
                int v = ((arw.data[i] - black) * ((x & 1) == 0 ? m0 : m1) + 2048) >> 12;
                mosaic[i] = (short) (v < 0 ? 0 : v > top ? top : v);
            }
        });
        return mosaic;
    }

    // The interpolations: Malvar-He-Cutler weights, times 16 (so the halves are whole numbers).
    private static final int OWN = 0;            // the well's own colour
    private static final int GREEN_AT_RB = 1;    // green at a red or blue well
    private static final int SIDEWAYS = 2;       // red or blue at a green well, from its left and right
    private static final int UPDOWN = 3;         // red or blue at a green well, from above and below
    private static final int DIAGONAL = 4;       // red at a blue well, or blue at a red one

    // The same weights as {dx, dy, weight}, for wells near the sensor's edge.
    private static final int[][][] WEIGHTS = {
        {{0, 0, 16}},
        {{0, 0, 8}, {-1, 0, 4}, {1, 0, 4}, {0, -1, 4}, {0, 1, 4},
         {-2, 0, -2}, {2, 0, -2}, {0, -2, -2}, {0, 2, -2}},
        {{0, 0, 10}, {-1, 0, 8}, {1, 0, 8},
         {-2, 0, -2}, {2, 0, -2}, {-1, -1, -2}, {1, -1, -2}, {-1, 1, -2}, {1, 1, -2},
         {0, -2, 1}, {0, 2, 1}},
        {{0, 0, 10}, {0, -1, 8}, {0, 1, 8},
         {0, -2, -2}, {0, 2, -2}, {-1, -1, -2}, {1, -1, -2}, {-1, 1, -2}, {1, 1, -2},
         {-2, 0, 1}, {2, 0, 1}},
        {{0, 0, 12}, {-1, -1, 4}, {1, -1, 4}, {-1, 1, 4}, {1, 1, 4},
         {-2, 0, -3}, {2, 0, -3}, {0, -2, -3}, {0, 2, -3}}};

    /** Which interpolation gives colour `want` at a well at (x, y). */
    private static int kernel(ArwReader arw, int x, int y, ArwReader.CfaColor want)
    {
        ArwReader.CfaColor own = arw.colorAt(x, y);
        if (own == want)
            return OWN;
        if (want == ArwReader.CfaColor.GREEN)
            return GREEN_AT_RB;
        if (own != ArwReader.CfaColor.GREEN)
            return DIAGONAL;
        return arw.colorAt(x + 1, y) == want ? SIDEWAYS : UPDOWN;
    }

    /** An interpolation at mosaic index i, at least 2 wells from every edge (the weights written out). */
    private static int weighted(short[] m, int i, int w, int kernel)
    {
        int c = m[i];
        switch (kernel)
        {
            case OWN:
                return c;
            case GREEN_AT_RB:
                return (8 * c + 4 * (m[i - 1] + m[i + 1] + m[i - w] + m[i + w])
                        - 2 * (m[i - 2] + m[i + 2] + m[i - 2 * w] + m[i + 2 * w]) + 8) >> 4;
            case SIDEWAYS:
                return (10 * c + 8 * (m[i - 1] + m[i + 1]) - 2 * (m[i - 2] + m[i + 2])
                        - 2 * (m[i - w - 1] + m[i - w + 1] + m[i + w - 1] + m[i + w + 1])
                        + m[i - 2 * w] + m[i + 2 * w] + 8) >> 4;
            case UPDOWN:
                return (10 * c + 8 * (m[i - w] + m[i + w]) - 2 * (m[i - 2 * w] + m[i + 2 * w])
                        - 2 * (m[i - w - 1] + m[i - w + 1] + m[i + w - 1] + m[i + w + 1])
                        + m[i - 2] + m[i + 2] + 8) >> 4;
            default:   // DIAGONAL
                return (12 * c + 4 * (m[i - w - 1] + m[i - w + 1] + m[i + w - 1] + m[i + w + 1])
                        - 3 * (m[i - 2] + m[i + 2] + m[i - 2 * w] + m[i + 2 * w]) + 8) >> 4;
        }
    }

    /** The same, for a well near the edge: neighbours outside are reflected back in. */
    private static int weightedAtEdge(ArwReader arw, short[] mosaic, int x, int y, int kernel)
    {
        int sum = 0;
        for (int[] w : WEIGHTS[kernel])
            sum += w[2] * mosaic[mirror(y + w[1], arw.height) * arw.width + mirror(x + w[0], arw.width)];
        return (sum + 8) >> 4;
    }

    /** A coordinate reflected back inside 0 .. size - 1, keeping the colour pattern (steps of 2). */
    private static int mirror(int i, int size)
    {
        if (i < 0)
            return i + 2 * ((1 - i) / 2);
        if (i >= size)
            return i - 2 * ((i - size + 2) / 2);
        return i;
    }

    /**
     * Camera colour matrices by model: XYZ (D65) to the camera's colours,
     * times 10000, as Adobe's DNG Converter has them (and LibRaw uses).
     */
    private static final java.util.Map<String, int[]> CAMERA_FROM_XYZ = new java.util.HashMap<>();
    static
    {
        CAMERA_FROM_XYZ.put("ILCE-7M4", new int[] {7460, -2365, -588, -5687, 13442, 2474, -624, 1156, 6584});
    }

    /** sRGB's (and BT.709's) red, green and blue in XYZ, D65 white. */
    private static final double[][] XYZ_FROM_SRGB = {
        {0.412453, 0.357580, 0.180423},
        {0.212671, 0.715160, 0.072169},
        {0.019334, 0.119193, 0.950227}};

    /**
     * The matrix taking a camera's white-balanced colours to linear sRGB:
     * the inverse of sRGB-to-camera, each row of that scaled so white stays
     * white (as dcraw and LibRaw do).
     *
     * @param model the camera model, as ArwReader reads it
     * @return a 3 x 3 matrix, or null for a camera not in the table
     */
    public static double[][] srgbFromCamera(String model)
    {
        int[] coefficients = CAMERA_FROM_XYZ.get(model);
        if (coefficients == null)
            return null;
        double[][] cameraFromSrgb = new double[3][3];
        for (int i = 0; i < 3; i++)
        {
            double rowSum = 0;
            for (int j = 0; j < 3; j++)
            {
                for (int k = 0; k < 3; k++)
                    cameraFromSrgb[i][j] += coefficients[3 * i + k] / 10000.0 * XYZ_FROM_SRGB[k][j];
                rowSum += cameraFromSrgb[i][j];
            }
            for (int j = 0; j < 3; j++)
                cameraFromSrgb[i][j] /= rowSum;
        }
        return invert(cameraFromSrgb);
    }

    private static double[][] invert(double[][] m)
    {
        double a = m[0][0], b = m[0][1], c = m[0][2];
        double d = m[1][0], e = m[1][1], f = m[1][2];
        double g = m[2][0], h = m[2][1], i = m[2][2];
        double det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g);
        return new double[][] {
            {(e * i - f * h) / det, (c * h - b * i) / det, (b * f - c * e) / det},
            {(f * g - d * i) / det, (a * i - c * g) / det, (c * d - a * f) / det},
            {(d * h - e * g) / det, (b * g - a * h) / det, (a * e - b * d) / det}};
    }

    /** The sRGB curve: a linear value 0 to 1 encoded, 0 to 1. */
    private static double srgbCurve(double v)
    {
        return v <= 0.0031308 ? 12.92 * v : 1.055 * Math.pow(v, 1 / 2.4) - 0.055;
    }

    /**
     * Turns the camera's linear colours (from {@link #demosaic}) into sRGB:
     * the colour matrix, values outside 0 to 1 clipped, then the sRGB curve,
     * as 16-bit values.
     *
     * @param camera {red, green, blue} from demosaic
     * @param top the full-scale value of those (whiteLevel - blackLevel)
     * @param srgbFromCamera the matrix, from {@link #srgbFromCamera}
     * @return {red, green, blue}, 0 to 65535 kept in shorts (read with &amp; 0xffff)
     */
    public static short[][] toSrgb(short[][] camera, int top, double[][] srgbFromCamera)
    {
        int n = camera[0].length;
        SrgbConverter converter = new SrgbConverter(srgbFromCamera, top);
        short[][] out = new short[3][n];
        IntStream.range(0, n).parallel().forEach(p ->
                converter.convert(camera[0][p], camera[1][p], camera[2][p], out, p));
        return out;
    }

    /**
     * The colour matrix and sRGB curve in integer arithmetic: the matrix in
     * fixed point (a linear value of 1 is 2^40), the curve a table of 65537
     * points, interpolated between them (within 0.01 of an output step of
     * the curve itself).
     */
    private static final class SrgbConverter
    {
        private static final long ONE = 1L << 40;
        private static final int STEPS = 1 << 16;
        private final int[][] matrix = new int[3][3];
        private final int[] curve = new int[STEPS + 1];   // output times 256

        SrgbConverter(double[][] srgbFromCamera, int top)
        {
            for (int c = 0; c < 3; c++)
                for (int k = 0; k < 3; k++)
                    matrix[c][k] = (int) Math.round(srgbFromCamera[c][k] * ONE / top);   // fits: |m| < 3 * 2^40 / top
            for (int i = 0; i <= STEPS; i++)
                curve[i] = (int) Math.round(65535.0 * 256 * srgbCurve((double) i / STEPS));
        }

        /** Converts one pixel's camera colours (0 to top) into out[0..2][at]. */
        void convert(int r, int g, int b, short[][] out, int at)
        {
            for (int c = 0; c < 3; c++)
            {
                int[] m = matrix[c];
                long v = (long) m[0] * r + (long) m[1] * g + (long) m[2] * b;   // linear, ONE = full scale
                int encoded;
                if (v <= 0)
                    encoded = 0;
                else if (v >= ONE)
                    encoded = 65535;
                else
                {
                    int i = (int) (v >> 24);          // table point below (2^40 / 2^16 = 2^24 per point)
                    int f = (int) (v >> 12 & 4095);   // and how far towards the next, in 4096ths
                    long t = (long) curve[i] * (4096 - f) + (long) curve[i + 1] * f;
                    encoded = (int) ((t + (1L << 19)) >> 20);   // / 4096 / 256, rounded
                }
                out[c][at] = (short) encoded;
            }
        }
    }

    /**
     * Writes red, green and blue arrays as a 16-bit RGB PNG, each value
     * multiplied by `scale`: 1 for sRGB values from {@link #toSrgb} (marked
     * sRGB), 4 for the linear values from {@link #demosaic} (marked gamma 1).
     *
     * @param path the PNG file
     * @param rgb {red, green, blue}, each width * height, row by row
     * @param width the image width
     * @param height the image height
     * @param scale what to multiply each value by (the result must fit in 16 bits)
     * @param srgb true to mark the file sRGB, false to mark it linear (gamma 1)
     * @throws IOException if the file can't be written
     */
    public static void writePng(String path, short[][] rgb, int width, int height, int scale, boolean srgb)
            throws IOException
    {
        // The pixel data is one zlib stream, deflated in parallel: bands of rows deflated on their own,
        // each ending on a byte boundary (a sync flush), then joined, with the Adler-32 checksums combined.
        int bandRows = 64;
        int bands = (height + bandRows - 1) / bandRows;
        byte[][] deflated = new byte[bands][];
        int[] adler = new int[bands];
        long[] length = new long[bands];
        IntStream.range(0, bands).parallel().forEach(k -> {
            int first = k * bandRows, last = Math.min(height, first + bandRows);
            int lineBytes = 1 + width * 6;
            byte[] raw = new byte[(last - first) * lineBytes];
            for (int y = first; y < last; y++)
            {
                int at = (y - first) * lineBytes;
                raw[at] = 2;   // filter "up": each byte minus the one above it
                for (int x = 0; x < width; x++)
                {
                    for (int c = 0; c < 3; c++)
                    {
                        int v = (rgb[c][y * width + x] & 0xffff) * scale;
                        int above = y > 0 ? (rgb[c][(y - 1) * width + x] & 0xffff) * scale : 0;
                        raw[at + 1 + x * 6 + c * 2] = (byte) ((v >> 8) - (above >> 8));
                        raw[at + 2 + x * 6 + c * 2] = (byte) (v - above);
                    }
                }
            }
            java.util.zip.Adler32 sum = new java.util.zip.Adler32();
            sum.update(raw, 0, raw.length);
            adler[k] = (int) sum.getValue();
            length[k] = raw.length;

            Deflater deflater = new Deflater(6, true);   // raw deflate: the zlib wrapper is added once
            deflater.setInput(raw);
            ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length / 2);
            byte[] buffer = new byte[1 << 16];
            if (k == bands - 1)
            {
                deflater.finish();
                while (!deflater.finished())
                    out.write(buffer, 0, deflater.deflate(buffer));
            }
            else
            {
                int n;
                do
                {
                    n = deflater.deflate(buffer, 0, buffer.length, Deflater.SYNC_FLUSH);
                    out.write(buffer, 0, n);
                }
                while (n == buffer.length || !deflater.needsInput());
            }
            deflater.end();
            deflated[k] = out.toByteArray();
        });
        int checksum = adler[0];
        for (int k = 1; k < bands; k++)
            checksum = adler32Combine(checksum, adler[k], length[k]);

        try (DataOutputStream out = new DataOutputStream(new java.io.BufferedOutputStream(new FileOutputStream(path), 1 << 20)))
        {
            out.write(new byte[] {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'});
            ByteArrayOutputStream header = new ByteArrayOutputStream();
            DataOutputStream h = new DataOutputStream(header);
            h.writeInt(width);
            h.writeInt(height);
            h.writeByte(16);   // bits per channel
            h.writeByte(2);    // RGB
            h.writeByte(0);    // compression: deflate
            h.writeByte(0);    // filtering: adaptive (per line)
            h.writeByte(0);    // not interlaced
            chunk(out, "IHDR", header.toByteArray());
            if (srgb)
            {
                chunk(out, "sRGB", new byte[] {0});   // perceptual rendering intent
                chunk(out, "gAMA", new byte[] {0, 0, (byte) 0xb1, (byte) 0x8f});   // 45455, for readers without sRGB
            }
            else
                chunk(out, "gAMA", new byte[] {0, 1, (byte) 0x86, (byte) 0xa0});   // 100000: gamma 1, linear

            // One IDAT chunk per band (the zlib header in the first, the checksum in the last).
            for (int k = 0; k < bands; k++)
            {
                ByteArrayOutputStream data = new ByteArrayOutputStream(deflated[k].length + 6);
                if (k == 0)
                {
                    data.write(0x78);   // zlib: deflate, 32K window
                    data.write(0x9c);   // default compression; header check
                }
                data.write(deflated[k]);
                if (k == bands - 1)
                    new DataOutputStream(data).writeInt(checksum);
                chunk(out, "IDAT", data.toByteArray());
            }
            chunk(out, "IEND", new byte[0]);
        }
    }

    /** The Adler-32 of two pieces of data joined, from theirs (as zlib's adler32_combine). */
    private static int adler32Combine(int adler1, int adler2, long length2)
    {
        final long base = 65521;
        long remainder = length2 % base;
        long sum1 = adler1 & 0xffffL;
        long sum2 = remainder * sum1 % base;
        sum1 += (adler2 & 0xffffL) + base - 1;
        sum2 += ((adler1 >>> 16) & 0xffffL) + ((adler2 >>> 16) & 0xffffL) + base - remainder;
        if (sum1 >= base)
            sum1 -= base;
        if (sum1 >= base)
            sum1 -= base;
        if (sum2 >= base << 1)
            sum2 -= base << 1;
        if (sum2 >= base)
            sum2 -= base;
        return (int) (sum1 | sum2 << 16);
    }

    private static void chunk(DataOutputStream out, String type, byte[] data) throws IOException
    {
        byte[] name = type.getBytes("US-ASCII");
        CRC32 crc = new CRC32();
        crc.update(name);
        crc.update(data);
        out.writeInt(data.length);
        out.write(name);
        out.write(data);
        out.writeInt((int) crc.getValue());
    }

    /**
     * java ArwDemosaic file.ARW out.png [--linear] [--no-white-balance]:
     * demosaics an ARW into a 16-bit PNG, in sRGB (the camera's colour
     * matrix and the sRGB curve), or with --linear in the camera's own
     * linear colours (values times 4); with the camera's white balance unless
     * told not to.
     *
     * @param args the ARW file, the PNG to write, and the options
     * @throws IOException if a file can't be read or written
     */
    public static void main(String[] args) throws IOException
    {
        if (args.length < 2)
        {
            System.out.println("Usage: java ArwDemosaic file.ARW out.png [--linear] [--no-white-balance]");
            return;
        }
        boolean linear = false, balance = true;
        for (int i = 2; i < args.length; i++)
        {
            if (args[i].equals("--linear"))
                linear = true;
            else if (args[i].equals("--no-white-balance"))
                balance = false;
            else
            {
                System.out.println("Unknown option " + args[i]);
                return;
            }
        }
        long start = System.nanoTime();
        ArwReader arw = ArwReader.read(args[0]);
        double[][] matrix = srgbFromCamera(arw.model);
        if (!linear && matrix == null)
        {
            System.out.println(args[0] + ": no colour matrix for " + arw.model + "; use --linear for the camera's own colours");
            return;
        }
        long read = System.nanoTime();
        short[][] rgb = demosaic(arw, balance ? arw.whiteBalance : null, linear ? null : matrix);
        long converted = System.nanoTime();
        writePng(args[1], rgb, arw.cropWidth, arw.cropHeight, linear ? 4 : 1, !linear);
        long written = System.nanoTime();
        System.out.printf("%s: %d x %d, %s, white balance %s; read %.2f s, demosaic %.2f s, png %.2f s%n",
                args[1], arw.cropWidth, arw.cropHeight, linear ? "camera colours, linear" : "sRGB",
                balance && arw.whiteBalance != null
                        ? String.format("red %.4f blue %.4f", arw.whiteBalance[0], arw.whiteBalance[2]) : "none",
                (read - start) / 1e9, (converted - read) / 1e9, (written - converted) / 1e9);
    }
}
