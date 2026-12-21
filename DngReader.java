import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;
import java.util.stream.IntStream;

/**
 * Reads the raw sensor values from a DNG file (Adobe's Digital Negative, as
 * phones, many cameras and Adobe's DNG Converter write), with no raw
 * library, and puts them in the form ArwDemosaic works on.
 * <p>
 * Two kinds of DNG are read:
 * <ul>
 * <li>a colour mosaic (PhotometricInterpretation CFA, a 2 x 2 red, green and
 * blue pattern), such as MotionCam's or a camera's: {@link #data}, one value
 * per well, which DngDemosaic demosaics as ArwDemosaic does an ARW;
 * <li>linear raw (PhotometricInterpretation LinearRaw), already demosaiced
 * by the camera, such as a Samsung phone's Pro mode: {@link #planes}, red,
 * green and blue at every pixel.
 * </ul>
 * The values can be stored uncompressed (8, 16 or any packed number of bits)
 * or as lossless JPEG (ITU T.81 process 14, any predictor, in strips or
 * tiles). Lossy JPEG and JPEG XL DNGs are refused.
 * <p>
 * The values are put in a standard form, as the DNG specification says to
 * read them: through the LinearizationTable if there is one, the black level
 * (BlackLevel with its repeat pattern, BlackLevelDeltaH and DeltaV) taken
 * off, and the GainMap opcodes of OpcodeList2 applied (the lens shading
 * correction phones put there for their dark corners); then scaled by 2 to
 * the {@link #shift}, the largest power of 2 that keeps the full scale within
 * 14 bits (as an ARW's), so the gains add no rounding; and clipped to 0 to
 * {@link #whiteLevel}. So the black level of what's read is 0. Only the
 * active area (ActiveArea) is kept; the crop is the DefaultCrop within it.
 * Without gain maps (or with gains of 1) the values are the file's, exactly,
 * times 2 to the shift.
 * <p>
 * What the file says about colour comes with them: the white balance
 * (AsShotNeutral) and the camera's colour matrix (the ColorMatrix for D65
 * if there's one, else the first; with CameraCalibration and AnalogBalance,
 * as the specification combines them), so no table of cameras is needed.
 * <p>
 * java DngReader file.dng prints what was read.
 */
public class DngReader implements MosaicMapper
{
    /** The width of the active area, in wells (or pixels, for linear raw). */
    public final int width;
    /** The height of the active area. */
    public final int height;
    /**
     * A mosaic's values, width * height, row by row, 0 to whiteLevel (the
     * black level taken off); null for linear raw.
     */
    public final short[] data;
    /**
     * Linear raw's red, green and blue, each width * height, row by row, 0
     * to whiteLevel (the black level taken off); null for a mosaic.
     */
    public final short[][] planes;
    /** The full scale of what's read: the file's white less black, times 2 to the shift. */
    public final int whiteLevel;
    /** How many bits the values were scaled up by (2 to the shift). */
    public final int shift;
    /** The file's black levels (BlackLevel, every value of its repeat pattern and sample). */
    public final double[] fileBlackLevels;
    /** The file's white level (the first sample's). */
    public final int fileWhiteLevel;
    /** The camera's crop within the active area (DefaultCrop). */
    public final int cropLeft, cropTop, cropWidth, cropHeight;
    /** The white balance for the shot (from AsShotNeutral): red, green, blue multipliers, green 1; null if the file doesn't say. */
    public final double[] whiteBalance;
    /** The camera's colour matrix: XYZ (D65) to the camera's colours, row by row (9 numbers); null if the file has none. */
    public final double[] cameraFromXyz;
    /** The illuminant of the colour matrix chosen (EXIF LightSource: 21 is D65, 17 standard light A), 0 if none. */
    public final int matrixIlluminant;
    /** The camera model (the Model tag; such as SM-S928U), or "". */
    public final String model;
    /** The camera's maker (the Make tag), or "". */
    public final String make;
    /** How many GainMap opcodes were applied (0 if there were none, or every gain was 1). */
    public final int gainMaps;
    /** How the values were stored, in words (such as "uncompressed, 16 bits"). */
    public final String storage;
    /**
     * How the image is turned (the Orientation tag, as in EXIF: 1 as stored,
     * 6 turned a quarter clockwise to be upright, 3 half, 8 a quarter
     * anticlockwise; 2, 4, 5 and 7 mirrored); 1 if the file doesn't say.
     */
    public final int orientation;
    /**
     * How the shot was taken (ISO, exposure time, f-number, focal length; the
     * EXIF tags, in IFD0 or the EXIF directory). For a phone camera in
     * {@link #LENSES}, the focal lengths are put right: MotionCam writes the
     * focal length in 35 mm film terms as the focal length, and no 35 mm
     * figure; here the focal length is the lens's own and the 35 mm figure
     * is filled in, as the phone's own camera app writes them.
     */
    public final Exif exif;
    /** The focal length the file gives, when it was the 35 mm figure and exif has the lens's own (0 otherwise). */
    public final double focalLengthWritten;

    /**
     * Phone cameras' focal lengths, as the phones' own camera apps write
     * them: the model (or the start of its model numbers), the f-number, the
     * focal length (mm), and in 35 mm film terms (mm). On these phones each
     * camera has an f-number of its own.
     */
    private static final Object[][] LENSES = {
        // Galaxy S24 Ultra: ultra-wide, main, 3x and 5x telephoto
        {"SM-S928", 2.2, 2.2, 13}, {"SM-S928", 1.7, 6.3, 23}, {"SM-S928", 2.4, 7.9, 69}, {"SM-S928", 3.4, 18.6, 115},
        {"Galaxy S24 Ultra", 2.2, 2.2, 13}, {"Galaxy S24 Ultra", 1.7, 6.3, 23}, {"Galaxy S24 Ultra", 2.4, 7.9, 69},
        {"Galaxy S24 Ultra", 3.4, 18.6, 115},
    };

