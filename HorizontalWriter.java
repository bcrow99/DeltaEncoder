import java.awt.image.BufferedImage;
import java.awt.image.IndexColorModel;
import java.awt.image.Raster;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import javax.imageio.ImageIO;

/**
 * HorizontalCoder's encoder on its own, made to be fast: a PNG in, a .hz
 * file out, the same file to the byte as HorizontalCoder's (so either
 * program's files can be read by HorizontalReader or HorizontalCoder).
 *
 * <pre>
 *   java HorizontalWriter in.png out.hz
 * </pre>
 *
 * It times the coding (the pixels to the coded bytes; not reading the PNG
 * or writing the file): once to warm up, so Java has compiled the code,
 * then three times, and prints each time and their average.
 * <p>
 * The coding is HorizontalCoder's: each value predicted by the pixel to its
 * left (at the start of a row, the pixel above; for the very first pixel,
 * the middle value), the error coded as its size (an adaptive table for the
 * channel), its sign (an adaptive table) and the bits below its top one
 * (50:50), by Witten, Neal and Cleary's arithmetic coder. See
 * HorizontalCoder for how the coder works.
 */
public class HorizontalWriter
{
	/** Not used: everything here is static. */
	private HorizontalWriter() {}

	// ---- The arithmetic coder's numbers (as HorizontalCoder's) -------------------
	static final long TOP = 0xFFFFFFFFL, HALF = 0x80000000L, QUARTER = 0x40000000L, THREE_QUARTERS = 0xC0000000L;
	static final int  SIZES = 18;
	static final int  STEP  = 32, LIMIT = 1 << 16;

	// ---- The encoder's state ------------------------------------------------------
	static long   low, high;   // the interval
	static int    pending;     // bits known to be the opposite of the next one
	static byte[] out;         // the coded bytes
	static int    out_size;    // how many of them are written
	static int    out_byte;    // the byte being filled
	static int    out_bits;    // how many bits it has

	/**
	 * Reads the PNG, times the coding, writes the .hz file.
	 *
	 * @param args the PNG to read and the file to write
	 * @throws IOException if a file can't be read or written
	 */
	public static void main(String[] args) throws IOException
	{
		if(args.length < 2)
		{
			System.out.println("Usage: java HorizontalWriter in.png out.hz");
			return;
		}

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
		System.out.println(String.format("average %.4f s: %.1f million samples a second", average, samples / average / 1e6));

		// ---- Write the file --------------------------------------------------------------
		try(FileOutputStream file = new FileOutputStream(args[1]))
		{
			file.write(out, 0, out_size);
		}
		long png_bytes = new File(args[0]).length();
		System.out.println(String.format("%s: %d x %d, %d channel(s), %d bits; %,d bytes as PNG, %,d coded "
		                                 + "(%.3f bits a sample); wrote %s",
		                                 args[0], width, height, channels, bits, png_bytes, out_size,
		                                 8.0 * out_size / samples, args[1]));
	}

