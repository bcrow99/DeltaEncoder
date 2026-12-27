import java.awt.image.BufferedImage;
import java.awt.image.Raster;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.IntStream;
import java.util.zip.Inflater;
import javax.imageio.ImageIO;

/**
 * A deep image: a 16-bit-per-channel PNG whose values have more than 8 bits
 * of precision, such as ArwDemosaic's (14-bit camera values, times 4), and
 * what GenericWriter and GenericReader need to code it.
 * <p>
 * The precision is found from the values: a PNG whose values are all
 * multiples of 4 has 14 bits, and so on. The PNG's ICC profile, gamma and
 * text entries come with it, are carried through the coded file (in a
 * prefix ahead of the usual format, {@link #writePrefix}), and go back into
 * the PNG the reader writes. For the 8-bit preview, {@link #displayPixels}
 * uses them: camera colours (ArwDemosaic's text entries) get the white
 * balance, colour matrix and sRGB curve; other linear values the sRGB curve;
 * the rest are just cut to 8 bits.
 */
public class DeepImage
{
    /** The prefix's first byte, ahead of the usual coded format. */
    public static final int PREFIX_ID = 'D';
    /**
     * The prefix's version: 2, the coding's contexts see the deltas and values
     * shifted right by contextShift (about 10-bit sizes: 2-10% smaller files
     * than 1's); 1 (still read), the contexts see them as they are.
     */
    public static final int PREFIX_VERSION = 2;
    /**
     * The size, in bits, a deep image's contexts see its values at
     * (contextShift): the coding's context tables are made for 8-bit
     * images' deltas, and a 14-bit image's lossless deltas code smallest
     * seen at about 10 bits (measured on A7 IV files: 8, 9, 10, 11 and 12 bits
     * tried).
     */
    public static final int CONTEXT_BITS = 10;

    /** The image's width and height. */
    public final int width, height;
    /** The bits of precision of each value, 9 to 16. */
    public final int depth;
    /** Red, green and blue, 0 to 2^depth - 1, row by row; null when only the description was read. */
    public final int[][] rgb;
    /** The PNG's text entries, in order. */
    public final Map<String, String> text;
    /** The PNG's ICC profile, or null. */
    public final byte[] iccProfile;
    /** The PNG says its values are linear (gamma 1). */
    public final boolean linear;
    /** The prefix version of the file the image was read from (PREFIX_VERSION for one read from a PNG). */
    public final int version;

    private DeepImage(int width, int height, int depth, int[][] rgb, Map<String, String> text, byte[] iccProfile, boolean linear, int version)
    {
        this.version = version;
        this.width = width;
        this.height = height;
        this.depth = depth;
        this.rgb = rgb;
        this.text = text;
        this.iccProfile = iccProfile;
        this.linear = linear;
    }

    /**
     * Whether a file is a PNG with 16 bits a channel.
     *
     * @param path the file
     * @return true for a 16-bit PNG
     * @throws IOException if it can't be read
     */
    public static boolean isDeepPng(String path) throws IOException
    {
        byte[] head = new byte[26];
        try (java.io.InputStream in = new java.io.FileInputStream(path))
        {
            if (in.read(head) < head.length)
                return false;
        }
        return (head[0] & 0xff) == 0x89 && head[1] == 'P' && head[2] == 'N' && head[3] == 'G'
                && head[12] == 'I' && head[13] == 'H' && head[14] == 'D' && head[15] == 'R' && head[24] == 16;
    }

