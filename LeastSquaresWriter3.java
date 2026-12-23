import java.awt.image.BufferedImage;
import java.awt.image.IndexColorModel;
import java.awt.image.Raster;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import javax.imageio.ImageIO;

/**
 * LeastSquaresWriter with tANS coding (tabled asymmetric numeral systems, the
 * coder in Zstandard) in place of the range coder: a PNG in, a .lst file out
 * (read by LeastSquaresReader3). The prediction, the contexts, the symbols,
 * the bands and threads and the timing are LeastSquaresWriter's, so the
 * coders can be compared directly. Like Huffman, tANS decodes a symbol with
 * a table lookup and a few bits; like the range coder, it can spend less
 * than a bit on a likely symbol.
 *
 * <pre>
 *   java LeastSquaresWriter3 in.png out.lst [threads]
 * </pre>
 *
 * <h2>The shares</h2>
 * As in LeastSquaresWriter2, each band is gone through twice, and the first
 * time the symbols are counted for each channel and context. Each table's
 * counts are scaled to shares of 4096 (2^12), each symbol that comes up at
 * least 1, and the shares go at the start of the band's stream.
 *
 * <h2>How tANS works</h2>
 * The coder has a state, a number from 4096 to 8191 (a separate one for each
 * table). The 4096 states are dealt out among the symbols, each symbol
 * getting as many as its share, spread evenly (see spread). Coding symbol s,
 * with share f, takes the state x to one of s's states: x is shifted right
 * by just enough bits (nb) to bring it into f .. 2f - 1, those nb bits are
 * sent, and what's left, f + k, picks s's k-th state. The decoder goes the
 * other way: a state says which symbol it is (the k-th of its symbol's), so
 * the previous state is f + k shifted back left by nb bits, with the nb bits
 * read back in. A likely symbol has a large share, so few bits are shifted
 * out: a share of 3/4 of the states costs about 0.4 bits.
 * <p>
 * The decoder takes the steps back in the opposite order, so the coder goes
 * through the band backwards, last value first, keeping the bits it sends
 * (with the errors' lower bits) in a list; the stream is that list from its
 * end, so the reader reads it front to back. The stream starts with the
 * shares and each table's final state: the reader's first.
 */
public class LeastSquaresWriter3
{
	/** Not used: everything here is static. */
	private LeastSquaresWriter3() {}

	// ---- The prediction and the contexts ------------------------------------------------
	static final int RADIUS   = 5;    // the fit's window: RADIUS rows above, RADIUS columns either side
	static final int CONTEXTS = 16;   // for each channel

	// ---- The symbols and the coder ----------------------------------------------------
	static final int SIZES      = 18;              // sizes of error: 0 .. 17
	static final int SYMBOLS    = 2 * SIZES - 1;   // 0, then each size + and -: 35
	static final int TABLE_LOG  = 12;              // the states: 2^TABLE_LOG of them
	static final int TABLE_SIZE = 1 << TABLE_LOG;

	// ---- The bands ----------------------------------------------------------------------
	static final int BAND_ROWS = 256;   // rows in a band (the last can have fewer)
	static int       threads;           // how many threads code the bands

	// ---- The file ---------------------------------------------------------------------
	static byte[] out;        // the coded file
	static int    out_size;   // how many of its bytes are written

