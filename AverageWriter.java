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
 * A fast lossless image coder, the writing half: a PNG in, a .av file out
 * (read by AverageReader). HorizontalWriter with a better prediction: each
 * value is predicted by the average of the pixel to its left and the one
 * above, as PNG's Average filter does (but on whole samples, not bytes).
 * AverageWriter2 is the same with Huffman coding and AverageWriter3 with
 * tANS, so the three coders can be compared on the same prediction.
 *
 * <pre>
 *   java AverageWriter in.png out.av [threads]
 * </pre>
 *
 * It times the coding (the pixels to the coded bytes; not reading the PNG
 * or writing the file): once to warm up, so Java has compiled the code,
 * then three times, and prints each time and their average.
 * <p>
 * The image is cut into bands of 256 rows, and each band's channels are
 * coded on their own, each with its own table and range coder, into its own
 * stream of bytes; the file is a header, each stream's length, then the
 * streams. So the streams can be coded at the same time: they're shared
 * out among as many threads as the computer has (or as many as asked for).
 * The bands are always the same, however many threads there are, so the file
 * is too.
 *
 * <h2>The coding</h2>
 * Each value is predicted by the average of the pixel to its left and the
 * one above, rounded down (in a band's first row, the pixel to the left; in
 * the first column, the pixel above; for a band's very first pixel, the
 * middle value). The error is coded as its size and sign (one symbol), then
 * the bits below its top one, all of those in one step (they are 50:50, so
 * k of them are just one of 2^k equal parts of the range).
 *
 * <h2>Channel differences</h2>
 * In a colour image the channels' errors move together (on photos their
 * correlation is about 0.9 to 0.95), so R and B are coded as their error
 * less G's error at the same pixel, which is usually much smaller. PNG gets
 * some of this from deflate, which finds a pixel's three bytes repeating;
 * here it's taken out before the coding. The reader decodes a band's G first,
 * then puts G's error back on R's and B's. Alpha, and grey images, are
 * coded as they are.
 *
 * <h2>The tables</h2>
 * Each channel has one table, of 35 symbols: the error's size and sign
 * together (0; then +1 and -1 in size 1; +2 and -2 in size 2, and so on up to
 * size 17), so the sign costs no step of its own, and it can depend on the
 * size. The table keeps counts, as HorizontalCoder's do, but codes with
 * shares that always add up to 4096 (2^12): the counts scaled to 4096, each
 * at least 1, kept as running totals (so a symbol's share is two lookups),
 * and remade from the counts after every 64 symbols coded with the table.
 * With a total of 4096, the coder
 * needs no division: the interval's range is cut into 4096 equal steps (range
 * >> 12), and a symbol's share starts at its running total times the step.
 *
 * <h2>The range coder</h2>
 * The coder keeps the interval as low and range (its width), and sends whole
 * bytes: when the range falls below 2^24, the top byte of low is settled (or
 * nearly: see below), so it goes out, and low and range are moved up 8 bits.
 * The range then stays between 2^24 and 2^32, so a share of 1 in 4096, or 16
 * 50:50 bits, never leaves it empty.
 * <p>
 * low can carry: adding to it can push a 1 past its top 32 bits, into the
 * bytes already settled. So the last settled byte is held back (cache), with
 * any 0xFF bytes after it counted but not yet written (cache_size), until it
 * is known whether a carry will reach them: then they go out, plus the carry.
 * This is the coder in LZMA (7-Zip), after Subbotin's and Schindler's range
 * coders. The first byte out is always the cache's first 0.
 */
public class AverageWriter
{
	/** Not used: everything here is static. */
	private AverageWriter() {}

	// ---- The tables -------------------------------------------------------------------
	static final int SIZES   = 18;              // sizes of error: 0 .. 17
	static final int SYMBOLS = 2 * SIZES - 1;   // 0, then each size + and -: 35
	static final int SHIFT   = 12;              // the shares add up to 2^SHIFT
	static final int SCALE   = 1 << SHIFT;
	static final int STEP    = 32;              // a count goes up by this for each symbol
	static final int LIMIT   = 1 << 16;         // and the counts are halved when they pass this
	static final int REMAKE  = 64;              // the shares are remade after this many symbols

	// ---- The range coder's numbers ---------------------------------------------------
	static final long BOTTOM = 1L << 24;   // the range is kept at least this

	// ---- The bands ----------------------------------------------------------------------
	static final int BAND_ROWS = 256;   // rows in a band (the last can have fewer)
	static int       threads;           // how many threads code the bands

	// ---- The file ---------------------------------------------------------------------
	static byte[] out;        // the coded file
	static int    out_size;   // how many of its bytes are written

