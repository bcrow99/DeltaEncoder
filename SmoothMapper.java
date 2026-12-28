import java.util.Map;

/**
 * Smoothing before quantizing (the writers' Quantization &gt; Smoothing):
 * edge-preserving noise reduction of three channels, G, G - R and G - B,
 * each through a bilateral filter and then anisotropic diffusion, each at
 * the channel's own level for it (0, not used, to MAX_LEVEL); then red and
 * blue are rebuilt from the smoothed G and differences. The file format doesn't change: the smoothed
 * image is what's quantized and coded, and the readers decode it as any
 * other.
 *
 * <p>Everything is in integers (the weights are rounded once into tables, the
 * sums are longs), so the Java here, the C (DeltaMapper_smooth in
 * NativeEncoder's native/DeltaMapper.c) and the Python (smooth_mapper.py in
 * DeltaEncoder3) give the same image to the bit. (The tables come from exp,
 * which libraries may differ in by an ulp; no entry is within 3e-5 of a
 * rounding boundary, so they all round the same.) The same file is in
 * NativeEncoder and DeltaEncoder.
 *
 * <ul>
 * <li>The bilateral filter: DeltaMapper.bilateralSmooth's filter (DeltaEncoder's
 * DeltaMapper, for DeltaWriter): a 5 x 5 window, spatial sigma 1.5, range
 * sigma level<sup>2</sup>; each pixel the weighted mean of its window, a
 * neighbour's weight its spatial weight times its range weight (by how far
 * its value is from the pixel's). Weights out of 4096.
 * <li>Anisotropic diffusion (Perona-Malik), as DeltaMapper.anisotropicSmooth:
 * level passes, each moving a pixel toward its 4 neighbours by lambda times
 * the conductance exp(-d<sup>2</sup>/K<sup>2</sup>) times the difference d,
 * K = 3 level + 5; but lambda 0.2, not 0.25 (at 0.25, a pattern alternating
 * pixel by pixel passes through each pass unchanged but for its sign, so
 * the finest noise wasn't reduced). The values are kept in 256ths between
 * passes.
 * </ul>
 *
 * <p>Deep images (more than 8 bits a value: GenericWriter's 16-bit PNGs, such
 * as ArwDemosaic's linear camera colours) are smoothed in a square-root
 * domain: each value v (0 to top = 2<sup>depth</sup> - 1) becomes t =
 * round(S sqrt(v / top)), S = 255 unit, unit = 2<sup>depth - 7</sup> (128
 * at 14 bits), where the sensor's noise is about the same size at every
 * brightness, as in the gamma-encoded 8-bit images the levels were tuned
 * on. There the filters work as on 8-bit values scaled by unit (the range
 * sigma, the diffusion's K and the tables' span all times unit), so a level
 * does about what it does to an 8-bit image; then t goes back to v =
 * round(top t<sup>2</sup> / S<sup>2</sup>). t has a step of at most about one v
 * (at the top), so nothing is lost but what the smoothing changes. The
 * square roots are IEEE (the same in every language) and the way back is
 * in integers. 8-bit images are smoothed exactly as before.
 */
public class SmoothMapper
{
	/** Not made: static methods only. */
	private SmoothMapper() { }

	/** The channels smoothed, each with its own levels: G, G - R, G - B. */
	static final String[] CHANNEL_NAMES = {"G", "G-R", "G-B"};

	/** The filters, in the order they're applied (the sliders' names). */
	static final String[] FILTER_NAMES = {"Bilateral", "Anisotropic"};

	/** The strongest level (0: no smoothing). */
	static final int MAX_LEVEL = 10;

	/** No limit (the top of an entry's range). */
	static final double ANY = Double.MAX_VALUE;

