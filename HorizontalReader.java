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
import javax.imageio.ImageIO;

/**
 * HorizontalCoder's decoder on its own, made to be fast: a .hz file (from
 * HorizontalWriter or HorizontalCoder) in, a PNG out.
 *
 * <pre>
 *   java HorizontalReader in.hz out.png [original.png]
 * </pre>
 *
 * It times the decoding (the coded bytes to the pixels; not reading the file
 * or writing the PNG): once to warm up, so Java has compiled the code, then
 * three times, and prints each time and their average. Given the original
 * PNG, it also checks every sample against it (outside the timing).
 */
public class HorizontalReader
{
	/** Not used: everything here is static. */
	private HorizontalReader() {}

	// ---- The arithmetic coder's numbers (as HorizontalCoder's) -------------------
	static final long TOP = 0xFFFFFFFFL, HALF = 0x80000000L, QUARTER = 0x40000000L, THREE_QUARTERS = 0xC0000000L;
	static final int  SIZES = 18;
	static final int  STEP  = 32, LIMIT = 1 << 16;

	// ---- The decoder's state ------------------------------------------------------
	static long   low, high;   // the interval
	static long   value;       // the 32 code bits being looked at
	static byte[] in;          // the coded bytes
	static int    in_bit;      // the next bit to read, counted from the start of in

	// ---- What the header says -------------------------------------------------------
	static int width, height, channels, bits;

	/**
	 * Reads the .hz file, times the decoding, writes the PNG, and checks it
	 * against the original if given.
	 *
	 * @param args the file to read, the PNG to write, and the original PNG if given
	 * @throws IOException if a file can't be read or written
	 */
	public static void main(String[] args) throws IOException
	{
		if(args.length < 2)
		{
			System.out.println("Usage: java HorizontalReader in.hz out.png [original.png]");
			return;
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
		System.out.println(String.format("average %.4f s: %.1f million samples a second", average, samples / average / 1e6));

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
		System.out.println(String.format("%s: %d x %d, %d channel(s), %d bits; wrote %s",
		                                 args[0], width, height, channels, bits, args[1]));

		// ---- Check against the original, if given ----------------------------------------
		if(args.length > 2)
		{
			BufferedImage original = ImageIO.read(new File(args[2]));
			if(original == null)
			{
				System.out.println(args[2] + ": not an image ImageIO reads");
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
				System.out.println(args[2] + ": a different size or number of channels");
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
				System.out.println("Checked against " + args[2] + ": every sample the same.");
			else
				System.out.println(String.format("Checked against %s: %,d samples DIFFERENT.", args[2], different));
		}
	}

	/**
	 * Decodes a .hz file's bytes: the same steps as the encoder's, in the same
	 * order. Returns the channels (and sets width, height, channels, bits).
	 */
	static int[][] decode(byte[] coded) throws IOException
	{
		in = coded;
		if(readInt(0) != 0x485A4331)
			throw new IOException("not a HorizontalCoder file");
		width    = readInt(4);
		height   = readInt(8);
		channels = coded[12];
		bits     = coded[13];
		int[][] pixels = new int[channels][width * height];

		int[][] size_count = new int[channels][SIZES];
		int[]   size_total = new int[channels];
		int[][] sign_count = new int[channels][2];
		for(int c = 0; c < channels; c++)
		{
			java.util.Arrays.fill(size_count[c], 1);
			size_total[c]    = SIZES;
			sign_count[c][0] = sign_count[c][1] = 1;
		}

		// The code starts after the 14-byte header; the first 32 bits go into value.
		in_bit = 14 * 8;
		low    = 0;
		high   = TOP;
		value  = 0;
		for(int i = 0; i < 32; i++)
			value = (value << 1) | readBit();

		int middle = 1 << (bits - 1);
		for(int y = 0; y < height; y++)
			for(int x = 0; x < width; x++)
			{
				int k = y * width + x;
				for(int c = 0; c < channels; c++)
				{
					// ---- Predict, as the encoder did ---------------------------------
					int[] v = pixels[c];
					int   prediction;
					if(x > 0)
						prediction = v[k - 1];
					else if(y > 0)
						prediction = v[k - width];
					else
						prediction = middle;

					// ---- The size: which share value is in ---------------------------
					int[] count  = size_count[c];
					long  target = decodeTarget(size_total[c]);
					int   size   = 0;
					int   from   = 0;
					while(from + count[size] <= target)
					{
						from += count[size];
						size++;
					}
					decodeSymbol(from, from + count[size], size_total[c]);

					// ---- The sign ------------------------------------------------------
					boolean negative = false;
					if(size > 0)
					{
						int[] sign = sign_count[c];
						if(decodeTarget(sign[0] + sign[1]) < sign[0])
							decodeSymbol(0, sign[0], sign[0] + sign[1]);
						else
						{
							decodeSymbol(sign[0], sign[0] + sign[1], sign[0] + sign[1]);
							negative = true;
						}
					}

					// ---- The bits below the top one ----------------------------------------
					int magnitude = 0;
					if(size > 0)
						magnitude = 1;   // the top bit, which wasn't sent
					for(int b = size - 2; b >= 0; b--)
					{
						int bit = (int) decodeTarget(2);
						decodeSymbol(bit, bit + 1, 2);
						magnitude = (magnitude << 1) | bit;
					}
					int error = magnitude;
					if(negative)
						error = -magnitude;
					v[k] = prediction + error;

					// ---- Learn, as the encoder did -------------------------------------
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
						if(negative)
							sign[1] += STEP;
						else
							sign[0] += STEP;
						if(sign[0] + sign[1] > LIMIT)
						{
							sign[0] = (sign[0] + 1) / 2;
							sign[1] = (sign[1] + 1) / 2;
						}
					}
				}
			}
		return pixels;
	}

	/**
	 * Where value falls in the interval, in a table's counts (0 .. total - 1):
	 * the symbol whose share holds it is the one that was coded.
	 */
	static long decodeTarget(long total)
	{
		long range = high - low + 1;
		return ((value - low + 1) * total - 1) / range;
	}

	/**
	 * Narrows the interval to the symbol's share and doubles it, as the
	 * encoder did, reading a new bit into value each time.
	 */
	static void decodeSymbol(long from, long to, long total)
	{
		long range = high - low + 1;
		high = low + range * to   / total - 1;
		low  = low + range * from / total;
		boolean fits_in_a_half = true;
		while(fits_in_a_half)
		{
			if(high < HALF)
			{
				// (the encoder sent a 0)
			}
			else if(low >= HALF)
			{
				low   -= HALF;
				high  -= HALF;
				value -= HALF;
			}
			else if(low >= QUARTER && high < THREE_QUARTERS)
			{
				low   -= QUARTER;
				high  -= QUARTER;
				value -= QUARTER;
			}
			else
				fits_in_a_half = false;   // (the encoder stopped here too)
			if(fits_in_a_half)
			{
				low   = 2 * low;
				high  = 2 * high + 1;
				value = 2 * value + readBit();
			}
		}
	}

	/** The next bit of the code (0s past its end). */
	static int readBit()
	{
		int at    = in_bit / 8;       // which byte
		int place = 7 - in_bit % 8;   // which bit of it, from the top
		in_bit++;
		if(at >= in.length)
			return 0;
		return (in[at] >> place) & 1;
	}

	/** Four bytes at a place, high first (as DataOutputStream writes an int). */
	static int readInt(int at)
	{
		return (in[at] & 0xff) << 24 | (in[at + 1] & 0xff) << 16 | (in[at + 2] & 0xff) << 8 | (in[at + 3] & 0xff);
	}
}
