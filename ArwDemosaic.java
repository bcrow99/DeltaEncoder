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
 * The steps: take off the black level, optionally apply the camera's white
 * balance, clip at the full-well value, and fill in each well's two missing
 * colours by Malvar, He and Cutler's gradient-corrected interpolation (2004):
 * the neighbours of the colour wanted, corrected by how the well's own colour
 * changes around it, with fixed 5 x 5 weights. The result of
 * {@link #demosaic} is the camera's own linear colours, over the camera's
 * crop, as three arrays of shorts holding 0 to whiteLevel - blackLevel
 * (15871 on the A7 IV, so about 14 bits).
 * <p>
 * By default nothing else is done to the values: no white balance, no colour
 * matrix, no curve, which is also what compresses best (white balance alone
 * stretches red and blue by about 2). What's needed to show them right goes
 * into the PNG instead ({@link #writePng}): an ICC colour profile (the
 * camera's colour matrix, with the white balance folded in, and a linear
 * curve), which colour-managed programs such as Photoshop use to display the
 * image correctly, and text entries with the camera model, levels, white
 * balance and matrices for other programs.
 * <p>
 * {@link #toSrgb}, or {@link #demosaic} given a matrix, instead turns them
 * into standard sRGB: the camera's colour matrix and the sRGB curve, as
 * 16-bit values (0 to 65535, kept in shorts: read them with {@code & 0xffff}).
 * Sixteen bits keep every step of the 14-bit data: the curve stretches the
 * shadows (one raw step there is about 50 output steps) and compresses the
 * highlights (about 2).
 */
public class ArwDemosaic
{
    private ArwDemosaic()
    {
    }

    /**
     * Demosaics raw values (an ARW's, or a DNG's) into the camera's linear colours.
     *
     * @param arw the raw values, as read
     * @param whiteBalance red, green and blue multipliers (green 1), or null
     *                     for none; arw.whiteBalance is the camera's
     * @return {red, green, blue}, each arw.cropWidth * arw.cropHeight, row by
     *         row, 0 to arw.whiteLevel - arw.blackLevel
     */
    public static short[][] demosaic(MosaicMapper arw, double[] whiteBalance)
    {
        return demosaic(arw, whiteBalance, null);
    }

    /**
     * Demosaics raw values, and if given a colour matrix turns them into
     * sRGB in the same pass (as {@link #toSrgb} would).
     *
     * @param arw the raw values, as read
     * @param whiteBalance red, green and blue multipliers (green 1), or null for none
     * @param srgbFromCamera the matrix from {@link #srgbFromCamera}, or null for
     *                       the camera's linear colours
     * @return {red, green, blue}, each arw.cropWidth * arw.cropHeight, row by
     *         row: linear 0 to arw.whiteLevel - arw.blackLevel, or sRGB 0 to
     *         65535 kept in shorts (read with &amp; 0xffff)
     */
    public static short[][] demosaic(MosaicMapper arw, double[] whiteBalance, double[][] srgbFromCamera)
    {
        int width = arw.width(), height = arw.height();
        int top = arw.whiteLevel() - arw.blackLevel();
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

        int outWidth = arw.cropWidth(), outHeight = arw.cropHeight(), cropLeft = arw.cropLeft(), cropTop = arw.cropTop();
        short[][] rgb = new short[3][outWidth * outHeight];
        IntStream.range(0, outHeight).parallel().forEach(row -> {
            int y = cropTop + row;
            boolean rowInside = y >= 2 && y < height - 2;
            for (int col = 0; col < outWidth; col++)
            {
                int x = cropLeft + col;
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
                    r = weightedAtEdge(width, height, mosaic, x, y, redKernel[p]);
                    g = weightedAtEdge(width, height, mosaic, x, y, greenKernel[p]);
                    b = weightedAtEdge(width, height, mosaic, x, y, blueKernel[p]);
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
    private static short[] balancedMosaic(MosaicMapper arw, double[] whiteBalance)
    {
        int width = arw.width(), height = arw.height();
        int top = arw.whiteLevel() - arw.blackLevel();
        short[] data = arw.data();
        int[] multiplier = new int[4];   // times 4096, for each position of the 2 x 2 pattern
        for (int p = 0; p < 4; p++)
        {
            double m = whiteBalance != null ? whiteBalance[arw.colorAt(p & 1, p >> 1).ordinal()] : 1;
            multiplier[p] = (int) Math.round(m * 4096);
        }
        short[] mosaic = new short[width * height];
        IntStream.range(0, height).parallel().forEach(y -> {
            int m0 = multiplier[(y & 1) * 2], m1 = multiplier[(y & 1) * 2 + 1];
            int black = arw.blackLevel();
            for (int x = 0, i = y * width; x < width; x++, i++)
            {
                int v = ((data[i] - black) * ((x & 1) == 0 ? m0 : m1) + 2048) >> 12;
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
    private static int kernel(MosaicMapper arw, int x, int y, ArwReader.CfaColor want)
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
    private static int weightedAtEdge(int width, int height, short[] mosaic, int x, int y, int kernel)
    {
        int sum = 0;
        for (int[] w : WEIGHTS[kernel])
            sum += w[2] * mosaic[mirror(y + w[1], height) * width + mirror(x + w[0], width)];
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
     * times 10000, as Adobe's DNG Converter has them; Sony's cameras, from
     * LibRaw's table (src/tables/colordata.cpp), in its order. As in LibRaw, a
     * model takes the first entry its name starts with, so "DSC-RX100M" covers
     * the RX100 II to V, and the RX100 VI's own entry comes before it. (The
     * DSC-F828, with four colours, is left out.)
     */
    private static final Matrix[] CAMERA_FROM_XYZ = {
        new Matrix("DSC-R1", 8512, -2641, -694, -8042, 15670, 2526, -1821, 2117, 7414),
        new Matrix("DSC-V3", 7511, -2571, -692, -7894, 15088, 3060, -948, 1111, 8128),
        new Matrix("DSC-HX9", 13076, -5686, -1481, -4027, 12851, 1251, -167, 725, 4937),
        new Matrix("ZV-1", 8280, -2987, -703, -3531, 11645, 2133, -550, 1542, 5312),
        new Matrix("ZV-E10M2", 6972, -2408, -600, -4330, 12101, 2515, -388, 1277, 5847),
        new Matrix("ZV-E10", 6355, -2067, -490, -3653, 11542, 2400, -406, 1258, 5506),
        new Matrix("ZV-E1", 6912, -2127, -469, -4470, 12175, 2587, -398, 1478, 6492),
        new Matrix("DSC-RX100M7", 10315, -4390, -937, -4859, 12734, 2365, -734, 1537, 5997),
        new Matrix("DSC-RX100M6", 7325, -2321, -596, -3494, 11674, 2055, -668, 1562, 5031),
        new Matrix("DSC-RX100M5A", 11176, -4700, -965, -4004, 12184, 2032, -763, 1726, 5876),
        new Matrix("DSC-RX100M", 6596, -2079, -562, -4782, 13016, 1933, -970, 1581, 5181),
        new Matrix("DSC-RX100", 8651, -2754, -1057, -3464, 12207, 1373, -568, 1398, 4434),
        new Matrix("DSC-RX10M4", 7699, -2566, -629, -2967, 11270, 1928, -378, 1286, 4807),
        new Matrix("DSC-RX10", 6679, -1825, -745, -5047, 13256, 1953, -1580, 2422, 5183),
        new Matrix("DSC-RX1RM3", 9034, -3490, -777, -4004, 11841, 2448, -484, 1352, 5552),
        new Matrix("DSC-RX1RM2", 6629, -1900, -483, -4618, 12349, 2550, -622, 1381, 6514),
        new Matrix("DSC-RX1R", 6344, -1612, -462, -4863, 12477, 2681, -865, 1786, 6899),
        new Matrix("DSC-RX1", 6344, -1612, -462, -4863, 12477, 2681, -865, 1786, 6899),
        new Matrix("DSC-RX0", 9396, -3507, -843, -2497, 11111, 1572, -343, 1355, 5089),
        new Matrix("DSLR-A290", 6038, -1484, -579, -9145, 16746, 2512, -875, 746, 7218),
        new Matrix("DSLR-A2", 9847, -3091, -928, -8485, 16345, 2225, -715, 595, 7103),
        new Matrix("DSLR-A300", 9847, -3091, -928, -8485, 16345, 2225, -715, 595, 7103),
        new Matrix("DSLR-A330", 9847, -3091, -929, -8485, 16346, 2225, -714, 595, 7103),
        new Matrix("DSLR-A3", 6038, -1484, -579, -9145, 16746, 2512, -875, 746, 7218),
        new Matrix("DSLR-A450", 4950, -580, -103, -5228, 12542, 3029, -709, 1435, 7371),
        new Matrix("DSLR-A580", 5932, -1492, -411, -4813, 12285, 2856, -741, 1524, 6739),
        new Matrix("DSLR-A500", 6046, -1127, -278, -5574, 13076, 2786, -691, 1419, 7625),
        new Matrix("DSLR-A5", 4950, -580, -103, -5228, 12542, 3029, -709, 1435, 7371),
        new Matrix("DSLR-A700", 5775, -805, -359, -8574, 16295, 2391, -1943, 2341, 7249),
        new Matrix("DSLR-A850", 5413, -1162, -365, -5665, 13098, 2866, -608, 1179, 8440),
        new Matrix("DSLR-A900", 5209, -1072, -397, -8845, 16120, 2919, -1618, 1803, 8654),
        new Matrix("DSLR-A", 5209, -1072, -397, -8845, 16120, 2919, -1618, 1803, 8654),
        new Matrix("ILCA-68", 6435, -1903, -536, -4722, 12449, 2550, -663, 1363, 6517),
        new Matrix("ILCA-77M2", 5991, -1732, -443, -4100, 11989, 2381, -704, 1467, 5992),
        new Matrix("ILCA-99M2", 6660, -1918, -471, -4613, 12398, 2485, -649, 1433, 6447),
        new Matrix("ILCE-1M2", 10058, -4074, -932, -4777, 12731, 2274, -544, 1282, 6102),
        new Matrix("ILCE-1", 8161, -2947, -739, -4811, 12668, 2389, -437, 1229, 6524),
        new Matrix("ILCE-7RM6", 11765, -5595, -1192, -3689, 11507, 2485, 51, 681, 5731),
        new Matrix("ILCE-7RM5", 8200, -2976, -719, -4296, 12053, 2532, -429, 1282, 5774),
        new Matrix("ILCE-7RM4", 7662, -2686, -660, -5240, 12965, 2530, -796, 1508, 6167),
        new Matrix("ILCE-7RM3", 6640, -1847, -503, -5238, 13010, 2474, -993, 1673, 6527),
        new Matrix("ILCE-7RM2", 6629, -1900, -483, -4618, 12349, 2550, -622, 1381, 6514),
        new Matrix("ILCE-7R", 4913, -541, -202, -6130, 13513, 2906, -1564, 2151, 7183),
        new Matrix("ILCE-7SM3", 6912, -2127, -469, -4470, 12175, 2587, -398, 1478, 6492),
        new Matrix("ILCE-7S", 5838, -1430, -246, -3497, 11477, 2297, -748, 1885, 5778),
        new Matrix("ILCE-7CR", 8200, -2976, -719, -4296, 12053, 2532, -429, 1282, 5774),
        new Matrix("ILCE-7CM2", 7460, -2365, -588, -5687, 13442, 2474, -624, 1156, 6584),
        new Matrix("ILCE-7C", 7374, -2389, -551, -5435, 13162, 2519, -1006, 1795, 6552),
        new Matrix("ILCE-7M5", 9089, -3577, -787, -3563, 11326, 2557, -114, 928, 5904),
        new Matrix("ILCE-7M4", 7460, -2365, -588, -5687, 13442, 2474, -624, 1156, 6584),
        new Matrix("ILCE-7M3", 7374, -2389, -551, -5435, 13162, 2519, -1006, 1795, 6552),
        new Matrix("ILCE-7", 5271, -712, -347, -6153, 13653, 2763, -1601, 2366, 7242),
        new Matrix("ILCE-9M3", 9811, -3908, -752, -3704, 11577, 2417, -73, 950, 5980),
        new Matrix("ILCE-9", 6389, -1703, -378, -4562, 12265, 2587, -670, 1489, 6550),
        new Matrix("ILCE-6100", 7657, -2847, -607, -4083, 11966, 2389, -684, 1418, 5844),
        new Matrix("ILCE-6300", 5973, -1695, -419, -3826, 11797, 2293, -639, 1398, 5789),
        new Matrix("ILCE-6400", 7657, -2847, -607, -4083, 11966, 2389, -684, 1418, 5844),
        new Matrix("ILCE-6500", 5973, -1695, -419, -3826, 11797, 2293, -639, 1398, 5789),
        new Matrix("ILCE-6600", 7657, -2847, -607, -4083, 11966, 2389, -684, 1418, 5844),
        new Matrix("ILCE-6700", 6972, -2408, -600, -4330, 12101, 2515, -388, 1277, 5847),
        new Matrix("ILCE-", 5991, -1456, -455, -4764, 12135, 2980, -707, 1425, 6701),
        new Matrix("ILME-FX2", 7460, -2365, -588, -5687, 13442, 2474, -624, 1156, 6584),
        new Matrix("ILME-FX30", 6972, -2408, -600, -4330, 12101, 2515, -388, 1277, 5847),
        new Matrix("ILME-FX3", 6912, -2127, -469, -4470, 12175, 2587, -398, 1478, 6492),
        new Matrix("ILX-LR1", 8200, -2976, -719, -4296, 12053, 2532, -429, 1282, 5774),
        new Matrix("NEX-5N", 5991, -1456, -455, -4764, 12135, 2980, -707, 1425, 6701),
        new Matrix("NEX-5R", 6129, -1545, -418, -4930, 12490, 2743, -977, 1693, 6615),
        new Matrix("NEX-5T", 6129, -1545, -418, -4930, 12490, 2743, -977, 1693, 6615),
        new Matrix("NEX-5", 6549, -1550, -436, -4880, 12435, 2753, -854, 1868, 6976),
        new Matrix("NEX-3N", 6129, -1545, -418, -4930, 12490, 2743, -977, 1693, 6615),
        new Matrix("NEX-3", 6549, -1550, -436, -4880, 12435, 2753, -854, 1868, 6976),
        new Matrix("NEX-6", 6129, -1545, -418, -4930, 12490, 2743, -977, 1693, 6615),
        new Matrix("NEX-7", 5491, -1192, -363, -4951, 12342, 2948, -911, 1722, 7192),
        new Matrix("NEX-VG30", 6129, -1545, -418, -4930, 12490, 2743, -977, 1693, 6615),
        new Matrix("NEX-VG900", 6344, -1612, -462, -4863, 12477, 2681, -865, 1786, 6899),
        new Matrix("NEX-", 5991, -1456, -455, -4764, 12135, 2980, -707, 1425, 6701),
        new Matrix("SLT-A33", 6069, -1221, -366, -5221, 12779, 2734, -1024, 2066, 6834),
        new Matrix("SLT-A35", 5986, -1618, -415, -4557, 11820, 3120, -681, 1404, 6971),
        new Matrix("SLT-A37", 5991, -1456, -455, -4764, 12135, 2980, -707, 1425, 6701),
        new Matrix("SLT-A55", 5932, -1492, -411, -4813, 12285, 2856, -741, 1524, 6739),
        new Matrix("SLT-A5", 5991, -1456, -455, -4764, 12135, 2980, -707, 1425, 6701),
        new Matrix("SLT-A65", 5491, -1192, -363, -4951, 12342, 2948, -911, 1722, 7192),
        new Matrix("SLT-A77", 5491, -1192, -363, -4951, 12342, 2948, -911, 1722, 7192),
        new Matrix("SLT-A99", 6344, -1612, -462, -4863, 12477, 2681, -865, 1786, 6899),
        new Matrix("SLT-A", 5986, -1618, -415, -4557, 11820, 3120, -681, 1404, 6971),
        new Matrix("MODEL-NAME", 5491, -1192, -363, -4951, 12342, 2948, -911, 1722, 7192)
    };

    /** A camera's entry in the table: the start of its model name, and its 9 numbers. */
    private static class Matrix
    {
        final String model;
        final int[]  coefficients;

        Matrix(String model, int... coefficients)
        {
            this.model        = model;
            this.coefficients = coefficients;
        }
    }

    /** The table's matrix for a model: the first entry the name starts with; null if none. */
    private static int[] tableEntry(String model)
    {
        if (model == null)
            return null;
        for (Matrix entry : CAMERA_FROM_XYZ)
            if (model.startsWith(entry.model))
                return entry.coefficients.clone();
        return null;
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
        int[] coefficients = tableEntry(model);
        if (coefficients == null)
            return null;
        double[] cameraFromXyz = new double[9];
        for (int k = 0; k < 9; k++)
            cameraFromXyz[k] = coefficients[k] / 10000.0;
        return srgbFromCamera(cameraFromXyz);
    }

    /**
     * The same, from a camera colour matrix itself (XYZ, D65, to the
     * camera's colours; such as a DNG's ColorMatrix).
     *
     * @param cameraFromXyz the matrix, row by row (9 numbers)
     * @return a 3 x 3 matrix
     */
    public static double[][] srgbFromCamera(double[] cameraFromXyz)
    {
        double[][] cameraFromSrgb = new double[3][3];
        for (int i = 0; i < 3; i++)
        {
            double rowSum = 0;
            for (int j = 0; j < 3; j++)
            {
                for (int k = 0; k < 3; k++)
                    cameraFromSrgb[i][j] += cameraFromXyz[3 * i + k] * XYZ_FROM_SRGB[k][j];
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

    /**
     * The camera's colour matrix as the table has it: XYZ (D65) to the
     * camera's colours, times 10000, row by row.
     *
     * @param model the camera model, as ArwReader reads it
     * @return 9 numbers, or null for a camera not in the table
     */
    public static int[] cameraFromXyz(String model)
    {
        return tableEntry(model);
    }

    /** Bradford adaptation from D65 to D50, the white of ICC profiles. */
    private static final double[][] D50_FROM_D65 = {
        {1.0478112, 0.0228866, -0.0501270},
        {0.0295424, 0.9904844, -0.0170491},
        {-0.0092345, 0.0150436, 0.7521316}};

    /**
     * An ICC colour profile (version 2.1, matrix and linear curves) for the
     * values as written: what a PNG value of 0 to 65535 in each channel means
     * in colour. Colour-managed programs use it to show the image right.
     *
     * @param srgbFromCamera the matrix from {@link #srgbFromCamera}
     * @param whiteBalance the white balance still to be applied to the values
     *                     (red, green, blue), or null if it has been
     * @param fullScale the PNG value of the camera's full scale (top * scale)
     * @param description the profile's name
     * @return the profile
     */
    public static byte[] iccProfile(double[][] srgbFromCamera, double[] whiteBalance, int fullScale, String description)
    {
        // PNG value v (0 to 1) -> balanced camera value -> linear sRGB -> XYZ D65 -> XYZ D50.
        double[] balance = whiteBalance != null ? whiteBalance : new double[] {1, 1, 1};
        double toCamera = 65535.0 / fullScale;
        double[][] xyz = multiply(D50_FROM_D65, multiply(XYZ_FROM_SRGB, srgbFromCamera));
        double[][] columns = new double[3][3];   // columns[c] = XYZ of channel c at 1
        for (int c = 0; c < 3; c++)
            for (int k = 0; k < 3; k++)
                columns[c][k] = xyz[k][c] * balance[c] * toCamera;

        java.nio.ByteBuffer icc = java.nio.ByteBuffer.allocate(1024);
        String[] tags = {"desc", "cprt", "wtpt", "rXYZ", "gXYZ", "bXYZ", "rTRC", "gTRC", "bTRC"};
        int tableAt = 128, dataAt = tableAt + 4 + 12 * tags.length;
        icc.position(dataAt);
        int[][] where = new int[tags.length][2];
        // desc: textDescriptionType (ASCII name, empty Unicode and ScriptCode parts)
        where[0][0] = icc.position();
        byte[] name = (description + "\0").getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        icc.put("desc".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(0).putInt(name.length).put(name);
        icc.putInt(0).putInt(0).putShort((short) 0).put((byte) 0).put(new byte[67]);
        where[0][1] = icc.position() - where[0][0];
        align(icc);
        // cprt: textType
        where[1][0] = icc.position();
        icc.put("text".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(0)
           .put("No copyright, use freely\0".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        where[1][1] = icc.position() - where[1][0];
        align(icc);
        // wtpt and the three columns: XYZType
        double[][] xyzTags = {{0.9642, 1.0, 0.8249}, columns[0], columns[1], columns[2]};
        for (int t = 0; t < 4; t++)
        {
            where[2 + t][0] = icc.position();
            icc.put("XYZ ".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(0);
            for (double v : xyzTags[t])
                icc.putInt((int) Math.round(v * 65536));
            where[2 + t][1] = 20;
        }
        // one linear curve (curveType with no points), shared by all three channels
        int curveAt = icc.position();
        icc.put("curv".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(0).putInt(0);
        for (int t = 6; t < 9; t++)
        {
            where[t][0] = curveAt;
            where[t][1] = 12;
        }
        int size = icc.position();

        // the header
        icc.putInt(0, size);
        icc.putInt(8, 0x02100000);   // version 2.1
        putAscii(icc, 12, "mntrRGB XYZ ");   // display class, RGB data, XYZ connection space
        icc.putShort(24, (short) 2026).putShort(26, (short) 1).putShort(28, (short) 1);
        putAscii(icc, 36, "acsp");
        icc.putInt(68, (int) Math.round(0.9642 * 65536)).putInt(72, 65536).putInt(76, (int) Math.round(0.8249 * 65536));
        // the tag table
        icc.putInt(tableAt, tags.length);
        for (int t = 0; t < tags.length; t++)
        {
            putAscii(icc, tableAt + 4 + 12 * t, tags[t]);
            icc.putInt(tableAt + 8 + 12 * t, where[t][0]);
            icc.putInt(tableAt + 12 + 12 * t, where[t][1]);
        }
        return java.util.Arrays.copyOf(icc.array(), size);
    }

    private static void putAscii(java.nio.ByteBuffer b, int at, String text)
    {
        for (int i = 0; i < text.length(); i++)
            b.put(at + i, (byte) text.charAt(i));
    }

    private static void align(java.nio.ByteBuffer b)
    {
        while (b.position() % 4 != 0)
            b.put((byte) 0);
    }

    private static double[][] multiply(double[][] a, double[][] b)
    {
        double[][] c = new double[3][3];
        for (int i = 0; i < 3; i++)
            for (int j = 0; j < 3; j++)
                for (int k = 0; k < 3; k++)
                    c[i][j] += a[i][k] * b[k][j];
        return c;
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
     * multiplied by `scale`: 1 for sRGB values (marked sRGB), 4 for linear
     * values (marked gamma 1).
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
        writePng(path, rgb, width, height, scale, srgb, null, null);
    }

    /**
     * Writes red, green and blue arrays as a 16-bit RGB PNG, each value
     * multiplied by `scale`, with an ICC colour profile and text entries.
     *
     * @param path the PNG file
     * @param rgb {red, green, blue}, each width * height, row by row
     * @param width the image width
     * @param height the image height
     * @param scale what to multiply each value by (the result must fit in 16 bits)
     * @param srgb true if the values are sRGB (then marked so, and no profile is written)
     * @param iccProfile a colour profile for the values (from {@link #iccProfile}), or null
     * @param text keyword and text pairs for tEXt entries (Latin-1, keywords up to 79 characters), or null
     * @throws IOException if the file can't be written
     */
    public static void writePng(String path, short[][] rgb, int width, int height, int scale, boolean srgb,
                                byte[] iccProfile, java.util.Map<String, String> text) throws IOException
    {
        writePng(path, rgb, width, height, scale, srgb, iccProfile, text, 16);
    }

    /**
     * The same, in 8 or 16 bits a channel (for 8, the values times scale
     * must fit in 8 bits).
     *
     * @param path the PNG file
     * @param rgb {red, green, blue}, each width * height, row by row
     * @param width the image width
     * @param height the image height
     * @param scale what to multiply each value by
     * @param srgb true if the values are sRGB (then marked so, and no profile is written)
     * @param iccProfile a colour profile for the values (from {@link #iccProfile}), or null
     * @param text keyword and text pairs for tEXt entries, or null
     * @param bits 8 or 16, the bits a channel
     * @throws IOException if the file can't be written
     */
    public static void writePng(String path, short[][] rgb, int width, int height, int scale, boolean srgb,
                                byte[] iccProfile, java.util.Map<String, String> text, int bits) throws IOException
    {
        int sampleBytes = bits / 8;
        // The pixel data is one zlib stream, deflated in parallel: bands of rows deflated on their own,
        // each ending on a byte boundary (a sync flush), then joined, with the Adler-32 checksums combined.
        int bandRows = 64;
        int bands = (height + bandRows - 1) / bandRows;
        byte[][] deflated = new byte[bands][];
        int[] adler = new int[bands];
        long[] length = new long[bands];
        IntStream.range(0, bands).parallel().forEach(k -> {
            int first = k * bandRows, last = Math.min(height, first + bandRows);
            int lineBytes = 1 + width * 3 * sampleBytes;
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
                        if (sampleBytes == 1)
                            raw[at + 1 + x * 3 + c] = (byte) (v - above);
                        else
                        {
                            raw[at + 1 + x * 6 + c * 2] = (byte) ((v >> 8) - (above >> 8));
                            raw[at + 2 + x * 6 + c * 2] = (byte) (v - above);
                        }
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
            h.writeByte(bits);   // bits per channel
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
            {
                chunk(out, "gAMA", new byte[] {0, 1, (byte) 0x86, (byte) 0xa0});   // 100000: gamma 1, linear
                if (iccProfile != null)
                {
                    ByteArrayOutputStream icc = new ByteArrayOutputStream();
                    icc.write("Camera RGB".getBytes("ISO-8859-1"));
                    icc.write(0);   // end of the name
                    icc.write(0);   // compression: deflate
                    try (java.util.zip.DeflaterOutputStream z = new java.util.zip.DeflaterOutputStream(icc))
                    {
                        z.write(iccProfile);
                    }
                    chunk(out, "iCCP", icc.toByteArray());
                }
            }
            if (text != null)
            {
                for (java.util.Map.Entry<String, String> entry : text.entrySet())
                {
                    ByteArrayOutputStream t = new ByteArrayOutputStream();
                    t.write(entry.getKey().getBytes("ISO-8859-1"));
                    t.write(0);
                    t.write(entry.getValue().getBytes("ISO-8859-1"));
                    chunk(out, "tEXt", t.toByteArray());
                }
            }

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

    /** What {@link #convert} writes: the camera's colours as they are. */
    public static final int CAMERA = 0;
    /** What {@link #convert} writes: the camera's colours, white-balanced. */
    public static final int WHITE_BALANCED = 1;
    /** What {@link #convert} writes: standard sRGB. */
    public static final int SRGB = 2;
    /** What {@link #convert} writes: standard sRGB in 8 bits (SRGB's values, rounded), as a JPEG holds. */
    public static final int SRGB8 = 3;
    /** Names for CAMERA, WHITE_BALANCED, SRGB and SRGB8. */
    public static final String[] OUTPUT_NAMES = {
        "Camera colours, linear (nothing applied)", "Camera colours, linear, white-balanced", "sRGB (white balance, colour matrix, sRGB curve)",
        "sRGB in 8 bits (as a JPEG holds)"};

    /**
     * sRGB's 16-bit values rounded to 8 bits (0 to 65535 to 0 to 255), for
     * SRGB8.
     *
     * @param rgb {red, green, blue}, 16-bit values
     * @return the 8-bit values, in new arrays
     */
    public static short[][] toEightBits(short[][] rgb)
    {
        short[][] out = new short[rgb.length][];
        for (int c = 0; c < rgb.length; c++)
        {
            short[] from = rgb[c], to = new short[from.length];
            for (int i = 0; i < from.length; i++)
                to[i] = (short) (((from[i] & 0xffff) * 255 + 32767) / 65535);
            out[c] = to;
        }
        return out;
    }

    /**
     * Demosaics an ARW (already read) into a 16-bit PNG, with an ICC profile
     * and text entries saying what its values are.
     *
     * @param arw    the raw values, as read
     * @param path   the PNG to write
     * @param output CAMERA, WHITE_BALANCED, SRGB or SRGB8
     * @return what was written, in words
     * @throws IOException if the PNG can't be written, or the file lacks what the output needs
     *                     (a colour matrix for SRGB and SRGB8, a white balance for all but CAMERA)
     */
    public static String convert(ArwReader arw, String path, int output) throws IOException
    {
        return convert(arw, path, output, false);
    }

    /**
     * The same, turned upright if asked (by the file's Orientation tag).
     *
     * @param arw     the raw values, as read
     * @param path    the PNG to write
     * @param output  CAMERA, WHITE_BALANCED, SRGB or SRGB8
     * @param upright true to turn the image as the camera says it was held
     * @return what was written, in words
     * @throws IOException if the PNG can't be written, or the file lacks what the output needs
     */
    public static String convert(ArwReader arw, String path, int output, boolean upright) throws IOException
    {
        boolean srgb = output == SRGB || output == SRGB8, balance = output == WHITE_BALANCED, eight = output == SRGB8;
        double[][] matrix = srgbFromCamera(arw.model);
        if (srgb && matrix == null)
            throw new IOException("no colour matrix for " + arw.model + "; the camera's own colours can still be written");
        if ((srgb || balance) && arw.whiteBalance == null)
            throw new IOException("the file has no white balance to apply");
        short[][] rgb = demosaic(arw, srgb || balance ? arw.whiteBalance : null, srgb ? matrix : null);

        int top = arw.whiteLevel - arw.blackLevel;
        int scale = srgb ? 1 : 4;
        java.util.Map<String, String> text = new java.util.LinkedHashMap<>();
        text.put("Source", arw.model);
        text.put("Software", "ArwDemosaic (DeltaEncoder)");
        arw.exif.putText(text);
        text.put("Description", eight ? "sRGB, 8-bit: camera white balance, colour matrix and sRGB curve applied; the 16-bit values rounded"
                : srgb ? "sRGB, 16-bit: camera white balance, colour matrix and sRGB curve applied"
                : "Camera RGB, linear, demosaiced; black level subtracted"
                  + (balance ? ", camera white balance applied" : ", no white balance applied")
                  + "; PNG value = camera value x " + scale);
        text.put("PNG value per camera value", Integer.toString(scale));
        text.put("White balance applied", srgb || balance ? "yes" : "no");
        text.put("Raw black level", Integer.toString(arw.blackLevel));
        text.put("Raw white level", Integer.toString(arw.whiteLevel));
        if (arw.whiteBalance != null)
            text.put("Camera white balance", String.format(java.util.Locale.ROOT, "%.6f %.6f %.6f",
                    arw.whiteBalance[0], arw.whiteBalance[1], arw.whiteBalance[2]));
        int[] cameraFromXyz = cameraFromXyz(arw.model);
        if (cameraFromXyz != null)
        {
            StringBuilder m = new StringBuilder();
            for (int v : cameraFromXyz)
                m.append(m.length() > 0 ? " " : "").append(v);
            text.put("Camera from XYZ (D65) x 10000", m.toString());
            StringBuilder t = new StringBuilder();
            for (double[] row : matrix)
                for (double v : row)
                    t.append(t.length() > 0 ? " " : "").append(String.format(java.util.Locale.ROOT, "%.6f", v));
            text.put("Linear sRGB from white-balanced camera RGB", t.toString());
        }
        byte[] profile = null;
        if (!srgb && matrix != null)
            profile = iccProfile(matrix, balance ? null : arw.whiteBalance, top * scale,
                    arw.model + " camera RGB, linear" + (balance ? ", white-balanced" : ""));
        int width = arw.cropWidth, height = arw.cropHeight;
        if (upright && arw.orientation != 1)
        {
            rgb = orient(rgb, width, height, arw.orientation);
            text.put("Orientation", "turned upright (the file's Orientation " + arw.orientation + ")");
            if (turnsSideways(arw.orientation))
            {
                width = arw.cropHeight;
                height = arw.cropWidth;
            }
        }
        if (eight)
            rgb = toEightBits(rgb);
        writePng(path, rgb, width, height, scale, srgb, profile, text, eight ? 8 : 16);
        return String.format("%s: %d x %d, %s", path, width, height,
                eight ? "sRGB, 8 bits" : srgb ? "sRGB" : balance ? "camera colours, linear, white-balanced" : "camera colours, linear");
    }

    /**
     * Whether an orientation (EXIF's, 1 to 8) swaps width and height.
     *
     * @param orientation the Orientation tag's value
     * @return true for 5 to 8
     */
    public static boolean turnsSideways(int orientation)
    {
        return orientation >= 5 && orientation <= 8;
    }

    /**
     * Turns an image as an Orientation tag (EXIF's) says, so it's upright: 2
     * mirrored left to right, 3 turned half, 4 mirrored top to bottom, 5
     * transposed, 6 turned a quarter clockwise, 7 transposed the other way,
     * 8 turned a quarter anticlockwise; 1 (or anything else) as it is.
     *
     * @param rgb         {red, green, blue}, each width * height, row by row
     * @param width       the width as stored
     * @param height      the height as stored
     * @param orientation the Orientation tag's value
     * @return the turned image (new arrays; height * width for 5 to 8), or rgb itself for 1
     */
    public static short[][] orient(short[][] rgb, int width, int height, int orientation)
    {
        if (orientation < 2 || orientation > 8)
            return rgb;
        boolean sideways = turnsSideways(orientation);
        int outWidth = sideways ? height : width, outHeight = sideways ? width : height;
        short[][] out = new short[rgb.length][width * height];
        IntStream.range(0, outHeight).parallel().forEach(y -> {
            for (int x = 0; x < outWidth; x++)
            {
                // Where (x, y) of the upright image is in the stored one.
                int sx, sy;
                switch (orientation)
                {
                    case 2: sx = width - 1 - x; sy = y; break;
                    case 3: sx = width - 1 - x; sy = height - 1 - y; break;
                    case 4: sx = x; sy = height - 1 - y; break;
                    case 5: sx = y; sy = x; break;
                    case 6: sx = y; sy = height - 1 - x; break;
                    case 7: sx = width - 1 - y; sy = height - 1 - x; break;
                    default: sx = width - 1 - y; sy = x; break;   // 8
                }
                for (int c = 0; c < rgb.length; c++)
                    out[c][y * outWidth + x] = rgb[c][sy * width + sx];
            }
        });
        return out;
    }

    /**
     * java ArwDemosaic file.ARW out.png [--white-balance | --srgb | --srgb8]: demosaics
     * an ARW into a 16-bit PNG. By default the camera's own linear colours,
     * with only the black level taken off (values times 4), plus an ICC
     * profile and text entries saying how to show them; --white-balance also
     * applies the camera's white balance; --srgb gives standard sRGB (white
     * balance, colour matrix and sRGB curve), and --srgb8 the same in 8 bits.
     * Demosaicer does the same in
     * a window, for ARW and DNG files and folders of them.
     *
     * @param args the ARW file, the PNG to write, and an option
     * @throws IOException if a file can't be read or written
     */
    public static void main(String[] args) throws IOException
    {
        if (args.length < 2)
        {
            System.out.println("Usage: java ArwDemosaic file.ARW out.png [--white-balance | --srgb | --srgb8]");
            return;
        }
        int output = CAMERA;
        for (int i = 2; i < args.length; i++)
        {
            if (args[i].equals("--white-balance"))
                output = WHITE_BALANCED;
            else if (args[i].equals("--srgb"))
                output = SRGB;
            else if (args[i].equals("--srgb8"))
                output = SRGB8;
            else
            {
                System.out.println("Unknown option " + args[i]);
                return;
            }
        }
        long start = System.nanoTime();
        ArwReader arw = ArwReader.read(args[0]);
        long read = System.nanoTime();
        try
        {
            String done = convert(arw, args[1], output);
            System.out.printf("%s; read %.2f s, demosaic and png %.2f s%n", done, (read - start) / 1e9, (System.nanoTime() - read) / 1e9);
        }
        catch (IOException e)
        {
            System.out.println(args[0] + ": " + e.getMessage());
        }
    }
}