	/**
	 * Reads the PNG, times the coding, writes the .av file.
	 *
	 * @param args the PNG to read, the file to write, and (if given) how many threads to use
	 * @throws Exception if a file can't be read or written, or a thread fails
	 */
	public static void main(String[] args) throws Exception
	{
		if(args.length < 2)
		{
			System.out.println("Usage: java AverageWriter in.png out.av [threads]");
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

		// ---- Time the coding: once to warm up, then three times -----------------------
		encode(pixels, width, height, channels, bits);
		double total = 0;
		for(int run = 1; run <= 3; run++)
		{
			long   start   = System.nanoTime();
			encode(pixels, width, height, channels, bits);
			double seconds = (System.nanoTime() - start) / 1e9;
			total += seconds;
			System.out.println(String.format("run %d: %.4f s", run, seconds));
		}
		double average = total / 3;
		double samples = (double) width * height * channels;
		System.out.println(String.format("average %.4f s: %.1f million samples a second (%d threads)",
		                                 average, samples / average / 1e6, threads));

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
	 * Codes an image into out (out_size bytes): a header (the magic "AVD1",
	 * width, height, channels, bits), each stream's length, then the streams:
	 * band by band, and in each band channel by channel. The streams are
	 * coded at the same time, shared out among the threads.
	 */
	static void encode(int[][] pixels, int width, int height, int channels, int bits) throws Exception
	{
		// ---- Code the streams: one for each channel of each band ------------------------
		int             bands   = (height + BAND_ROWS - 1) / BAND_ROWS;
		BandCoder[]     coders  = new BandCoder[bands * channels];
		ExecutorService pool    = Executors.newFixedThreadPool(threads);
		List<Future<?>> results = new ArrayList<>();
		for(int b = 0; b < bands; b++)
			for(int c = 0; c < channels; c++)
			{
				int       first_row = b * BAND_ROWS;
				int       end_row   = Math.min(height, first_row + BAND_ROWS);
				BandCoder coder     = new BandCoder(pixels[c], reference(pixels, c), width, first_row, end_row, bits);
				coders[b * channels + c] = coder;
				results.add(pool.submit(coder));
			}
		for(Future<?> result : results)
			result.get();   // waits for it (and passes on anything that went wrong)
		pool.shutdown();

		// ---- Put the file together -------------------------------------------------------
		int file_size = 14 + 4 * coders.length;
		for(BandCoder coder : coders)
			file_size += coder.out_size;
		out      = new byte[file_size];
		out_size = 0;
		writeInt(0x41564431);   // "AVD1"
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
	 * A table's shares from its counts: each count scaled to SCALE (4096) in
	 * all, each at least 1, what's left from rounding down given to the most
	 * common symbol; written as running totals into start (start[0] = 0,
	 * start[n] = SCALE).
	 */
	static void makeShares(int[] count, int[] start)
	{
		int  n     = count.length;
		long total = 0;
		int  most  = 0;   // the most common symbol
		for(int i = 0; i < n; i++)
		{
			total += count[i];
			if(count[i] > count[most])
				most = i;
		}
		// Each share: 1, plus its part of the rest (SCALE - n), rounded down;
		// the running totals after the most common symbol then move up by
		// what's left, which puts it all in that symbol's share.
		start[0] = 0;
		for(int i = 0; i < n; i++)
			start[i + 1] = start[i] + 1 + (int) (count[i] * (long) (SCALE - n) / total);
		int left = SCALE - start[n];
		for(int i = most + 1; i <= n; i++)
			start[i] += left;
	}

	/**
	 * One band of one channel's coder: its table, its range coder and its
	 * stream of bytes. run() codes it (so it can be given to a thread). A band
	 * is coded as if it were an image of its own.
	 */
	static class BandCoder implements Runnable
	{
		// ---- The band --------------------------------------------------------------------
		final int[] v;                     // the channel's values
		final int[] reference;             // G's values, whose error is taken off this channel's (else null)
		final int   width;
		final int   first_row, end_row;    // the band's rows: first_row .. end_row - 1
		final int   bits;

		// ---- The range coder's state --------------------------------------------------
		long   low;          // the interval's start (33 bits: the top one a carry)
		long   range;        // its width
		int    cache;        // the last settled byte, held back for a carry
		long   cache_size;   // it and the 0xFF bytes after it, not yet written
		byte[] out;          // the coded bytes
		int    out_size;     // how many of them are written

		BandCoder(int[] v, int[] reference, int width, int first_row, int end_row, int bits)
		{
			this.v         = v;
			this.reference = reference;
			this.width     = width;
			this.first_row = first_row;
			this.end_row   = end_row;
			this.bits      = bits;
		}

		/** Codes the band into out (out_size bytes). */
		public void run()
		{
			// Room for the worst case: about 2 bytes a sample more than the raw
			// values (an error can take a size and sign, and 16 bits).
			out        = new byte[(int) Math.min(Integer.MAX_VALUE - 16, 16 + 5L * width * (end_row - first_row))];
			out_size   = 0;
			low        = 0;
			range      = 0xFFFFFFFFL;
			cache      = 0;
			cache_size = 1;

			// The table: the symbols' counts and their shares (as running
			// totals: share i is start[i] .. start[i + 1]). Every count starts at 1.
			int[] count = new int[SYMBOLS];
			int[] start = new int[SYMBOLS + 1];
			int   since = 0;   // symbols since the shares were made
			java.util.Arrays.fill(count, 1);
			makeShares(count, start);

			// A row at a time.
			int middle = 1 << (bits - 1);
			for(int y = first_row; y < end_row; y++)
			{
				// Each value is predicted by the average of the one to its left and
				// the one above (see predict).
				int     k         = y * width;
				boolean row_above = y > first_row;   // (the band's first row has none)
				for(int x = 0; x < width; x++, k++)
				{
					int prediction = predict(v, k, x, row_above, width, middle);
					int error      = v[k] - prediction;
					if(reference != null)
						error -= reference[k] - predict(reference, k, x, row_above, width, middle);   // less G's error
					int magnitude  = Math.abs(error);
					int size       = 32 - Integer.numberOfLeadingZeros(magnitude);   // 0 for 0

					// ---- The size and sign: one symbol --------------------------------
					// 0 for 0; 2 * size - 1 for +, 2 * size for -.
					int symbol = 0;
					if(error > 0)
						symbol = 2 * size - 1;
					else if(error < 0)
						symbol = 2 * size;
					encodeSymbol(start[symbol], start[symbol + 1]);

					// ---- The bits below the top one, all at once -----------------------
					if(size > 1)
						encodeBits(magnitude & ((1 << (size - 1)) - 1), size - 1);

					// ---- Learn: count it, and remake the shares now and then -----------
					count[symbol] += STEP;
					if(count[symbol] > LIMIT)
						for(int i = 0; i < SYMBOLS; i++)
							count[i] = (count[i] + 1) / 2;
					since++;
					if(since == REMAKE)
					{
						makeShares(count, start);
						since = 0;
					}
				}
			}

			// ---- Finish: send all of low (its 4 bytes, and the one held back) ---------
			for(int i = 0; i < 5; i++)
				shiftLow();
		}

		/**
		 * Codes a symbol: its share is from .. to out of 4096. The range is cut
		 * into 4096 equal steps; the interval moves up to the share's start and
		 * narrows to its width.
		 */
		void encodeSymbol(long from, long to)
		{
			long step = range >>> SHIFT;
			low   += step * from;
			range  = step * (to - from);
			while(range < BOTTOM)
			{
				range <<= 8;
				shiftLow();
			}
		}

		/**
		 * Codes k 50:50 bits at once (value, 0 .. 2^k - 1): one of 2^k equal parts
		 * of the range.
		 */
		void encodeBits(int value, int k)
		{
			range >>>= k;
			low     += value * range;
			while(range < BOTTOM)
			{
				range <<= 8;
				shiftLow();
			}
		}

		/**
		 * Moves low up a byte: its top byte (bits 24 .. 31) is settled unless a
		 * carry could still reach it, so it goes into the cache, and the byte
		 * that was there goes out, with the 0xFF bytes after it, once it's known
		 * whether a carry (bit 32 of low) reached them.
		 */
		void shiftLow()
		{
			if(low < 0xFF000000L || low >= (1L << 32))
			{
				// The top byte isn't 0xFF, or a carry has come: the held-back bytes are settled.
				int carry = (int) (low >>> 32);
				int b     = cache;
				while(cache_size > 0)
				{
					out[out_size++] = (byte) (b + carry);
					b               = 0xFF;
					cache_size--;
				}
				cache = (int) (low >>> 24) & 0xFF;
			}
			// (A top byte of 0xFF waits with the others: a carry would turn it to 0x00.)
			cache_size++;
			low = (low & 0x00FFFFFFL) << 8;
		}
	}

	/**
	 * The channel whose error is taken off channel c's: in a colour image
	 * (3 or 4 channels: R, G, B and maybe alpha), G for R and B; otherwise
	 * none (null).
	 */
	static int[] reference(int[][] pixels, int c)
	{
		if(pixels.length >= 3 && (c == 0 || c == 2))
			return pixels[1];
		return null;
	}

	/**
	 * The prediction of the value at k (column x): the average of the one to
	 * its left and the one above, rounded down, as PNG's Average filter but
	 * on whole samples. In the band's first row, the one to the left; in the
	 * first column, the one above; for the band's very first, the middle value.
	 */
	static int predict(int[] v, int k, int x, boolean row_above, int width, int middle)
	{
		if(x > 0 && row_above)
			return (v[k - 1] + v[k - width]) >> 1;
		if(x > 0)
			return v[k - 1];
		if(row_above)
			return v[k - width];
		return middle;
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
