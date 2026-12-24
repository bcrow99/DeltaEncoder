import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.stream.IntStream;

/**
 * Turns a DNG's raw values (DngReader) into a 16-bit PNG, as ArwDemosaic does
 * an ARW: the same three outputs, the same demosaicing (Malvar, He and
 * Cutler's, ArwDemosaic's own code), the same PNG with an ICC profile and
 * text entries, so GenericWriter and GenericReader code it as a deep image.
 * <p>
 * A colour mosaic is demosaiced; linear raw (already demosaiced by the
 * camera, such as a Samsung phone's Pro mode) is taken as it is. The colour
 * matrix and white balance are the DNG's own (DngReader), so any camera's
 * file is shown right, with no table of cameras.
 * <p>
 * The values written are DngReader's standard form: black level off, the
 * phone's lens shading (GainMap) applied, scaled to a full scale of up to 14
 * bits, then times 4 in the PNG (as an ARW's). Without gain maps they are the
 * file's own values exactly (GenericWriter finds their precision: 10 bits
 * for a MotionCam DNG, 12 for a Samsung one); with gain maps they keep the
 * gains' fractions too.
 * <p>
 * java DngDemosaic file.dng out.png [--white-balance | --srgb]
 * <p>
 * Demosaicer does the same in a window, for ARW and DNG files and folders of them.
 */
public class DngDemosaic
{
    private DngDemosaic()
    {
    }

    /**
     * The camera's linear colours over the crop: a mosaic demosaiced, linear
     * raw cropped; white-balanced if whiteBalance isn't null, sRGB if
     * srgbFromCamera isn't (as ArwDemosaic.demosaic).
     *
     * @param dng the values, as read
     * @param whiteBalance red, green and blue multipliers (green 1), or null for none
     * @param srgbFromCamera the matrix from ArwDemosaic.srgbFromCamera, or null for the camera's linear colours
     * @return {red, green, blue}, each dng.cropWidth * dng.cropHeight, row by
     *         row: linear 0 to dng.whiteLevel, or sRGB 0 to 65535 kept in shorts
     */
    public static short[][] demosaic(DngReader dng, double[] whiteBalance, double[][] srgbFromCamera)
    {
        if (dng.isMosaic())
            return ArwDemosaic.demosaic(dng, whiteBalance, srgbFromCamera);
        // Linear raw: the crop, the white balance as ArwDemosaic applies it (in fixed point, clipped).
        int w = dng.cropWidth, h = dng.cropHeight, top = dng.whiteLevel;
        short[][] rgb = new short[3][w * h];
        for (int c = 0; c < 3; c++)
        {
            int multiplier = (int) Math.round((whiteBalance != null ? whiteBalance[c] : 1) * 4096);
            short[] plane = dng.planes[c], out = rgb[c];
            IntStream.range(0, h).parallel().forEach(row -> {
                int from = (dng.cropTop + row) * dng.width + dng.cropLeft, to = row * w;
                for (int x = 0; x < w; x++)
                {
                    int v = multiplier == 4096 ? plane[from + x] : (plane[from + x] * multiplier + 2048) >> 12;
                    out[to + x] = (short) (v > top ? top : v);
                }
            });
        }
        return srgbFromCamera != null ? ArwDemosaic.toSrgb(rgb, top, srgbFromCamera) : rgb;
    }

    /**
     * Demosaics a DNG (already read) into a 16-bit PNG, with an ICC profile
     * and text entries saying what its values are.
     *
     * @param dng    the values, as read
     * @param path   the PNG to write
     * @param output ArwDemosaic.CAMERA, WHITE_BALANCED or SRGB
     * @return what was written, in words
     * @throws IOException if the PNG can't be written, or the file lacks what the output needs
     *                     (a colour matrix for SRGB, a white balance for SRGB and WHITE_BALANCED)
     */
    public static String convert(DngReader dng, String path, int output) throws IOException
    {
        return convert(dng, path, output, false);
    }