	/**
	 * Levels for deep images (the 16-bit path: camera colours at their own
	 * precision, smoothed in the square-root domain), by camera and ISO,
	 * measured on ISO ladders: for each camera (its model; its sensor, a
	 * phone's camera unit as Exif.SENSORS names it, "" for a camera whose
	 * body is its one sensor; its lens, as the PNG's "Lens" entry names it,
	 * "" for any lens; and the shots it's for, {the shortest and longest
	 * exposure times, s, the lowest and highest f-numbers, the shortest and
	 * longest focal lengths, mm}, 0 and ANY for no limit, or null for any
	 * shot), rows of {the highest ISO the
	 * row is for, G's bilateral and anisotropic levels, then G - R's and G -
	 * B's (the same)}. Each row's highest ISO is halfway (geometrically)
	 * to the next ladder step. The A7 IV's: its IsoLadder and IsoLadder3
	 * ladders (camera colours from ArwDemosaic), the levels whose worst loss
	 * against either ladder's own best is least, never falling as the ISO
	 * rises. The Galaxy S24 Ultra's main camera (f/1.7) in MotionCam's DNGs
	 * (SM-S928U): its IsoLadder4 ladder (camera colours from DngDemosaic;
	 * three frames an ISO, under fluorescent light), the same way; and its
	 * 5x telephoto (f/3.4), from its IsoLadder5 ladder, likewise. The A7
	 * IV's lenses apart, scored as LEVELS_BY_ISO_8BIT's are (in the
	 * square-root domain, on Demosaicer's camera colours): the FE 24-105mm F4
	 * G OSS's from IsoLadder and IsoLadder6 (at most 0.27 dB short of either's
	 * best), the Sigma 150-600mm's from IsoLadder3 alone; the camera's rows
	 * for any lens for others, and for PNGs that don't name their lens.
	 */
	private static final Object[][] LEVELS_BY_ISO = {
		{"ILCE-7M4", "", "FE 24-105mm F4 G OSS", null, new int[][] {
			{141,   1, 0, 1, 0},
			{283,   1, 0, 1, 0},
			{566,   1, 1, 1, 0},
			{1131,  1, 1, 2, 0},
			{2263,  1, 2, 2, 2},
			{4525,  2, 2, 2, 7},
			{Integer.MAX_VALUE, 2, 3, 3, 9}}},
		{"ILCE-7M4", "", "150-600mm F5-6.3 DG DN OS | Sports 021", null, new int[][] {
			{141,   0, 1, 1, 0},
			{283,   1, 1, 2, 0},
			{566,   1, 2, 2, 2},
			{1131,  1, 3, 2, 4},
			{2263,  1, 3, 2, 6},
			{4525,  2, 3, 2, 10},
			{Integer.MAX_VALUE, 3, 3, 4, 10}}},
		{"ILCE-7M4", "", "", null, new int[][] {
			{141,   0, 1, 1, 0},
			{283,   1, 1, 2, 0},
			{566,   1, 1, 2, 1},
			{1131,  1, 2, 2, 3},
			{2263,  2, 2, 2, 6},
			{4525,  2, 3, 2, 10},
			{Integer.MAX_VALUE, 2, 4, 3, 10}}},
		{"SM-S928U", "main camera", "", null, new int[][] {
			{70,    1, 1, 2, 6},
			{141,   1, 2, 2, 8},
			{281,   1, 2, 3, 9},
			{562,   2, 2, 3, 10},
			{1125,  4, 2, 4, 10},
			{2251,  4, 4, 4, 10},
			{Integer.MAX_VALUE, 4, 5, 4, 10}}},
		{"SM-S928U", "5x telephoto", "", null, new int[][] {
			{70,    1, 1, 2, 5},
			{141,   1, 2, 2, 10},
			{281,   2, 2, 4, 10},
			{562,   2, 4, 4, 10},
			{1127,  4, 4, 6, 10},
			{2253,  4, 7, 6, 10},
			{Integer.MAX_VALUE, 4, 10, 6, 10}}},
	};

