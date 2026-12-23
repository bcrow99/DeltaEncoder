import java.awt.Transparency;
import java.awt.color.ColorSpace;
import java.awt.image.BufferedImage;
import java.awt.image.ComponentColorModel;
import java.awt.image.DataBuffer;
import java.awt.image.IndexColorModel;
import java.awt.image.Raster;
import java.awt.image.WritableRaster;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import javax.imageio.ImageIO;

/**
 * A lossless image coder, the reading half: a .lsa file (from
 * LeastSquaresWriter) in, a PNG out.
 *
 * <pre>
 *   java LeastSquaresReader in.lsa out.png [original.png] [threads]
 * </pre>
 *
 * It does what LeastSquaresWriter did, in the same order, with the same
 * predictions and tables (see LeastSquaresWriter for how the coding works):
 * each value is predicted, the error decoded with the table for its channel
 * and context, and the value is the prediction + the error. The bands are
 * decoded at the same time, shared out among as many threads as the
 * computer has (or as many as asked for). It times the decoding, once, and
 * given the original PNG checks every sample against it.
 */
public class LeastSquaresReader
{
	/** Not used: everything here is static. */
	private LeastSquaresReader() {}

	// ---- The prediction, the contexts, the tables and the range coder (as LeastSquaresWriter's)
	static final int  RADIUS   = 5;
	static final int  CONTEXTS = 16;
	static final int  SIZES    = 18;
	static final int  SYMBOLS  = 2 * SIZES - 1;
	static final int  SHIFT    = 12;
	static final int  SCALE    = 1 << SHIFT;
	static final int  STEP     = 32;
	static final int  LIMIT    = 1 << 16;
	static final int  REMAKE   = 64;
	static final long BOTTOM   = 1L << 24;

	// ---- The file -----------------------------------------------------------------------
	static byte[] in;   // the coded file

	// ---- The bands (as LeastSquaresWriter's) -------------------------------------------
	static final int BAND_ROWS = 256;
	static int       threads;   // how many threads decode the bands

	// ---- What the header says -------------------------------------------------------
	static int width, height, channels, bits;

