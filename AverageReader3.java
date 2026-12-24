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
 * AverageReader with tANS decoding: a .av3 file (from AverageWriter3) in, a
 * PNG out. Everything but the decoding is as AverageReader's.
 *
 * <pre>
 *   java AverageReader3 in.av3 out.png [original.png] [threads]
 * </pre>
 *
 * Each stream starts with its table's 35 shares and its starting state. From
 * the shares, the table gets 4096 entries, one for each state, dealt out as
 * AverageWriter3 deals them (see spread): the state's symbol, how many bits
 * to read for the next state (nb), and the base they're added to. So a
 * symbol is one lookup, then nb bits, then its lower bits, as in a Huffman
 * decoder. See LeastSquaresWriter3 for how tANS works.
 */
public class AverageReader3
{
	/** Not used: everything here is static. */
	private AverageReader3() {}

	// ---- The symbols and codes (as AverageWriter3's) ----------------------------------
	static final int SIZES      = 18;
	static final int SYMBOLS    = 2 * SIZES - 1;
	static final int TABLE_LOG  = 12;
	static final int TABLE_SIZE = 1 << TABLE_LOG;

	// ---- The file -----------------------------------------------------------------------
	static byte[] in;   // the coded file

	// ---- The bands (as AverageWriter3's) ------------------------------------------------
	static final int BAND_ROWS = 256;
	static int       threads;   // how many threads decode the bands

	// ---- What the header says -------------------------------------------------------
	static int width, height, channels, bits;

	/**
	 * Reads the .hz file, times the decoding, writes the PNG, and checks it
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
			System.out.println("Usage: java AverageReader3 in.av3 out.png [original.png] [threads]");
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

		// ---- Time the decoding: once to warm up, then three times ---------------------
		int[][] pixels = decode(coded);
		double  total  = 0;
		for(int run = 1; run <= 3; run++)
		{
			long   start   = System.nanoTime();
			pixels         = decode(coded);
			double seconds = (System.nanoTime() - start) / 1e9;
			total += seconds;
			System.out.println(String.format("run %d: %.4f s", run, seconds));
		}
		double average = total / 3;
		double samples = (double) width * height * channels;
		System.out.println(String.format("average %.4f s: %.1f million samples a second (%d threads)",
		                                 average, samples / average / 1e6, threads));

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
	 * Decodes a .hz file's bytes: its streams (band by band, and in each
	 * band channel by channel) decoded at the same time, shared out among the
	 * threads. Returns the channels (and sets width, height, channels, bits).
	 */
	static int[][] decode(byte[] coded) throws Exception
	{
		in = coded;
		if(readInt(0) != 0x41564433)
			throw new IOException("not an AverageWriter3 file");
		width    = readInt(4);
		height   = readInt(8);
		channels = coded[12];
		bits     = coded[13];
		int[][] pixels = new int[channels][width * height];

		// ---- Decode the streams: they start after the header and their lengths ------------
		int             bands   = (height + BAND_ROWS - 1) / BAND_ROWS;
		int             streams = bands * channels;
		ExecutorService pool    = Executors.newFixedThreadPool(threads);
		List<Future<?>> results = new ArrayList<>();
		int             at      = 14 + 4 * streams;
		for(int b = 0; b < bands; b++)
		{
			int           first_row = b * BAND_ROWS;
			int           end_row   = Math.min(height, first_row + BAND_ROWS);
			BandDecoder[] decoders  = new BandDecoder[channels];
			for(int c = 0; c < channels; c++)
			{
				int length  = readInt(14 + 4 * (b * channels + c));
				decoders[c] = new BandDecoder(pixels[c], reference(pixels, c), first_row, end_row, coded, at, at + length);
				at += length;
			}
			// A band is one task: its channels one after another, G first (R and B
			// need G's errors).
			results.add(pool.submit(() ->
			{
				for(int c : decodingOrder(channels))
					decoders[c].run();
			}));
		}
		for(Future<?> result : results)
			result.get();   // waits for it (and passes on anything that went wrong)
		pool.shutdown();
		return pixels;
	}

	/** Deals out the states among the symbols, exactly as LeastSquaresWriter3 does. */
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
	 * One band of one channel's decoder: its tANS table and its stream.
	 * run() decodes it into v (so it can be given to a thread).
	 */
	static class BandDecoder implements Runnable
	{
		// ---- The band and its stream --------------------------------------------------
		final int[]  v;                    // the channel's values, filled in here
		final int[]  reference;            // G's values, whose error was taken off this channel's (else null)
		final int    first_row, end_row;   // the band's rows: first_row .. end_row - 1
		final byte[] in;                   // the coded file
		final int    in_end;               // where the stream ends

		// ---- The bits being read --------------------------------------------------------
		long bit_buffer;   // bits read but not yet used: the low bit_count of them
		int  bit_count;
		int  in_at;        // the next byte to read

		BandDecoder(int[] v, int[] reference, int first_row, int end_row, byte[] in, int in_start, int in_end)
		{
			this.v         = v;
			this.reference = reference;
			this.first_row = first_row;
			this.end_row   = end_row;
			this.in        = in;
			this.in_at     = in_start;
			this.in_end    = in_end;
		}