    // The 2 x 2 colour pattern: pattern[(y & 1) * 2 + (x & 1)] (a mosaic's; null for linear raw).
    private final ArwReader.CfaColor[] pattern;

    private DngReader(Builder b)
    {
        width = b.width;
        height = b.height;
        data = b.data;
        planes = b.planes;
        whiteLevel = b.whiteLevel;
        shift = b.shift;
        fileBlackLevels = b.fileBlackLevels;
        fileWhiteLevel = b.fileWhiteLevel;
        cropLeft = b.crop[0];
        cropTop = b.crop[1];
        cropWidth = b.crop[2];
        cropHeight = b.crop[3];
        whiteBalance = b.whiteBalance;
        cameraFromXyz = b.cameraFromXyz;
        matrixIlluminant = b.matrixIlluminant;
        model = b.model;
        make = b.make;
        gainMaps = b.gainMaps;
        storage = b.storage;
        orientation = b.orientation >= 1 && b.orientation <= 8 ? b.orientation : 1;
        exif = b.exif;
        focalLengthWritten = b.focalLengthWritten;
        pattern = b.pattern;
    }

    /** What read() finds, before the DngReader is made. */
    private static final class Builder
    {
        int width, height, whiteLevel, shift, fileWhiteLevel, matrixIlluminant, gainMaps, orientation;
        Exif exif = Exif.NONE;
        double focalLengthWritten;
        short[] data;
        short[][] planes;
        double[] fileBlackLevels, whiteBalance, cameraFromXyz;
        int[] crop;
        String model = "", make = "", storage = "";
        ArwReader.CfaColor[] pattern;
    }

    /**
     * Whether the DNG is a colour mosaic (to be demosaiced), not linear raw.
     *
     * @return true for a mosaic
     */
    public boolean isMosaic()
    {
        return data != null;
    }

    /**
     * The colour of the filter over the well at (x, y) (a mosaic's).
     *
     * @param x the column
     * @param y the row
     * @return RED, GREEN or BLUE
     */
    @Override
    public ArwReader.CfaColor colorAt(int x, int y)
    {
        return pattern[(y & 1) * 2 + (x & 1)];
    }

    // MosaicMapper: the fields, for ArwDemosaic (the black level of what's read is 0).
    @Override public int width() { return width; }
    @Override public int height() { return height; }
    @Override public short[] data() { return data; }
    @Override public int blackLevel() { return 0; }
    @Override public int whiteLevel() { return whiteLevel; }
    @Override public int cropLeft() { return cropLeft; }
    @Override public int cropTop() { return cropTop; }
    @Override public int cropWidth() { return cropWidth; }
    @Override public int cropHeight() { return cropHeight; }