	/**
	 * Levels for 8-bit sRGB camera images (Demosaicer's --srgb8: the camera's
	 * white balance, colour matrix and sRGB curve applied, rounded to 8
	 * bits), laid out as LEVELS_BY_ISO. The colour matrix mixes the
	 * channels' noise into the colour differences, so they want more
	 * smoothing than the camera's own colours do. The A7 IV's: its
	 * IsoLadder (53 mm, f/5.6), IsoLadder3 (150 mm, f/6.3) and IsoLadder6
	 * (68 mm, f/4) ladders, converted with Demosaicer --srgb8; each ISO's
	 * best-agreeing frame scored against its ladder's ISO 100 frames
	 * averaged (aligned to it exactly, fitted to its brightness, what moved
	 * between the frames left out), PSNR on G and on G - R and G - B; the
	 * levels whose worst shortfall from any ladder's own best is least,
	 * never falling as the ISO rises (at most 0.41 dB short of a ladder's
	 * best). The A7 IV's lenses apart: the FE 24-105mm F4 G OSS's from
	 * IsoLadder and IsoLadder6 (at most 0.31 dB short), the Sigma
	 * 150-600mm's from IsoLadder3 alone; the camera's row for any lens (all
	 * three ladders) for others, and for PNGs that don't name their lens.
	 * The Galaxy S24 Ultra's main camera (f/1.7) and 5x telephoto (f/3.4) in
	 * MotionCam's DNGs: its IsoLadder4 and IsoLadder5 ladders, the same way
	 * (the ISO 50 frames the reference); their colour wants the strongest
	 * levels from ISO 100 up, and G reaches the scored grid's top (6:8).
	 */
	private static final Object[][] LEVELS_BY_ISO_8BIT = {
		{"ILCE-7M4", "", "FE 24-105mm F4 G OSS", null, new int[][] {
			{141,   1, 0, 2, 0},
			{283,   1, 1, 2, 0},
			{566,   1, 1, 2, 2},
			{1131,  2, 1, 3, 4},
			{2263,  2, 2, 3, 9},
			{4525,  2, 3, 4, 10},
			{Integer.MAX_VALUE, 3, 4, 10, 10}}},
		{"ILCE-7M4", "", "150-600mm F5-6.3 DG DN OS | Sports 021", null, new int[][] {
			{141,   2, 0, 3, 0},
			{283,   2, 0, 3, 3},
			{566,   3, 0, 3, 5},
			{1131,  4, 0, 3, 9},
			{2263,  4, 3, 4, 10},
			{4525,  4, 4, 10, 10},
			{Integer.MAX_VALUE, 4, 7, 10, 10}}},
		{"ILCE-7M4", "", "", null, new int[][] {
			{141,   1, 0, 2, 0},
			{283,   2, 0, 3, 0},
			{566,   2, 0, 3, 3},
			{1131,  3, 0, 3, 6},
			{2263,  3, 1, 3, 9},
			{4525,  3, 3, 5, 10},
			{Integer.MAX_VALUE, 3, 5, 10, 10}}},
		{"SM-S928U", "main camera", "", null, new int[][] {
			{70,    3, 0, 5, 10},
			{141,   4, 0, 10, 10},
			{281,   4, 1, 10, 10},
			{562,   4, 4, 10, 10},
			{1125,  4, 8, 10, 10},
			{2251,  6, 8, 10, 10},
			{Integer.MAX_VALUE, 6, 8, 10, 10}}},
		{"SM-S928U", "5x telephoto", "", null, new int[][] {
			{70,    1, 2, 3, 10},
			{141,   2, 3, 10, 10},
			{281,   3, 6, 10, 10},
			{562,   4, 8, 10, 10},
			{1127,  6, 8, 10, 10},
			{2253,  6, 8, 10, 10},
			{Integer.MAX_VALUE, 6, 8, 10, 10}}},
	};

	/**
	 * The levels for a deep image from a camera at an ISO (LEVELS_BY_ISO),
	 * or null if there are none for that camera.
	 *
	 * @param model   the camera model (a PNG's "Source" entry, such as ILCE-7M4)
	 * @param fNumber the f-number (to tell a phone's cameras apart), 0 if unknown
	 * @param iso     the ISO
	 * @return {bilateral levels, anisotropic levels}, each for G, G - R and G - B; or null
	 */
	static int[][] levelsFor(String model, double fNumber, int iso)
	{
		return levelsFor(model, fNumber, iso, 16);
	}

	/**
	 * The levels for an image from a camera at an ISO, for any lens, its
	 * camera unit (a phone's) found from its f-number: see
	 * {@link #levelsFor(String, String, String, int, int)}.
	 *
	 * @param model   the camera model (a PNG's "Source" entry, such as ILCE-7M4)
	 * @param fNumber the f-number (to tell a phone's cameras apart), 0 if unknown
	 * @param iso     the ISO
	 * @param depth   the image's bits per value (8 for an 8-bit sRGB PNG)
	 * @return {bilateral levels, anisotropic levels}, each for G, G - R and G - B; or null
	 */
	static int[][] levelsFor(String model, double fNumber, int iso, int depth)
	{
		return levelsFor(model, Exif.sensorFor(model, fNumber, 0), "", iso, depth);
	}

