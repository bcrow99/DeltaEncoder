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
 * AverageWriter with Huffman coding in place of the range coder: a PNG
 * in, a .av2 file out (read by AverageReader2). Everything else is as
 * AverageWriter's: the prediction, the symbols, the bands and threads,
 * and the timing, so the two can be compared directly.
 *
 * <pre>
 *   java AverageWriter2 in.png out.av2 [threads]
 * </pre>
 *
 * <h2>The coding</h2>
 * Each value is predicted by the average of the pixel to its left and the
 * one above (see AverageWriter). The error is a symbol, its size and sign together (0; then +1 and -1 in size
 * 1; +2 and -2 in size 2, and so on up to size 17: 35 symbols), then the bits
 * below its top one, sent as they are.
 *
 * <h2>The Huffman codes</h2>
 * Each band's channel has a code of its own, made from its own counts, so
 * it's coded twice: once to count its symbols, once to code them. The code
 * is a canonical Huffman code, its lengths at most 12 bits (so the reader
 * can decode a symbol with one lookup in a table of 4096), and the stream
 * starts with the 35 lengths, 4 bits each; a symbol that doesn't come up
 * has length 0 (no code).
 * <p>
 * The bits go out a high one first, gathered in a 64-bit buffer and written
 * 32 at a time. A symbol's code and its lower bits are put in together (at
 * most 12 + 16 bits).
 */
public class AverageWriter2
{
	/** Not used: everything here is static. */
	private AverageWriter2() {}

	// ---- The tables -------------------------------------------------------------------
	static final int SIZES      = 18;              // sizes of error: 0 .. 17
	static final int SYMBOLS    = 2 * SIZES - 1;   // 0, then each size + and -: 35
	static final int MAX_LENGTH = 12;              // the longest code, in bits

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
			System.out.println("Usage: java AverageWriter2 in.png out.av2 [threads]");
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
	 * Codes an image into out (out_size bytes): a header (the magic "AVD2",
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
		writeInt(0x41564432);   // "AVD2"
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
	 * The Huffman code's lengths for symbols with these counts: at most
	 * MAX_LENGTH bits, 0 for a symbol whose count is 0. If the code is too
	 * long, the counts are halved (keeping each at least 1) and it's made
	 * again, which evens them out until it fits.
	 */
	static int[] codeLengths(int[] count)
	{
		int   n      = count.length;
		int[] weight = new int[2 * n];   // the symbols, then the nodes made from them
		int[] parent = new int[2 * n];
		int[] length = new int[n];
		for(int i = 0; i < n; i++)
			weight[i] = count[i];

		boolean too_long = true;
		while(too_long)
		{
			// ---- Build the tree: join the two lightest until one is left ------------------
			boolean[] joined = new boolean[2 * n];
			int       nodes  = n;
			int       used   = 0;   // symbols that come up
			for(int i = 0; i < n; i++)
			{
				joined[i] = weight[i] == 0;
				if(weight[i] > 0)
					used++;
			}
			for(int left = used; left > 1; left--)
			{
				int first  = -1;
				int second = -1;
				for(int i = 0; i < nodes; i++)
					if(!joined[i])
					{
						if(first < 0 || weight[i] < weight[first])
						{
							second = first;
							first  = i;
						}
						else if(second < 0 || weight[i] < weight[second])
							second = i;
					}
				weight[nodes]  = weight[first] + weight[second];
				parent[first]  = nodes;
				parent[second] = nodes;
				joined[first]  = true;
				joined[second] = true;
				nodes++;
			}

			// ---- A symbol's length: how far it is from the root ---------------------------
			int root    = nodes - 1;
			int longest = 0;
			for(int i = 0; i < n; i++)
			{
				length[i] = 0;
				if(weight[i] > 0)
				{
					if(used == 1)
						length[i] = 1;   // a single symbol: no tree, but it still needs a bit
					else
						for(int node = i; node != root; node = parent[node])
							length[i]++;
				}
				if(length[i] > longest)
					longest = length[i];
			}
			too_long = longest > MAX_LENGTH;
			if(too_long)
				for(int i = 0; i < n; i++)
					if(weight[i] > 0)
						weight[i] = (weight[i] + 1) / 2;
		}
		return length;
	}

	/**
	 * The canonical codes for these lengths: the symbols in order of length,
	 * and of number within a length, get consecutive codes.
	 */
	static int[] canonicalCodes(int[] length)
	{
		int[] code = new int[length.length];
		int   next = 0;
		for(int bits = 1; bits <= MAX_LENGTH; bits++)
		{
			for(int i = 0; i < length.length; i++)
				if(length[i] == bits)
					code[i] = next++;
			next <<= 1;
		}
		return code;
	}

	/**
	 * One band of one channel's coder: its Huffman code and its stream of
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
			// Room for the worst case: 12 + 16 bits a sample, and the lengths.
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

			// ---- The code, and its lengths at the stream's start ------------------------------
			int[] length = codeLengths(count);
			int[] code   = canonicalCodes(length);
			for(int i = 0; i < SYMBOLS; i++)
				put(length[i], 4);

			// For each symbol: its code with room after it for the lower bits,
			// how many bits the two take, and the mask that picks the lower bits
			// out of the magnitude (none for 0 and the size 1 symbols).
			long[] code_shifted = new long[SYMBOLS];
			int[]  total_bits   = new int[SYMBOLS];
			int[]  lower_mask   = new int[SYMBOLS];
			for(int i = 0; i < SYMBOLS; i++)
			{
				int size  = (i + 1) / 2;
				int lower = 0;
				if(size > 1)
					lower = size - 1;
				code_shifted[i] = (long) code[i] << lower;
				total_bits[i]   = length[i] + lower;
				lower_mask[i]   = (1 << lower) - 1;
			}

			// ---- The second time through: code them (the magnitude is worked out
			// again for its lower bits; the symbol is the one kept) ------------------------
			// Each value is predicted by the average of the one to its left and
			// the one above (see predict).
			at = 0;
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
					// ---- The symbol's code and the bits below the top one, put in together
					int symbol = symbols[at++];
					put(code_shifted[symbol] | (magnitude & lower_mask[symbol]), total_bits[symbol]);
				}
			}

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