	/**
	 * Codes an image into out (out_size bytes): a header (the magic "HZC1",
	 * width, height, channels, bits), then the arithmetic coder's bits.
	 */
	static void encode(int[][] pixels, int width, int height, int channels, int bits)
	{
		// Room for the worst case: about 2 bytes a sample more than the raw
		// values (an error can take a size, a sign and 16 bits), and the header.
		out      = new byte[(int) Math.min(Integer.MAX_VALUE - 16, 14 + 5L * width * height * channels)];
		out_size = 0;
		writeInt(0x485A4331);   // "HZC1"
		writeInt(width);
		writeInt(height);
		out[out_size++] = (byte) channels;
		out[out_size++] = (byte) bits;

		// The tables: for each channel, counts for the sizes and for the
		// signs, every count starting at 1.
		int[][] size_count = new int[channels][SIZES];
		int[]   size_total = new int[channels];
		int[][] sign_count = new int[channels][2];
		for(int c = 0; c < channels; c++)
		{
			java.util.Arrays.fill(size_count[c], 1);
			size_total[c]    = SIZES;
			sign_count[c][0] = sign_count[c][1] = 1;
		}

		low      = 0;
		high     = TOP;
		pending  = 0;
		out_byte = 0;
		out_bits = 0;

		int middle = 1 << (bits - 1);
		for(int y = 0; y < height; y++)
			for(int x = 0; x < width; x++)
			{
				int k = y * width + x;
				for(int c = 0; c < channels; c++)
				{
					// ---- Predict: the pixel to the left ----------------------------
					int[] v = pixels[c];
					int   prediction;
					if(x > 0)
						prediction = v[k - 1];
					else if(y > 0)
						prediction = v[k - width];
					else
						prediction = middle;
					int error     = v[k] - prediction;
					int magnitude = Math.abs(error);
					int size      = 32 - Integer.numberOfLeadingZeros(magnitude);   // 0 for 0

					// ---- The size ----------------------------------------------------
					int[] count = size_count[c];
					int   from  = 0;
					for(int i = 0; i < size; i++)
						from += count[i];
					encodeSymbol(from, from + count[size], size_total[c]);

					// ---- The sign ----------------------------------------------------
					if(size > 0)
					{
						int[] sign = sign_count[c];
						if(error > 0)
							encodeSymbol(0, sign[0], sign[0] + sign[1]);
						else
							encodeSymbol(sign[0], sign[0] + sign[1], sign[0] + sign[1]);
					}

					// ---- The bits below the top one, each 50:50 ----------------------
					for(int b = size - 2; b >= 0; b--)
					{
						int bit = (magnitude >> b) & 1;
						encodeSymbol(bit, bit + 1, 2);
					}

					// ---- Learn ----------------------------------------------------------
					count[size]   += STEP;
					size_total[c] += STEP;
					if(size_total[c] > LIMIT)
					{
						size_total[c] = 0;
						for(int i = 0; i < SIZES; i++)
						{
							count[i]       = (count[i] + 1) / 2;
							size_total[c] += count[i];
						}
					}
					if(size > 0)
					{
						int[] sign = sign_count[c];
						if(error > 0)
							sign[0] += STEP;
						else
							sign[1] += STEP;
						if(sign[0] + sign[1] > LIMIT)
						{
							sign[0] = (sign[0] + 1) / 2;
							sign[1] = (sign[1] + 1) / 2;
						}
					}
				}
			}

		// ---- Finish: two more bits pick a point inside the final interval -------------
		pending++;
		if(low < QUARTER)
			sendBit(0);
		else
			sendBit(1);
		if(out_bits > 0)
			out[out_size++] = (byte) (out_byte << (8 - out_bits));
	}

	/**
	 * Narrows the interval to a symbol's share (from .. to out of total), then
	 * sends every bit that has become certain.
	 */
	static void encodeSymbol(long from, long to, long total)
	{
		long range = high - low + 1;
		high = low + range * to   / total - 1;
		low  = low + range * from / total;

		// Double the interval as long as it fits in a half: the lower half
		// (the next bit is 0), the upper half (1), or the middle half (pending).
		boolean fits_in_a_half = true;
		while(fits_in_a_half)
		{
			if(high < HALF)
				sendBit(0);
			else if(low >= HALF)
			{
				sendBit(1);
				low  -= HALF;
				high -= HALF;
			}
			else if(low >= QUARTER && high < THREE_QUARTERS)
			{
				pending++;
				low  -= QUARTER;
				high -= QUARTER;
			}
			else
				fits_in_a_half = false;
			if(fits_in_a_half)
			{
				low  = 2 * low;
				high = 2 * high + 1;
			}
		}
	}

	/** Sends a bit, then the pending bits, each its opposite. */
	static void sendBit(int bit)
	{
		for(int p = 0; p <= pending; p++)
		{
			int b;
			if(p == 0)
				b = bit;
			else
				b = 1 - bit;
			out_byte = (out_byte << 1) | b;
			out_bits++;
			if(out_bits == 8)
			{
				out[out_size++] = (byte) out_byte;
				out_byte        = 0;
				out_bits        = 0;
			}
		}
		pending = 0;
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