		/** Decodes the band: the same steps as the encoder's, in the same order. */
		public void run()
		{
			bit_buffer = 0;
			bit_count  = 0;

			// ---- The shares, and the table made from them: for each state, symbol
			// + nb << 8 + base << 16, so the next state is base + the nb bits read ----
			int[] share = new int[SYMBOLS];
			for(int s = 0; s < SYMBOLS; s++)
			{
				int n = read(4);   // how many bits the share has: 0 for 0
				if(n > 0)
					share[s] = (1 << (n - 1)) | read(n - 1);
			}
			int[] symbol_of = spread(share);
			int[] seen      = new int[SYMBOLS];
			int[] table     = new int[TABLE_SIZE];
			for(int x = 0; x < TABLE_SIZE; x++)
			{
				// State x is its symbol's k-th: the previous state was (f + k) << nb, plus nb bits.
				int s    = symbol_of[x];
				int next = share[s] + seen[s];
				int nb   = TABLE_LOG - (31 - Integer.numberOfLeadingZeros(next));
				table[x] = s | nb << 8 | ((next << nb) - TABLE_SIZE) << 16;
				seen[s]++;
			}
			int state = read(TABLE_LOG);

			// For each symbol: its magnitude's top bit, the mask for its lower bits
			// (none for 0 and the size 1 symbols), and its sign: 0 for +, -1 for -.
			int[] top        = new int[SYMBOLS];
			int[] lower_mask = new int[SYMBOLS];
			int[] lower_bits = new int[SYMBOLS];   // how many lower bits
			int[] sign       = new int[SYMBOLS];
			for(int i = 1; i < SYMBOLS; i++)
			{
				int size      = (i + 1) / 2;
				top[i]        = 1 << (size - 1);
				lower_mask[i] = top[i] - 1;
				lower_bits[i] = size - 1;
				if(i % 2 == 0)
					sign[i] = -1;
			}

			// A row at a time.
			int middle = 1 << (AverageReader3.bits - 1);
			for(int y = first_row; y < end_row; y++)
			{
				// Each value is predicted by the average of the one to its left and
				// the one above (see predict).
				int     k         = y * width;
				boolean row_above = y > first_row;   // (the band's first row has none)
				for(int x = 0; x < width; x++, k++)
				{
					int prediction = predict(v, k, x, row_above, width, middle);
					fill();

					// ---- The symbol: its state's entry; then the next state, from nb bits
					int entry  = table[state];
					int symbol = entry & 0xff;
					int nb     = (entry >>> 8) & 0xff;
					bit_count -= nb;
					state      = (entry >>> 16) + ((int) (bit_buffer >>> bit_count) & ((1 << nb) - 1));

					// ---- The bits below the top one, as they are --------------------------
					bit_count    -= lower_bits[symbol];
					int magnitude = top[symbol] | ((int) (bit_buffer >>> bit_count) & lower_mask[symbol]);

					// The error: the magnitude, its sign changed for the - symbols
					// ((m ^ -1) - -1 is -m; (m ^ 0) - 0 is m).
					int error = (magnitude ^ sign[symbol]) - sign[symbol];
					if(reference != null)
						error += reference[k] - predict(reference, k, x, row_above, width, middle);   // G's error back on
					v[k] = prediction + error;
				}
			}
		}

		/** The next n bits (n at most 32), high first. */
		int read(int n)
		{
			fill();
			bit_count -= n;
			return (int) (bit_buffer >>> bit_count) & (int) ((1L << n) - 1);
		}

		/** Reads 32 more bits if fewer than 32 are left (0s past the stream's end). */
		void fill()
		{
			if(bit_count < 32)
			{
				int word;
				if(in_at + 4 <= in_end)
				{
					word = (in[in_at] & 0xff) << 24 | (in[in_at + 1] & 0xff) << 16
					       | (in[in_at + 2] & 0xff) << 8 | (in[in_at + 3] & 0xff);
					in_at += 4;
				}
				else
				{
					word = 0;
					for(int i = 0; i < 4; i++)
					{
						word <<= 8;
						if(in_at < in_end)
							word |= in[in_at++] & 0xff;
					}
				}
				bit_buffer  = (bit_buffer << 32) | (word & 0xFFFFFFFFL);
				bit_count  += 32;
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

	/** The order a band's channels are decoded in: G (1) first in a colour image. */
	static int[] decodingOrder(int channels)
	{
		int[] order = new int[channels];
		for(int c = 0; c < channels; c++)
			order[c] = c;
		if(channels >= 3)
		{
			order[0] = 1;
			order[1] = 0;
		}
		return order;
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

	/** Four bytes at a place, high first (as DataOutputStream writes an int). */
	static int readInt(int at)
	{
		return (in[at] & 0xff) << 24 | (in[at + 1] & 0xff) << 16 | (in[at + 2] & 0xff) << 8 | (in[at + 3] & 0xff);
	}
}
