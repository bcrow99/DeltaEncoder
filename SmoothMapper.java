/**
 * Smoothing before quantizing (the writers' Quantization &gt; Smoothing):
 * edge-preserving noise reduction of red, green and blue, or of the colour
 * only, by a bilateral filter or anisotropic diffusion, at a level from 0
 * (none) to MAX_LEVEL. The file format doesn't change: the smoothed image is
 * what's quantized and coded, and the readers decode it as any other.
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
 * <li>Channels RGB: red, green and blue each smoothed.
 * <li>Channels COLOUR: blue - green and red - green smoothed, and blue and red
 * rebuilt from green, which is left as it was: the colour noise (most of a
 * camera's, after demosaicing) goes, the brightness detail stays.
 * <li>BILATERAL: DeltaMapper.bilateralSmooth's filter (DeltaEncoder's
 * DeltaMapper, for DeltaWriter): a 5 x 5 window, spatial sigma 1.5, range
 * sigma level<sup>2</sup>; each pixel the weighted mean of its window, a
 * neighbour's weight its spatial weight times its range weight (by how far
 * its value is from the pixel's). Weights out of 4096.
 * <li>ANISOTROPIC: Perona-Malik diffusion, as DeltaMapper.anisotropicSmooth:
 * level passes, each moving a pixel toward its 4 neighbours by lambda times
 * the conductance exp(-d<sup>2</sup>/K<sup>2</sup>) times the difference d,
 * K = 3 level + 5; but lambda 0.2, not 0.25 (at 0.25, a pattern alternating
 * pixel by pixel passes through each pass unchanged but for its sign, so
 * the finest noise wasn't reduced). The values are kept in 256ths between
 * passes.
 * </ul>
 */
public class SmoothMapper
{
	/** Not made: static methods only. */
	private SmoothMapper() { }

	/** Channels: red, green and blue each smoothed. */
	static final int RGB    = 0;
	/** Channels: only the colour (blue - green and red - green). */
	static final int COLOUR = 1;
	/** The channel choices' names, by RGB and COLOUR (the menu's). */
	static final String[] CHANNEL_NAMES = {"Red, Green and Blue", "Color Only"};

	/** The bilateral filter. */
	static final int BILATERAL   = 0;
	/** Anisotropic (Perona-Malik) diffusion. */
	static final int ANISOTROPIC = 1;
	/** The filters' names, by BILATERAL and ANISOTROPIC (the menu's). */
	static final String[] FILTER_NAMES = {"Bilateral", "Anisotropic"};

	/** The strongest level (0: no smoothing). */
	static final int MAX_LEVEL = 10;

	/** The bilateral filter's window radius (5 x 5). */
	static final int RADIUS = 2;

	/** The weights' scale (12 bits). */
	static final int ONE = 4096;

	/** The largest difference between two values (colour: -255 to 255). */
	static final int SPAN = 510;

	/**
	 * Red, green and blue smoothed.
	 *
	 * @param rgb      red, green and blue (0 to 255; any order, as long as
	 *                 the second is green)
	 * @param xdim     the width
	 * @param ydim     the height
	 * @param channels RGB or COLOUR
	 * @param filter   BILATERAL or ANISOTROPIC
	 * @param level    0 (rgb itself is returned) to MAX_LEVEL
	 * @param threads  the threads to use
	 * @return the smoothed channels (new arrays, unless level is 0)
	 */
	public static int[][] smooth(int[][] rgb, int xdim, int ydim, int channels, int filter, int level, int threads)
	{
		if(level <= 0) return rgb;
		level = Math.min(level, MAX_LEVEL);
		int n = xdim * ydim;
		int[][] out = new int[3][];
		if(channels == COLOUR)
		{
			// The two colour differences (from green), smoothed, then the
			// first and last channels rebuilt from green.
			int[] a = new int[n], b = new int[n];
			for(int k = 0; k < n; k++) { a[k] = rgb[0][k] - rgb[1][k]; b[k] = rgb[2][k] - rgb[1][k]; }
			a = filter(a, xdim, ydim, filter, level, -255, 255, threads);
			b = filter(b, xdim, ydim, filter, level, -255, 255, threads);
			out[0] = new int[n]; out[1] = rgb[1].clone(); out[2] = new int[n];
			for(int k = 0; k < n; k++)
			{
				out[0][k] = Math.max(0, Math.min(255, rgb[1][k] + a[k]));
				out[2][k] = Math.max(0, Math.min(255, rgb[1][k] + b[k]));
			}
		}
		else
			for(int i = 0; i < 3; i++) out[i] = filter(rgb[i], xdim, ydim, filter, level, 0, 255, threads);
		return out;
	}

	/**
	 * One channel through a filter.
	 *
	 * @param src     the channel
	 * @param xdim    the width
	 * @param ydim    the height
	 * @param filter  BILATERAL or ANISOTROPIC
	 * @param level   1 to MAX_LEVEL
	 * @param lo      the least value
	 * @param hi      the greatest value
	 * @param threads the threads to use
	 * @return the smoothed channel
	 */
	static int[] filter(int[] src, int xdim, int ydim, int filter, int level, int lo, int hi, int threads)
	{
		return (filter == ANISOTROPIC) ? anisotropic(src, xdim, ydim, level, lo, hi, threads) : bilateral(src, xdim, ydim, level, threads);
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
	 * exp(-d<sup>2</sup> / (2 sigma<sup>2</sup>)), sigma = level<sup>2</sup>,
	 * rounded, for d from 0 to SPAN.
	 *
	 * @param level the level
	 * @return the weights
	 */
	static int[] rangeWeights(int level)
	{
		double sigma = level * level, r2 = 2.0 * sigma * sigma;
		int[] w = new int[SPAN + 1];
		for(int d = 0; d <= SPAN; d++) w[d] = (int) Math.floor(ONE * StrictMath.exp(-(double) (d * d) / r2) + 0.5);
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
	 * @param threads the threads to use
	 * @return the smoothed channel
	 */
	static int[] bilateral(int[] src, int xdim, int ydim, int level, int threads)
	{
		int[] ws = spatialWeights(), wr = rangeWeights(level);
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
	 * K = 3 level + 5, rounded, for d from 0 to SPAN.
	 *
	 * @param level the level
	 * @return the weights
	 */
	static int[] stepWeights(int level)
	{
		int    k  = 3 * level + 5;
		double k2 = k * k;
		int[] w = new int[SPAN + 1];
		for(int d = 0; d <= SPAN; d++) w[d] = (int) Math.floor(ONE * StrictMath.exp(-(double) (d * d) / k2) / 5.0 + 0.5);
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
	 * @param threads the threads to use
	 * @return the smoothed channel
	 */
	static int[] anisotropic(int[] src, int xdim, int ydim, int level, int lo, int hi, int threads)
	{
		int[] step = stepWeights(level);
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
	 * values, rounded, at most SPAN) times the difference.
	 *
	 * @param d    the difference, in 256ths
	 * @param step the step weights
	 * @return the flow, in 4096ths of 256ths
	 */
	private static long flow(int d, int[] step)
	{
		return (long) step[Math.min(SPAN, (Math.abs(d) + 128) >> 8)] * d;
	}
}
