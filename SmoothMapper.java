/**
 * Smoothing before quantizing (the writers' Quantization &gt; Smoothing):
 * edge-preserving noise reduction of three channels, G, G - R and G - B,
 * each with its own filter (a bilateral filter or anisotropic diffusion) and
 * level (0, none, to MAX_LEVEL); then red and blue are rebuilt from the
 * smoothed G and differences. The file format doesn't change: the smoothed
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

	/** The channels smoothed, each with its own filter and level: G, G - R, G - B. */
	static final String[] CHANNEL_NAMES = {"G", "G-R", "G-B"};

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

	/** The largest difference between two values (G - R, G - B: -255 to 255). */
	static final int SPAN = 510;

	/**
	 * Red, green and blue, smoothed: G, G - R and G - B, each through its
	 * filter at its level (0: left as it is), then red = G - (G - R) and
	 * blue = G - (G - B), from the smoothed ones, kept to 0 to 255.
	 *
	 * @param rgb     red, green and blue (0 to 255)
	 * @param xdim    the width
	 * @param ydim    the height
	 * @param filter  each channel's filter (G, G - R, G - B): BILATERAL or ANISOTROPIC
	 * @param level   each channel's level: 0 to MAX_LEVEL
	 * @param threads the threads to use
	 * @return the smoothed channels (new arrays), or rgb itself if every
	 *         level is 0
	 */
	public static int[][] smooth(int[][] rgb, int xdim, int ydim, int[] filter, int[] level, int threads)
	{
		if(level[0] <= 0 && level[1] <= 0 && level[2] <= 0) return rgb;
		int n = xdim * ydim;
		int[] g = rgb[1], gr = new int[n], gb = new int[n];
		for(int k = 0; k < n; k++) { gr[k] = g[k] - rgb[0][k]; gb[k] = g[k] - rgb[2][k]; }
		if(level[0] > 0) g  = filter(g,  xdim, ydim, filter[0], Math.min(level[0], MAX_LEVEL), 0, 255, threads);
		if(level[1] > 0) gr = filter(gr, xdim, ydim, filter[1], Math.min(level[1], MAX_LEVEL), -255, 255, threads);
		if(level[2] > 0) gb = filter(gb, xdim, ydim, filter[2], Math.min(level[2], MAX_LEVEL), -255, 255, threads);
		int[][] out = {new int[n], g.clone(), new int[n]};
		for(int k = 0; k < n; k++)
		{
			out[0][k] = Math.max(0, Math.min(255, g[k] - gr[k]));
			out[2][k] = Math.max(0, Math.min(255, g[k] - gb[k]));
		}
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
