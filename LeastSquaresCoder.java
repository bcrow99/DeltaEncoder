import java.awt.Transparency;
import java.awt.color.ColorSpace;
import java.awt.image.BufferedImage;
import java.awt.image.ComponentColorModel;
import java.awt.image.DataBuffer;
import java.awt.image.IndexColorModel;
import java.awt.image.Raster;
import java.awt.image.WritableRaster;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import javax.imageio.ImageIO;

/**
 * A lossless image coder in one file: least-squares prediction and an
 * arithmetic coder, written to be read rather than to be fast.
 *
 * <pre>
 *   java LeastSquaresCoder encode in.png out.lsq [radius]
 *   java LeastSquaresCoder decode in.lsq out.png
 *   java LeastSquaresCoder test   in.png [radius]     (encode, decode, compare)
 * </pre>
 *
 * Any PNG ImageIO reads: grey, grey and alpha, RGB or RGBA, 8 or 16 bits a
 * sample (a palette image is coded as RGB or RGBA). Only the pixel values are
 * kept, not the PNG's other chunks (colour profile, text). Low bits that are
 * 0 in every sample (as in Demosaicer's PNGs, camera values times 4) are left
 * out and put back.
 *
 * How it works, pixel by pixel in raster order, the channels of a pixel in
 * order:
 * <ol>
 * <li>Prediction. The value is predicted from its neighbours N, W, NW, NE,
 * WW and NN, from the channels already coded at this pixel (and their W and
 * N), and a constant: the weights are fitted by least squares to the pixels
 * just before it (the radius rows above, radius columns either side, and
 * radius pixels to the left), so the predictor follows the image. Near the
 * edges, or if the fit fails, it falls back to the median predictor of
 * JPEG-LS.</li>
 * <li>Context. How large the errors were at W, N, NW and NE says how large
 * this one is likely to be: one of 16 contexts for each channel.</li>
 * <li>Coding. The error is coded as its size (the number of bits of its
 * magnitude, 0 to 17) with an adaptive frequency table for the context, its
 * sign with an adaptive two-symbol table, and the bits below its top bit,
 * each as a plain 50:50 symbol.</li>
 * </ol>
 * The arithmetic coder is the classic one (Witten, Neal and Cleary, 1987):
 * 32-bit low and high, a bit at a time out, the pending-bits trick near the
 * middle. The decoder does exactly what the encoder did, in the same order,
 * with the same arithmetic, so every prediction and every table is the same
 * on both sides. (Java's doubles give the same results on every machine:
 * since Java 17 by definition, and before that on any 64-bit x86 or ARM.)
 * <p>
 * It's slow: every pixel's fit is computed from scratch, about 10,000
 * multiplications a sample at radius 5. A 12-megapixel RGB photo takes some
 * minutes each way.
 */
public class LeastSquaresCoder
{
	/** Not used: everything here is static. */
	private LeastSquaresCoder() {}

