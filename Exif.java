import java.util.Locale;
import java.util.Map;

/**
 * What a raw file says about how the shot was taken (its EXIF tags): the
 * ISO, the exposure time, the f-number, the focal length and the lens's name. ArwReader and
 * DngReader read it; ArwDemosaic and DngDemosaic write it into the PNG's text
 * entries ({@link #putText}), where GenericWriter finds the ISO for its
 * smoothing levels (SmoothMapper.levelsFor) and the f-number and focal length
 * tell a phone's cameras apart. The lens's name (EXIF LensModel, which Sony
 * writes and MotionCam doesn't) tells an interchangeable lens camera's lenses
 * apart; a phone's camera unit (its sensor and fixed lens: {@link #SENSORS})
 * is found from its f-number and focal length.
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
    /**
     * The lens's name (EXIF LensModel, such as "FE 24-105mm F4 G OSS"), with
     * only printable ASCII kept and no outer spaces; "" if the file doesn't say.
     */
    public final String lens;
    /**
     * A phone's camera unit, its sensor and fixed lens (such as "main camera"
     * or "5x telephoto": {@link #SENSORS}); "" for a camera whose body is its
     * one sensor, or a phone not in SENSORS.
     */
    public final String sensor;
    /**
     * The lens's range (EXIF LensSpecification): {its shortest and longest
     * focal lengths, mm, and its widest f-numbers at each, 0 if unsaid}, or
     * null if the file doesn't say.
     */
    public final double[] lensRange;

    /**
     * Phones' camera units, each a sensor and its fixed lens: the model (or
     * the start of its model numbers), the f-number, the focal length (mm),
     * in 35 mm film terms (mm), and the unit's name. On these phones each
     * unit has an f-number of its own. DngReader puts a phone's focal lengths
     * right from these (as the phone's own camera app writes them).
     */
    static final Object[][] SENSORS = {
        // Galaxy S24 Ultra: ultra-wide, main, 3x and 5x telephoto
        {"SM-S928", 2.2, 2.2, 13, "ultra-wide"}, {"SM-S928", 1.7, 6.3, 23, "main camera"},
        {"SM-S928", 2.4, 7.9, 69, "3x telephoto"}, {"SM-S928", 3.4, 18.6, 115, "5x telephoto"},
        {"Galaxy S24 Ultra", 2.2, 2.2, 13, "ultra-wide"}, {"Galaxy S24 Ultra", 1.7, 6.3, 23, "main camera"},
        {"Galaxy S24 Ultra", 2.4, 7.9, 69, "3x telephoto"}, {"Galaxy S24 Ultra", 3.4, 18.6, 115, "5x telephoto"},
    };

    /** Nothing known. */
    public static final Exif NONE = new Exif(0, null, 0, 0, 0);

    /**
     * What a file says (0 or null for what it doesn't), without a lens name.
     *
     * @param iso           the ISO
     * @param exposureTime  {numerator, denominator} seconds, or null
     * @param fNumber       the f-number
     * @param focalLength   the focal length, mm
     * @param focalLength35 the focal length in 35 mm film terms, mm
     */
    public Exif(int iso, long[] exposureTime, double fNumber, double focalLength, int focalLength35)
    {
        this(iso, exposureTime, fNumber, focalLength, focalLength35, "", "", null);
    }

    /**
     * What a file says (0 or null for what it doesn't), with a lens name and no camera unit.
     *
     * @param iso           the ISO
     * @param exposureTime  {numerator, denominator} seconds, or null
     * @param fNumber       the f-number
     * @param focalLength   the focal length, mm
     * @param focalLength35 the focal length in 35 mm film terms, mm
     * @param lens          the lens's name, or "" or null
     */
    public Exif(int iso, long[] exposureTime, double fNumber, double focalLength, int focalLength35, String lens)
    {
        this(iso, exposureTime, fNumber, focalLength, focalLength35, lens, "", null);
    }

    /**
     * What a file says (0 or null for what it doesn't), without the lens's range.
     *
     * @param iso           the ISO
     * @param exposureTime  {numerator, denominator} seconds, or null
     * @param fNumber       the f-number
     * @param focalLength   the focal length, mm
     * @param focalLength35 the focal length in 35 mm film terms, mm
     * @param lens          the lens's name, or "" or null
     * @param sensor        a phone's camera unit (SENSORS), or "" or null
     */
    public Exif(int iso, long[] exposureTime, double fNumber, double focalLength, int focalLength35, String lens, String sensor)
    {
        this(iso, exposureTime, fNumber, focalLength, focalLength35, lens, sensor, null);
    }

    /**
     * What a file says (0 or null for what it doesn't).
     *
     * @param iso           the ISO
     * @param exposureTime  {numerator, denominator} seconds, or null
     * @param fNumber       the f-number
     * @param focalLength   the focal length, mm
     * @param focalLength35 the focal length in 35 mm film terms, mm
     * @param lens          the lens's name, or "" or null
     * @param sensor        a phone's camera unit (SENSORS), or "" or null
     * @param lensRange     the lens's range (LensSpecification: shortest and longest focal length, then their f-numbers), or null
     */
    public Exif(int iso, long[] exposureTime, double fNumber, double focalLength, int focalLength35, String lens, String sensor,
                double[] lensRange)
    {
        this.iso = Math.max(0, iso);
        this.exposureTime = exposureTime != null && exposureTime.length == 2 && exposureTime[0] > 0 && exposureTime[1] > 0
                ? exposureTime.clone() : null;
        this.fNumber = fNumber > 0 && fNumber < 1000 ? fNumber : 0;
        this.focalLength = focalLength > 0 && focalLength < 100000 ? focalLength : 0;
        this.focalLength35 = Math.max(0, focalLength35);
        this.lens = printable(lens);
        this.sensor = printable(sensor);
        this.lensRange = range(lensRange);
    }

    /**
     * A LensSpecification's four values kept if they make sense (a shortest
     * focal length above 0, the longest no shorter; an f-number below 0 or
     * not a number taken as unsaid, 0), else null.
     */
    private static double[] range(double[] v)
    {
        if (v == null || v.length < 4)
            return null;
        boolean focal_ok = v[0] > 0 && v[1] >= v[0] && v[1] < 100000;
        if (!focal_ok)
            return null;
        double[] kept = {v[0], v[1], v[2], v[3]};
        for (int i = 2; i < 4; i++)
            if (!(kept[i] > 0 && kept[i] < 1000))
                kept[i] = 0;
        return kept;
    }

    /**
     * The lens's range as text: "24-105 mm, f/4", "150-600 mm, f/5-6.3", or
     * "50 mm, f/1.8" for a prime; "" if unknown.
     *
     * @return the text
     */
    public String lensRangeText()
    {
        if (lensRange == null)
            return "";
        String text = decimal(lensRange[0]);
        if (lensRange[1] > lensRange[0])
            text = text + "-" + decimal(lensRange[1]);
        text = text + " mm";
        if (lensRange[2] > 0)
        {
            text = text + ", f/" + decimal(lensRange[2]);
            if (lensRange[3] > 0 && lensRange[3] != lensRange[2])
                text = text + "-" + decimal(lensRange[3]);
        }
        return text;
    }

    /**
     * A phone's camera unit from its model, f-number and focal length (the
     * lens's own, mm; 0 if unknown): the first SENSORS entry whose model
     * starts the model, with the f-number (to 0.05) and the focal length (to
     * 5%, the lens's own or the 35 mm figure, unless unknown); "" if none.
     *
     * @param model       the camera model
     * @param fNumber     the f-number
     * @param focalLength the focal length, mm, or 0
     * @return the unit's name, or ""
     */
    public static String sensorFor(String model, double fNumber, double focalLength)
    {
        if (model == null)
            return "";
        for (Object[] unit : SENSORS)
        {
            double  unit_f     = (Double) unit[1];
            double  unit_focal = (Double) unit[2];
            int     unit_35    = (Integer) unit[3];
            boolean same_model = model.startsWith((String) unit[0]);
            boolean same_f     = Math.abs(fNumber - unit_f) <= 0.05;
            boolean same_focal = focalLength <= 0 || Math.abs(focalLength - unit_focal) <= 0.05 * unit_focal
                                 || Math.abs(focalLength - unit_35) <= 0.05 * unit_35;
            if (same_model && same_f && same_focal)
                return (String) unit[4];
        }
        return "";
    }

    /** Only the printable ASCII characters of a name, without outer spaces; "" for null. */
    static String printable(String name)
    {
        StringBuilder kept = new StringBuilder();
        if (name != null)
            for (int i = 0; i < name.length(); i++)
            {
                char c = name.charAt(i);
                if (c >= ' ' && c <= '~')
                    kept.append(c);
            }
        return kept.toString().trim();
    }

    /**
     * Puts what's known into a PNG's text entries, in this order: "ISO"
     * (such as 400), "Exposure time" (1/125 s, or 2.5 s), "F-number" (5.6),
     * "Focal length" (6.3 mm), "Focal length (35 mm film)" (23 mm),
     * "Sensor" (main camera), "Lens" (FE 24-105mm F4 G OSS) and "Lens range"
     * (24-105 mm, f/4).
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
        if (sensor.length() > 0)
            text.put("Sensor", sensor);
        if (lens.length() > 0)
            text.put("Lens", lens);
        if (lensRange != null)
            text.put("Lens range", lensRangeText());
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
     * The lens a PNG's text entries name, "" if none.
     *
     * @param text the entries
     * @return the lens's name
     */
    public static String lensOf(Map<String, String> text)
    {
        String lens = text.get("Lens");
        if (lens == null)
            return "";
        return lens.trim();
    }

    /**
     * A phone's camera unit, from a PNG's text entries: its "Sensor" entry,
     * or for a PNG without one, found from its "Source", "F-number" and
     * "Focal length" entries ({@link #sensorFor}); "" if none.
     *
     * @param text the entries
     * @return the unit's name, or ""
     */
    public static String sensorOf(Map<String, String> text)
    {
        String sensor = text.get("Sensor");
        if (sensor != null && sensor.trim().length() > 0)
            return sensor.trim();
        return sensorFor(text.get("Source"), fNumberOf(text), focalLengthOf(text));
    }

    /**
     * The focal length a PNG's text entries give ("Focal length", such as
     * 6.3 mm), mm; 0 if none.
     *
     * @param text the entries
     * @return the focal length
     */
    public static double focalLengthOf(Map<String, String> text)
    {
        String written = text.get("Focal length");
        if (written == null)
            return 0;
        try
        {
            return Double.parseDouble(written.replace("mm", "").trim());
        }
        catch (NumberFormatException e)
        {
            return 0;
        }
    }

    /**
     * The exposure time a PNG's text entries give ("Exposure time", such as
     * 1/125 s or 2.5 s), seconds; 0 if none.
     *
     * @param text the entries
     * @return the exposure time
     */
    public static double exposureOf(Map<String, String> text)
    {
        String written = text.get("Exposure time");
        if (written == null)
            return 0;
        String time = written.replace("s", "").trim();
        try
        {
            int slash = time.indexOf('/');
            if (slash < 0)
                return Double.parseDouble(time);
            double over = Double.parseDouble(time.substring(slash + 1).trim());
            if (over <= 0)
                return 0;
            return Double.parseDouble(time.substring(0, slash).trim()) / over;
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