    /**
     * Reads a DNG file.
     *
     * @param path the file
     * @return its values in standard form, colour pattern, crop and colour description
     * @throws IOException if it can't be read, or isn't a DNG this class handles
     */
    public static DngReader read(String path) throws IOException
    {
        byte[] file = Files.readAllBytes(Paths.get(path));
        if (file.length < 8)
            throw new IOException(path + ": not a DNG");
        ByteBuffer buffer = ByteBuffer.wrap(file);
        if (file[0] == 'I' && file[1] == 'I')
            buffer.order(ByteOrder.LITTLE_ENDIAN);
        else if (file[0] != 'M' || file[1] != 'M')
            throw new IOException(path + ": not a DNG (not a TIFF file)");
        Ifd ifd0 = new Ifd(buffer, buffer.getInt(4));
        if (ifd0.values(50706) == null)
            throw new IOException(path + ": not a DNG (no DNGVersion)");
        Ifd raw = findRawIfd(buffer, ifd0);
        if (raw == null)
            throw new IOException(path + ": no raw image found");

        Builder b = new Builder();
        b.model = ifd0.text(272);
        b.make = ifd0.text(271);
        b.orientation = (int) ifd0.value(274, 1);
        exif(buffer, ifd0, b);
        int photometric = (int) raw.value(262, 0);
        boolean mosaic = photometric == 32803;
        int samples = (int) raw.value(277, 1);
        if (mosaic ? samples != 1 : samples != 3)
            throw new IOException(path + ": " + samples + " samples a pixel not handled");
        int fullWidth = (int) raw.value(256, 0), fullHeight = (int) raw.value(257, 0);
        if (fullWidth <= 0 || fullHeight <= 0 || (long) fullWidth * fullHeight * samples > 400_000_000L)
            throw new IOException(path + ": a size of " + fullWidth + " x " + fullHeight + " not handled");

        if (mosaic)
        {
            double[] repeat = raw.values(33421), cfa = raw.values(33422);
            if (repeat == null || cfa == null || repeat[0] != 2 || repeat[1] != 2 || cfa.length != 4)
                throw new IOException(path + ": not a 2 x 2 colour mosaic");
            double[] planeColor = raw.values(50710);
            b.pattern = new ArwReader.CfaColor[4];
            for (int i = 0; i < 4; i++)
            {
                int c = (int) cfa[i];
                if (planeColor != null && c < planeColor.length)
                    c = (int) planeColor[c];   // (CFAPlaneColor: which colour each plane number is)
                if (c < 0 || c > 2)
                    throw new IOException(path + ": not a red, green and blue mosaic");
                b.pattern[i] = ArwReader.CfaColor.values()[c];
            }
        }

        // The stored values, every sample, row by row.
        int[] values = new int[fullWidth * fullHeight * samples];
        b.storage = readValues(raw, file, buffer, fullWidth, fullHeight, samples, values, path);

        // Linearization, through the table if there is one.
        double[] table = raw.values(50712);
        if (table != null && table.length > 0)
        {
            int last = table.length - 1;
            for (int i = 0; i < values.length; i++)
                values[i] = (int) table[Math.min(values[i], last)];
        }

        // The active area, and the camera's crop within it.
        double[] area = raw.values(50829);   // top, left, bottom, right
        int top = 0, left = 0, bottom = fullHeight, right = fullWidth;
        if (area != null && area.length == 4)
        {
            top = (int) area[0];
            left = (int) area[1];
            bottom = (int) area[2];
            right = (int) area[3];
        }
        if (top < 0 || left < 0 || bottom > fullHeight || right > fullWidth || bottom - top < 8 || right - left < 8)
            throw new IOException(path + ": an active area not handled");
        int width = right - left, height = bottom - top;
        b.width = width;
        b.height = height;
        double[] cropOrigin = raw.values(50719), cropSize = raw.values(50720);
        int[] crop = {0, 0, width, height};
        if (cropOrigin != null && cropSize != null && cropOrigin.length == 2 && cropSize.length == 2)
        {
            crop = new int[] {(int) Math.round(cropOrigin[0]), (int) Math.round(cropOrigin[1]),
                              (int) Math.round(cropSize[0]), (int) Math.round(cropSize[1])};
            if (mosaic)
            {
                // (keep the crop on the colour pattern: an even origin)
                crop[0] &= ~1;
                crop[1] &= ~1;
            }
            if (crop[0] < 0 || crop[1] < 0 || crop[2] <= 0 || crop[3] <= 0 || crop[0] + crop[2] > width || crop[1] + crop[3] > height)
                crop = new int[] {0, 0, width, height};
        }
        b.crop = crop;
        if (mosaic && ((left | top) & 1) != 0)
        {
            // The pattern is the stored image's: move it to the active area's origin.
            ArwReader.CfaColor[] moved = new ArwReader.CfaColor[4];
            for (int p = 0; p < 4; p++)
                moved[p] = b.pattern[(((p >> 1) + top) & 1) * 2 + (((p & 1) + left) & 1)];
            b.pattern = moved;
        }

        // The levels.
        double[] repeatDim = raw.values(50713);
        int repeatRows = repeatDim != null && repeatDim.length == 2 ? (int) repeatDim[0] : 1;
        int repeatCols = repeatDim != null && repeatDim.length == 2 ? (int) repeatDim[1] : 1;
        double[] black = raw.values(50714);
        if (black == null)
            black = new double[] {0};
        if (black.length != repeatRows * repeatCols * samples)
        {
            if (black.length == 1 || black.length == samples)
                repeatRows = repeatCols = 1;
            else
                throw new IOException(path + ": BlackLevel doesn't fit its repeat pattern");
        }
        double[] deltaH = raw.values(50715), deltaV = raw.values(50716);
        double[] white = raw.values(50717);
        b.fileBlackLevels = black;
        b.fileWhiteLevel = white != null ? (int) white[0] : (1 << (int) raw.value(258, 16)) - 1;
        double[] whites = new double[samples];
        for (int s = 0; s < samples; s++)
            whites[s] = white != null ? white[Math.min(s, white.length - 1)] : b.fileWhiteLevel;
        double blackLeast = Double.MAX_VALUE, whiteMost = 0;
        for (double v : black)
            blackLeast = Math.min(blackLeast, v);
        for (double v : whites)
            whiteMost = Math.max(whiteMost, v);
        int range = (int) Math.round(whiteMost - blackLeast);   // the file's full scale
        if (range < 1 || range > 65535)
            throw new IOException(path + ": levels not handled (black " + blackLeast + ", white " + whiteMost + ")");
        int shift = 0;
        while ((range << (shift + 1)) <= 16383)
            shift++;
        b.shift = shift;
        b.whiteLevel = range << shift;

        // The gain maps (lens shading), from OpcodeList2.
        java.util.List<GainMap> maps = GainMap.read(raw.bytes(51009));
        b.gainMaps = maps.size();

        // Into standard form: (value - black) / (white - black) * gain, at the full scale whiteLevel.
        int full = b.whiteLevel;
        int aLeft = left, aTop = top, rows = repeatRows, cols = repeatCols;
        double[] blackLevels = black, dH = deltaH, dV = deltaV;
        short[][] out = new short[samples][width * height];
        IntStream.range(0, height).parallel().forEach(y -> {
            double[] gain = new double[width];
            for (int s = 0; s < samples; s++)
            {
                java.util.Arrays.fill(gain, 1.0);
                for (GainMap m : maps)
                    m.apply(gain, y, s, width, height);
                for (int x = 0; x < width; x++)
                {
                    int stored = values[((y + aTop) * fullWidth + x + aLeft) * samples + s];
                    double level = blackLevels[((y % rows) * cols + (x % cols)) * samples + s];
                    if (dH != null && x < dH.length)
                        level += dH[x];
                    if (dV != null && y < dV.length)
                        level += dV[y];
                    double scale = full / (whites[s] - level);
                    double v = (stored - level) * gain[x] * scale;
                    int r = (int) Math.floor(v + 0.5);
                    out[s][y * width + x] = (short) (r < 0 ? 0 : r > full ? full : r);
                }
            }
        });
        if (mosaic)
            b.data = out[0];
        else
            b.planes = out;

        // Colour: the white balance and the colour matrix.
        double[] neutral = raw.values(50728);
        if (neutral == null)
            neutral = ifd0.values(50728);
        if (neutral != null && neutral.length == 3 && neutral[0] > 0 && neutral[1] > 0 && neutral[2] > 0)
            b.whiteBalance = new double[] {neutral[1] / neutral[0], 1.0, neutral[1] / neutral[2]};
        Ifd colour = raw.values(50721) != null ? raw : ifd0;
        double[] matrix1 = colour.values(50721), matrix2 = colour.values(50722);
        int illuminant1 = (int) colour.value(50778, 0), illuminant2 = (int) colour.value(50779, 0);
        double[] matrix = matrix1;
        int illuminant = illuminant1;
        if (matrix2 != null && matrix2.length == 9 && illuminant2 == 21 && illuminant1 != 21)
        {
            matrix = matrix2;   // the one for D65
            illuminant = illuminant2;
        }
        if (matrix != null && matrix.length == 9)
        {
            // XYZ to camera = AnalogBalance x CameraCalibration x ColorMatrix.
            double[] calibration = colour.values(matrix == matrix2 ? 50724 : 50723);
            double[] analog = colour.values(50727);
            double[][] m = toMatrix(matrix);
            if (calibration != null && calibration.length == 9)
                m = multiply(toMatrix(calibration), m);
            if (analog != null && analog.length == 3)
                m = multiply(new double[][] {{analog[0], 0, 0}, {0, analog[1], 0}, {0, 0, analog[2]}}, m);
            b.cameraFromXyz = new double[9];
            for (int i = 0; i < 9; i++)
                b.cameraFromXyz[i] = m[i / 3][i % 3];
            b.matrixIlluminant = illuminant;
        }
        return new DngReader(b);
    }