	/**
	 * Reads the .lsa file, times the decoding, writes the PNG, and checks it
	 * against the original if given.
	 *
	 * @param args the file to read, the PNG to write, and if given the original
	 *             PNG and how many threads to use
	 * @throws Exception if a file can't be read or written, or a thread fails
	 */
	public static void main(String[] args) throws Exception
	{
		if(args.length < 2)
		{
			System.out.println("Usage: java LeastSquaresReader in.lsa out.png [original.png] [threads]");
			return;
		}
		// After the two files: the original PNG, and a number of threads, either or both.
		String original_name = null;
		threads = Runtime.getRuntime().availableProcessors();
		for(int i = 2; i < args.length; i++)
		{
			if(args[i].matches("[0-9]+"))
				threads = Integer.parseInt(args[i]);
			else
				original_name = args[i];
		}
		byte[] coded = Files.readAllBytes(new File(args[0]).toPath());

		// ---- Time the decoding: once ----------------------------------------------------
		long    start   = System.nanoTime();
		int[][] pixels  = decode(coded);
		double  seconds = (System.nanoTime() - start) / 1e9;
		double  samples = (double) width * height * channels;
		System.out.println(String.format("%.3f s: %.2f million samples a second (%d threads)",
		                                 seconds, samples / seconds / 1e6, threads));

		// ---- Write the PNG ------------------------------------------------------------
		BufferedImage image;
		if(bits == 8 && channels == 1)
			image = new BufferedImage(width, height, BufferedImage.TYPE_BYTE_GRAY);
		else if(bits == 8 && channels == 3)
			image = new BufferedImage(width, height, BufferedImage.TYPE_3BYTE_BGR);
		else if(bits == 8 && channels == 4)
			image = new BufferedImage(width, height, BufferedImage.TYPE_4BYTE_ABGR);
		else
		{
			// 16 bits, or grey and alpha: Java has no ready-made type, so build one.
			ColorSpace space;
			if(channels <= 2)
				space = ColorSpace.getInstance(ColorSpace.CS_GRAY);
			else
				space = ColorSpace.getInstance(ColorSpace.CS_sRGB);
			boolean alpha = channels == 2 || channels == 4;
			int     transparency;
			if(alpha)
				transparency = Transparency.TRANSLUCENT;
			else
				transparency = Transparency.OPAQUE;
			int sample_type;
			if(bits == 8)
				sample_type = DataBuffer.TYPE_BYTE;
			else
				sample_type = DataBuffer.TYPE_USHORT;
			ComponentColorModel model = new ComponentColorModel(space, alpha, false, transparency, sample_type);
			image                     = new BufferedImage(model, model.createCompatibleWritableRaster(width, height), false, null);
		}
		WritableRaster raster = image.getRaster();
		for(int c = 0; c < channels; c++)
			raster.setSamples(0, 0, width, height, c, pixels[c]);
		ImageIO.write(image, "png", new File(args[1]));
		double raw_bytes = samples * bits / 8;   // the samples as they are, uncompressed
		System.out.println(String.format("%s: %d x %d, %d channel(s), %d bits; compression rate %.4f "
		                                 + "(the coded size / the raw samples' size); wrote %s",
		                                 args[0], width, height, channels, bits, coded.length / raw_bytes, args[1]));

		// ---- Check against the original, if given ----------------------------------------
		if(original_name != null)
		{
			BufferedImage original = ImageIO.read(new File(original_name));
			if(original == null)
			{
				System.out.println(original_name + ": not an image ImageIO reads");
				return;
			}
			if(original.getColorModel() instanceof IndexColorModel)
			{
				BufferedImage rgb;
				if(original.getColorModel().hasAlpha())
					rgb = new BufferedImage(original.getWidth(), original.getHeight(), BufferedImage.TYPE_4BYTE_ABGR);
				else
					rgb = new BufferedImage(original.getWidth(), original.getHeight(), BufferedImage.TYPE_3BYTE_BGR);
				rgb.getGraphics().drawImage(original, 0, 0, null);
				original = rgb;
			}
			Raster o = original.getRaster();
			if(o.getWidth() != width || o.getHeight() != height || o.getNumBands() != channels)
			{
				System.out.println(original_name + ": a different size or number of channels");
				return;
			}
			long  different = 0;
			int[] samples_o = new int[width * height];
			for(int c = 0; c < channels; c++)
			{
				o.getSamples(0, 0, width, height, c, samples_o);
				for(int k = 0; k < width * height; k++)
					if(samples_o[k] != pixels[c][k])
						different++;
			}
			if(different == 0)
				System.out.println("Checked against " + original_name + ": every sample the same.");
			else
				System.out.println(String.format("Checked against %s: %,d samples DIFFERENT.", original_name, different));
		}
	}

	/**
	 * Decodes a .lsa file's bytes: its bands decoded at the same time,
	 * shared out among the threads. Returns the channels (and sets width,
	 * height, channels, bits).
	 */
	static int[][] decode(byte[] coded) throws Exception
	{
		in = coded;
		if(readInt(0) != 0x4C534131)
			throw new IOException("not a LeastSquaresWriter file");
		width    = readInt(4);
		height   = readInt(8);
		channels = coded[12];
		bits     = coded[13];
		int[][] pixels = new int[channels][width * height];

		// ---- Decode the bands: their streams start after the header and their lengths ----
		int             bands   = (height + BAND_ROWS - 1) / BAND_ROWS;
		ExecutorService pool    = Executors.newFixedThreadPool(threads);
		List<Future<?>> results = new ArrayList<>();
		int             at      = 14 + 4 * bands;
		for(int b = 0; b < bands; b++)
		{
			int first_row = b * BAND_ROWS;
			int end_row   = Math.min(height, first_row + BAND_ROWS);
			int length    = readInt(14 + 4 * b);
			results.add(pool.submit(new BandDecoder(pixels, first_row, end_row, coded, at, at + length)));
			at += length;
		}
		for(Future<?> result : results)
			result.get();   // waits for it (and passes on anything that went wrong)
		pool.shutdown();
		return pixels;
	}

