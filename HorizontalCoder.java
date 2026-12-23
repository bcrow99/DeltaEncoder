import java.awt.Transparency;
import java.awt.color.ColorSpace;
import java.awt.image.BufferedImage;
import java.awt.image.ComponentColorModel;
import java.awt.image.DataBuffer;
import java.awt.image.IndexColorModel;
import java.awt.image.Raster;
import java.awt.image.WritableRaster;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import javax.imageio.ImageIO;

/**
 * A lossless image coder in one file, as simple as it can be, to show how an
 * arithmetic coder works: each value is predicted by the pixel to its left,
 * and the error is arithmetic coded.
 *
 * <pre>
 *   java HorizontalCoder encode in.png out.hz
 *   java HorizontalCoder decode in.hz out.png
 *   java HorizontalCoder test   in.png              (encode, decode, compare)
 *   java HorizontalCoder trace  in.png [count]      (the coder's steps for the first count symbols)
 * </pre>
 *
 * Any PNG ImageIO reads: grey, grey and alpha, RGB or RGBA, 8 or 16 bits a
 * sample (a palette image is coded as RGB or RGBA). Only the pixel values are
 * kept.
 *
 * <h2>Prediction</h2>
 * The pixel to the left (W). At the start of a row, the pixel above; for the
 * very first pixel, the middle value (128, or 32768). The error is the value
 * less the prediction.
 *
 * <h2>What is coded</h2>
 * Each error goes out as up to three kinds of symbol:
 * <ol>
 * <li>its size: 0 for no error, else the number of bits of its magnitude (an
 * error of 5, binary 101, has size 3), from an adaptive table of counts for
 * the channel (sizes 0 to 17);</li>
 * <li>if it isn't 0, its sign, from an adaptive table of two counts;</li>
 * <li>the bits of its magnitude below the top one (the top one is always 1,
 * so it isn't sent), each as a plain 50:50 choice.</li>
 * </ol>
 * After each error, the counts of the size and sign it had go up, so common
 * sizes get cheaper. The decoder keeps the same counts, so it always knows
 * the same probabilities.
 *
 * <h2>The arithmetic coder</h2>
 * The coder keeps an interval, low to high, in 32-bit whole numbers: at the
 * start, all of 0 to 2^32 - 1. To code a symbol it narrows the interval to the
 * symbol's share: a symbol whose counts run from "from" to "to", out of
 * "total", gets the part from low + range * from / total to low + range * to /
 * total - 1. A likely symbol has a large share, so the interval shrinks
 * little; an unlikely one has a small share, and it shrinks a lot. How many
 * bits the whole message takes is about how many times the interval halves.
 * <p>
 * When the interval is all in the lower half, the next bit of the code must
 * be 0; all in the upper half, 1. That bit is sent, and the interval doubled
 * (scaled up) so it never gets too narrow to split. When it straddles the
 * middle but lies within the middle half (a quarter to three quarters), the
 * next bit isn't known yet, but it is known that the bit after it will be
 * the opposite: the coder counts it as pending, doubles the interval about
 * the middle, and sends the pending bits once the next bit is known. This is
 * Witten, Neal and Cleary's coder (1987).
 * <p>
 * The decoder reads the code 32 bits at a time into "value", sees which
 * symbol's share it falls in, and narrows and doubles exactly as the encoder
 * did, reading a new bit each time the encoder sent one.
 */
public class HorizontalCoder
{
	/** Not used: everything here is static. */
	private HorizontalCoder() {}

	// ---- The arithmetic coder's numbers ---------------------------------------
	// The interval is low .. high, within 0 .. TOP; HALF, QUARTER and
	// THREE_QUARTERS are the points where its bits are decided.
	static final long TOP = 0xFFFFFFFFL, HALF = 0x80000000L, QUARTER = 0x40000000L, THREE_QUARTERS = 0xC0000000L;

	// The sizes of error: 0 .. 17 (a 16-bit image's error has at most 16 bits).
	static final int SIZES = 18;