	/**
	 * The levels for an image from a camera, sensor and lens at an ISO, the
	 * shot's exposure time, f-number and focal length unknown: see
	 * {@link #levelsForShot}.
	 *
	 * @param model  the camera model (a PNG's "Source" entry, such as ILCE-7M4)
	 * @param sensor a phone's camera unit (Exif.sensorOf), "" or null for none
	 * @param lens   the lens (a PNG's "Lens" entry), "" or null if unknown
	 * @param iso    the ISO
	 * @param depth  the image's bits per value (8 for an 8-bit sRGB PNG)
	 * @return {bilateral levels, anisotropic levels}, each for G, G - R and G - B; or null
	 */
	static int[][] levelsFor(String model, String sensor, String lens, int iso, int depth)
	{
		return rowFor(cameraFor(model, sensor, lens, 0, 0, 0, depth), iso);
	}

	/**
	 * The levels for a shot, from a PNG's text entries ("Source", "Sensor",
	 * "Lens", "ISO", "Exposure time", "F-number", "Focal length"): a deep
	 * image's (depth over 8: LEVELS_BY_ISO), or an 8-bit sRGB one's
	 * (LEVELS_BY_ISO_8BIT). The table's narrowest entry for the camera and
	 * sensor that takes the shot: one for its lens before one for any lens,
	 * then the one with the most limits on the exposure time, f-number and
	 * focal length (each holding the shot's), then the first; null if none.
	 *
	 * @param text  the PNG's text entries
	 * @param depth the image's bits per value (8 for an 8-bit sRGB PNG)
	 * @return {bilateral levels, anisotropic levels}, each for G, G - R and G - B; or null
	 */
	static int[][] levelsForShot(Map<String, String> text, int depth)
	{
		return rowFor(cameraForShot(text, depth), Exif.isoOf(text));
	}

	/**
	 * What levelsForShot's levels were measured for: the camera model, then
	 * ", " and the sensor if it's a phone's camera unit, ", " and the lens if
	 * they're that lens's own, and the shots they're for if they're limited
	 * (such as "up to 1 s, f/4-5.6, 24-50 mm"); "" if there are none.
	 *
	 * @param text  the PNG's text entries
	 * @param depth the image's bits per value
	 * @return such as "ILCE-7M4, FE 24-105mm F4 G OSS", "SM-S928U, main camera", or "ILCE-7M4"
	 */
	static String levelsSourceFor(Map<String, String> text, int depth)
	{
		return sourceOf(cameraForShot(text, depth));
	}

	/**
	 * What the levels for a camera, sensor and lens were measured for (the
	 * shot otherwise unknown): see {@link #levelsSourceFor}.
	 *
	 * @param model  the camera model (a PNG's "Source" entry)
	 * @param sensor a phone's camera unit, "" or null for none
	 * @param lens   the lens (a PNG's "Lens" entry), "" or null if unknown
	 * @param depth  the image's bits per value
	 * @return such as "ILCE-7M4, FE 24-105mm F4 G OSS", "SM-S928U, main camera", or "ILCE-7M4"
	 */
	static String levelsSource(String model, String sensor, String lens, int depth)
	{
		return sourceOf(cameraFor(model, sensor, lens, 0, 0, 0, depth));
	}

	/** A table entry's row for an ISO, as levels; null if no entry. */
	private static int[][] rowFor(Object[] camera, int iso)
	{
		if(camera == null || iso <= 0) return null;
		for(int[] row : (int[][]) camera[4])
			if(iso <= row[0])
				return new int[][] {{row[1], row[3], row[3]}, {row[2], row[4], row[4]}};
		return null;
	}

	/** The table's entry for a PNG's text entries' shot (cameraFor). */
	private static Object[] cameraForShot(Map<String, String> text, int depth)
	{
		return cameraFor(text.get("Source"), Exif.sensorOf(text), Exif.lensOf(text), Exif.exposureOf(text),
		                 Exif.fNumberOf(text), Exif.focalLengthOf(text), depth);
	}