	/**
	 * Reads the PNG, times the coding, writes the .lst file.
	 *
	 * @param args the PNG to read, the file to write, and (if given) how many threads to use
	 * @throws Exception if a file can't be read or written, or a thread fails
	 */
	public static void main(String[] args) throws Exception
	{
		if(args.length < 2)
		{
			System.out.println("Usage: java LeastSquaresWriter3 in.png out.lst [threads]");
			return;
		}
		threads = Runtime.getRuntime().availableProcessors();
		if(args.length > 2)
			threads = Integer.parseInt(args[2]);

		// ---- Read the PNG into one int array per channel ---------------------------
		BufferedImage image = ImageIO.read(new File(args[0]));
		if(image == null)
		{
			System.out.println(args[0] + ": not an image ImageIO reads");
			return;
		}
		if(image.getColorModel() instanceof IndexColorModel)
		{
			// A palette image: code its colours, not its palette indexes.
			BufferedImage rgb;
			if(image.getColorModel().hasAlpha())
				rgb = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_4BYTE_ABGR);
			else
				rgb = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_3BYTE_BGR);
			rgb.getGraphics().drawImage(image, 0, 0, null);
			image = rgb;
		}
		Raster raster   = image.getRaster();
		int    width    = raster.getWidth();
		int    height   = raster.getHeight();
		int    channels = raster.getNumBands();
		int    bits     = image.getColorModel().getComponentSize(0);
		if(bits != 8 && bits != 16)
		{
			System.out.println(args[0] + ": " + bits + " bits a sample; only 8 and 16 are handled");
			return;
		}
		int[][] pixels = new int[channels][width * height];
		for(int c = 0; c < channels; c++)
			raster.getSamples(0, 0, width, height, c, pixels[c]);

		// ---- Time the coding: once (it takes long enough that Java has compiled
		// the code early on) ----------------------------------------------------------
		long   start   = System.nanoTime();
		encode(pixels, width, height, channels, bits);
		double seconds = (System.nanoTime() - start) / 1e9;
		double samples = (double) width * height * channels;
		System.out.println(String.format("%.3f s: %.2f million samples a second (%d threads)",
		                                 seconds, samples / seconds / 1e6, threads));

		// ---- Write the file --------------------------------------------------------------
		try(FileOutputStream file = new FileOutputStream(args[1]))
		{
			file.write(out, 0, out_size);
		}
		long   png_bytes = new File(args[0]).length();
		double raw_bytes = samples * bits / 8;   // the samples as they are, uncompressed
		System.out.println(String.format("%s: %d x %d, %d channel(s), %d bits; %,d bytes as PNG, %,d coded "
		                                 + "(%.3f bits a sample); wrote %s",
		                                 args[0], width, height, channels, bits, png_bytes, out_size,
		                                 8.0 * out_size / samples, args[1]));
		System.out.println(String.format("compression rate %.4f (the coded size / the raw samples' size); the PNG's %.4f",
		                                 out_size / raw_bytes, png_bytes / raw_bytes));
	}

	/**
	 * Codes an image into out (out_size bytes): a header (the magic "LST1",
	 * width, height, channels, bits), each band's stream's length, then the
	 * streams. The bands are coded at the same time, shared out among the
	 * threads.
	 */
	static void encode(int[][] pixels, int width, int height, int channels, int bits) throws Exception
	{
		// ---- Code the bands ----------------------------------------------------------------
		int             bands   = (height + BAND_ROWS - 1) / BAND_ROWS;
		BandCoder[]     coders  = new BandCoder[bands];
		ExecutorService pool    = Executors.newFixedThreadPool(threads);
		List<Future<?>> results = new ArrayList<>();
		for(int b = 0; b < bands; b++)
		{
			int first_row = b * BAND_ROWS;
			int end_row   = Math.min(height, first_row + BAND_ROWS);
			coders[b] = new BandCoder(pixels, width, first_row, end_row, bits);
			results.add(pool.submit(coders[b]));
		}
		for(Future<?> result : results)
			result.get();   // waits for it (and passes on anything that went wrong)
		pool.shutdown();

		// ---- Put the file together -------------------------------------------------------
		int file_size = 14 + 4 * bands;
		for(BandCoder coder : coders)
			file_size += coder.out_size;
		out      = new byte[file_size];
		out_size = 0;
		writeInt(0x4C535431);   // "LST1"
		writeInt(width);
		writeInt(height);
		out[out_size++] = (byte) channels;
		out[out_size++] = (byte) bits;
		for(BandCoder coder : coders)
			writeInt(coder.out_size);
		for(BandCoder coder : coders)
		{
			System.arraycopy(coder.out, 0, out, out_size, coder.out_size);
			out_size += coder.out_size;
		}
	}

	/**
	 * A table's shares from its counts: each count scaled to TABLE_SIZE (4096)
	 * in all, each symbol that comes up at least 1, one that doesn't 0; what's
	 * left from rounding down goes to the most common symbol.
	 */
	static int[] makeShares(int[] count)
	{
		int  n     = count.length;
		long total = 0;
		int  used  = 0;   // symbols that come up
		int  most  = 0;   // the most common
		for(int i = 0; i < n; i++)
		{
			total += count[i];
			if(count[i] > 0)
				used++;
			if(count[i] > count[most])
				most = i;
		}
		int[] share = new int[n];
		if(total == 0)
			return share;   // the table isn't used
		int sum = 0;
		for(int i = 0; i < n; i++)
			if(count[i] > 0)
			{
				share[i] = 1 + (int) (count[i] * (long) (TABLE_SIZE - used) / total);
				sum     += share[i];
			}
		share[most] += TABLE_SIZE - sum;
		return share;
	}

	/**
	 * Deals out the 4096 states among the symbols, each as many as its share:
	 * symbol by symbol, each taking the next state 2563 on (about 5/8 of the
	 * way round, odd, so every state is reached once), which spreads each
	 * symbol's states evenly. Returns each state's symbol.
	 */
	static int[] spread(int[] share)
	{
		int[] symbol_of = new int[TABLE_SIZE];
		int   step      = (TABLE_SIZE >> 1) + (TABLE_SIZE >> 3) + 3;
		int   position  = 0;
		for(int s = 0; s < share.length; s++)
			for(int i = 0; i < share[s]; i++)
			{
				symbol_of[position] = s;
				position            = (position + step) & (TABLE_SIZE - 1);
			}
		return symbol_of;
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
	 * One band's coder: its tANS tables (one for each channel and context) and
	 * its stream of bytes. run() codes the band (so it can be given to a
	 * thread).
	 */
	static class BandCoder implements Runnable
	{
		// ---- The band --------------------------------------------------------------------
		final int[][] pixels;               // the image's channels
		final int     width;
		final int     first_row, end_row;   // the band's rows: first_row .. end_row - 1
		final int     bits;

		// ---- The stream ------------------------------------------------------------------
		long   bit_buffer;   // bits not yet written: the low bit_count of them
		int    bit_count;
		byte[] out;          // the coded bytes
		int    out_size;     // how many of them are written

		BandCoder(int[][] pixels, int width, int first_row, int end_row, int bits)
		{
			this.pixels    = pixels;
			this.width     = width;
			this.first_row = first_row;
			this.end_row   = end_row;
			this.bits      = bits;
		}

		/** Codes the band into out (out_size bytes). */
		public void run()
		{
			int channels = pixels.length;
			int rows     = end_row - first_row;
			int samples  = width * rows;
			int max      = (1 << bits) - 1;

			// ---- The first time through: predict, and keep each error, its symbol
			// and its context; count the symbols for each channel and context ----------
			int[][]   errors   = new int[channels][samples];
			byte[][]  symbols  = new byte[channels][samples];
			byte[][]  contexts = new byte[channels][samples];
			int[][][] count    = new int[channels][CONTEXTS][SYMBOLS];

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
						int prediction  = fits[c].predict(pixels, x, y, first_row, width, max);
						int error       = pixels[c][k] - prediction;
						errors[c][here] = error;
						int context     = context(errors[c], x, y - first_row, width);

						// The symbol: 0 for 0; 2 * size - 1 for +, 2 * size for -.
						int size   = 32 - Integer.numberOfLeadingZeros(Math.abs(error));
						int symbol = 0;
						if(error > 0)
							symbol = 2 * size - 1;
						else if(error < 0)
							symbol = 2 * size;
						symbols[c][here]  = (byte) symbol;
						contexts[c][here] = (byte) context;
						count[c][context][symbol]++;
					}
				}

			// ---- The tables: for each channel and context, its shares, and for
			// each symbol its states in order (symbol s's k-th state is
			// state_list[first_state[s] + k]) --------------------------------------------
			int[][][] share       = new int[channels][CONTEXTS][];
			int[][][] first_state = new int[channels][CONTEXTS][SYMBOLS];
			int[][][] state_list  = new int[channels][CONTEXTS][TABLE_SIZE];
			int[][][] top_bit     = new int[channels][CONTEXTS][SYMBOLS];   // the top bit of each share
			for(int c = 0; c < channels; c++)
				for(int t = 0; t < CONTEXTS; t++)
				{
					share[c][t] = makeShares(count[c][t]);
					int[] f = share[c][t];
					int   next = 0;
					for(int s = 0; s < SYMBOLS; s++)
					{
						first_state[c][t][s] = next;
						next                += f[s];
						if(f[s] > 0)
							top_bit[c][t][s] = 31 - Integer.numberOfLeadingZeros(f[s]);
					}
					int[] symbol_of = spread(f);
					int[] seen      = new int[SYMBOLS];   // each symbol's states listed so far
					for(int state = 0; state < TABLE_SIZE; state++)
					{
						int s = symbol_of[state];
						if(f[s] > 0)
						{
							state_list[c][t][first_state[c][t][s] + seen[s]] = state;
							seen[s]++;
						}
					}
				}

			// ---- Code the band backwards: keep the bits to send in a list, two
			// items for each value (its lower bits, then its state's bits), so
			// that read from the end the list gives them in the reader's order ---------
			int[]  chunk_value = new int[2 * samples * channels];
			byte[] chunk_bits  = new byte[2 * samples * channels];
			int    chunks      = 0;

			// Each table's state x, TABLE_SIZE .. 2 TABLE_SIZE - 1, starting at TABLE_SIZE.
			int[][] state = new int[channels][CONTEXTS];
			for(int c = 0; c < channels; c++)
				java.util.Arrays.fill(state[c], TABLE_SIZE);
			int[] lower_mask = new int[SYMBOLS];   // picks a symbol's lower bits out of the magnitude
			for(int i = 0; i < SYMBOLS; i++)
				lower_mask[i] = (1 << Math.max(0, (i + 1) / 2 - 1)) - 1;

			for(int here = samples - 1; here >= 0; here--)
				for(int c = channels - 1; c >= 0; c--)
				{
					int s = symbols[c][here];
					int t = contexts[c][here];

					// The lower bits, as they are.
					chunk_value[chunks] = Math.abs(errors[c][here]) & lower_mask[s];
					chunk_bits[chunks]  = (byte) Integer.bitCount(lower_mask[s]);
					chunks++;

					// The symbol: shift x right until it's in f .. 2f - 1 (nb bits, sent),
					// then go to s's (x - f)-th state.
					int x  = state[c][t];
					int f  = share[c][t][s];
					int nb = TABLE_LOG - top_bit[c][t][s];
					if((x >> nb) < f)
						nb--;
					chunk_value[chunks] = x & ((1 << nb) - 1);
					chunk_bits[chunks]  = (byte) nb;
					chunks++;
					state[c][t] = TABLE_SIZE + state_list[c][t][first_state[c][t][s] + (x >> nb) - f];
				}

			// ---- Write the stream: the shares, each used table's final state, then
			// the list from its end ---------------------------------------------------------
			out        = new byte[(int) Math.min(Integer.MAX_VALUE - 16, 64 + 8L * CONTEXTS * SYMBOLS * channels
			                                     + 4L * samples * channels)];
			out_size   = 0;
			bit_buffer = 0;
			bit_count  = 0;
			for(int c = 0; c < channels; c++)
				for(int t = 0; t < CONTEXTS; t++)
					for(int s = 0; s < SYMBOLS; s++)
					{
						// A share: how many bits it has (4 bits: 0 for 0), then those below its top one.
						int f = share[c][t][s];
						int n = 32 - Integer.numberOfLeadingZeros(f);
						put(n, 4);
						if(n > 1)
							put(f & ((1 << (n - 1)) - 1), n - 1);
					}
			for(int c = 0; c < channels; c++)
				for(int t = 0; t < CONTEXTS; t++)
					if(used(share[c][t]))
						put(state[c][t] - TABLE_SIZE, TABLE_LOG);
			for(int i = chunks - 1; i >= 0; i--)
				put(chunk_value[i], chunk_bits[i]);

			// ---- Finish: the last bits, the rest of their byte 0s -------------------------
			while(bit_count > 0)
			{
				if(bit_count >= 8)
				{
					bit_count -= 8;
					out[out_size++] = (byte) (bit_buffer >>> bit_count);
				}
				else
				{
					out[out_size++] = (byte) (bit_buffer << (8 - bit_count));
					bit_count = 0;
				}
			}
		}

		/**
		 * Puts the low n bits of value (n at most 32) after those already
		 * put, and writes 32 of them once there are that many.
		 */
		void put(long value, int n)
		{
			bit_buffer  = (bit_buffer << n) | value;
			bit_count  += n;
			if(bit_count >= 32)
			{
				bit_count -= 32;
				int word = (int) (bit_buffer >>> bit_count);
				out[out_size]      = (byte) (word >> 24);
				out[out_size + 1]  = (byte) (word >> 16);
				out[out_size + 2]  = (byte) (word >> 8);
				out[out_size + 3]  = (byte) word;
				out_size          += 4;
			}
		}

		/** Whether a table is used: whether any of its shares isn't 0. */
		static boolean used(int[] share)
		{
			for(int f : share)
				if(f > 0)
					return true;
			return false;
		}
	}

	/** Four bytes, high first (as DataOutputStream writes an int). */
	static void writeInt(int v)
	{
		out[out_size++] = (byte) (v >> 24);
		out[out_size++] = (byte) (v >> 16);
		out[out_size++] = (byte) (v >> 8);
		out[out_size++] = (byte) v;
	}
}