	/** A table's shares from its counts, exactly as LeastSquaresWriter makes them. */
	static void makeShares(int[] count, int[] start)
	{
		int  n     = count.length;
		long total = 0;
		int  most  = 0;
		for(int i = 0; i < n; i++)
		{
			total += count[i];
			if(count[i] > count[most])
				most = i;
		}
		start[0] = 0;
		for(int i = 0; i < n; i++)
			start[i + 1] = start[i] + 1 + (int) (count[i] * (long) (SCALE - n) / total);
		int left = SCALE - start[n];
		for(int i = most + 1; i <= n; i++)
			start[i] += left;
	}

	/**
	 * A table's shortcut for the search: for each 64th of 4096 (target >> 6),
	 * the first symbol whose share reaches into it, so the search starts
	 * there and not at 0. It's remade with the shares.
	 */
	static void makeFirst(int[] start, int[] first)
	{
		int symbol = 0;
		for(int b = 0; b < 64; b++)
		{
			while(start[symbol + 1] <= b << 6)
				symbol++;
			first[b] = symbol;
		}
	}

	/**
	 * The context of the pixel at (x, y) in a band: from the sizes of the
	 * errors already made at W, N, NW and NE (those in the band), 0 (small)
	 * to 15 (large). errors is the band's errors for this channel, and y is
	 * counted from the band's first row.
	 */
	static int context(int[] errors, int x, int y, int width)
	{
		int k   = y * width + x;
		int sum = 0;
		if(x > 0)
			sum += 2 * Math.abs(errors[k - 1]);
		if(y > 0)
			sum += 2 * Math.abs(errors[k - width]);
		if(x > 0 && y > 0)
			sum += Math.abs(errors[k - width - 1]);
		if(y > 0 && x < width - 1)
			sum += Math.abs(errors[k - width + 1]);
		int context = 32 - Integer.numberOfLeadingZeros(sum);   // its number of bits: 0 for 0
		return Math.min(context, CONTEXTS - 1);
	}

	/** The median predictor of JPEG-LS (LOCO-I), from W, N and NW. */
	static int median(int w, int n, int nw)
	{
		if(nw >= Math.max(w, n))
			return Math.min(w, n);
		if(nw <= Math.min(w, n))
			return Math.max(w, n);
		return w + n - nw;
	}

	/**
	 * One channel's least-squares prediction, in one band: the prediction of
	 * channel c from what's already known, the pixels before it in its band
	 * (which starts at row top), and the channels before c at this pixel. As
	 * LeastSquaresCoder's, but a band's rows are treated as an image of their
	 * own, so the bands don't depend on each other.
	 * <p>
	 * The fit: each pixel of the window (the RADIUS rows above, RADIUS
	 * columns either side, and the RADIUS pixels to its left, those with all
	 * their own neighbours inside the band) gives an equation, its value =
	 * the weights times its features (N, W, NW, NE, WW, NN, a constant, and
	 * for each channel before c its value here and at W and N); the weights
	 * that make the squared misses least solve the normal equations,
	 * (F'F + a little) w = F'v, here by Cholesky's method (the equations are
	 * symmetric and positive). The prediction
	 * is the weights times this pixel's features, rounded and kept in 0..max.
	 * Near the band's edges, or if the fit fails, it's the median predictor
	 * of JPEG-LS.
	 * <p>
	 * The sums F'F and F'v aren't added up afresh for each pixel: from one
	 * pixel to the next along a row, the window gains a column on the right
	 * and loses one on the left (in the rows above), and in the pixel's own
	 * row gains the pixel just before it and loses the one RADIUS + 1 before
	 * it. So the sums are made at the row's first fitted pixel (x = 2), then
	 * each step adds the pixels coming in and takes away those going out:
	 * 12 pixels in place of 60. The features are whole numbers, so the sums
	 * are kept as longs, and are exactly what adding them up afresh gives.
	 * This means predict must be called for every pixel of a row in order,
	 * as the coding does.
	 */
	static class Fit
	{
		final int     c;          // the channel
		final int     features;   // 6 neighbours, a constant, 3 for each channel before
		final long[][] sums;      // F'F (the upper half: j >= i), with F'v as column features
		int           samples;    // how many pixels are in the sums