	/** A table entry's description (levelsSourceFor's); "" if no entry. */
	private static String sourceOf(Object[] camera)
	{
		if(camera == null) return "";
		String   measured        = (String) camera[0];
		String   measured_sensor = (String) camera[1];
		String   measured_lens   = (String) camera[2];
		double[] shots           = (double[]) camera[3];
		if(measured_sensor.length() > 0)
			measured = measured + ", " + measured_sensor;
		if(measured_lens.length() > 0)
			measured = measured + ", " + measured_lens;
		if(shots != null)
		{
			String[] units  = {" s", "", " mm"};
			String[] before = {"", "f/", ""};
			for(int k = 0; k < 3; k++)
			{
				String limit = limitText(shots[2 * k], shots[2 * k + 1], before[k], units[k]);
				if(limit.length() > 0)
					measured = measured + ", " + limit;
			}
		}
		return measured;
	}

	/** A range as text ("f/4-5.6", "up to 1 s", "from 50 mm"); "" if it has no limit. */
	private static String limitText(double lo, double hi, String before, String unit)
	{
		boolean low_limit  = lo > 0;
		boolean high_limit = hi < ANY;
		if(low_limit && high_limit)
			return before + Exif.decimal(lo) + "-" + Exif.decimal(hi) + unit;
		if(high_limit)
			return "up to " + before + Exif.decimal(hi) + unit;
		if(low_limit)
			return "from " + before + Exif.decimal(lo) + unit;
		return "";
	}

	/** Whether an entry's range holds a shot's value (0: unknown, held only by no limit). */
	private static boolean holds(double lo, double hi, double value)
	{
		boolean limited = lo > 0 || hi < ANY;
		if(!limited) return true;
		return value > 0 && value >= lo && value <= hi;
	}

	/**
	 * The table's narrowest entry for a camera, sensor and lens at a depth
	 * that holds the shot (exposure time, f-number and focal length, each 0
	 * if unknown): a lens's own before one for any lens, then the most
	 * limits, then the first; null if none.
	 */
	private static Object[] cameraFor(String model, String sensor, String lens, double exposure, double fNumber, double focal, int depth)
	{
		if(model == null) return null;
		String name        = model.trim();
		String sensor_name = "";
		String lens_name   = "";
		if(sensor != null)
			sensor_name = sensor.trim();
		if(lens != null)
			lens_name = lens.trim();
		double[]   shot  = {exposure, fNumber, focal};
		Object[][] table = LEVELS_BY_ISO_8BIT;
		if(depth > 8)
			table = LEVELS_BY_ISO;
		Object[] best       = null;
		int      best_score = -1;
		for(Object[] camera : table)
		{
			String   camera_lens = (String) camera[2];
			double[] shots       = (double[]) camera[3];
			boolean  same_camera = camera[0].equals(name);
			boolean  same_sensor = camera[1].equals(sensor_name);
			boolean  lens_own    = camera_lens.length() > 0;
			if(!same_camera || !same_sensor) continue;
			if(lens_own && !camera_lens.equals(lens_name)) continue;
			int     score      = 0;
			boolean holds_shot = true;
			if(lens_own)
				score = 100;
			if(shots != null)
				for(int k = 0; k < 3; k++)
				{
					double lo = shots[2 * k], hi = shots[2 * k + 1];
					if(!holds(lo, hi, shot[k]))
						holds_shot = false;
					if(lo > 0 || hi < ANY)
						score++;
				}
			if(holds_shot && score > best_score)
			{
				best       = camera;
				best_score = score;
			}
		}
		return best;
	}

	/** The bilateral filter's window radius (5 x 5). */
	static final int RADIUS = 2;

	/** The weights' scale (12 bits). */
	static final int ONE = 4096;

	/** The largest difference between two values (G - R, G - B: -255 to 255). */
	static final int SPAN = 510;

	/**
	 * Red, green and blue, smoothed: G, G - R and G - B, each through the
	 * bilateral filter at its level, then anisotropic diffusion at its level
	 * (0: that filter not used), then red = G - (G - R) and blue = G - (G -
	 * B), from the smoothed ones, kept to 0 to 255.
	 *
	 * @param rgb         red, green and blue (0 to 255)
	 * @param xdim        the width
	 * @param ydim        the height
	 * @param bilateral   each channel's bilateral level (G, G - R, G - B): 0 to MAX_LEVEL
	 * @param anisotropic each channel's anisotropic level: 0 to MAX_LEVEL
	 * @param threads     the threads to use
	 * @return the smoothed channels (new arrays), or rgb itself if every
	 *         level is 0
	 */
	public static int[][] smooth(int[][] rgb, int xdim, int ydim, int[] bilateral, int[] anisotropic, int threads)
	{
		return smooth(rgb, xdim, ydim, bilateral, anisotropic, threads, 8);
	}