    /**
     * The same, turned upright if asked (by the file's Orientation tag).
     *
     * @param dng     the values, as read
     * @param path    the PNG to write
     * @param output  ArwDemosaic.CAMERA, WHITE_BALANCED, SRGB or SRGB8
     * @param upright true to turn the image as the camera says it was held
     * @return what was written, in words
     * @throws IOException if the PNG can't be written, or the file lacks what the output needs
     */
    public static String convert(DngReader dng, String path, int output, boolean upright) throws IOException
    {
        boolean srgb = output == ArwDemosaic.SRGB || output == ArwDemosaic.SRGB8, balance = output == ArwDemosaic.WHITE_BALANCED;
        boolean eight = output == ArwDemosaic.SRGB8;
        double[][] matrix = dng.cameraFromXyz != null ? ArwDemosaic.srgbFromCamera(dng.cameraFromXyz) : null;
        if (srgb && matrix == null)
            throw new IOException("the file has no colour matrix; the camera's own colours can still be written");
        if ((srgb || balance) && dng.whiteBalance == null)
            throw new IOException("the file has no white balance to apply");
        short[][] rgb = demosaic(dng, srgb || balance ? dng.whiteBalance : null, srgb ? matrix : null);

        int top = dng.whiteLevel;
        int scale = srgb ? 1 : 4;
        String name = (dng.make + " " + dng.model).trim();
        Map<String, String> text = new LinkedHashMap<>();
        text.put("Source", dng.model);
        text.put("Software", "DngDemosaic (DeltaEncoder)");
        dng.exif.putText(text);
        text.put("Description", eight ? "sRGB, 8-bit: camera white balance, colour matrix and sRGB curve applied; the 16-bit values rounded"
                : srgb ? "sRGB, 16-bit: camera white balance, colour matrix and sRGB curve applied"
                : "Camera RGB, linear, " + (dng.isMosaic() ? "demosaiced" : "linear raw (demosaiced by the camera)")
                  + "; black level subtracted" + (dng.gainMaps > 0 ? ", lens shading (GainMap) applied" : "")
                  + (balance ? ", camera white balance applied" : ", no white balance applied")
                  + "; PNG value = camera value x " + scale);
        text.put("PNG value per camera value", Integer.toString(scale));
        text.put("White balance applied", srgb || balance ? "yes" : "no");
        // The camera values here are DngReader's standard form: black 0, full scale whiteLevel.
        text.put("Raw black level", "0");
        text.put("Raw white level", Integer.toString(top));
        StringBuilder black = new StringBuilder();
        for (double v : dng.fileBlackLevels)
            black.append(black.length() > 0 ? " " : "").append(number(v));
        text.put("DNG levels", "black " + black + ", white " + dng.fileWhiteLevel + "; camera value = (DNG value - black)"
                + (dng.gainMaps > 0 ? " x gain" : "") + " x " + (1 << dng.shift));
        text.put("DNG storage", dng.storage + (dng.isMosaic() ? ", colour mosaic" : ", linear raw"));
        if (dng.focalLengthWritten > 0)
            text.put("DNG focal length", Exif.decimal(dng.focalLengthWritten)
                    + " mm as written: the 35 mm film figure (the focal lengths here are the lens's own and in 35 mm terms)");
        if (dng.whiteBalance != null)
            text.put("Camera white balance", String.format(Locale.ROOT, "%.6f %.6f %.6f",
                    dng.whiteBalance[0], dng.whiteBalance[1], dng.whiteBalance[2]));
        if (matrix != null)
        {
            StringBuilder m = new StringBuilder();
            for (double v : dng.cameraFromXyz)
                m.append(m.length() > 0 ? " " : "").append(String.format(Locale.ROOT, "%.6f", v));
            text.put("Camera from XYZ (DNG ColorMatrix, illuminant " + dng.matrixIlluminant + ")", m.toString());
            StringBuilder t = new StringBuilder();
            for (double[] row : matrix)
                for (double v : row)
                    t.append(t.length() > 0 ? " " : "").append(String.format(Locale.ROOT, "%.6f", v));
            text.put("Linear sRGB from white-balanced camera RGB", t.toString());
        }
        byte[] profile = null;
        if (!srgb && matrix != null)
            profile = ArwDemosaic.iccProfile(matrix, balance ? null : dng.whiteBalance, top * scale,
                    name + " camera RGB, linear" + (balance ? ", white-balanced" : ""));
        int width = dng.cropWidth, height = dng.cropHeight;
        if (upright && dng.orientation != 1)
        {
            rgb = ArwDemosaic.orient(rgb, width, height, dng.orientation);
            text.put("Orientation", "turned upright (the file's Orientation " + dng.orientation + ")");
            if (ArwDemosaic.turnsSideways(dng.orientation))
            {
                width = dng.cropHeight;
                height = dng.cropWidth;
            }
        }
        if (eight)
            rgb = ArwDemosaic.toEightBits(rgb);
        ArwDemosaic.writePng(path, rgb, width, height, scale, srgb, profile, text, eight ? 8 : 16);
        return String.format("%s: %d x %d, %s", path, width, height,
                eight ? "sRGB, 8 bits" : srgb ? "sRGB" : balance ? "camera colours, linear, white-balanced" : "camera colours, linear");
    }

    /** A number as written in the text entries: whole numbers without a fraction. */
    private static String number(double v)
    {
        return v == Math.rint(v) && Math.abs(v) < 1e9 ? Long.toString((long) v) : String.format(Locale.ROOT, "%.6f", v);
    }

    /**
     * java DngDemosaic file.dng out.png [--white-balance | --srgb | --srgb8]: a DNG into
     * a 16-bit PNG. By default the camera's own linear colours (black level
     * off, lens shading applied), plus an ICC profile and text entries saying
     * how to show them; --white-balance also applies the camera's white
     * balance; --srgb gives standard sRGB (white balance, colour matrix and
     * sRGB curve), and --srgb8 the same in 8 bits.
     *
     * @param args the DNG file, the PNG to write, and an option
     * @throws IOException if a file can't be read or written
     */
    public static void main(String[] args) throws IOException
    {
        if (args.length < 2)
        {
            System.out.println("Usage: java DngDemosaic file.dng out.png [--white-balance | --srgb | --srgb8]");
            return;
        }
        int output = ArwDemosaic.CAMERA;
        for (int i = 2; i < args.length; i++)
        {
            if (args[i].equals("--white-balance"))
                output = ArwDemosaic.WHITE_BALANCED;
            else if (args[i].equals("--srgb"))
                output = ArwDemosaic.SRGB;
            else if (args[i].equals("--srgb8"))
                output = ArwDemosaic.SRGB8;
            else
            {
                System.out.println("Unknown option " + args[i]);
                return;
            }
        }
        long start = System.nanoTime();
        DngReader dng;
        try
        {
            dng = DngReader.read(args[0]);
        }
        catch (IOException e)
        {
            System.out.println(e.getMessage());
            return;
        }
        long read = System.nanoTime();
        try
        {
            String done = convert(dng, args[1], output);
            System.out.printf("%s; read %.2f s, %s and png %.2f s%n", done, (read - start) / 1e9,
                    dng.isMosaic() ? "demosaic" : "colour", (System.nanoTime() - read) / 1e9);
        }
        catch (IOException e)
        {
            System.out.println(args[0] + ": " + e.getMessage());
        }
    }
}