	/**
	 * Encodes, decodes or tests (see the class's comment).
	 *
	 * @param args the command, its files, and the radius if given
	 * @throws IOException if a file can't be read or written
	 */
	public static void main(String[] args) throws IOException
	{
		if(args.length < 2)
		{
			System.out.println("Usage: java LeastSquaresCoder encode in.png out.lsq [radius]");
			System.out.println("       java LeastSquaresCoder decode in.lsq out.png");
			System.out.println("       java LeastSquaresCoder test   in.png [radius]");
			return;
		}
		String command = args[0];

		if(command.equals("encode") || command.equals("test"))
		{
			int radius = 5;
			// The radius comes after the files: the 4th argument for encode, the 3rd for test.
			if(command.equals("encode") && args.length > 3)
				radius = Integer.parseInt(args[3]);
			if(command.equals("test") && args.length > 2)
				radius = Integer.parseInt(args[2]);
			if(radius < 2 || radius > 30)
			{
				System.out.println("The radius should be 2 to 30.");
				return;
			}

			// ---- Read the PNG into one int array per channel ----------------
			BufferedImage image = ImageIO.read(new File(args[1]));
			if(image == null)
			{
				System.out.println(args[1] + ": not an image ImageIO reads");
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
			Raster raster = image.getRaster();
			int width = raster.getWidth(), height = raster.getHeight(), channels = raster.getNumBands();
			int bits = image.getColorModel().getComponentSize(0);
			if(bits != 8 && bits != 16)
			{
				System.out.println(args[1] + ": " + bits + " bits a sample; only 8 and 16 are handled");
				return;
			}
			int[][] pixels = new int[channels][width * height];
			for(int c = 0; c < channels; c++)
				raster.getSamples(0, 0, width, height, c, pixels[c]);

			// ---- Encode ------------------------------------------------------
			long   start          = System.nanoTime();
			byte[] coded          = encode(pixels, width, height, channels, bits, radius);
			double encode_seconds = (System.nanoTime() - start) / 1e9;
			long   png_bytes      = new File(args[1]).length();
			System.out.println(String.format("%s: %d x %d, %d channel(s), %d bits; %,d bytes as PNG, %,d coded "
			                                 + "(%.3f bits a sample, %.1f%% of the PNG), radius %d, %.1f s",
			                                 args[1], width, height, channels, bits, png_bytes,
			                                 coded.length, 8.0 * coded.length / ((double) width * height * channels),
			                                 100.0 * coded.length / png_bytes, radius, encode_seconds));

			if(command.equals("encode"))
			{
				try(FileOutputStream out = new FileOutputStream(args[2]))
				{
					out.write(coded);
				}
				System.out.println("Wrote " + args[2]);
				return;
			}

			// ---- Test: decode it again and compare --------------------------
			start = System.nanoTime();
			int[][] decoded        = decode(coded);
			double  decode_seconds = (System.nanoTime() - start) / 1e9;
			long    different      = 0;
			for(int c = 0; c < channels; c++)
				for(int k = 0; k < width * height; k++)
					if(decoded[c][k] != pixels[c][k]) different++;
			if(different == 0)
				System.out.println(String.format("Decoded in %.1f s: every sample the same.", decode_seconds));
			else
				System.out.println(String.format("Decoded in %.1f s: %,d samples DIFFERENT.", decode_seconds, different));
			return;
		}

		if(command.equals("decode"))
		{
			if(args.length < 3)
			{
				System.out.println("Usage: java LeastSquaresCoder decode in.lsq out.png");
				return;
			}
			byte[]  coded   = Files.readAllBytes(new File(args[1]).toPath());
			long    start   = System.nanoTime();
			int[][] pixels  = decode(coded);
			double  seconds = (System.nanoTime() - start) / 1e9;

			// The size and depth are in the header (see encode).
			DataInputStream header = new DataInputStream(new java.io.ByteArrayInputStream(coded));
			header.readInt();
			int width = header.readInt(), height = header.readInt(), channels = header.readByte(), bits = header.readByte();

			// ---- Write the PNG ------------------------------------------------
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
				int transparency;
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
				image = new BufferedImage(model, model.createCompatibleWritableRaster(width, height), false, null);
			}
			WritableRaster raster = image.getRaster();
			for(int c = 0; c < channels; c++)
				raster.setSamples(0, 0, width, height, c, pixels[c]);
			ImageIO.write(image, "png", new File(args[2]));
			System.out.println(String.format("%s: %d x %d, %d channel(s), %d bits, decoded in %.1f s; wrote %s",
			                                 args[1], width, height, channels, bits, seconds, args[2]));
			return;
		}

		System.out.println("Unknown command " + command + " (encode, decode or test)");
	}

	// The arithmetic coder's numbers: 32-bit low and high, and the points a
	// half and a quarter of the way.
	static final long TOP = 0xFFFFFFFFL, HALF = 0x80000000L, QUARTER = 0x40000000L, THREE_QUARTERS = 0xC0000000L;