	/**
	 * smooth for values of any depth: 8 bits as above; deeper values in the
	 * square-root domain (see the class comment), red, green and blue kept to
	 * 0 to 2<sup>depth</sup> - 1.
	 *
	 * @param rgb         red, green and blue (0 to 2<sup>depth</sup> - 1)
	 * @param xdim        the width
	 * @param ydim        the height
	 * @param bilateral   each channel's bilateral level (G, G - R, G - B): 0 to MAX_LEVEL
	 * @param anisotropic each channel's anisotropic level: 0 to MAX_LEVEL
	 * @param threads     the threads to use
	 * @param depth       the bits of each value, 8 to 16
	 * @return the smoothed channels (new arrays), or rgb itself if every
	 *         level is 0
	 */
	public static int[][] smooth(int[][] rgb, int xdim, int ydim, int[] bilateral, int[] anisotropic, int threads, int depth)
	{
		if(depth > 8)
			return smoothDeep(rgb, xdim, ydim, bilateral, anisotropic, threads, depth);
		boolean any = false;
		for(int c = 0; c < 3; c++) any |= bilateral[c] > 0 || anisotropic[c] > 0;
		if(!any) return rgb;
		int n = xdim * ydim;
		int[][] ch = {rgb[1], new int[n], new int[n]};
		for(int k = 0; k < n; k++) { ch[1][k] = rgb[1][k] - rgb[0][k]; ch[2][k] = rgb[1][k] - rgb[2][k]; }
		for(int c = 0; c < 3; c++)
		{
			int lo = (c == 0) ? 0 : -255;
			if(bilateral[c] > 0)   ch[c] = bilateral(ch[c], xdim, ydim, Math.min(bilateral[c], MAX_LEVEL), 1, threads);
			if(anisotropic[c] > 0) ch[c] = anisotropic(ch[c], xdim, ydim, Math.min(anisotropic[c], MAX_LEVEL), lo, 255, 1, threads);
		}
		int[][] out = {new int[n], ch[0].clone(), new int[n]};
		for(int k = 0; k < n; k++)
		{
			out[0][k] = Math.max(0, Math.min(255, ch[0][k] - ch[1][k]));
			out[2][k] = Math.max(0, Math.min(255, ch[0][k] - ch[2][k]));
		}
		return out;
	}

	/**
	 * smooth for a deep image: into the square-root domain, G, G - R and G -
	 * B smoothed there as 8-bit values scaled by unit, red and blue rebuilt
	 * (kept to 0 to S), and back.
	 */
	private static int[][] smoothDeep(int[][] rgb, int xdim, int ydim, int[] bilateral, int[] anisotropic, int threads, int depth)
	{
		boolean any = false;
		for(int c = 0; c < 3; c++) any |= bilateral[c] > 0 || anisotropic[c] > 0;
		if(!any) return rgb;
		int n = xdim * ydim, top = (1 << depth) - 1, unit = 1 << (depth - 7), span = 255 * unit;
		int[] root = rootTable(depth);
		int[][] t = new int[3][n];
		for(int c = 0; c < 3; c++)
			for(int k = 0; k < n; k++) t[c][k] = root[Math.max(0, Math.min(top, rgb[c][k]))];
		int[][] ch = {t[1], new int[n], new int[n]};
		for(int k = 0; k < n; k++) { ch[1][k] = t[1][k] - t[0][k]; ch[2][k] = t[1][k] - t[2][k]; }
		for(int c = 0; c < 3; c++)
		{
			int lo = (c == 0) ? 0 : -span;
			if(bilateral[c] > 0)   ch[c] = bilateral(ch[c], xdim, ydim, Math.min(bilateral[c], MAX_LEVEL), unit, threads);
			if(anisotropic[c] > 0) ch[c] = anisotropic(ch[c], xdim, ydim, Math.min(anisotropic[c], MAX_LEVEL), lo, span, unit, threads);
		}
		int[][] out = new int[3][n];
		for(int k = 0; k < n; k++)
		{
			out[0][k] = square(Math.max(0, Math.min(span, ch[0][k] - ch[1][k])), top, span);
			out[1][k] = square(ch[0][k], top, span);
			out[2][k] = square(Math.max(0, Math.min(span, ch[0][k] - ch[2][k])), top, span);
		}
		return out;
	}