    /**
     * Reads a 16-bit PNG: its values (at their precision) and its profile,
     * gamma and text entries.
     *
     * @param path the file
     * @return the image
     * @throws IOException if it can't be read, or isn't a 16-bit RGB PNG
     */
    public static DeepImage read(String path) throws IOException
    {
        byte[] file = Files.readAllBytes(new File(path).toPath());
        Map<String, String> text = pngText(file);
        byte[] icc = null;
        boolean linear = false;
        // The chunks before the pixels: the profile, the gamma (the text entries: pngText).
        ByteBuffer b = ByteBuffer.wrap(file);
        for (int at = 8; at + 8 <= file.length; )
        {
            int length = b.getInt(at);
            String type = new String(file, at + 4, 4, "ISO-8859-1");
            int data = at + 8;
            if (type.equals("iCCP"))
            {
                int zero = data;
                while (file[zero] != 0)
                    zero++;
                icc = inflate(file, zero + 2, data + length - zero - 2);
            }
            else if (type.equals("gAMA"))
                linear = b.getInt(data) == 100000;
            else if (type.equals("IEND"))
                break;
            at = data + length + 4;
        }

        BufferedImage image = ImageIO.read(new java.io.ByteArrayInputStream(file));
        if (image == null)
            throw new IOException(path + " is not a PNG Java can read.");
        Raster raster = image.getRaster();
        if (raster.getNumBands() < 3 || raster.getSampleModel().getSampleSize(0) != 16)
            throw new IOException(path + ": only 16-bit RGB PNGs are read as deep images.");
        int w = image.getWidth(), h = image.getHeight();
        int[][] rgb = new int[3][];
        for (int c = 0; c < 3; c++)
            rgb[c] = raster.getSamples(0, 0, w, h, c, (int[]) null);

        // The precision: 16 less the low bits that are zero in every value.
        int all = 0;
        for (int[] channel : rgb)
            for (int v : channel)
                all |= v;
        int unused = all == 0 ? 0 : Math.min(8, Integer.numberOfTrailingZeros(all));
        if (unused > 0)
            for (int[] channel : rgb)
                for (int i = 0; i < channel.length; i++)
                    channel[i] >>= unused;
        return new DeepImage(w, h, 16 - unused, rgb, text, icc, linear, PREFIX_VERSION);
    }

    /**
     * A PNG's text entries (its tEXt chunks), whatever its depth: an 8-bit
     * camera PNG (Demosaicer's --srgb8) names its camera and gives the
     * shot's EXIF as a 16-bit one does. Empty for a file that isn't a PNG.
     *
     * @param path the file
     * @return the entries, in the file's order
     * @throws IOException if it can't be read
     */
    public static Map<String, String> readText(String path) throws IOException
    {
        return pngText(Files.readAllBytes(new File(path).toPath()));
    }

    /**
     * The tEXt chunks of a PNG's bytes (read's and readText's).
     *
     * @param file the PNG's bytes
     * @return the entries, in the file's order; empty if file isn't a PNG
     * @throws IOException never in practice (ISO-8859-1 is always there)
     */
    private static Map<String, String> pngText(byte[] file) throws IOException
    {
        Map<String, String> text = new LinkedHashMap<>();
        if (file.length < 8 || (file[0] & 0xff) != 0x89 || file[1] != 'P' || file[2] != 'N' || file[3] != 'G')
            return text;
        ByteBuffer b = ByteBuffer.wrap(file);
        for (int at = 8; at + 8 <= file.length; )
        {
            int length = b.getInt(at);
            String type = new String(file, at + 4, 4, "ISO-8859-1");
            int data = at + 8;
            if (length < 0 || data + length > file.length)
                break;
            if (type.equals("tEXt"))
            {
                int zero = data;
                while (zero < data + length && file[zero] != 0)
                    zero++;
                if (zero < data + length)
                    text.put(new String(file, data, zero - data, "ISO-8859-1"),
                             new String(file, zero + 1, data + length - zero - 1, "ISO-8859-1"));
            }
            else if (type.equals("IDAT") || type.equals("IEND"))
                break;
            at = data + length + 4;
        }
        return text;
    }

    private static byte[] inflate(byte[] data, int offset, int length) throws IOException
    {
        Inflater inflater = new Inflater();
        inflater.setInput(data, offset, length);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        try
        {
            while (!inflater.finished())
            {
                int n = inflater.inflate(buffer);
                if (n == 0 && (inflater.needsInput() || inflater.needsDictionary()))
                    throw new IOException("a damaged ICC profile");
                out.write(buffer, 0, n);
            }
        }
        catch (java.util.zip.DataFormatException e)
        {
            throw new IOException("a damaged ICC profile");
        }
        finally
        {
            inflater.end();
        }
        return out.toByteArray();
    }

