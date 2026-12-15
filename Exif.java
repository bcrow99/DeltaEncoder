import java.util.Locale;
import java.util.Map;

/**
 * What a raw file says about how the shot was taken (its EXIF tags): the
 * ISO, the exposure time, the f-number and the focal length. ArwReader and
 * DngReader read it; ArwDemosaic and DngDemosaic write it into the PNG's text
 * entries ({@link #putText}), where GenericWriter finds the ISO for its
 * smoothing levels (SmoothMapper.levelsFor) and the f-number and focal length
 * tell a phone's cameras apart.
 */
public final class Exif
{
    /** The ISO (EXIF PhotographicSensitivity), 0 if the file doesn't say. */
    public final int iso;
    /** The exposure time as the file gives it: {numerator, denominator} seconds, or null. */
    public final long[] exposureTime;
    /** The f-number, 0 if the file doesn't say. */
    public final double fNumber;
    /** The lens's focal length, in mm, 0 if the file doesn't say. */
    public final double focalLength;
    /** The focal length in 35 mm film terms, in mm, 0 if the file doesn't say. */
    public final int focalLength35;

    /** Nothing known. */
    public static final Exif NONE = new Exif(0, null, 0, 0, 0);

    /**
     * What a file says (0 or null for what it doesn't).
     *
     * @param iso           the ISO
     * @param exposureTime  {numerator, denominator} seconds, or null
     * @param fNumber       the f-number
     * @param focalLength   the focal length, mm
     * @param focalLength35 the focal length in 35 mm film terms, mm
     */
    public Exif(int iso, long[] exposureTime, double fNumber, double focalLength, int focalLength35)
    {
        this.iso = Math.max(0, iso);
        this.exposureTime = exposureTime != null && exposureTime.length == 2 && exposureTime[0] > 0 && exposureTime[1] > 0
                ? exposureTime.clone() : null;
        this.fNumber = fNumber > 0 && fNumber < 1000 ? fNumber : 0;
        this.focalLength = focalLength > 0 && focalLength < 100000 ? focalLength : 0;
        this.focalLength35 = Math.max(0, focalLength35);
    }

    /**
     * Puts what's known into a PNG's text entries, in this order: "ISO"
     * (such as 400), "Exposure time" (1/125 s, or 2.5 s), "F-number" (5.6),
     * "Focal length" (6.3 mm) and "Focal length (35 mm film)" (23 mm).
     *
     * @param text the entries
     */
    public void putText(Map<String, String> text)
    {
        if (iso > 0)
            text.put("ISO", Integer.toString(iso));
        if (exposureTime != null)
        {
            long n = exposureTime[0], d = exposureTime[1];
            text.put("Exposure time", n < d ? "1/" + (d + n / 2) / n + " s" : decimal((double) n / d) + " s");
        }
        if (fNumber > 0)
            text.put("F-number", decimal(fNumber));
        if (focalLength > 0)
            text.put("Focal length", decimal(focalLength) + " mm");
        if (focalLength35 > 0)
            text.put("Focal length (35 mm film)", focalLength35 + " mm");
    }

    /** A number to 6 decimals at most, without trailing zeros (5.6, 23.161766, 4). */
    static String decimal(double v)
    {
        String s = String.format(Locale.ROOT, "%.6f", v);
        s = s.replaceAll("0+$", "");
        return s.endsWith(".") ? s.substring(0, s.length() - 1) : s;
    }

    /**
     * The ISO a PNG's text entries give (ArwDemosaic's and DngDemosaic's), 0 if none.
     *
     * @param text the entries
     * @return the ISO
     */
    public static int isoOf(Map<String, String> text)
    {
        try
        {
            return text.containsKey("ISO") ? Integer.parseInt(text.get("ISO").trim()) : 0;
        }
        catch (NumberFormatException e)
        {
            return 0;
        }
    }

    /**
     * The f-number a PNG's text entries give, 0 if none.
     *
     * @param text the entries
     * @return the f-number
     */
    public static double fNumberOf(Map<String, String> text)
    {
        try
        {
            return text.containsKey("F-number") ? Double.parseDouble(text.get("F-number").trim()) : 0;
        }
        catch (NumberFormatException e)
        {
            return 0;
        }
    }
}
