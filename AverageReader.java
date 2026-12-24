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
 * A fast lossless image coder, the reading half: a .av file (from
 * AverageWriter) in, a PNG out.
 *
 * <pre>
 *   java AverageReader in.av out.png [original.png] [threads]
 * </pre>
 *
 * It times the decoding (the coded bytes to the pixels; not reading the file
 * or writing the PNG): once to warm up, so Java has compiled the code, then
 * three times, and prints each time and their average. Given the original
 * PNG, it also checks every sample against it (outside the timing).
 * <p>
 * It does what AverageWriter did, in the same order, with the same
 * tables; see AverageWriter for how the coding works. The decoder keeps
 * code, the coded number less the interval's start, and the range; which
 * share code falls in says which symbol was coded. That takes a division:
 * which of the range's 4096 steps (or 2^k parts) code is in.
 * <p>
 * Each band's channels have their own streams, so they're decoded at the
 * same time, shared out among as many threads as the computer has (or as
 * many as asked for).
 */
public class AverageReader
{
	/** Not used: everything here is static. */
	private AverageReader() {}

	// ---- The arithmetic coder's numbers, and the tables' (as AverageWriter's) ----
	static final long BOTTOM  = 1L << 24;           // the range is kept at least this
	static final int  SIZES   = 18;
	static final int  SYMBOLS = 2 * SIZES - 1;
	static final int  SHIFT   = 12;
	static final int  SCALE   = 1 << SHIFT;
	static final int  STEP    = 32;
	static final int  LIMIT   = 1 << 16;
	static final int  REMAKE  = 64;

	// ---- The file -----------------------------------------------------------------------
	static byte[] in;   // the coded file

	// ---- The bands (as AverageWriter's) ------------------------------------------------
	static final int BAND_ROWS = 256;
	static int       threads;   // how many threads decode the bands

	// ---- What the header says -------------------------------------------------------
	static int width, height, channels, bits;

	/**
	 * Reads the .av file, times the decoding, writes the PNG, and checks it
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
			System.out.println("Usage: java AverageReader in.av out.png [original.png] [threads]");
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
	 * Decodes a .av file's bytes: its streams (band by band, and in each
	 * band channel by channel) decoded at the same time, shared out among the
	 * threads. Returns the channels (and sets width, height, channels, bits).
	 */
	static int[][] decode(byte[] coded) throws Exception
	{
		in = coded;
		if(readInt(0) != 0x41564431)
			throw new IOException("not an AverageWriter file");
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

	/** A table's shares from its counts, exactly as AverageWriter makes them. */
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
	 * One band of one channel's decoder: its table, its range decoder and its
	 * stream. run() decodes it into v (so it can be given to a thread).
	 */
	static class BandDecoder implements Runnable
	{
		// ---- The band and its stream --------------------------------------------------
		final int[]  v;                    // the channel's values, filled in here
		final int[]  reference;            // G's values, whose error was taken off this channel's (else null)
		final int    first_row, end_row;   // the band's rows: first_row .. end_row - 1
		final byte[] in;                   // the coded file
		final int    in_end;               // where the stream ends

		// ---- The range decoder's state --------------------------------------------------
		long code;    // the coded number, less the interval's start (always below range)
		long range;   // the interval's width
		long step;    // range / 4096, for the symbol being decoded
		int  in_at;   // the next byte to read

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
			// The stream's first 5 bytes (the first always 0) go into code.
			range = 0xFFFFFFFFL;
			code  = 0;
			for(int i = 0; i < 5; i++)
				code = (code << 8) | readByte();

			int[] count = new int[SYMBOLS];
			int[] start = new int[SYMBOLS + 1];
			int[] first = new int[64];   // for each 64th of 4096: the first symbol in it
			int   since = 0;
			java.util.Arrays.fill(count, 1);
			makeShares(count, start);
			makeFirst(start, first);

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
					// ---- The size and sign: which share code is in -------------------
					int target = decodeTarget();
					int symbol = first[target >> 6];   // the search's start
					while(start[symbol + 1] <= target)
						symbol++;
					decodeSymbol(start[symbol], start[symbol + 1]);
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
					if(reference != null)
						error += reference[k] - predict(reference, k, x, row_above, width, middle);   // G's error back on
					v[k] = prediction + error;

					// ---- Learn, as the encoder did -------------------------------------
					count[symbol] += STEP;
					if(count[symbol] > LIMIT)
						for(int i = 0; i < SYMBOLS; i++)
							count[i] = (count[i] + 1) / 2;
					since++;
					if(since == REMAKE)
					{
						makeShares(count, start);
						makeFirst(start, first);
						since = 0;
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
