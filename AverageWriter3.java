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
 * AverageWriter with tANS coding (tabled asymmetric numeral systems, the
 * coder in Zstandard) in place of the range coder: a PNG in, a .av3 file out
 * (read by AverageReader3). Everything else is as AverageWriter's: the
 * prediction, the symbols, the bands and threads, and the timing, so the
 * coders can be compared directly.
 *
 * <pre>
 *   java AverageWriter3 in.png out.av3 [threads]
 * </pre>
 *
 * Each value is predicted by the average of the pixel to its left and the
 * one above (see AverageWriter). The error is a symbol, its size and sign
 * together (35 of them), then the bits below its top one, sent as they are.
 * <p>
 * Each band's channel has a table of its own: it's gone through once to
 * count its symbols, and the counts are scaled to shares of 4096 states,
 * which go at the start of its stream. Then it's coded backwards, last value
 * first, keeping the bits to send in a list, and the stream is the list from
 * its end, so the reader goes forwards. See LeastSquaresWriter3 for how tANS
 * works.
 */
public class AverageWriter3
{
	/** Not used: everything here is static. */
	private AverageWriter3() {}

	// ---- The tables -------------------------------------------------------------------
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
	 * Reads the PNG, times the coding, writes the .hz file.
	 *
	 * @param args the PNG to read, the file to write, and (if given) how many threads to use
	 * @throws Exception if a file can't be read or written, or a thread fails
	 */
	public static void main(String[] args) throws Exception
	{
		if(args.length < 2)
		{
			System.out.println("Usage: java AverageWriter3 in.png out.av3 [threads]");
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
	 * Codes an image into out (out_size bytes): a header (the magic "AVD3",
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
		writeInt(0x41564433);   // "AVD3"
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
	 * One band of one channel's coder: its tANS table and its stream of
	 * bytes. run() codes it (so it can be given to a thread). A band is coded
	 * as if it were an image of its own.
	 */
	static class BandCoder implements Runnable
	{
		// ---- The band --------------------------------------------------------------------
		final int[] v;                     // the channel's values
		final int[] reference;             // G's values, whose error is taken off this channel's (else null)
		final int   width;
		final int   first_row, end_row;    // the band's rows: first_row .. end_row - 1
		final int   bits;

		// ---- The stream ------------------------------------------------------------------
		long   bit_buffer;   // bits not yet written: the low bit_count of them
		int    bit_count;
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
			// Room for the worst case: 12 + 16 bits a sample, and the shares.
			out        = new byte[(int) Math.min(Integer.MAX_VALUE - 64, 64 + 4L * width * (end_row - first_row))];
			out_size   = 0;
			bit_buffer = 0;
			bit_count  = 0;
			int middle = 1 << (bits - 1);

			// ---- The first time through: count the symbols, and keep them --------------
			int[]  count   = new int[SYMBOLS];
			byte[] symbols = new byte[width * (end_row - first_row)];   // the band's symbols, in order
			int    at      = 0;                                         // where the next goes
			for(int y = first_row; y < end_row; y++)
			{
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
					// The symbol: 2 * size - 1 for +, 2 * size for -, 0 for 0
					// ((-error) >>> 31 is 1 when the error is above 0, else 0).
					int symbol = 2 * size - ((-error) >>> 31);
					count[symbol]++;
					symbols[at++] = (byte) symbol;
				}
			}

			// ---- The table: the shares, and for each symbol its states in order
			// (symbol s's k-th state is state_list[first_state[s] + k]) ------------------
			int[] share       = makeShares(count);
			int[] first_state = new int[SYMBOLS];
			int[] top_bit     = new int[SYMBOLS];   // the top bit of each share
			int   next        = 0;
			for(int s = 0; s < SYMBOLS; s++)
			{
				first_state[s] = next;
				next          += share[s];
				if(share[s] > 0)
					top_bit[s] = 31 - Integer.numberOfLeadingZeros(share[s]);
			}
			int[] symbol_of  = spread(share);
			int[] state_list = new int[TABLE_SIZE];
			int[] seen       = new int[SYMBOLS];   // each symbol's states listed so far
			for(int state = 0; state < TABLE_SIZE; state++)
			{
				int s = symbol_of[state];
				state_list[first_state[s] + seen[s]] = state;
				seen[s]++;
			}
			int[] lower_mask = new int[SYMBOLS];   // picks a symbol's lower bits out of the magnitude
			int[] lower_bits = new int[SYMBOLS];   // and how many there are
			for(int i = 0; i < SYMBOLS; i++)
			{
				lower_bits[i] = Math.max(0, (i + 1) / 2 - 1);
				lower_mask[i] = (1 << lower_bits[i]) - 1;
			}

			// ---- Code the band backwards: keep the bits to send in a list, two
			// items for each value (its lower bits, then its state's bits), so
			// that read from the end the list gives them in the reader's order ---------
			int    samples     = width * (end_row - first_row);
			int[]  chunk_value = new int[2 * samples];
			byte[] chunk_bits  = new byte[2 * samples];
			int    chunks      = 0;
			int    x_state     = TABLE_SIZE;   // the state, TABLE_SIZE .. 2 TABLE_SIZE - 1
			at = samples;
			for(int y = end_row - 1; y >= first_row; y--)
			{
				boolean row_above = y > first_row;   // (the band's first row has none)
				for(int x = width - 1, k = y * width + width - 1; x >= 0; x--, k--)
				{
					int prediction = predict(v, k, x, row_above, width, middle);
					int symbol     = symbols[--at];

					int error      = v[k] - prediction;
					if(reference != null)
						error -= reference[k] - predict(reference, k, x, row_above, width, middle);   // less G's error

					// The lower bits, as they are.
					chunk_value[chunks] = Math.abs(error) & lower_mask[symbol];
					chunk_bits[chunks]  = (byte) lower_bits[symbol];
					chunks++;

					// The symbol: shift the state right until it's in f .. 2f - 1 (nb
					// bits, sent), then go to the symbol's (state - f)-th state.
					int f  = share[symbol];
					int nb = TABLE_LOG - top_bit[symbol];
					if((x_state >> nb) < f)
						nb--;
					chunk_value[chunks] = x_state & ((1 << nb) - 1);
					chunk_bits[chunks]  = (byte) nb;
					chunks++;
					x_state = TABLE_SIZE + state_list[first_state[symbol] + (x_state >> nb) - f];
				}
			}

			// ---- Write the stream: the shares, the final state, then the list from
			// its end -------------------------------------------------------------------------
			for(int s = 0; s < SYMBOLS; s++)
			{
				// A share: how many bits it has (4 bits: 0 for 0), then those below its top one.
				int n = 32 - Integer.numberOfLeadingZeros(share[s]);
				put(n, 4);
				if(n > 1)
					put(share[s] & ((1 << (n - 1)) - 1), n - 1);
			}
			put(x_state - TABLE_SIZE, TABLE_LOG);
			for(int i = chunks - 1; i >= 0; i--)
				put(chunk_value[i], chunk_bits[i]);

			// ---- Finish: the last bits, the rest of their byte 0s -------------------------
			while(bit_count > 0)
			{
				if(bit_count >= 8)
				{
					bit_count       -= 8;
					out[out_size++]  = (byte) (bit_buffer >>> bit_count);
				}
				else
				{
					out[out_size++] = (byte) (bit_buffer << (8 - bit_count));
					bit_count       = 0;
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