    /** How the shot was taken: the EXIF tags, from IFD0 or else the EXIF directory (phones write either). */
    /** How the shot was taken, into b.exif (and b.focalLengthWritten): see {@link #exif}. */
    private static void exif(ByteBuffer buffer, Ifd ifd0, Builder b)
    {
        int at = (int) ifd0.value(34665, 0);
        Ifd exif = at > 0 && at + 2 <= buffer.capacity() ? new Ifd(buffer, at) : null;
        double iso = ifd0.value(34855, exif != null ? exif.value(34855, 0) : 0);
        long[] time = ifd0.rational(33434);
        if (time == null && exif != null)
            time = exif.rational(33434);
        double f = ifd0.value(33437, exif != null ? exif.value(33437, 0) : 0);
        double focal = ifd0.value(37386, exif != null ? exif.value(37386, 0) : 0);
        double focal35 = ifd0.value(41989, exif != null ? exif.value(41989, 0) : 0);
        if (focal35 <= 0 && focal > 0)
        {
            for (Object[] lens : LENSES)
            {
                double lensF = (Double) lens[1], lensFocal = (Double) lens[2];
                int lens35 = (Integer) lens[3];
                if (!b.model.startsWith((String) lens[0]) || Math.abs(f - lensF) > 0.05)
                    continue;
                if (Math.abs(focal - lens35) <= 0.05 * lens35)
                {
                    // The 35 mm figure, written as the focal length.
                    b.focalLengthWritten = focal;
                    focal = lensFocal;
                    focal35 = lens35;
                }
                else if (Math.abs(focal - lensFocal) <= 0.05 * lensFocal)
                    focal35 = lens35;
                break;
            }
        }
        b.exif = new Exif((int) iso, time, f, focal, (int) focal35);
    }