		// Working space.
		final long[]     fl;       // a pixel's features, as whole numbers
		final double[][] a;        // the equations being solved
		final double[]   weight;   // the fitted weights

		Fit(int c)
		{
			this.c   = c;
			features = 7 + 3 * c;
			sums     = new long[features][features + 1];
			fl       = new long[features];
			a        = new double[features][features + 1];
			weight   = new double[features];
		}

		/** The prediction at (x, y); see the class's description. */
		int predict(int[][] pixels, int x, int y, int top, int width, int max)
		{
			int[] v = pixels[c];
			int   k = y * width + x;

			// ---- Near the edges: the median predictor (as JPEG-LS), or simpler ----
			if(y < top + 2 || x < 2 || x > width - 3)
			{
				if(y == top && x == 0)
					return (max + 1) / 2;   // the band's very first: the middle value
				if(y == top)
					return v[k - 1];        // the band's first row: the pixel to the left
				if(x == 0)
					return v[k - width];    // the first column: the pixel above
				return median(v[k - 1], v[k - width], v[k - width - 1]);
			}
			int median = median(v[k - 1], v[k - width], v[k - width - 1]);

			// ---- The sums over the window: made afresh at x = 2, else moved along ----
			int first_ty = Math.max(y - RADIUS, top + 2);   // the window's rows above: first_ty .. y - 1
			if(x == 2)
			{
				for(int i = 0; i < features; i++)
					java.util.Arrays.fill(sums[i], 0);
				samples = 0;
				int last_tx = Math.min(x + RADIUS, width - 3);
				for(int ty = first_ty; ty < y; ty++)
					for(int tx = 2; tx <= last_tx; tx++)
						add(pixels, ty * width + tx, width, 1);
				// (In this pixel's own row there's nothing yet: the window starts at x = 2.)
			}
			else
			{
				int in_tx  = x + RADIUS;       // the column coming in, in the rows above
				int out_tx = x - RADIUS - 1;   // the column going out, in every row
				for(int ty = first_ty; ty < y; ty++)
				{
					if(in_tx <= width - 3)
						add(pixels, ty * width + in_tx, width, 1);
					if(out_tx >= 2)
						add(pixels, ty * width + out_tx, width, -1);
				}
				add(pixels, y * width + x - 1, width, 1);   // the pixel just before, in this row
				if(out_tx >= 2)
					add(pixels, y * width + out_tx, width, -1);
			}
			if(samples < 2 * features)
				return median;

			// ---- The equations: the sums, a little added to the diagonal -------------
			// (Only the lower half is needed: a[i][j] for j <= i, and the right side.)
			for(int i = 0; i < features; i++)
			{
				for(int j = 0; j <= i; j++)
					a[i][j] = sums[j][i];
				a[i][features]  = sums[i][features];
				a[i][i]        += 1e-6 * a[i][i] + 1e-3;
			}

			// ---- Solve by Cholesky: the equations are symmetric and positive, so
			// they're L L' w = b, L lower triangular (made in place of a's lower half);
			// then L z = b forward (z in place of b), and L' w = z back ----------------
			for(int i = 0; i < features; i++)
			{
				for(int j = 0; j <= i; j++)
				{
					double sum = a[i][j];
					for(int m = 0; m < j; m++)
						sum -= a[i][m] * a[j][m];
					if(j < i)
						a[i][j] = sum / a[j][j];
					else if(sum > 1e-9)
						a[i][i] = Math.sqrt(sum);
					else
						return median;   // not positive: the fit fails
				}
				double sum = a[i][features];
				for(int m = 0; m < i; m++)
					sum -= a[i][m] * a[m][features];
				a[i][features] = sum / a[i][i];
			}

			// Back-substitution, and the prediction as it goes: weight i times this
			// pixel's feature i.
			featuresOf(pixels, k, width);
			double prediction = 0;
			for(int row = features - 1; row >= 0; row--)
			{
				double sum = a[row][features];
				for(int j = row + 1; j < features; j++)
					sum -= a[j][row] * weight[j];
				weight[row]  = sum / a[row][row];
				prediction  += weight[row] * fl[row];
			}
			if(Double.isNaN(prediction))
				return median;
			long rounded = Math.round(prediction);
			return (int) Math.max(0, Math.min(max, rounded));
		}

