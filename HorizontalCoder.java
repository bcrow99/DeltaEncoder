import java.awt.Transparency;
import java.awt.color.ColorSpace;
import java.awt.image.BufferedImage;
import java.awt.image.ComponentColorModel;
import java.awt.image.DataBuffer;
import java.awt.image.IndexColorModel;
import java.awt.image.Raster;
import java.awt.image.WritableRaster;
import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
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
 * The trace shows each step: the symbol's share, the interval before and
 * after (in the coder's 32-bit numbers, after the doubling), the bits sent
 * ("nothing" when the interval only narrowed, too wide still to settle a
 * bit) and how many are pending; and the same interval as a part of 0 to 1,
 * the whole message's: its start and length, and how many bits the message
 * has needed so far (minus log2 of the length).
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
	static int out_byte, out_bits;     // the byte being filled, and how many bits it has

	// ---- The decoder's state ----------------------------------------------------
	static long value;               // the 32 code bits being looked at
	static byte[] in;
	static int in_bit;                // the next bit to read, counted from the start of in

	// ---- Tracing (java HorizontalCoder trace) -----------------------------------
	// The sizes' labels, made once (so coding a size makes no new text).
	static final String[] SIZE_LABELS = new String[SIZES];
	static
	{
		for(int i = 0; i < SIZES; i++)
			SIZE_LABELS[i] = "size " + i;
	}
	static int trace_left = 0;        // how many more symbols to print
	// For the trace's "real" interval: the bits sent so far, as a fraction
	// 0.b1 b2 b3 ... (exactly, in decimal), and how many there are.
	static BigDecimal sent_value = BigDecimal.ZERO;
	static int        sent_count = 0;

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
			byte[]          coded  = Files.readAllBytes(new File(args[1]).toPath());
			DataInputStream header = new DataInputStream(new ByteArrayInputStream(coded));
			header.readInt();
			int width = header.readInt(), height = header.readInt(), channels = header.readByte(), bits = header.readByte();
			long    start   = System.nanoTime();
			int[][] pixels  = decode(coded);
			double  seconds = (System.nanoTime() - start) / 1e9;

			// ---- Write the PNG ------------------------------------------------------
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
			System.out.println(String.format("%s: %d x %d, %d channel(s), %d bits, decoded in %.2f s; wrote %s",
			                                 args[1], width, height, channels, bits, seconds, args[2]));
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

		if(command.equals("trace"))
		{
			trace_left = 30;
			if(args.length > 2)
				trace_left = Integer.parseInt(args[2]);
		}

		// ---- Encode -----------------------------------------------------------------
		long   start          = System.nanoTime();
		byte[] coded          = encode(pixels, width, height, channels, bits);
		double encode_seconds = (System.nanoTime() - start) / 1e9;
		long   png_bytes      = new File(args[1]).length();
		System.out.println(String.format("%s: %d x %d, %d channel(s), %d bits; %,d bytes as PNG, %,d coded "
		                                 + "(%.3f bits a sample, %.1f%% of the PNG), %.2f s",
		                                 args[1], width, height, channels, bits, png_bytes,
		                                 coded.length, 8.0 * coded.length / ((double) width * height * channels),
		                                 100.0 * coded.length / png_bytes, encode_seconds));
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
		int[][] decoded        = decode(coded);
		double  decode_seconds = (System.nanoTime() - start) / 1e9;
		long    different      = 0;
		for(int c = 0; c < channels; c++)
			for(int k = 0; k < width * height; k++)
				if(decoded[c][k] != pixels[c][k]) different++;
		if(different == 0)
			System.out.println(String.format("Decoded in %.2f s: every sample the same.", decode_seconds));
		else
			System.out.println(String.format("Decoded in %.2f s: %,d samples DIFFERENT.", decode_seconds, different));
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

		for(int y = 0; y < height; y++)
			for(int x = 0; x < width; x++)
			{
				int k = y * width + x;
				for(int c = 0; c < channels; c++)
				{
					// ---- Predict: the pixel to the left ----------------------------
					int[] v = pixels[c];
					int prediction;
					if(x > 0)
						prediction = v[k - 1];          // the pixel to the left
					else if(y > 0)
						prediction = v[k - width];      // the first in a row: the pixel above
					else
						prediction = 1 << (bits - 1);   // the very first: the middle value
					int error     = v[k] - prediction;
					int magnitude = Math.abs(error);
					int size      = 32 - Integer.numberOfLeadingZeros(magnitude);   // 0 for 0
					if(trace_left > 0)
						System.out.println(String.format("pixel (%d, %d) channel %d: value %d, predicted %d, error %d, size %d",
						                                 x, y, c, v[k], prediction, error, size));

					// ---- The size: its share of the table ---------------------------
					int[] count = size_count[c];
					int   from  = 0;
					for(int i = 0; i < size; i++)
						from += count[i];
					encodeSymbol(from, from + count[size], size_total[c], SIZE_LABELS[size]);

					// ---- The sign ----------------------------------------------------
					if(size > 0)
					{
						int[] sign = sign_count[c];
						if(error > 0)
							encodeSymbol(0, sign[0], sign[0] + sign[1], "sign +");
						else
							encodeSymbol(sign[0], sign[0] + sign[1], sign[0] + sign[1], "sign -");
					}

					// ---- The bits below the top one, each 50:50 ----------------------
					for(int b = size - 2; b >= 0; b--)
					{
						int bit = (magnitude >> b) & 1;
						if(bit == 0)
							encodeSymbol(0, 1, 2, "bit 0");
						else
							encodeSymbol(1, 2, 2, "bit 1");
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
			sendBit(0);   // the point a quarter of the way: 01 then ones
		else
			sendBit(1);   // three quarters: 10 then zeros
		if(out_bits > 0)
			out.write(out_byte << (8 - out_bits));   // the last byte, padded with 0s
		return out.toByteArray();
	}

	/**
	 * The encoder: narrows the interval to a symbol's share (from .. to out of
	 * total), then sends every bit that has become certain.
	 */
	static void encodeSymbol(long from, long to, long total)
	{
		long range = high - low + 1;
		high = low + range * to   / total - 1;
		low  = low + range * from / total;

		// Double the interval as long as it fits in a half: the lower half
		// (the next bit is 0), the upper half (1), or the middle half (not
		// known yet: pending). Each doubling settles a bit or makes one pending.
		boolean fits_in_a_half = true;
		while(fits_in_a_half)
		{
			if(high < HALF)
			{
				// All in the lower half: the next bit is 0.
				sendBit(0);
			}
			else if(low >= HALF)
			{
				// All in the upper half: the next bit is 1.
				sendBit(1);
				low  -= HALF;
				high -= HALF;
			}
			else if(low >= QUARTER && high < THREE_QUARTERS)
			{
				// In the middle half: not known yet, but the bit after the next
				// will be the opposite of it. Count it, and double about the middle.
				pending++;
				low  -= QUARTER;
				high -= QUARTER;
			}
			else
			{
				// It fits in none of the three halves: it crosses the middle and
				// a quarter point (so it's wider than a quarter of the range). No
				// bit is settled yet; stop until the next symbol narrows it.
				fits_in_a_half = false;
			}
			if(fits_in_a_half)
			{
				low  = 2 * low;
				high = 2 * high + 1;
			}
		}
	}

	/**
	 * The same, and while tracing (java HorizontalCoder trace), it prints
	 * what happened: the symbol (trace_label), its share, the interval
	 * before and after, the bits sent and how many are pending, and the same
	 * interval as a part of 0 .. 1, the whole message's.
	 */
	static void encodeSymbol(long from, long to, long total, String trace_label)
	{
		if(trace_left == 0)
		{
			encodeSymbol(from, to, total);
			return;
		}
		trace_left--;
		long old_low        = low;
		long old_high       = high;
		long bits_before    = bitsSent();
		int  pending_before = pending;

		encodeSymbol(from, to, total);

		// The bits this symbol sent: those written since bits_before.
		long   bits_after = bitsSent();
		byte[] written    = out.toByteArray();
		String sent       = "";
		for(long i = bits_before; i < bits_after; i++)
		{
			int bit;
			if(i < 8L * written.length)
				bit = (written[(int) (i / 8)] >> (7 - (int) (i % 8))) & 1;
			else
				bit = (out_byte >> (out_bits - 1 - (int) (i - 8L * written.length))) & 1;   // still in out_byte
			sent += bit;
			sent_count++;
			if(bit == 1)
				sent_value = sent_value.add(power(sent_count));
		}
		if(!sent.isEmpty())
		{
			if(pending > 0)
				sent += ", then " + pending + " pending";
		}
		else if(pending > pending_before)
			sent = "nothing yet: " + pending + " pending";   // doubled about the middle
		else
		{
			sent = "nothing: the interval only narrowed";
			if(pending > 0)
				sent += " (" + pending + " pending)";
		}
		System.out.println(String.format("    %-8s share %6d..%-6d of %6d   interval %08X..%08X -> %08X..%08X   sent %s",
		                                 trace_label, from, to, total, old_low, old_high, low, high, sent));

		// The same interval as a part of 0 .. 1, the whole message's: where it
		// starts and how long it is. The bits sent so far say where it is to
		// within 2^-sent_count; low .. high is the part of that window it
		// covers, doubled about the middle once for each pending bit, so a
		// pending step is undone by halving about the middle.
		int        n           = sent_count;
		BigDecimal window      = power(n);                                              // 2^-n, the window's length
		BigDecimal u           = new BigDecimal(low).multiply(power(32));               // low as a fraction of the 32-bit range
		BigDecimal half        = new BigDecimal("0.5");
		BigDecimal w           = half.add(u.subtract(half).multiply(power(pending)));   // where it starts in the window
		BigDecimal start       = sent_value.add(w.multiply(window));
		long       width       = high - low + 1;
		double     length      = Math.scalb((double) width, -(32 + n + pending));
		double     bits_so_far = -Math.log(length) / Math.log(2);
		int        digits      = (int) Math.ceil(bits_so_far * 0.30103) + 4;            // enough decimals to show the length's first few digits
		System.out.println(String.format("             real interval: start %s, length %.4g   (%.2f bits so far)",
		                                 start.setScale(digits, RoundingMode.DOWN).toPlainString(), length, bits_so_far));
	}

	/** How many bits the encoder has sent so far (for the trace). */
	static long bitsSent()
	{
		return 8L * out.size() + out_bits;
	}

	/** 2^-n, exactly, as a decimal (it is 5^n / 10^n). */
	static BigDecimal power(int n)
	{
		return new BigDecimal(BigInteger.valueOf(5).pow(n), n);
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
				out.write(out_byte);
				out_byte = 0;
				out_bits = 0;
			}
		}
		pending = 0;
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
		in     = coded;
		in_bit = 14 * 8;
		low    = 0;
		high   = TOP;
		value  = 0;
		for(int i = 0; i < 32; i++)
			value = (value << 1) | readBit();

		for(int y = 0; y < height; y++)
			for(int x = 0; x < width; x++)
			{
				int k = y * width + x;
				for(int c = 0; c < channels; c++)
				{
					// ---- Predict, as the encoder did ---------------------------------
					int[] v = pixels[c];
					int prediction;
					if(x > 0)
						prediction = v[k - 1];
					else if(y > 0)
						prediction = v[k - width];
					else
						prediction = 1 << (bits - 1);

					// ---- The size: which share value is in ---------------------------
					int[] count  = size_count[c];
					long  target = decodeTarget(size_total[c]);
					int size = 0, from = 0;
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
		low  = low + range * from / total;
		// Double the interval as the encoder did, as long as it fits in a half,
		// reading the next code bit into value each time.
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
}