    private static double[][] toMatrix(double[] v)
    {
        return new double[][] {{v[0], v[1], v[2]}, {v[3], v[4], v[5]}, {v[6], v[7], v[8]}};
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

    // ---------------------------------------------------------------- values

    /**
     * Reads the raw IFD's stored values (strips or tiles; uncompressed or
     * lossless JPEG) into values, every sample, row by row. Returns how they
     * were stored, in words.
     */
    private static String readValues(Ifd raw, byte[] file, ByteBuffer buffer, int fullWidth, int fullHeight, int samples,
                                     int[] values, String path) throws IOException
    {
        int compression = (int) raw.value(259, 1);
        int bits = (int) raw.value(258, 16);
        if (compression == 34892)
            throw new IOException(path + ": a lossy JPEG DNG (not raw values) is not handled");
        if (compression == 52546)
            throw new IOException(path + ": a JPEG XL DNG is not handled");
        if (compression != 1 && compression != 7)
            throw new IOException(path + ": compression " + compression + " not handled");
        if (compression == 1 && (bits < 1 || bits > 16))
            throw new IOException(path + ": " + bits + " bits a sample not handled");
        if ((int) raw.value(284, 1) != 1)
            throw new IOException(path + ": separate planes not handled");

        // The pieces: tiles, or strips (each a tile the full width).
        double[] offsets, counts;
        int pieceWidth, pieceHeight;
        if (raw.values(322) != null)
        {
            pieceWidth = (int) raw.value(322, 0);
            pieceHeight = (int) raw.value(323, 0);
            offsets = raw.values(324);
            counts = raw.values(325);
        }
        else
        {
            pieceWidth = fullWidth;
            pieceHeight = (int) Math.min(raw.value(278, fullHeight), fullHeight);
            offsets = raw.values(273);
            counts = raw.values(279);
        }
        if (offsets == null || counts == null || offsets.length != counts.length || pieceWidth <= 0 || pieceHeight <= 0)
            throw new IOException(path + ": the image's strips or tiles are missing");
        int across = (fullWidth + pieceWidth - 1) / pieceWidth;
        int down = (fullHeight + pieceHeight - 1) / pieceHeight;
        if (offsets.length < across * down)
            throw new IOException(path + ": too few strips or tiles");
        boolean little = buffer.order() == ByteOrder.LITTLE_ENDIAN;
        String[] failure = new String[1];
        IntStream.range(0, across * down).parallel().forEach(t -> {
            try
            {
                long start = (long) offsets[t], end = start + (long) counts[t];
                if (start < 0 || end > file.length)
                    throw new IOException("a strip or tile is outside the file");
                int x0 = (t % across) * pieceWidth, y0 = (t / across) * pieceHeight;
                int[] piece = new int[pieceWidth * pieceHeight * samples];
                if (compression == 7)
                    LosslessJpeg.decode(file, (int) start, (int) end, piece, pieceWidth * samples, pieceHeight);
                else
                    unpack(file, (int) start, (int) end, piece, pieceWidth * samples, pieceHeight, bits, little);
                for (int y = 0; y < pieceHeight && y0 + y < fullHeight; y++)
                {
                    int n = Math.min(pieceWidth, fullWidth - x0) * samples;
                    System.arraycopy(piece, y * pieceWidth * samples, values, ((y0 + y) * fullWidth + x0) * samples, n);
                }
            }
            catch (IOException | RuntimeException e)
            {
                failure[0] = e.getMessage() != null ? e.getMessage() : e.toString();
            }
        });
        if (failure[0] != null)
            throw new IOException(path + ": " + failure[0]);
        String pieces = raw.values(322) != null ? across * down + " tiles" : across * down + (across * down == 1 ? " strip" : " strips");
        return (compression == 7 ? "lossless JPEG" : "uncompressed") + ", " + bits + " bits, " + pieces;
    }

    /**
     * Uncompressed values: 8 or 16 bits (16 in the file's byte order), or
     * any other number packed big-endian, each row starting on a byte.
     */
    private static void unpack(byte[] file, int start, int end, int[] out, int rowValues, int rows, int bits, boolean little)
            throws IOException
    {
        if (bits == 8)
        {
            for (int i = 0; i < out.length && start + i < end; i++)
                out[i] = file[start + i] & 0xff;
            return;
        }
        if (bits == 16)
        {
            for (int i = 0, at = start; i < out.length && at + 1 < end; i++, at += 2)
                out[i] = little ? (file[at] & 0xff) | (file[at + 1] & 0xff) << 8 : (file[at] & 0xff) << 8 | (file[at + 1] & 0xff);
            return;
        }
        int rowBytes = (rowValues * bits + 7) / 8;
        for (int y = 0; y < rows; y++)
        {
            long buffer = 0;
            int count = 0, at = start + y * rowBytes;
            for (int x = 0; x < rowValues; x++)
            {
                while (count < bits)
                {
                    buffer = buffer << 8 | (at < end ? file[at] & 0xff : 0);
                    at++;
                    count += 8;
                }
                count -= bits;
                out[y * rowValues + x] = (int) (buffer >>> count) & ((1 << bits) - 1);
            }
        }
    }

    // ---------------------------------------------------------- lossless JPEG

    /** Lossless JPEG (ITU T.81, process 14): any components, predictor and restart interval. */
    private static final class LosslessJpeg
    {
        /**
         * Decodes one JPEG into out: its lines of samples x components values
         * each, in order (for a DNG, the strip's or tile's values, row by row).
         */
        static void decode(byte[] file, int start, int end, int[] out, int rowValues, int rows) throws IOException
        {
            int precision = 0, lines = 0, samples = 0, components = 0, predictor = 0, transform = 0, restart = 0;
            int[][] tables = new int[4][];
            int[] componentTable = new int[4], componentId = new int[4];
            if ((file[start] & 0xff) != 0xff || (file[start + 1] & 0xff) != 0xd8)
                throw new IOException("a tile is not a JPEG");
            int at = start + 2;
            boolean scan = false;
            while (at + 4 <= end)
            {
                int marker = (file[at] & 0xff) << 8 | (file[at + 1] & 0xff);
                int length = (file[at + 2] & 0xff) << 8 | (file[at + 3] & 0xff);
                if (marker == 0xffc3)   // SOF3: lossless, Huffman
                {
                    precision = file[at + 4] & 0xff;
                    lines = (file[at + 5] & 0xff) << 8 | (file[at + 6] & 0xff);
                    samples = (file[at + 7] & 0xff) << 8 | (file[at + 8] & 0xff);
                    components = file[at + 9] & 0xff;
                    if (components < 1 || components > 4)
                        throw new IOException(components + " JPEG components not handled");
                    for (int c = 0; c < components; c++)
                        componentId[c] = file[at + 10 + 3 * c] & 0xff;
                }
                else if (marker == 0xffc4)   // DHT: one or more Huffman tables
                {
                    int p = at + 4;
                    while (p < at + 2 + length)
                    {
                        int id = file[p] & 0x0f;
                        int[] counts = new int[17];
                        int total = 0;
                        for (int i = 1; i <= 16; i++)
                        {
                            counts[i] = file[p + i] & 0xff;
                            total += counts[i];
                        }
                        if (id < 4)
                            tables[id] = lookup(counts, file, p + 17);
                        p += 17 + total;
                    }
                }
                else if (marker == 0xffdd)   // DRI: the restart interval
                    restart = (file[at + 4] & 0xff) << 8 | (file[at + 5] & 0xff);
                else if (marker == 0xffda)   // SOS: the scan starts after this
                {
                    int n = file[at + 4] & 0xff;
                    for (int i = 0; i < n; i++)
                    {
                        int id = file[at + 5 + 2 * i] & 0xff, table = (file[at + 6 + 2 * i] & 0xff) >> 4;
                        for (int c = 0; c < components; c++)
                            if (componentId[c] == id)
                                componentTable[c] = table;
                    }
                    predictor = file[at + 5 + 2 * n] & 0xff;
                    transform = file[at + 7 + 2 * n] & 0x0f;
                    at += 2 + length;
                    scan = true;
                    break;
                }
                else if (marker == 0xffd9)
                    break;
                at += 2 + length;
            }
            if (!scan || precision == 0)
                throw new IOException("a JPEG without a lossless scan");
            if ((long) lines * samples * components != (long) rowValues * rows)
                throw new IOException("a JPEG of " + samples + " x " + lines + " x " + components + " doesn't fit its tile");
            if (predictor < 1 || predictor > 7)
                throw new IOException("JPEG predictor " + predictor + " not handled");
            for (int c = 0; c < components; c++)
                if (tables[componentTable[c]] == null)
                    throw new IOException("a JPEG Huffman table is missing");

            Bits bits = new Bits(file, at, end);
            int width = samples * components;   // values a line
            int initial = 1 << (precision - transform - 1);
            int mask = (1 << precision) - 1;
            int sinceRestart = 0;
            boolean fresh = true;    // in the first line of the image or of a restart interval: predicted from the left
            boolean first = true;    // the first sample of the image or of a restart interval: from initial
            for (int line = 0; line < lines; line++)
            {
                int row = line * width;
                for (int s = 0; s < samples; s++)
                {
                    if (restart > 0 && sinceRestart == restart)
                    {
                        bits.restart();
                        sinceRestart = 0;
                        fresh = first = true;
                    }
                    for (int c = 0; c < components; c++)
                    {
                        int i = row + s * components + c;
                        int predicted;
                        if (first)
                            predicted = initial;
                        else if (fresh)
                            predicted = out[i - components];                     // the first line: from the left
                        else if (s == 0)
                            predicted = out[i - width];                          // a line's first: from above
                        else
                        {
                            int ra = out[i - components], rb = out[i - width], rc = out[i - width - components];
                            switch (predictor)
                            {
                                case 1: predicted = ra; break;
                                case 2: predicted = rb; break;
                                case 3: predicted = rc; break;
                                case 4: predicted = ra + rb - rc; break;
                                case 5: predicted = ra + ((rb - rc) >> 1); break;
                                case 6: predicted = rb + ((ra - rc) >> 1); break;
                                default: predicted = (ra + rb) >> 1; break;
                            }
                        }
                        out[i] = (predicted + bits.difference(tables[componentTable[c]])) & mask;
                    }
                    sinceRestart++;
                    first = false;
                }
                fresh = false;   // (a restart interval that began within a line: its first line is the rest of that line)
            }
            if (transform != 0)
                for (int i = 0; i < out.length; i++)
                    out[i] <<= transform;
        }

        /** A Huffman table as a lookup on the next 16 bits: symbol &lt;&lt; 8 | code length. */
        private static int[] lookup(int[] counts, byte[] file, int symbols)
        {
            int[] lookup = new int[1 << 16];
            int code = 0, k = 0;
            for (int length = 1; length <= 16; length++)
            {
                for (int i = 0; i < counts[length]; i++, k++)
                {
                    int first = code << (16 - length), last = first + (1 << (16 - length));
                    int entry = (file[symbols + k] & 0xff) << 8 | length;
                    for (int v = first; v < last && v < lookup.length; v++)
                        lookup[v] = entry;
                    code++;
                }
                code <<= 1;
            }
            return lookup;
        }
    }

    /** A JPEG scan's bits, the 0x00 stuffed after each 0xff removed, zeros past the end. */
    private static final class Bits
    {
        private final byte[] file;
        private final int end;
        private int at;
        private long buffer;   // the next bits, from the top
        private int count;     // how many of them are real

        Bits(byte[] file, int at, int end)
        {
            this.file = file;
            this.at = at;
            this.end = end;
        }

        private void fill()
        {
            while (count <= 56)
            {
                long b = 0;
                if (at < end)
                {
                    b = file[at] & 0xff;
                    if (b == 0xff)
                    {
                        int next = at + 1 < end ? file[at + 1] & 0xff : 0;
                        if (next == 0)
                            at += 2;     // stuffed zero
                        else
                            b = 0;       // a marker: the data has ended (or a restart comes)
                    }
                    else
                        at++;
                }
                buffer |= b << (56 - count);
                count += 8;
            }
        }

        /** The next difference: a Huffman-coded size, then that many bits, sign-extended. */
        int difference(int[] table)
        {
            if (count < 32)
                fill();
            int entry = table[(int) (buffer >>> 48)];
            int length = entry & 0xff;
            buffer <<= length;
            count -= length;
            int size = entry >> 8;
            if (size == 0)
                return 0;
            if (size == 16)
                return 32768;
            int v = (int) (buffer >>> (64 - size));
            buffer <<= size;
            count -= size;
            return v < 1 << (size - 1) ? v - (1 << size) + 1 : v;
        }

        /**
         * At a restart: what's left in the buffer dropped (only the padding of
         * the interval's last byte, and zeros: fill stops at a marker), the
         * RSTn marker skipped.
         */
        void restart()
        {
            buffer = 0;
            count = 0;
            while (at + 1 < end && !((file[at] & 0xff) == 0xff && (file[at + 1] & 0xff) >= 0xd0 && (file[at + 1] & 0xff) <= 0xd7))
                at++;
            at += 2;
        }
    }

    // ---------------------------------------------------------- gain maps

    /** A GainMap opcode (DNG 1.3): gains for one or more planes over an area, interpolated from a grid. */
    private static final class GainMap
    {
        int top, left, bottom, right, plane, planes, rowPitch, colPitch, pointsV, pointsH, mapPlanes;
        double spacingV, spacingH, originV, originH;
        float[] gains;   // pointsV x pointsH x mapPlanes

        /** The GainMap opcodes of an opcode list (always big-endian), [] if none or every gain is 1. */
        static java.util.List<GainMap> read(byte[] list)
        {
            java.util.List<GainMap> maps = new java.util.ArrayList<>();
            if (list == null || list.length < 4)
                return maps;
            ByteBuffer b = ByteBuffer.wrap(list).order(ByteOrder.BIG_ENDIAN);
            int count = b.getInt(0), at = 4;
            boolean any = false;
            for (int i = 0; i < count && at + 16 <= list.length; i++)
            {
                int id = b.getInt(at), size = b.getInt(at + 12);
                int body = at + 16;
                at = body + size;
                if (id != 9 || body + 76 > list.length)
                    continue;
                GainMap m = new GainMap();
                m.top = b.getInt(body);
                m.left = b.getInt(body + 4);
                m.bottom = b.getInt(body + 8);
                m.right = b.getInt(body + 12);
                m.plane = b.getInt(body + 16);
                m.planes = b.getInt(body + 20);
                m.rowPitch = Math.max(1, b.getInt(body + 24));
                m.colPitch = Math.max(1, b.getInt(body + 28));
                m.pointsV = b.getInt(body + 32);
                m.pointsH = b.getInt(body + 36);
                m.spacingV = b.getDouble(body + 40);
                m.spacingH = b.getDouble(body + 48);
                m.originV = b.getDouble(body + 56);
                m.originH = b.getDouble(body + 64);
                m.mapPlanes = Math.max(1, b.getInt(body + 72));
                long n = (long) m.pointsV * m.pointsH * m.mapPlanes;
                if (m.pointsV < 1 || m.pointsH < 1 || body + 76 + 4 * n > list.length)
                    continue;
                m.gains = new float[(int) n];
                for (int k = 0; k < n; k++)
                {
                    m.gains[k] = b.getFloat(body + 76 + 4 * k);
                    any |= m.gains[k] != 1f;
                }
                maps.add(m);
            }
            if (!any)
                maps.clear();
            return maps;
        }

        /**
         * Multiplies row y's gains (for sample s) by this map's, where it
         * applies: its area, rows and columns at its pitch, its planes. The
         * map's positions are relative, 0 to 1 over the image.
         */
        void apply(double[] gain, int y, int s, int width, int height)
        {
            if (y < top || y >= bottom || (y - top) % rowPitch != 0 || s < plane || s >= plane + planes)
                return;
            int mapPlane = Math.min(s - plane, mapPlanes - 1);
            double v = clamp(((y + 0.5) / height - originV) / spacingV, pointsV - 1);
            int v0 = Math.min((int) v, Math.max(pointsV - 2, 0)), v1 = Math.min(v0 + 1, pointsV - 1);
            double fv = v - v0;
            for (int x = left; x < right && x < width; x += colPitch)
            {
                double h = clamp(((x + 0.5) / width - originH) / spacingH, pointsH - 1);
                int h0 = Math.min((int) h, Math.max(pointsH - 2, 0)), h1 = Math.min(h0 + 1, pointsH - 1);
                double fh = h - h0;
                double g = at(v0, h0, mapPlane) * (1 - fv) * (1 - fh) + at(v1, h0, mapPlane) * fv * (1 - fh)
                         + at(v0, h1, mapPlane) * (1 - fv) * fh + at(v1, h1, mapPlane) * fv * fh;
                gain[x] *= g;
            }
        }

        private double at(int v, int h, int p)
        {
            return gains[(v * pointsH + h) * mapPlanes + p];
        }

        private static double clamp(double v, int most)
        {
            return v < 0 ? 0 : v > most ? most : v;
        }
    }

    // ---------------------------------------------------------------- TIFF

    /** Finds the raw image: the full-size (NewSubfileType 0) CFA or LinearRaw IFD, in IFD0 or its sub-IFDs. */
    private static Ifd findRawIfd(ByteBuffer buffer, Ifd ifd0)
    {
        ArrayDeque<Integer> todo = new ArrayDeque<>();
        Set<Integer> seen = new HashSet<>();
        todo.add(ifd0.offset);
        while (!todo.isEmpty())
        {
            int offset = todo.poll();
            if (offset <= 0 || offset + 2 > buffer.capacity() || !seen.add(offset))
                continue;
            Ifd ifd = new Ifd(buffer, offset);
            int photometric = (int) ifd.value(262, 0);
            if ((photometric == 32803 || photometric == 34892) && ifd.value(254, 0) == 0)
                return ifd;
            double[] sub = ifd.values(330);
            if (sub != null)
                for (double s : sub)
                    todo.add((int) s);
            todo.add(ifd.next());
        }
        return null;
    }

    /** One TIFF directory: its entries, read on demand. */
    private static final class Ifd
    {
        private final ByteBuffer file;
        private final int offset, count;

        Ifd(ByteBuffer file, int offset)
        {
            this.file = file;
            this.offset = offset;
            this.count = offset > 0 && offset + 2 <= file.capacity() ? file.getShort(offset) & 0xffff : 0;
        }

        /** Where a tag's entry is, or -1. */
        private int entry(int tag)
        {
            for (int i = 0; i < count; i++)
            {
                int e = offset + 2 + 12 * i;
                if (e + 12 > file.capacity())
                    return -1;
                if ((file.getShort(e) & 0xffff) == tag)
                    return e;
            }
            return -1;
        }

        /** A tag's values as numbers (any numeric type; rationals divided out), or null if it's absent. */
        double[] values(int tag)
        {
            int e = entry(tag);
            if (e < 0)
                return null;
            int type = file.getShort(e + 2) & 0xffff;
            long n = file.getInt(e + 4) & 0xffffffffL;
            int size = type == 3 || type == 8 ? 2 : type == 5 || type == 10 || type == 12 ? 8 : type == 4 || type == 9 || type == 11 || type == 13 ? 4 : 1;
            if (n > 10_000_000 || n * size > file.capacity())
                return null;
            int at = n * size <= 4 ? e + 8 : file.getInt(e + 8);
            if (at < 0 || at + n * size > file.capacity())
                return null;
            double[] v = new double[(int) n];
            for (int k = 0; k < n; k++)
            {
                int p = at + k * size;
                switch (type)
                {
                    case 3: v[k] = file.getShort(p) & 0xffff; break;
                    case 8: v[k] = file.getShort(p); break;
                    case 4: case 13: v[k] = file.getInt(p) & 0xffffffffL; break;
                    case 9: v[k] = file.getInt(p); break;
                    case 5: { long d = file.getInt(p + 4) & 0xffffffffL; v[k] = d == 0 ? 0 : (file.getInt(p) & 0xffffffffL) / (double) d; break; }
                    case 10: { int d = file.getInt(p + 4); v[k] = d == 0 ? 0 : file.getInt(p) / (double) d; break; }
                    case 11: v[k] = file.getFloat(p); break;
                    case 12: v[k] = file.getDouble(p); break;
                    case 6: v[k] = file.get(p); break;
                    default: v[k] = file.get(p) & 0xff; break;
                }
            }
            return v;
        }

        /** A tag's first value as a fraction {numerator, denominator} (RATIONAL or SRATIONAL), or null. */
        long[] rational(int tag)
        {
            int e = entry(tag);
            if (e < 0)
                return null;
            int type = file.getShort(e + 2) & 0xffff;
            if ((type != 5 && type != 10) || file.getInt(e + 4) == 0)
                return null;
            int at = file.getInt(e + 8);
            if (at < 0 || at + 8 > file.capacity())
                return null;
            long n = type == 5 ? file.getInt(at) & 0xffffffffL : file.getInt(at);
            long d = type == 5 ? file.getInt(at + 4) & 0xffffffffL : file.getInt(at + 4);
            return d == 0 ? null : new long[] {n, d};
        }

        /** A tag's raw bytes (such as an opcode list), or null. */
        byte[] bytes(int tag)
        {
            int e = entry(tag);
            if (e < 0)
                return null;
            long n = file.getInt(e + 4) & 0xffffffffL;
            int type = file.getShort(e + 2) & 0xffff;
            if (type != 1 && type != 7 && type != 2)
                return null;
            int at = n <= 4 ? e + 8 : file.getInt(e + 8);
            if (n > file.capacity() || at < 0 || at + n > file.capacity())
                return null;
            byte[] b = new byte[(int) n];
            for (int k = 0; k < n; k++)
                b[k] = file.get(at + k);
            return b;
        }

        /** The first value of a tag, or a default. */
        double value(int tag, double otherwise)
        {
            double[] v = values(tag);
            return v != null && v.length > 0 ? v[0] : otherwise;
        }

        /** A text tag, without its ending zero and outer spaces, or "". */
        String text(int tag)
        {
            byte[] b = bytes(tag);
            if (b == null)
                return "";
            int n = 0;
            while (n < b.length && b[n] != 0)
                n++;
            return new String(b, 0, n, java.nio.charset.StandardCharsets.ISO_8859_1).trim();
        }

        int next()
        {
            int at = offset + 2 + 12 * count;
            return at + 4 <= file.capacity() ? file.getInt(at) : 0;
        }
    }

    /**
     * java DngReader file.dng: prints what's read.
     *
     * @param args the DNG file
     * @throws IOException if it can't be read
     */
    public static void main(String[] args) throws IOException
    {
        if (args.length < 1)
        {
            System.out.println("Usage: java DngReader file.dng");
            return;
        }
        long start = System.nanoTime();
        DngReader dng = read(args[0]);
        System.out.printf("%s: %s %s, %s, %d x %d %s, read in %.2f s%n", args[0], dng.make, dng.model, dng.storage, dng.width, dng.height,
                dng.isMosaic() ? "mosaic" : "linear raw", (System.nanoTime() - start) / 1e9);
        System.out.println("levels: black " + java.util.Arrays.toString(dng.fileBlackLevels) + ", white " + dng.fileWhiteLevel
                + "; read at full scale " + dng.whiteLevel + " (times " + (1 << dng.shift) + ")");
        System.out.println("crop " + dng.cropLeft + "," + dng.cropTop + " " + dng.cropWidth + " x " + dng.cropHeight
                + "; gain maps applied: " + dng.gainMaps);
        if (dng.isMosaic())
            System.out.println("pattern: " + dng.colorAt(0, 0) + " " + dng.colorAt(1, 0) + " / " + dng.colorAt(0, 1) + " " + dng.colorAt(1, 1));
        if (dng.whiteBalance != null)
            System.out.printf("white balance: red %.4f, green 1, blue %.4f%n", dng.whiteBalance[0], dng.whiteBalance[2]);
        System.out.println("orientation: " + dng.orientation);
        java.util.Map<String, String> shot = new java.util.LinkedHashMap<>();
        dng.exif.putText(shot);
        System.out.println("shot: " + shot);
        if (dng.cameraFromXyz != null)
            System.out.println("colour matrix (illuminant " + dng.matrixIlluminant + "): " + java.util.Arrays.toString(dng.cameraFromXyz));
    }
}