		/**
		 * Adds training pixel t's equation to the sums (sign 1), or takes it
		 * away (sign -1).
		 */
		void add(int[][] pixels, int t, int width, int sign)
		{
			featuresOf(pixels, t, width);
			long target = pixels[c][t];
			for(int i = 0; i < features; i++)
			{
				long   fi  = sign * fl[i];
				long[] row = sums[i];
				for(int j = i; j < features; j++)
					row[j] += fi * fl[j];
				row[features] += fi * target;
			}
			samples += sign;
		}

		/**
		 * The features of pixel t, into fl: N, W, NW, NE, WW, NN, 1, then for
		 * each channel before c, its value at t and at W and N.
		 */
		void featuresOf(int[][] pixels, int t, int width)
		{
			int[] v = pixels[c];
			fl[0] = v[t - width];
			fl[1] = v[t - 1];
			fl[2] = v[t - width - 1];
			fl[3] = v[t - width + 1];
			fl[4] = v[t - 2];
			fl[5] = v[t - 2 * width];
			fl[6] = 1;
			for(int j = 0; j < c; j++)
			{
				fl[7 + 3 * j] = pixels[j][t];
				fl[8 + 3 * j] = pixels[j][t - 1];
				fl[9 + 3 * j] = pixels[j][t - width];
			}
		}
	}

	/**
	 * One band's decoder: its tables, its range decoder and its stream. run()
	 * decodes the band into pixels (so it can be given to a thread).
	 */
	static class BandDecoder implements Runnable
	{
		// ---- The band and its stream --------------------------------------------------
		final int[][] pixels;               // the image's channels, filled in here
		final int     first_row, end_row;   // the band's rows: first_row .. end_row - 1
		final byte[]  in;                   // the coded file
		final int     in_end;               // where the stream ends

		// ---- The range decoder's state --------------------------------------------------
		long code;    // the coded number, less the interval's start (always below range)
		long range;   // the interval's width
		long step;    // range / 4096, for the symbol being decoded
		int  in_at;   // the next byte to read

		BandDecoder(int[][] pixels, int first_row, int end_row, byte[] in, int in_start, int in_end)
		{
			this.pixels    = pixels;
			this.first_row = first_row;
			this.end_row   = end_row;
			this.in        = in;
			this.in_at     = in_start;
			this.in_end    = in_end;
		}