	// The error's size: 0 for no error, else the number of bits of its
	// magnitude (a 16-bit image's error is at most 65535: 16 bits, so 0..16;
	// one more for safety).
	static final int SIZES = 18;

	// The contexts for each channel.
	static final int CONTEXTS = 16;

	// An adaptive table's counts are halved when their total passes this.
	static final int LIMIT = 1 << 16;

	/**
	 * Codes an image: a header (the magic "LSQ1", width, height, channels,
	 * bits, radius, shift), then the arithmetic coder's bits. pixels isn't
	 * changed.
	 */
	static byte[] encode(int[][] pixels, int width, int height, int channels, int bits, int radius) throws IOException
	{
		// ---- Low bits that are 0 in every sample: leave them out --------------
		int all = 0;
		for(int c = 0; c < channels; c++)
			for(int k = 0; k < width * height; k++)
				all |= pixels[c][k];
		int shift = 0;
		if(all != 0)
			shift = Math.min(Integer.numberOfTrailingZeros(all), bits - 1);
		if(shift > 0)
		{
			int[][] shifted = new int[channels][width * height];
			for(int c = 0; c < channels; c++)
				for(int k = 0; k < width * height; k++)
					shifted[c][k] = pixels[c][k] >> shift;
			pixels = shifted;
		}

		ByteArrayOutputStream bytes  = new ByteArrayOutputStream();
		DataOutputStream      header = new DataOutputStream(bytes);
		header.writeInt(0x4C535131);   // "LSQ1"
		header.writeInt(width);
		header.writeInt(height);
		header.writeByte(channels);
		header.writeByte(bits);
		header.writeByte(radius);
		header.writeByte(shift);
		header.flush();

		int     max    = ((1 << bits) - 1) >> shift;
		int[][] errors = new int[channels][width * height];

		// The adaptive tables: for each channel and context, counts for the
		// sizes, and counts for the sign. Every count starts at 1.
		int[][][] size_count = new int[channels][CONTEXTS][SIZES];
		int[][]   size_total = new int[channels][CONTEXTS];
		int[][][] sign_count = new int[channels][CONTEXTS][2];
		for(int c = 0; c < channels; c++)
			for(int x = 0; x < CONTEXTS; x++)
			{
				java.util.Arrays.fill(size_count[c][x], 1);
				size_total[c][x]    = SIZES;
				sign_count[c][x][0] = sign_count[c][x][1] = 1;
			}

		// The arithmetic coder's state, and its output a bit at a time.
		long low = 0, high = TOP;
		int pending = 0;
		int out_byte = 0, out_bits = 0;

		// The least-squares fit's working space (see predict).
		int        features = 7 + 3 * (channels - 1);
		double[][] a        = new double[features][features + 1];
		double[]   f        = new double[features];

		for(int y = 0; y < height; y++)
			for(int x = 0; x < width; x++)
			{
				int k = y * width + x;
				for(int c = 0; c < channels; c++)
				{
					// ---- Predict, and the error -----------------------------
					int prediction = predict(pixels, c, x, y, width, max, radius, a, f);
					int error      = pixels[c][k] - prediction;
					errors[c][k] = error;

					// ---- The context: how large the neighbours' errors were ----
					int context = context(errors[c], x, y, width);

					// ---- What to code: the size, the sign, the lower bits ----
					int magnitude = Math.abs(error);
					int size      = 32 - Integer.numberOfLeadingZeros(magnitude);   // 0 for 0

					// The symbols, as (start, end, total) of their share of the
					// range: the size, then the sign, then the lower bits.
					// The size, and if it isn't 0 the sign and the size - 1 lower bits.
					int symbols = 1;
					if(size > 0)
						symbols = 1 + 1 + (size - 1);
					for(int s = 0; s < symbols; s++)
					{
						long from, to, total;
						if(s == 0)
						{
							int[] count = size_count[c][context];
							from = 0;
							for(int i = 0; i < size; i++) from += count[i];
							to    = from + count[size];
							total = size_total[c][context];
						}
						else if(s == 1)
						{
							int[] count = sign_count[c][context];
							if(error > 0)
							{
								from = 0;          // + is the first share
								to   = count[0];
							}
							else
							{
								from = count[0];   // - is the second
								to   = count[0] + count[1];
							}
							total = count[0] + count[1];
						}
						else
						{
							int bit = (magnitude >> (size - s)) & 1;   // from just below the top bit down
							from  = bit;
							to    = bit + 1;
							total = 2;
						}

						// ---- The arithmetic coder: narrow the range, send settled bits ----
						long range = high - low + 1;
						high = low + range * to / total - 1;
						low  = low + range * from / total;
						// Double the interval as long as it fits in a half: the lower
						// half (the next bit is 0), the upper half (1), or the middle
						// half (not known yet: pending).
						boolean fits_in_a_half = true;
						while(fits_in_a_half)
						{
							int settled = -1;   // the bit this doubling settles, if any
							if(high < HALF)
								settled = 0;
							else if(low >= HALF)
							{
								settled  = 1;
								low     -= HALF;
								high    -= HALF;
							}
							else if(low >= QUARTER && high < THREE_QUARTERS)
							{
								// Straddling the middle: the next bit isn't known yet.
								pending++;
								low  -= QUARTER;
								high -= QUARTER;
							}
							else
							{
								// It fits in none of the three halves: it crosses the
								// middle and a quarter point (so it's wider than a quarter
								// of the range). No bit is settled yet; stop until the
								// next symbol narrows it.
								fits_in_a_half = false;
							}
							if(settled >= 0)
							{
								// Send the bit, then the pending ones, each its opposite.
								for(int p = 0; p <= pending; p++)
								{
									int bit;
									if(p == 0)
										bit = settled;
									else
										bit = 1 - settled;
									out_byte = (out_byte << 1) | bit;
									out_bits++;
									if(out_bits == 8)
									{
										bytes.write(out_byte);
										out_byte = 0;
										out_bits = 0;
									}
								}
								pending = 0;
							}
							if(fits_in_a_half)
							{
								low  = 2 * low;
								high = 2 * high + 1;
							}
						}
					}

					// ---- Learn: the tables count what was coded ---------------
					int[] count = size_count[c][context];
					count[size]            += 32;
					size_total[c][context] += 32;
					if(size_total[c][context] > LIMIT)
					{
						size_total[c][context] = 0;
						for(int i = 0; i < SIZES; i++)
						{
							count[i]                = (count[i] + 1) / 2;
							size_total[c][context] += count[i];
						}
					}
					if(size > 0)
					{
						int[] sign = sign_count[c][context];
						if(error > 0)
							sign[0] += 32;
						else
							sign[1] += 32;
						if(sign[0] + sign[1] > LIMIT)
						{
							sign[0] = (sign[0] + 1) / 2;
							sign[1] = (sign[1] + 1) / 2;
						}
					}
				}
			}

		// ---- Finish: two more bits settle which part of the range is meant ----
		pending++;
		int last;
		if(low < QUARTER)
			last = 0;   // the point a quarter of the way: 01 then ones
		else
			last = 1;   // three quarters: 10 then zeros
		for(int p = 0; p <= pending; p++)
		{
			int bit;
			if(p == 0)
				bit = last;
			else
				bit = 1 - last;
			out_byte = (out_byte << 1) | bit;
			out_bits++;
			if(out_bits == 8)
			{
				bytes.write(out_byte);
				out_byte = 0;
				out_bits = 0;
			}
		}
		if(out_bits > 0)
			bytes.write(out_byte << (8 - out_bits));   // (the decoder reads zeros past the end)
		return bytes.toByteArray();
	}