    // ------------------------------------------------------------ preview

    /**
     * An 8-bit preview of deep values: camera colours shown with their white
     * balance, colour matrix and the sRGB curve; other linear values with the
     * sRGB curve; the rest cut to 8 bits.
     *
     * @param red   red, 0 to 2^depth - 1 (larger values are clipped)
     * @param green green
     * @param blue  blue
     * @return the pixels, 0xRRGGBB
     */
    public int[] displayPixels(int[] red, int[] green, int[] blue)
    {
        int n = red.length, max = (1 << depth) - 1;
        int[] out = new int[n];
        double[][] matrix = numbers("Linear sRGB from white-balanced camera RGB", 9) != null ? toMatrix() : null;
        double[] balance = numbers("Camera white balance", 3);
        double[] scale = numbers("PNG value per camera value", 1);
        double[] black = numbers("Raw black level", 1), white = numbers("Raw white level", 1);
        boolean balanced = "yes".equals(text.get("White balance applied"));
        if (linear && matrix != null && balance != null && scale != null && black != null && white != null)
        {
            // Camera colours: value (at depth) -> PNG value -> camera value -> balanced -> linear sRGB.
            double toCamera = (double) (1 << (16 - depth)) / scale[0] / (white[0] - black[0]);
            double[] m = new double[9];
            for (int c = 0; c < 3; c++)
                for (int k = 0; k < 3; k++)
                    m[3 * c + k] = matrix[c][k] * (balanced ? 1 : balance[k]) * toCamera;
            byte[] curve = srgbTable();
            IntStream.range(0, n).parallel().forEach(i -> {
                double r = Math.min(red[i], max), g = Math.min(green[i], max), b = Math.min(blue[i], max);
                int rr = encode(curve, m[0] * r + m[1] * g + m[2] * b);
                int gg = encode(curve, m[3] * r + m[4] * g + m[5] * b);
                int bb = encode(curve, m[6] * r + m[7] * g + m[8] * b);
                out[i] = rr << 16 | gg << 8 | bb;
            });
        }
        else if (linear)
        {
            byte[] curve = srgbTable();
            IntStream.range(0, n).parallel().forEach(i ->
                out[i] = encode(curve, (double) red[i] / max) << 16 | encode(curve, (double) green[i] / max) << 8
                       | encode(curve, (double) blue[i] / max));
        }
        else
        {
            int down = depth - 8;
            IntStream.range(0, n).parallel().forEach(i ->
                out[i] = Math.min(255, red[i] >> down) << 16 | Math.min(255, green[i] >> down) << 8 | Math.min(255, blue[i] >> down));
        }
        return out;
    }

    private static final int TABLE = 1 << 14;

    /** The sRGB curve, 0 to 1 in TABLE steps, to 8 bits. */
    private static byte[] srgbTable()
    {
        byte[] t = new byte[TABLE + 1];
        for (int i = 0; i <= TABLE; i++)
        {
            double v = (double) i / TABLE;
            double e = v <= 0.0031308 ? 12.92 * v : 1.055 * Math.pow(v, 1 / 2.4) - 0.055;
            t[i] = (byte) Math.round(255 * e);
        }
        return t;
    }

    private static int encode(byte[] curve, double v)
    {
        int i = v <= 0 ? 0 : v >= 1 ? TABLE : (int) (v * TABLE + 0.5);
        return curve[i] & 0xff;
    }

    /** A text entry's numbers, or null if it's missing or has another count. */
    private double[] numbers(String key, int count)
    {
        String s = text.get(key);
        if (s == null)
            return null;
        String[] parts = s.trim().split("\\s+");
        if (parts.length != count)
            return null;
        double[] v = new double[count];
        try
        {
            for (int i = 0; i < count; i++)
                v[i] = Double.parseDouble(parts[i]);
        }
        catch (NumberFormatException e)
        {
            return null;
        }
        return v;
    }