	// A table's counts go up by this for each symbol, and are halved when
	// their total passes LIMIT (so they follow the image, and stay small
	// enough for the arithmetic: range * total must fit in a long).
	static final int STEP = 32, LIMIT = 1 << 16;

	// ---- The encoder's state ----------------------------------------------------
	static long low, high;           // the interval
	static int pending;              // bits known to be the opposite of the next one
	static ByteArrayOutputStream out;
	static int outByte, outBits;     // the byte being filled, and how many bits it has

	// ---- The decoder's state ----------------------------------------------------
	static long value;               // the 32 code bits being looked at
	static byte[] in;
	static int inBit;                // the next bit to read, counted from the start of in

	// ---- Tracing (java HorizontalCoder trace) -----------------------------------
	static int traceLeft = 0;        // how many more symbols to print

	/**
	 * Encodes, decodes, tests or traces (see the class's comment).
	 *
	 * @param args the command and its files
	 * @throws IOException if a file can't be read or written
	 */
	public static void main(String[] args) throws IOException
	{
		if(args.length < 2)
		{
			System.out.println("Usage: java HorizontalCoder encode in.png out.hz");
			System.out.println("       java HorizontalCoder decode in.hz out.png");
			System.out.println("       java HorizontalCoder test   in.png");
			System.out.println("       java HorizontalCoder trace  in.png [count]");
			return;
		}
		String command = args[0];

		if(command.equals("decode"))
		{
			if(args.length < 3)
			{
				System.out.println("Usage: java HorizontalCoder decode in.hz out.png");
				return;
			}
			byte[] coded = Files.readAllBytes(new File(args[1]).toPath());
			DataInputStream header = new DataInputStream(new ByteArrayInputStream(coded));
			header.readInt();
			int width = header.readInt(), height = header.readInt(), channels = header.readByte(), bits = header.readByte();
			long start = System.nanoTime();
			int[][] pixels = decode(coded);
			double seconds = (System.nanoTime() - start) / 1e9;

			// ---- Write the PNG ------------------------------------------------------
			BufferedImage image;
			if(bits == 8 && channels != 2)
				image = new BufferedImage(width, height, channels == 1 ? BufferedImage.TYPE_BYTE_GRAY
				                          : channels == 3 ? BufferedImage.TYPE_3BYTE_BGR : BufferedImage.TYPE_4BYTE_ABGR);
			else
			{
				boolean grey = channels <= 2, alpha = channels == 2 || channels == 4;
				ComponentColorModel model = new ComponentColorModel(ColorSpace.getInstance(grey ? ColorSpace.CS_GRAY : ColorSpace.CS_sRGB),
				                                                    alpha, false, alpha ? Transparency.TRANSLUCENT : Transparency.OPAQUE,
				                                                    bits == 8 ? DataBuffer.TYPE_BYTE : DataBuffer.TYPE_USHORT);
				image = new BufferedImage(model, model.createCompatibleWritableRaster(width, height), false, null);
			}
			WritableRaster raster = image.getRaster();
			for(int c = 0; c < channels; c++)
				raster.setSamples(0, 0, width, height, c, pixels[c]);
			ImageIO.write(image, "png", new File(args[2]));
			System.out.println(String.format("%s: %d x %d, %d channel%s, %d bits, decoded in %.2f s; wrote %s",
			                                 args[1], width, height, channels, channels == 1 ? "" : "s", bits, seconds, args[2]));
			return;
		}

		if(!command.equals("encode") && !command.equals("test") && !command.equals("trace"))
		{
			System.out.println("Unknown command " + command + " (encode, decode, test or trace)");
			return;
		}
		if(command.equals("encode") && args.length < 3)
		{
			System.out.println("Usage: java HorizontalCoder encode in.png out.hz");
			return;
		}

		// ---- Read the PNG into one int array per channel ---------------------------
		BufferedImage image = ImageIO.read(new File(args[1]));
		if(image == null)
		{
			System.out.println(args[1] + ": not an image ImageIO reads");
			return;
		}
		if(image.getColorModel() instanceof IndexColorModel)
		{
			// A palette image: code its colours, not its palette indexes.
			boolean alpha = image.getColorModel().hasAlpha();
			BufferedImage rgb = new BufferedImage(image.getWidth(), image.getHeight(),
			                                      alpha ? BufferedImage.TYPE_4BYTE_ABGR : BufferedImage.TYPE_3BYTE_BGR);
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

		if(command.equals("trace"))
			traceLeft = args.length > 2 ? Integer.parseInt(args[2]) : 30;

		// ---- Encode -----------------------------------------------------------------
		long start = System.nanoTime();
		byte[] coded = encode(pixels, width, height, channels, bits);
		double encodeSeconds = (System.nanoTime() - start) / 1e9;
		long pngBytes = new File(args[1]).length();
		System.out.println(String.format("%s: %d x %d, %d channel%s, %d bits; %,d bytes as PNG, %,d coded "
		                                 + "(%.3f bits a sample, %.1f%% of the PNG), %.2f s",
		                                 args[1], width, height, channels, channels == 1 ? "" : "s", bits, pngBytes,
		                                 coded.length, 8.0 * coded.length / ((double) width * height * channels),
		                                 100.0 * coded.length / pngBytes, encodeSeconds));
		if(command.equals("trace"))
			return;
		if(command.equals("encode"))
		{
			try(FileOutputStream file = new FileOutputStream(args[2]))
			{
				file.write(coded);
			}
			System.out.println("Wrote " + args[2]);
			return;
		}

		// ---- Test: decode and compare -------------------------------------------------
		start = System.nanoTime();
		int[][] decoded = decode(coded);
		double decodeSeconds = (System.nanoTime() - start) / 1e9;
		long different = 0;
		for(int c = 0; c < channels; c++)
			for(int k = 0; k < width * height; k++)
				if(decoded[c][k] != pixels[c][k]) different++;
		System.out.println(String.format("Decoded in %.2f s: %s", decodeSeconds,
		                                 different == 0 ? "every sample the same." : String.format("%,d samples DIFFERENT.", different)));
	}

	/**
	 * Codes an image: a header (the magic "HZC1", width, height, channels,
	 * bits), then the arithmetic coder's bits.
	 */
	static byte[] encode(int[][] pixels, int width, int height, int channels, int bits) throws IOException
	{
		out = new ByteArrayOutputStream();
		DataOutputStream header = new DataOutputStream(out);
		header.writeInt(0x485A4331);   // "HZC1"
		header.writeInt(width);
		header.writeInt(height);
		header.writeByte(channels);
		header.writeByte(bits);
		header.flush();

		// The tables: for each channel, counts for the sizes and for the
		// signs, every count starting at 1 (so nothing is impossible).
		int[][] sizeCount = new int[channels][SIZES];
		int[] sizeTotal = new int[channels];
		int[][] signCount = new int[channels][2];
		for(int c = 0; c < channels; c++)
		{
			java.util.Arrays.fill(sizeCount[c], 1);
			sizeTotal[c] = SIZES;
			signCount[c][0] = signCount[c][1] = 1;
		}

		low = 0;
		high = TOP;
		pending = 0;
		outByte = 0;
		outBits = 0;

		for(int y = 0; y < height; y++)
			for(int x = 0; x < width; x++)
			{
				int k = y * width + x;
				for(int c = 0; c < channels; c++)
				{
					// ---- Predict: the pixel to the left ----------------------------
					int[] v = pixels[c];
					int prediction = x > 0 ? v[k - 1] : y > 0 ? v[k - width] : 1 << (bits - 1);
					int error = v[k] - prediction;
					int magnitude = Math.abs(error);
					int size = 32 - Integer.numberOfLeadingZeros(magnitude);   // 0 for 0
					if(traceLeft > 0)
						System.out.println(String.format("pixel (%d, %d) channel %d: value %d, predicted %d, error %d, size %d",
						                                 x, y, c, v[k], prediction, error, size));

					// ---- The size: its share of the table ---------------------------
					int[] count = sizeCount[c];
					int from = 0;
					for(int i = 0; i < size; i++)
						from += count[i];
					encodeSymbol(from, from + count[size], sizeTotal[c], "size " + size);

					// ---- The sign ----------------------------------------------------
					if(size > 0)
					{
						int[] sign = signCount[c];
						if(error > 0)
							encodeSymbol(0, sign[0], sign[0] + sign[1], "sign +");
						else
							encodeSymbol(sign[0], sign[0] + sign[1], sign[0] + sign[1], "sign -");
					}

					// ---- The bits below the top one, each 50:50 ----------------------
					for(int b = size - 2; b >= 0; b--)
					{
						int bit = (magnitude >> b) & 1;
						encodeSymbol(bit, bit + 1, 2, "bit " + bit);
					}

					// ---- Learn ----------------------------------------------------------
					count[size] += STEP;
					sizeTotal[c] += STEP;
					if(sizeTotal[c] > LIMIT)
					{
						sizeTotal[c] = 0;
						for(int i = 0; i < SIZES; i++)
						{
							count[i] = (count[i] + 1) / 2;
							sizeTotal[c] += count[i];
						}
					}
					if(size > 0)
					{
						int[] sign = signCount[c];
						sign[error > 0 ? 0 : 1] += STEP;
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
			sendBit(0);   // the point a quarter of the way: 01 then ones
		else
			sendBit(1);   // three quarters: 10 then zeros
		if(outBits > 0)
			out.write(outByte << (8 - outBits));   // the last byte, padded with 0s
		return out.toByteArray();
	}

	/**
	 * The encoder: narrows the interval to a symbol's share (from .. to out of
	 * total), then sends every bit that has become certain.
	 */
	static void encodeSymbol(long from, long to, long total, String what)
	{
		long range = high - low + 1;
		long oldLow = low, oldHigh = high;
		high = low + range * to / total - 1;
		low = low + range * from / total;
		String sent = "";
		while(true)
		{
			if(high < HALF)
			{
				// All in the lower half: the next bit is 0.
				sent += sendBit(0);
			}
			else if(low >= HALF)
			{
				// All in the upper half: the next bit is 1.
				sent += sendBit(1);
				low -= HALF;
				high -= HALF;
			}
			else if(low >= QUARTER && high < THREE_QUARTERS)
			{
				// In the middle half: not known yet, but the bit after the next
				// will be the opposite of it. Count it, and double about the middle.
				pending++;
				sent += "?";
				low -= QUARTER;
				high -= QUARTER;
			}
			else
				break;
			low = 2 * low;
			high = 2 * high + 1;
		}
		if(traceLeft > 0)
		{
			traceLeft--;
			System.out.println(String.format("    %-8s share %6d..%-6d of %6d   interval %08X..%08X -> %08X..%08X   sent %s",
			                                 what, from, to, total, oldLow, oldHigh, low, high, sent.isEmpty() ? "-" : sent));
		}
	}

	/**
	 * Sends a bit, then the pending bits (each its opposite). Returns them, as
	 * text, for the trace.
	 */
	static String sendBit(int bit)
	{
		String sent = "";
		for(int p = -1; p < pending; p++)
		{
			int b = p < 0 ? bit : 1 - bit;
			sent += b;
			outByte = (outByte << 1) | b;
			if(++outBits == 8)
			{
				out.write(outByte);
				outByte = 0;
				outBits = 0;
			}
		}
		pending = 0;
		return sent;
	}

	/**
	 * Decodes what encode wrote: the same steps in the same order. Returns the
	 * channels.
	 */
	static int[][] decode(byte[] coded) throws IOException
	{
		DataInputStream header = new DataInputStream(new ByteArrayInputStream(coded));
		if(header.readInt() != 0x485A4331)
			throw new IOException("not a HorizontalCoder file");
		int width = header.readInt(), height = header.readInt(), channels = header.readByte(), bits = header.readByte();
		int[][] pixels = new int[channels][width * height];

		int[][] sizeCount = new int[channels][SIZES];
		int[] sizeTotal = new int[channels];
		int[][] signCount = new int[channels][2];
		for(int c = 0; c < channels; c++)
		{
			java.util.Arrays.fill(sizeCount[c], 1);
			sizeTotal[c] = SIZES;
			signCount[c][0] = signCount[c][1] = 1;
		}

		// The code starts after the 14-byte header; the first 32 bits go into value.
		in = coded;
		inBit = 14 * 8;
		low = 0;
		high = TOP;
		value = 0;
		for(int i = 0; i < 32; i++)
			value = (value << 1) | readBit();

		for(int y = 0; y < height; y++)
			for(int x = 0; x < width; x++)
			{
				int k = y * width + x;
				for(int c = 0; c < channels; c++)
				{
					int[] v = pixels[c];
					int prediction = x > 0 ? v[k - 1] : y > 0 ? v[k - width] : 1 << (bits - 1);

					// ---- The size: which share value is in ---------------------------
					int[] count = sizeCount[c];
					long target = decodeTarget(sizeTotal[c]);
					int size = 0, from = 0;
					while(from + count[size] <= target)
					{
						from += count[size];
						size++;
					}
					decodeSymbol(from, from + count[size], sizeTotal[c]);

					// ---- The sign ------------------------------------------------------
					boolean negative = false;
					if(size > 0)
					{
						int[] sign = signCount[c];
						if(decodeTarget(sign[0] + sign[1]) < sign[0])
							decodeSymbol(0, sign[0], sign[0] + sign[1]);
						else
						{
							decodeSymbol(sign[0], sign[0] + sign[1], sign[0] + sign[1]);
							negative = true;
						}
					}

					// ---- The bits below the top one ----------------------------------------
					int magnitude = size > 0 ? 1 : 0;
					for(int b = size - 2; b >= 0; b--)
					{
						int bit = (int) decodeTarget(2);
						decodeSymbol(bit, bit + 1, 2);
						magnitude = (magnitude << 1) | bit;
					}
					int error = negative ? -magnitude : magnitude;
					v[k] = prediction + error;

					// ---- Learn, as the encoder did -------------------------------------
					count[size] += STEP;
					sizeTotal[c] += STEP;
					if(sizeTotal[c] > LIMIT)
					{
						sizeTotal[c] = 0;
						for(int i = 0; i < SIZES; i++)
						{
							count[i] = (count[i] + 1) / 2;
							sizeTotal[c] += count[i];
						}
					}
					if(size > 0)
					{
						int[] sign = signCount[c];
						sign[negative ? 1 : 0] += STEP;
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
	 * The decoder: where value falls in the interval, in a table's counts (0 ..
	 * total - 1). The symbol whose share holds it is the one that was coded.
	 */
	static long decodeTarget(long total)
	{
		long range = high - low + 1;
		return ((value - low + 1) * total - 1) / range;
	}

	/**
	 * The decoder: narrows the interval to the symbol's share and doubles it,
	 * as encodeSymbol did, reading a new bit into value each time.
	 */
	static void decodeSymbol(long from, long to, long total)
	{
		long range = high - low + 1;
		high = low + range * to / total - 1;
		low = low + range * from / total;
		while(true)
		{
			if(high < HALF)
			{
				// (the encoder sent a 0)
			}
			else if(low >= HALF)
			{
				low -= HALF;
				high -= HALF;
				value -= HALF;
			}
			else if(low >= QUARTER && high < THREE_QUARTERS)
			{
				low -= QUARTER;
				high -= QUARTER;
				value -= QUARTER;
			}
			else
				break;
			low = 2 * low;
			high = 2 * high + 1;
			value = 2 * value + readBit();
		}
	}

	/** The next bit of the code (0s past its end). */
	static int readBit()
	{
		int at = inBit >> 3;
		int bit = at < in.length ? (in[at] >> (7 - (inBit & 7))) & 1 : 0;
		inBit++;
		return bit;
	}
}