		/** Decodes the band: the same steps as the encoder's, in the same order. */
		public void run()
		{
			int rows = end_row - first_row;
			int max  = (1 << bits) - 1;

			// The stream's first 5 bytes (the first always 0) go into code.
			range = 0xFFFFFFFFL;
			code  = 0;
			for(int i = 0; i < 5; i++)
				code = (code << 8) | readByte();

			// The tables, as the encoder's, and for each a shortcut for the search.
			int[][][] count = new int[channels][CONTEXTS][SYMBOLS];
			int[][][] start = new int[channels][CONTEXTS][SYMBOLS + 1];
			int[][][] first = new int[channels][CONTEXTS][64];   // for each 64th of 4096: the first symbol in it
			int[][]   since = new int[channels][CONTEXTS];
			for(int c = 0; c < channels; c++)
				for(int t = 0; t < CONTEXTS; t++)
				{
					java.util.Arrays.fill(count[c][t], 1);
					makeShares(count[c][t], start[c][t]);
					makeFirst(start[c][t], first[c][t]);
				}

			int[][]    errors   = new int[channels][width * rows];
			// Each channel's fit (its sums and working space).
			Fit[] fits = new Fit[channels];
			for(int c = 0; c < channels; c++)
				fits[c] = new Fit(c);

			for(int y = first_row; y < end_row; y++)
				for(int x = 0; x < width; x++)
				{
					int k    = y * width + x;                 // in the image
					int here = (y - first_row) * width + x;   // in the band
					for(int c = 0; c < channels; c++)
					{
						// ---- Predict, as the encoder did, and the context ----------------
						int prediction = fits[c].predict(pixels, x, y, first_row, width, max);
						int context    = context(errors[c], x, y - first_row, width);

						// ---- The size and sign: which share code is in -------------------
						int[] share  = start[c][context];
						int   target = decodeTarget();
						int   symbol = first[c][context][target >> 6];   // the search's start
						while(share[symbol + 1] <= target)
							symbol++;
						decodeSymbol(share[symbol], share[symbol + 1]);
						int size = (symbol + 1) / 2;   // 0; 1, 1; 2, 2; ...

						// ---- The bits below the top one, all at once ----------------------
						int magnitude = 0;
						if(size == 1)
							magnitude = 1;   // just the top bit, which isn't sent
						else if(size > 1)
							magnitude = (1 << (size - 1)) | decodeBits(size - 1);
						int error = magnitude;
						if(symbol % 2 == 0)   // the even symbols (above 0) are the - ones
							error = -magnitude;
						errors[c][here] = error;
						pixels[c][k]    = prediction + error;

						// ---- Learn, as the encoder did -------------------------------------
						int[] counts = count[c][context];
						counts[symbol] += STEP;
						if(counts[symbol] > LIMIT)
							for(int i = 0; i < SYMBOLS; i++)
								counts[i] = (counts[i] + 1) / 2;
						since[c][context]++;
						if(since[c][context] == REMAKE)
						{
							makeShares(counts, share);
							makeFirst(share, first[c][context]);
							since[c][context] = 0;
						}
					}
				}
		}

		/**
		 * Which of the range's 4096 steps code is in (0 .. 4095): the symbol
		 * whose share holds it is the one that was coded.
		 */
		int decodeTarget()
		{
			step = range >>> SHIFT;
			return (int) Math.min(code / step, SCALE - 1);
		}

		/** Takes the symbol's share (from .. to) off, as the encoder did, using decodeTarget's step. */
		void decodeSymbol(long from, long to)
		{
			code  -= step * from;
			range  = step * (to - from);
			while(range < BOTTOM)
			{
				range <<= 8;
				code    = (code << 8) | readByte();
			}
		}

		/** k 50:50 bits at once: which of the range's 2^k equal parts code is in. */
		int decodeBits(int k)
		{
			range >>>= k;
			long value = code / range;
			code -= value * range;
			while(range < BOTTOM)
			{
				range <<= 8;
				code    = (code << 8) | readByte();
			}
			return (int) value;
		}

		/** The stream's next byte (0s past its end). */
		int readByte()
		{
			if(in_at >= in_end)
				return 0;
			return in[in_at++] & 0xff;
		}
	}

	/** Four bytes at a place, high first (as DataOutputStream writes an int). */
	static int readInt(int at)
	{
		return (in[at] & 0xff) << 24 | (in[at + 1] & 0xff) << 16 | (in[at + 2] & 0xff) << 8 | (in[at + 3] & 0xff);
	}
}