    private double[][] toMatrix()
    {
        double[] v = numbers("Linear sRGB from white-balanced camera RGB", 9);
        return new double[][] {{v[0], v[1], v[2]}, {v[3], v[4], v[5]}, {v[6], v[7], v[8]}};
    }

    // --------------------------------------------------------- the prefix

    /**
     * The shift the coding's contexts see the values and deltas with (prefix
     * version 2): the bits above CONTEXT_BITS that are left after the Color
     * Resolution drops colour_shift, 0 if none (or for a version 1 file).
     *
     * @param colour_shift the bits the Color Resolution drops
     * @return the shift, 0 to depth - CONTEXT_BITS
     */
    public int contextShift(int colour_shift)
    {
        if (version < 2)
            return 0;
        return Math.max(0, depth - colour_shift - CONTEXT_BITS);
    }

    /**
     * Writes the prefix that goes ahead of the usual coded format: PREFIX_ID,
     * PREFIX_VERSION, the depth, then the PNG's description (gamma, text
     * entries, ICC profile).
     *
     * @param out the coded file
     * @throws IOException if it can't be written
     */
    public void writePrefix(DataOutputStream out) throws IOException
    {
        out.writeByte(PREFIX_ID);
        out.writeByte(PREFIX_VERSION);
        out.writeByte(depth);
        out.writeBoolean(linear);
        out.writeShort(text.size());
        for (Map.Entry<String, String> e : text.entrySet())
        {
            out.writeUTF(e.getKey());
            out.writeUTF(e.getValue());
        }
        out.writeInt(iccProfile == null ? 0 : iccProfile.length);
        if (iccProfile != null)
            out.write(iccProfile);
    }

    /**
     * Reads the prefix, after its first byte (PREFIX_ID).
     *
     * @param in the coded file
     * @param width the image's width
     * @param height the image's height
     * @param name the file's name, for messages
     * @return the description (no values)
     * @throws IOException if it can't be read
     */
    public static DeepImage readPrefix(DataInputStream in, int width, int height, String name) throws IOException
    {
        int version = in.readUnsignedByte();
        if (version < 1 || version > PREFIX_VERSION)
            throw new IOException(name + " has deep-image prefix version " + version + "; this reader reads versions 1 to " + PREFIX_VERSION + ".");
        int depth = in.readUnsignedByte();
        if (depth < 9 || depth > 16)
            throw new IOException(name + ": a depth of " + depth + " bits.");
        boolean linear = in.readBoolean();
        int entries = in.readUnsignedShort();
        Map<String, String> text = new LinkedHashMap<>();
        for (int i = 0; i < entries; i++)
            text.put(in.readUTF(), in.readUTF());
        int length = in.readInt();
        byte[] icc = null;
        if (length > 0)
        {
            icc = new byte[length];
            in.readFully(icc);
        }
        return new DeepImage(width, height, depth, null, text, icc, linear, version);
    }

    // --------------------------------------------------------- the output

    /**
     * Writes deep values as a 16-bit PNG, with this image's profile, gamma
     * and text entries.
     *
     * @param path  the PNG file
     * @param red   red, 0 to 2^depth - 1
     * @param green green
     * @param blue  blue
     * @param w     the width
     * @param h     the height
     * @throws IOException if it can't be written
     */
    public void writePng(String path, int[] red, int[] green, int[] blue, int w, int h) throws IOException
    {
        int max = (1 << depth) - 1;
        short[][] rgb = new short[3][];
        int[][] in = {red, green, blue};
        for (int c = 0; c < 3; c++)
        {
            int[] v = in[c];
            short[] s = new short[v.length];
            for (int i = 0; i < v.length; i++)
                s[i] = (short) Math.max(0, Math.min(max, v[i]));
            rgb[c] = s;
        }
        boolean srgb = !linear && iccProfile == null;
        ArwDemosaic.writePng(path, rgb, w, h, 1 << (16 - depth), srgb, linear ? iccProfile : null, text);
    }
}