	/**
	 * Decodes what encode wrote: the same steps in the same order, the
	 * arithmetic decoder in place of the encoder. Returns the channels.
	 */
	static int[][] decode(byte[] coded) throws IOException
	{
		DataInputStream header = new DataInputStream(new java.io.ByteArrayInputStream(coded));
		if(header.readInt() != 0x4C535131)
			throw new IOException("not a LeastSquaresCoder file");
		int width = header.readInt(), height = header.readInt();
		int channels = header.readByte(), bits = header.readByte(), radius = header.readByte(), shift = header.readByte();
		int at = 16;   // where the coder's bits start

		int     max    = ((1 << bits) - 1) >> shift;
		int[][] pixels = new int[channels][width * height];
		int[][] errors = new int[channels][width * height];

		int[][][] size_count = new int[channels][CONTEXTS][SIZES];
		int[][]   size_total = new int[channels][CONTEXTS];
		int[][][] sign_count = new int[channels][CONTEXTS][2];
		for(int c = 0; c < channels; c++)
			for(int x = 0; x < CONTEXTS; x++)
			{
				java.util.Arrays.fill(size_count[c][x], 1);
				size_total[c][x]    = SIZES;
				sign_count[c][x][0] = sign_count[c][x][1] = 1;
			}

		// The arithmetic decoder's state: the range, and the 32 bits being read.
		long low = 0, high = TOP, value = 0;
		int in_bit = 0;   // which bit of the coded bytes comes next, from at
		for(int i = 0; i < 32; i++)
		{
			// The next bit: which byte, which bit of it from the top; 0 past the end.
			int byte_at = at + in_bit / 8, place = 7 - in_bit % 8;
			int bit = 0;
			if(byte_at < coded.length)
				bit = (coded[byte_at] >> place) & 1;
			in_bit++;
			value = (value << 1) | bit;
		}

		int        features = 7 + 3 * (channels - 1);
		double[][] a        = new double[features][features + 1];
		double[]   f        = new double[features];

		for(int y = 0; y < height; y++)
			for(int x = 0; x < width; x++)
			{
				int k = y * width + x;
				for(int c = 0; c < channels; c++)
				{
					int prediction = predict(pixels, c, x, y, width, max, radius, a, f);
					int context    = context(errors[c], x, y, width);

					// ---- Read the symbols: the size first; it says how many follow ----
					int size = 0, sign = 0, magnitude = 0;
					int symbols = 1;
					for(int s = 0; s < symbols; s++)
					{
						long total;
						if(s == 0) total = size_total[c][context];
						else if(s == 1) total = sign_count[c][context][0] + sign_count[c][context][1];
						else total = 2;

						// Where value falls in the range, in the table's counts.
						long range  = high - low + 1;
						long target = ((value - low + 1) * total - 1) / range;

						long from, to;
						if(s == 0)
						{
							int[] count = size_count[c][context];
							from = 0;
							size = 0;
							while(from + count[size] <= target)
							{
								from += count[size];
								size++;
							}
							to = from + count[size];
							if(size > 0)
							{
								symbols   = 1 + 1 + (size - 1);   // then the sign and the lower bits
								magnitude = 1;                    // the top bit, which wasn't sent
							}
						}
						else if(s == 1)
						{
							int[] count = sign_count[c][context];
							if(target < count[0])
							{
								sign = 0;   // +
								from = 0;
								to   = count[0];
							}
							else
							{
								sign = 1;   // -
								from = count[0];
								to   = count[0] + count[1];
							}
						}
						else
						{
							int bit = (int) target;
							magnitude = (magnitude << 1) | bit;
							from      = bit;
							to        = bit + 1;
						}

						// ---- The same narrowing as the encoder's, reading bits in ----
						high = low + range * to / total - 1;
						low  = low + range * from / total;
						// Double the interval as the encoder did, as long as it fits in
						// a half, reading the next code bit into value each time.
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
								low  = 2 * low;
								high = 2 * high + 1;
								int byte_at = at + in_bit / 8, place = 7 - in_bit % 8;
								int bit = 0;
								if(byte_at < coded.length)
									bit = (coded[byte_at] >> place) & 1;
								in_bit++;
								value = 2 * value + bit;
							}
						}
					}

					int error = magnitude;
					if(sign == 1)
						error = -magnitude;
					errors[c][k] = error;
					pixels[c][k] = prediction + error;

					// ---- Learn, as the encoder did ----------------------------
					int[] count = size_count[c][context];
					count[size]            += 32;
					size_total[c][context] += 32;
					if(size_total[c][context] > LIMIT)
					{
						size_total[c][context] = 0;
						for(int i = 0; i < SIZES; i++)
						{
							count[i]                = (count[i] + 1) / 2;
							size_total[c][context] += count[i];
						}
					}
					if(size > 0)
					{
						int[] s = sign_count[c][context];
						s[sign] += 32;
						if(s[0] + s[1] > LIMIT)
						{
							s[0] = (s[0] + 1) / 2;
							s[1] = (s[1] + 1) / 2;
						}
					}
				}
			}
		if(shift > 0)
			for(int c = 0; c < channels; c++)
				for(int k = 0; k < width * height; k++)
					pixels[c][k] <<= shift;
		return pixels;
	}

	/**
	 * The context of the pixel at (x, y): from the sizes of the errors already
	 * made at W, N, NW and NE (those that exist), 0 (small) to 15 (large).
	 */
	static int context(int[] errors, int x, int y, int width)
	{
		int k   = y * width + x;
		int sum = 0;
		if(x > 0) sum += 2 * Math.abs(errors[k - 1]);
		if(y > 0) sum += 2 * Math.abs(errors[k - width]);
		if(x > 0 && y > 0) sum += Math.abs(errors[k - width - 1]);
		if(y > 0 && x < width - 1) sum += Math.abs(errors[k - width + 1]);
		int context = 32 - Integer.numberOfLeadingZeros(sum);   // its number of bits: 0 for 0
		return Math.min(context, CONTEXTS - 1);
	}

	/**
	 * The prediction of channel c at (x, y), from what's already known: the
	 * pixels before it, and the channels before c at this pixel.
	 * <p>
	 * The fit: each pixel of the window (the radius rows above, radius
	 * columns either side, and the radius pixels to its left, those with all
	 * their own neighbours inside the image) gives an equation, its value =
	 * the weights times its features (see below); the weights that make the
	 * squared misses least solve the normal equations, (F'F + a little) w =
	 * F'v, here by Gaussian elimination. The prediction is the weights times
	 * this pixel's features, rounded and kept in 0..max.
	 * <p>
	 * a and f are working space (a: features x features + 1, f: features).
	 */
	static int predict(int[][] pixels, int c, int x, int y, int width, int max, int radius, double[][] a, double[] f)
	{
		int[] v = pixels[c];
		int   k = y * width + x;

		// ---- Near the edges: the median predictor (as JPEG-LS), or simpler ----
		if(y < 2 || x < 2 || x > width - 3)
		{
			if(y == 0 && x == 0)
				return (max + 1) / 2;   // the very first: the middle value
			if(y == 0)
				return v[k - 1];        // the first row: the pixel to the left
			if(x == 0)
				return v[k - width];    // the first column: the pixel above
			int w = v[k - 1], n = v[k - width], nw = v[k - width - 1];
			if(nw >= Math.max(w, n))
				return Math.min(w, n);
			if(nw <= Math.min(w, n))
				return Math.max(w, n);
			return w + n - nw;
		}

		// ---- Add up the normal equations over the window ---------------------
		int features = 7 + 3 * c;   // 6 neighbours, a constant, 3 for each channel before
		for(int i = 0; i < features; i++)
			java.util.Arrays.fill(a[i], 0, features + 1, 0.0);
		int samples = 0;
		for(int ty = y - radius; ty <= y; ty++)
		{
			if(ty < 2) continue;
			// The rows above run radius either side; this pixel's own row stops just before it.
			int x0 = x - radius, x1;
			if(ty < y)
				x1 = x + radius;
			else
				x1 = x - 1;
			for(int tx = x0; tx <= x1; tx++)
			{
				if(tx < 2 || tx > width - 3) continue;
				int t = ty * width + tx;
				// The training pixel's features: N, W, NW, NE, WW, NN, 1, then
				// for each channel before c, its value here and at W and N.
				f[0] = v[t - width];
				f[1] = v[t - 1];
				f[2] = v[t - width - 1];
				f[3] = v[t - width + 1];
				f[4] = v[t - 2];
				f[5] = v[t - 2 * width];
				f[6] = 1;
				for(int j = 0; j < c; j++)
				{
					f[7 + 3 * j] = pixels[j][t];
					f[8 + 3 * j] = pixels[j][t - 1];
					f[9 + 3 * j] = pixels[j][t - width];
				}
				double target = v[t];
				for(int i = 0; i < features; i++)
				{
					for(int jj = i; jj < features; jj++)
						a[i][jj] += f[i] * f[jj];
					a[i][features] += f[i] * target;
				}
				samples++;
			}
		}

		// This pixel's own features (the same list).
		f[0] = v[k - width];
		f[1] = v[k - 1];
		f[2] = v[k - width - 1];
		f[3] = v[k - width + 1];
		f[4] = v[k - 2];
		f[5] = v[k - 2 * width];
		f[6] = 1;
		for(int j = 0; j < c; j++)
		{
			f[7 + 3 * j] = pixels[j][k];
			f[8 + 3 * j] = pixels[j][k - 1];
			f[9 + 3 * j] = pixels[j][k - width];
		}

		// The median predictor, for when there's too little to fit or it fails.
		int w = v[k - 1], n = v[k - width], nw = v[k - width - 1];
		int median;
		if(nw >= Math.max(w, n))
			median = Math.min(w, n);
		else if(nw <= Math.min(w, n))
			median = Math.max(w, n);
		else
			median = w + n - nw;
		if(samples < 2 * features)
			return median;

		// ---- Solve: fill in the lower half, add a little to the diagonal ------
		for(int i = 0; i < features; i++)
		{
			for(int jj = 0; jj < i; jj++)
				a[i][jj] = a[jj][i];
			a[i][i] += 1e-6 * a[i][i] + 1e-3;
		}
		// Gaussian elimination with the largest pivot in each column.
		for(int col = 0; col < features; col++)
		{
			int best = col;
			for(int row = col + 1; row < features; row++)
				if(Math.abs(a[row][col]) > Math.abs(a[best][col])) best = row;
			if(Math.abs(a[best][col]) < 1e-9)
				return median;
			double[] swap = a[col];
			a[col]  = a[best];
			a[best] = swap;
			for(int row = col + 1; row < features; row++)
			{
				double factor = a[row][col] / a[col][col];
				if(factor == 0) continue;
				for(int jj = col; jj <= features; jj++)
					a[row][jj] -= factor * a[col][jj];
			}
		}
		// Back-substitution, and the prediction as it goes: weight i times feature i.
		double   prediction = 0;
		double[] weight     = new double[features];
		for(int row = features - 1; row >= 0; row--)
		{
			double sum = a[row][features];
			for(int jj = row + 1; jj < features; jj++)
				sum -= a[row][jj] * weight[jj];
			weight[row]  = sum / a[row][row];
			prediction  += weight[row] * f[row];
		}
		if(Double.isNaN(prediction))
			return median;
		long rounded = Math.round(prediction);
		return (int) Math.max(0, Math.min(max, rounded));
	}
}