	/**
	 * Into the square-root domain: for each value v, 0 to top =
	 * 2<sup>depth</sup> - 1, round(S sqrt(v / top)), S = 255 unit.
	 *
	 * @param depth the bits of each value
	 * @return the table
	 */
	static int[] rootTable(int depth)
	{
		int top = (1 << depth) - 1, span = 255 << (depth - 7);
		int[] t = new int[top + 1];
		for(int v = 0; v <= top; v++) t[v] = (int) Math.floor(span * Math.sqrt((double) v / top) + 0.5);
		return t;
	}

	/**
	 * Out of the square-root domain: round(top t<sup>2</sup> / S<sup>2</sup>), in integers (halves up).
	 *
	 * @param t    the value there, 0 to span
	 * @param top  the largest value
	 * @param span S
	 * @return the value
	 */
	static int square(int t, int top, int span)
	{
		long s2 = (long) span * span;
		return (int) ((2L * top * t * t + s2) / (2 * s2));
	}

	// ---- The bilateral filter -------------------------------------------------

	/**
	 * The bilateral filter's spatial weights: ONE exp(-(dx<sup>2</sup> +
	 * dy<sup>2</sup>) / (2 1.5<sup>2</sup>)), rounded, row by row.
	 *
	 * @return the 25 weights
	 */
	static int[] spatialWeights()
	{
		int size = 2 * RADIUS + 1;
		int[] w = new int[size * size];
		for(int dy = -RADIUS; dy <= RADIUS; dy++)
			for(int dx = -RADIUS; dx <= RADIUS; dx++)
				w[(dy + RADIUS) * size + dx + RADIUS] = (int) Math.floor(ONE * StrictMath.exp(-(double) (dx * dx + dy * dy) / 4.5) + 0.5);
		return w;
	}

	/**
	 * The bilateral filter's range weights at a level: ONE
	 * exp(-d<sup>2</sup> / (2 sigma<sup>2</sup>)), sigma = level<sup>2</sup>
	 * unit, rounded, for d from 0 to SPAN unit.
	 *
	 * @param level the level
	 * @param unit  1 for 8-bit values; a deep image's scale (smoothDeep)
	 * @return the weights
	 */
	static int[] rangeWeights(int level, int unit)
	{
		double sigma = level * level * unit, r2 = 2.0 * sigma * sigma;
		int[] w = new int[SPAN * unit + 1];
		for(int d = 0; d < w.length; d++) w[d] = (int) Math.floor(ONE * StrictMath.exp(-((double) d * d) / r2) + 0.5);
		return w;
	}

	/**
	 * The bilateral filter: each pixel the weighted mean of its 5 x 5 window
	 * (the parts inside the image), rounded to the nearest (halves up).
	 *
	 * @param src     the channel
	 * @param xdim    the width
	 * @param ydim    the height
	 * @param level   1 to MAX_LEVEL
	 * @param unit    1 for 8-bit values; a deep image's scale (smoothDeep)
	 * @param threads the threads to use
	 * @return the smoothed channel
	 */
	static int[] bilateral(int[] src, int xdim, int ydim, int level, int unit, int threads)
	{
		int[] ws = spatialWeights(), wr = rangeWeights(level, unit);
		int[] dst = new int[src.length];
		int size = 2 * RADIUS + 1, parts = Math.max(1, Math.min(threads, ydim));
		ViewerSupport.parallel(parts, part ->
		{
			int y0 = (int) ((long) ydim * part / parts), y1 = (int) ((long) ydim * (part + 1) / parts);
			for(int y = y0; y < y1; y++)
			{
				int ylo = Math.max(0, y - RADIUS), yhi = Math.min(ydim - 1, y + RADIUS);
				for(int x = 0; x < xdim; x++)
				{
					int xlo = Math.max(0, x - RADIUS), xhi = Math.min(xdim - 1, x + RADIUS);
					int centre = src[y * xdim + x];
					long sum_w = 0, sum_v = 0;
					for(int ny = ylo; ny <= yhi; ny++)
					{
						int row = (ny - y + RADIUS) * size - x + RADIUS;
						for(int nx = xlo; nx <= xhi; nx++)
						{
							int  v = src[ny * xdim + nx];
							long w = (long) ws[row + nx] * wr[Math.abs(v - centre)];
							sum_w += w;
							sum_v += w * v;
						}
					}
					dst[y * xdim + x] = (int) Math.floorDiv(2 * sum_v + sum_w, 2 * sum_w);
				}
			}
		});
		return dst;
	}

	// ---- Anisotropic diffusion ------------------------------------------------

	/**
	 * Anisotropic diffusion's step weights at a level: ONE lambda
	 * exp(-d<sup>2</sup> / K<sup>2</sup>), lambda 0.2 (ONE exp(...) / 5),
	 * K = (3 level + 5) unit, rounded, for d from 0 to SPAN unit.
	 *
	 * @param level the level
	 * @param unit  1 for 8-bit values; a deep image's scale (smoothDeep)
	 * @return the weights
	 */
	static int[] stepWeights(int level, int unit)
	{
		int    k  = (3 * level + 5) * unit;
		double k2 = (double) k * k;
		int[] w = new int[SPAN * unit + 1];
		for(int d = 0; d < w.length; d++) w[d] = (int) Math.floor(ONE * StrictMath.exp(-((double) d * d) / k2) / 5.0 + 0.5);
		return w;
	}

	/**
	 * Anisotropic diffusion: level passes over the image, in 256ths; each
	 * pixel moves by the sum, over its neighbours above, below, left and
	 * right (those inside the image), of the step weight (by the difference
	 * in whole values, rounded) times the difference, in 4096ths rounded;
	 * then each value rounded back to a whole one and kept from lo to hi.
	 *
	 * @param src     the channel
	 * @param xdim    the width
	 * @param ydim    the height
	 * @param level   1 to MAX_LEVEL (the passes)
	 * @param lo      the least value
	 * @param hi      the greatest value
	 * @param unit    1 for 8-bit values; a deep image's scale (smoothDeep)
	 * @param threads the threads to use
	 * @return the smoothed channel
	 */
	static int[] anisotropic(int[] src, int xdim, int ydim, int level, int lo, int hi, int unit, int threads)
	{
		int[] step = stepWeights(level, unit);
		int[][] u = new int[2][src.length];
		for(int k = 0; k < src.length; k++) u[0][k] = src[k] << 8;
		int parts = Math.max(1, Math.min(threads, ydim));
		for(int pass = 0; pass < level; pass++)
		{
			int[] a = u[pass & 1], b = u[(pass + 1) & 1];
			ViewerSupport.parallel(parts, part ->
			{
				int y0 = (int) ((long) ydim * part / parts), y1 = (int) ((long) ydim * (part + 1) / parts);
				for(int y = y0; y < y1; y++)
					for(int x = 0; x < xdim; x++)
					{
						int  k = y * xdim + x, v = a[k];
						long sum = 0;
						if(y > 0)        sum += flow(a[k - xdim] - v, step);
						if(y < ydim - 1) sum += flow(a[k + xdim] - v, step);
						if(x > 0)        sum += flow(a[k - 1] - v, step);
						if(x < xdim - 1) sum += flow(a[k + 1] - v, step);
						b[k] = v + (int) ((sum + ONE / 2) >> 12);
					}
			});
		}
		int[] last = u[level & 1], dst = new int[src.length];
		for(int k = 0; k < src.length; k++) dst[k] = Math.max(lo, Math.min(hi, (last[k] + 128) >> 8));
		return dst;
	}

	/**
	 * One neighbour's flow: its step weight (by the difference in whole
	 * values, rounded, at most the table's end) times the difference.
	 *
	 * @param d    the difference, in 256ths
	 * @param step the step weights
	 * @return the flow, in 4096ths of 256ths
	 */
	private static long flow(int d, int[] step)
	{
		return (long) step[Math.min(step.length - 1, (Math.abs(d) + 128) >> 8)] * d;
	}
}
