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
 * LS_Writer with a Chroma Resolution, as JPEG has: LeastSquaresWriter3's
 * coding (least-squares prediction, tANS), its fit made as GenericWriter2's
 * RowFit makes it (Fit), with GenericWriter's quantizing
 * switches, and the colour coded at a lower resolution than the brightness,
 * for comparing with JPEGs: a PNG in, a .ls2 file out (read by LS_Reader2,
 * which rebuilds the image at its full size and says how close it is to the
 * original).
 *
 * <pre>
 *   java LS_Writer2 in.png out.ls2 [--pixel N] [--colour N] [--chroma N] [--chroma-colour N]
 *                   [--near N] [--chroma-near N] [--smooth B A [B A B A]] [--threads N]
 * </pre>
 *
 * The switches are GenericWriter's, done with the same code, so a setting
 * means the same in both, and they're done in its order:
 * <ol>
 * <li>Smoothing (--smooth, SmoothMapper.smooth; colour images): G, G - R and
 * G - B each through the bilateral filter at level B, then anisotropic
 * diffusion at level A (0, not used, to 10). Two numbers set all three
 * channels; six set G's, G - R's and G - B's in turn. Only the writer needs
 * it: the reader decodes the smoothed image.</li>
 * <li>Pixel Resolution (--pixel, 0 to 10, ResizeMapper.resize2): the image
 * made smaller, by up to half each way at 10 (DeltaMapper.getQuantizedSize);
 * the reader makes it full size again.</li>
 * <li>Colour Resolution (--colour, DeltaMapper.quantizeChannel): N low bits
 * dropped from each value, rounding to the nearest (0 to 7 for 8-bit
 * images); the reader shifts them back (DeltaMapper.shift).</li>
 * </ol>
 * One switch of its own, as JPEG does with colour:
 * <ul>
 * <li>Chroma Resolution (--chroma, 0 to 10; 8-bit colour images): after
 * the smoothing, red, green and blue become brightness and two colour
 * differences by YCoCg-R (Co = R - B, t = B + Co / 2, Cg = G - t, Y = t + Cg
 * / 2, the halves rounded down: whole numbers, and exactly undone), and Co and
 * Cg are made smaller than Y by the same scale as the Pixel Resolution (10:
 * half each way, as JPEG's 4:2:0). Y (with alpha, if there is one) is then
 * coded as one image, and Co and Cg, each plus 255 so they're 0 to 510 (9
 * bits), as another, smaller one. The eye sees much less detail in colour
 * than in brightness.</li>
 * <li>Chroma Colour Resolution (--chroma-colour, 0 to 8): the bits dropped
 * from Co and Cg (as the Colour Resolution drops them from Y; the same as
 * it if not given). The colour can take more: JPEG quantizes it more
 * coarsely too.</li>
 * </ul>
 * And one done inside the coding, as JPEG-LS's near-lossless mode:
 * <ul>
 * <li>Near (--near N): each prediction error rounded to the nearest
 * multiple of 2N + 1, and only that multiple coded; the coder then goes on
 * with the value as the reader will make it (the prediction plus the
 * rounded error, kept to 0 to the largest value), so its predictions are
 * made from the same values as the reader's, and every value comes back
 * within N of what was coded. Done on the first image (all the channels,
 * or Y and alpha).</li>
 * <li>Chroma Near (--chroma-near N): the same for Co and Cg, the second
 * image (in their own units, which run twice as far as Y's: 0 to 510).
 * With it, --chroma-colour is 0 unless given.</li>
 * </ul>
 * Then the image, as small and coarse as the switches made it, is coded as
 * LeastSquaresWriter3 codes it (see that for how tANS works), with three
 * changes. The prediction is Fit's: least squares from the rows above, the
 * window's sums kept per column, solved at every EVERY-th pixel, as
 * GenericWriter2's RowFit does it, here written out plainly; about 3.5
 * times as fast as the fit solved at every pixel. The context (context)
 * looks further: WW and NN too, and the earlier channels' errors at the
 * pixel. And the symbols (symbolOf) code the bit just below each error's
 * top one, which isn't even, rather than sending it as it is. With every
 * switch 0 the image is coded losslessly. The
 * header (the magic "LSS3", the full width and height, the channels, the
 * bits, the Pixel and Colour Resolutions, the six smoothing levels, the
 * Chroma and Chroma Colour Resolutions, Near, Chroma Near, and the length of
 * the first image's part) says what the reader needs and what was done; then
 * the first image (all the channels, or Y and alpha), then the second (Co
 * and Cg), if there is one.
 */
public class LS_Writer2
{
	/** Not used: everything here is static. */
	private LS_Writer2() {}

	// ---- The prediction and the contexts ------------------------------------------------
	static final int RADIUS   = 10;   // the fit's window: RADIUS rows above, RADIUS columns either side (as GenericWriter2's)
	static final int EVERY    = 4;    // the fit solved at every EVERY-th pixel along a row (Fit)
	static final int CONTEXTS = 16;   // for each channel

	// ---- The symbols and the coder ----------------------------------------------------
	static final int SIZES      = 18;                   // sizes of error: 0 .. 17
	static final int SYMBOLS    = 3 + 4 * (SIZES - 2);  // 0; size 1 + and -; each size from 2, by the bit below its top, + and -: 67
	static final int TABLE_LOG  = 12;              // the states: 2^TABLE_LOG of them
	static final int TABLE_SIZE = 1 << TABLE_LOG;

	// ---- The header ------------------------------------------------------------------
	static final int HEADER = 30;   // magic, width, height, channels, bits, 2 resolutions, 6 smoothing levels, 2 chroma, 2 near, a length

	// ---- The bands ----------------------------------------------------------------------
	static final int BAND_ROWS = 256;   // rows in a band (the last can have fewer)
	static int       threads;           // how many threads code the bands

	// ---- The file ---------------------------------------------------------------------
	static byte[] out;        // the coded file
	static int    out_size;   // how many of its bytes are written

	/**
	 * Reads the PNG, applies the switches, codes it (timed), writes the .ls2 file.
	 *
	 * @param args the PNG to read, the file to write, and the switches
	 * @throws Exception if a file can't be read or written, or a thread fails
	 */
	public static void main(String[] args) throws Exception
	{
		if(args.length < 2)
		{
			System.out.println("Usage: java LS_Writer2 in.png out.ls2 [--pixel N] [--colour N] [--chroma N] [--smooth B A [B A B A]] [--threads N]");
			System.out.println("       --pixel 0 to 10 (Pixel Resolution), --colour bits dropped (Colour Resolution),");
			System.out.println("       --chroma 0 to 10 (Chroma Resolution: Co and Cg made smaller than Y, 8-bit colour images),");
			System.out.println("       --chroma-colour bits dropped from Co and Cg (as --colour if not given),");
			System.out.println("       --near N: prediction errors rounded to multiples of 2N + 1 as they're coded (each value within N),");
			System.out.println("       --chroma-near N: the same for Co and Cg,");
			System.out.println("       --smooth bilateral and anisotropic levels 0 to 10, for all channels or G, G-R and G-B");
			return;
		}
		threads = Runtime.getRuntime().availableProcessors();
		int   pixel_quant = 0;
		int   pixel_shift = 0;
		int   chroma      = 0;
		int   chroma_shift = -1;   // -1: as pixel_shift
		int   near         = 0;
		int   chroma_near  = 0;
		int[] bilateral   = new int[3];   // G, G - R, G - B
		int[] anisotropic = new int[3];
		for(int i = 2; i < args.length; i++)
		{
			if(args[i].equals("--pixel"))
				pixel_quant = Integer.parseInt(args[++i]);
			else if(args[i].equals("--colour") || args[i].equals("--color"))
				pixel_shift = Integer.parseInt(args[++i]);
			else if(args[i].equals("--chroma"))
				chroma = Integer.parseInt(args[++i]);
			else if(args[i].equals("--chroma-colour") || args[i].equals("--chroma-color"))
				chroma_shift = Integer.parseInt(args[++i]);
			else if(args[i].equals("--near"))
				near = Integer.parseInt(args[++i]);
			else if(args[i].equals("--chroma-near"))
				chroma_near = Integer.parseInt(args[++i]);
			else if(args[i].equals("--threads"))
				threads = Integer.parseInt(args[++i]);
			else if(args[i].equals("--smooth"))
			{
				// The numbers after it: 2 (all channels) or 6 (G, G - R, G - B).
				List<Integer> levels = new ArrayList<>();
				while(i + 1 < args.length && args[i + 1].matches("[0-9]+"))
					levels.add(Integer.parseInt(args[++i]));
				if(levels.size() == 2)
					for(int c = 0; c < 3; c++)
					{
						bilateral[c]   = levels.get(0);
						anisotropic[c] = levels.get(1);
					}
				else if(levels.size() == 6)
					for(int c = 0; c < 3; c++)
					{
						bilateral[c]   = levels.get(2 * c);
						anisotropic[c] = levels.get(2 * c + 1);
					}
				else
				{
					System.out.println("--smooth takes 2 numbers (all channels) or 6 (G, G-R and G-B)");
					return;
				}
			}
			else
			{
				System.out.println("Unknown option " + args[i]);
				return;
			}
		}
		if(pixel_quant < 0 || pixel_quant > 10 || chroma < 0 || chroma > 10)
		{
			System.out.println("--pixel and --chroma go from 0 to 10");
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
		if(pixel_shift < 0 || pixel_shift >= bits)
		{
			System.out.println("--colour goes from 0 to " + (bits - 1) + " for " + bits + "-bit images");
			return;
		}
		if(chroma_shift < 0 && chroma_near > 0)
			chroma_shift = 0;
		if(chroma_shift < 0)
			chroma_shift = pixel_shift;
		if(chroma_shift > 8)
		{
			System.out.println("--chroma-colour goes from 0 to 8");
			return;
		}

		// ---- Time the work: once (it takes long enough that Java has compiled
		// the code early on) ----------------------------------------------------------
		long start = System.nanoTime();

		// ---- 1. Smoothing (colour images: red, green and blue; alpha as it is) --------
		boolean smoothing = false;
		for(int c = 0; c < 3; c++)
			if(bilateral[c] > 0 || anisotropic[c] > 0)
				smoothing = true;
		if(smoothing && channels >= 3)
		{
			int[][] rgb      = {pixels[0], pixels[1], pixels[2]};
			int[][] smoothed = SmoothMapper.smooth(rgb, width, height, bilateral, anisotropic, threads, bits);
			for(int c = 0; c < 3; c++)
				pixels[c] = smoothed[c];
		}
		else if(smoothing)
			System.out.println("(Smoothing is for colour images: not done)");
		long smoothed_at = System.nanoTime();

		// ---- Chroma Resolution: brightness and colour differences (YCoCg-R) -----------
		if(chroma > 0 && (channels < 3 || bits != 8))
		{
			System.out.println("(Chroma Resolution is for 8-bit colour images: not done)");
			chroma = 0;
		}
		int[][] first  = pixels;   // the first image's channels: all, or Y (and alpha)
		int[][] second = null;     // the second's: Co and Cg, plus 255
		if(chroma > 0)
		{
			int   n  = width * height;
			int[] y  = new int[n];
			int[] co = new int[n];
			int[] cg = new int[n];
			for(int k = 0; k < n; k++)
			{
				int r = pixels[0][k];
				int g = pixels[1][k];
				int b = pixels[2][k];
				int o = r - b;
				int t = b + (o >> 1);
				int e = g - t;
				y[k]  = t + (e >> 1);
				co[k] = o + 255;
				cg[k] = e + 255;
			}
			if(channels == 4)
				first = new int[][] {y, pixels[3]};
			else
				first = new int[][] {y};
			second = new int[][] {co, cg};
		}

		// ---- 2. Pixel Resolution, 3. Colour Resolution ------------------------------------
		int[]   size         = DeltaMapper.getQuantizedSize(width, height, pixel_quant);
		int     coded_width  = size[0];
		int     coded_height = size[1];
		int     max          = (1 << bits) - 1;
		int[][] coded        = new int[first.length][];
		for(int c = 0; c < first.length; c++)
		{
			int[] v = first[c];
			if(pixel_quant != 0)
				v = ResizeMapper.resize2(v, width, coded_width, coded_height);
			coded[c] = DeltaMapper.quantizeChannel(v, pixel_shift, max);
		}
		// The colour differences, smaller again by the Chroma Resolution.
		int     chroma_width  = 0;
		int     chroma_height = 0;
		int[][] coded_chroma  = null;
		if(second != null)
		{
			int[] chroma_size = DeltaMapper.getQuantizedSize(coded_width, coded_height, chroma);
			chroma_width      = chroma_size[0];
			chroma_height     = chroma_size[1];
			coded_chroma      = new int[2][];
			for(int c = 0; c < 2; c++)
			{
				int[] v = ResizeMapper.resize2(second[c], width, chroma_width, chroma_height);
				coded_chroma[c] = DeltaMapper.quantizeChannel(v, chroma_shift, 510);
			}
		}
		long quantized_at = System.nanoTime();

		// ---- 4. The coding: the first image, then the second if there is one ---------------
		byte[] first_part  = encode(coded, coded_width, coded_height, coded.length, bits - pixel_shift, near);
		byte[] second_part = new byte[0];
		if(coded_chroma != null)
			second_part = encode(coded_chroma, chroma_width, chroma_height, 2, 9 - chroma_shift, chroma_near);
		out      = new byte[HEADER + first_part.length + second_part.length];
		out_size = HEADER;
		System.arraycopy(first_part, 0, out, HEADER, first_part.length);
		System.arraycopy(second_part, 0, out, HEADER + first_part.length, second_part.length);
		out_size = out.length;
		writeHeader(width, height, channels, bits, pixel_quant, pixel_shift, bilateral, anisotropic, chroma, chroma_shift, near, chroma_near, first_part.length);
		double seconds = (System.nanoTime() - start) / 1e9;
		double samples = (double) width * height * channels;
		System.out.println(String.format("%.3f s (smoothing %.3f s, resolutions %.3f s, coding %.3f s; %d threads)",
		                                 seconds, (smoothed_at - start) / 1e9, (quantized_at - smoothed_at) / 1e9,
		                                 (System.nanoTime() - quantized_at) / 1e9, threads));
		System.out.println(String.format("pixel resolution %d (coded %d x %d), colour resolution %d, chroma resolution %d (%d x %d), "
		                                 + "chroma colour resolution %d, near %d, chroma near %d, smoothing G %d %d, G-R %d %d, G-B %d %d",
		                                 pixel_quant, coded_width, coded_height, pixel_shift, chroma, chroma_width, chroma_height, chroma_shift, near, chroma_near,
		                                 bilateral[0], anisotropic[0], bilateral[1], anisotropic[1], bilateral[2], anisotropic[2]));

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
	 * Codes an image (as the switches left it: width x height, bits a value):
	 * returns each band's stream's length, then the streams. The bands are
	 * coded at the same time, shared out among the threads. With near above
	 * 0, the errors are rounded to multiples of 2 near + 1, and the image's
	 * values are changed, as they're coded, to what the reader will make.
	 */
	static byte[] encode(int[][] pixels, int width, int height, int channels, int bits, int near) throws Exception
	{
		// ---- Code the bands ----------------------------------------------------------------
		int             bands   = (height + BAND_ROWS - 1) / BAND_ROWS;
		BandCoder[]     coders  = new BandCoder[bands];
		ExecutorService pool    = Executors.newFixedThreadPool(threads);
		List<Future<?>> results = new ArrayList<>();
		for(int b = 0; b < bands; b++)
		{
			int first_row = b * BAND_ROWS;
			int end_row   = Math.min(height, first_row + BAND_ROWS);
			coders[b] = new BandCoder(pixels, width, first_row, end_row, bits, near);
			results.add(pool.submit(coders[b]));
		}
		for(Future<?> result : results)
			result.get();   // waits for it (and passes on anything that went wrong)
		pool.shutdown();

		// ---- Put the file together -------------------------------------------------------
		int part_size = 4 * bands;
		for(BandCoder coder : coders)
			part_size += coder.out_size;
		out      = new byte[part_size];
		out_size = 0;
		for(BandCoder coder : coders)
			writeInt(coder.out_size);
		for(BandCoder coder : coders)
		{
			System.arraycopy(coder.out, 0, out, out_size, coder.out_size);
			out_size += coder.out_size;
		}
		return out;
	}

	/**
	 * The header, at the start of out: the magic "LSS3", the image's full width
	 * and height, its channels and bits, the Pixel and Colour Resolutions, and
	 * the smoothing levels (G's bilateral and anisotropic, then G - R's, then
	 * G - B's), the Chroma and Chroma Colour Resolutions, and the length of the
	 * first image's part.
	 */
	static void writeHeader(int width, int height, int channels, int bits, int pixel_quant, int pixel_shift,
	                        int[] bilateral, int[] anisotropic, int chroma, int chroma_shift, int near, int chroma_near,
	                        int first_length)
	{
		int end  = out_size;
		out_size = 0;
		writeInt(0x4C535333);   // "LSS3" ("LSS2": the fit solved at every pixel, its own row in the window)
		writeInt(width);
		writeInt(height);
		out[out_size++] = (byte) channels;
		out[out_size++] = (byte) bits;
		out[out_size++] = (byte) pixel_quant;
		out[out_size++] = (byte) pixel_shift;
		for(int c = 0; c < 3; c++)
		{
			out[out_size++] = (byte) bilateral[c];
			out[out_size++] = (byte) anisotropic[c];
		}
		out[out_size++] = (byte) chroma;
		out[out_size++] = (byte) chroma_shift;
		out[out_size++] = (byte) near;
		out[out_size++] = (byte) chroma_near;
		writeInt(first_length);
		out_size = end;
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
	 * The context of channel c's pixel at (x, y) in a band: from the sizes
	 * of the errors already made around it, 0 (small) to 15 (large): twice
	 * W's and N's, once NW's, NE's, WW's and NN's (those in the band), and
	 * once each earlier channel's at this pixel (a busy place in one channel
	 * is usually busy in the others); the sum's number of bits. errors is
	 * the band's errors for each channel, and y is counted from the band's
	 * first row.
	 */
	static int context(int[][] errors, int c, int x, int y, int width)
	{
		int[] e   = errors[c];
		int   k   = y * width + x;
		long  sum = 0;
		if(x > 0)
			sum += 2 * Math.abs(e[k - 1]);
		if(y > 0)
			sum += 2 * Math.abs(e[k - width]);
		if(x > 0 && y > 0)
			sum += Math.abs(e[k - width - 1]);
		if(y > 0 && x < width - 1)
			sum += Math.abs(e[k - width + 1]);
		if(x > 1)
			sum += Math.abs(e[k - 2]);
		if(y > 1)
			sum += Math.abs(e[k - 2 * width]);
		for(int j = 0; j < c; j++)
			sum += Math.abs(errors[j][k]);
		int context = 64 - Long.numberOfLeadingZeros(sum);   // its number of bits: 0 for 0
		return Math.min(context, CONTEXTS - 1);
	}

	/**
	 * An error's symbol, what tANS codes: 0 for 0; 1 and 2 for +1 and -1;
	 * then for each size s from 2 (2^(s-1) to 2^s - 1 in magnitude), four:
	 * by the bit just below the top one (0 or 1), each + then -. The bit below
	 * the top isn't even (small magnitudes are commoner), so it's worth
	 * coding; the bits below it (rawBits) are sent as they are.
	 *
	 * @param error the error
	 * @return its symbol, 0 to SYMBOLS - 1
	 */
	static int symbolOf(int error)
	{
		int magnitude = Math.abs(error);
		int size      = 32 - Integer.numberOfLeadingZeros(magnitude);   // 0 for 0
		if(size == 0)
			return 0;
		int symbol;
		if(size == 1)
			symbol = 1;
		else
			symbol = 3 + 4 * (size - 2) + 2 * ((magnitude >> (size - 2)) & 1);
		if(error < 0)
			symbol++;
		return symbol;
	}

	/**
	 * A symbol's size: 0 for 0, 1 for the size 1 symbols, then 2 and up.
	 *
	 * @param symbol the symbol
	 * @return its size
	 */
	static int sizeOf(int symbol)
	{
		if(symbol < 3)
			return (symbol + 1) / 2;
		return 2 + (symbol - 3) / 4;
	}

	/**
	 * How many of a symbol's magnitude's bits are sent as they are: those
	 * below the top one and the one below it.
	 *
	 * @param symbol the symbol
	 * @return the number of bits
	 */
	static int rawBits(int symbol)
	{
		return Math.max(0, sizeOf(symbol) - 2);
	}

	/**
	 * A symbol's magnitude less its raw bits: the top bit, and for size 2
	 * and up the bit below it.
	 *
	 * @param symbol the symbol
	 * @return the magnitude's coded part
	 */
	static int codedMagnitude(int symbol)
	{
		int size = sizeOf(symbol);
		if(size == 0)
			return 0;
		if(size == 1)
			return 1;
		int below = ((symbol - 3) / 2) & 1;
		return (2 | below) << (size - 2);
	}

	/**
	 * Whether a symbol's error is negative.
	 *
	 * @param symbol the symbol
	 * @return true for the - symbols
	 */
	static boolean negative(int symbol)
	{
		return symbol > 0 && (symbol - 1) % 2 == 1;
	}

	/** The median predictor of JPEG-LS (LOCO-I), from W, N and NW. */
	static int median(int w, int n, int nw)
	{
		if(nw >= Math.max(w, n))
			return Math.min(w, n);
		if(nw <= Math.min(w, n))
			return Math.max(w, n);
		return w + n - nw;
	}

	/**
	 * What predicts a channel's values in a band, pixel by pixel in order
	 * (the Fit; LS_Reader2 also has the one older files were coded with).
	 */
	interface Predictor
	{
		/**
		 * The prediction at (x, y), called for every pixel of the band in order.
		 *
		 * @param pixels the channels (the band's values so far as the reader has them)
		 * @param x      the column
		 * @param y      the row
		 * @param top    the band's first row
		 * @param width  the width
		 * @param max    the largest value
		 * @return the prediction, 0 to max
		 */
		int predict(int[][] pixels, int x, int y, int top, int width, int max);
	}

	/**
	 * The prediction for channel c at (x, y): least squares fitted to the
	 * pixels above, as GenericWriter's and GenericWriter2's RowFit fits them,
	 * written plainly. A band's rows are an image of their own, so the bands
	 * don't depend on each other.
	 * <p>
	 * The fit: each pixel of the window (the RADIUS rows above, RADIUS
	 * columns either side, those with all their own neighbours inside the
	 * band) gives an equation, its value = the weights times its features (N,
	 * W, NW, NE, WW, NN, a constant, and for each channel before c its value
	 * here and at W and N); the weights that make the squared misses least
	 * solve the normal equations, (F'F + a little) w = F'v, here by
	 * Cholesky's method (the equations are symmetric and positive). The
	 * prediction is the weights times this pixel's features, rounded and kept
	 * in 0..max. Near the band's edges, or if the fit fails, it's the median
	 * predictor of JPEG-LS.
	 * <p>
	 * Three things make it fast, as in RowFit:
	 * <ol>
	 * <li>The window is only the rows above, so a row's fits don't depend on
	 * the row itself (it costs a little compression: the pixels just to the
	 * left are the closest ones). That lets the sums be kept per column:</li>
	 * <li>For each column, the sums of its window pixels' products (F'F and
	 * F'v for that column alone). When a row starts, each column adds its
	 * pixel in the row just above and drops the one RADIUS + 1 rows up: two
	 * pixels a column, however big the window, so it can be as big as
	 * GenericWriter2's (RADIUS 10: 10 rows of 21 columns), which more than
	 * makes up what leaving out the pixel's own row costs.
	 * A window's sums are then its 2 RADIUS + 1 columns' sums added up, and
	 * from one solved pixel to the next they're moved along, the columns
	 * coming in added and those going out taken away.</li>
	 * <li>The equations are solved only at every EVERY-th pixel along a row
	 * (x = 2, 2 + EVERY, ...), and the pixels up to the next one use those
	 * weights.</li>
	 * </ol>
	 * The features are whole numbers, so the sums are kept as longs, and are
	 * exactly what adding them up afresh gives; the solving is done in the
	 * same order in the writer and the reader, so both get the same
	 * predictions. This means predict must be called for every pixel of a
	 * band in order, as the coding does.
	 */
	static class Fit implements Predictor
	{
		final int     c;          // the channel
		final int     features;   // 6 neighbours, a constant, 3 for each channel before
		final int     terms;      // the sums kept: F'F's upper half (j >= i), then F'v
		final int     width;      // the image's width
		final long[]  column;     // column x's sums at x * terms (rows y - RADIUS .. y - 1)
		final long[]  window;     // the solved pixel's window's sums
		int           window_x;   // the solved pixel the window is at (-1: none yet this row)
		int           rows;       // how many rows are in the columns' sums
		int           row = -1;   // the row the columns are at

		// Working space.
		final long[]     fl;       // a pixel's features, as whole numbers
		final double[][] a;        // the equations being solved
		final double[]   weight;   // the fitted weights
		boolean          solved;   // whether the last solve worked (weight is good)

		/**
		 * Channel c's fit, for an image this wide.
		 *
		 * @param c     the channel
		 * @param width the image's width
		 */
		Fit(int c, int width)
		{
			this.c     = c;
			this.width = width;
			features   = 7 + 3 * c;
			terms      = features * (features + 1) / 2 + features;
			column     = new long[width * terms];
			window     = new long[terms];
			fl         = new long[features];
			a          = new double[features][features + 1];
			weight     = new double[features];
		}

		/** The prediction at (x, y); see the class's description. */
		public int predict(int[][] pixels, int x, int y, int top, int width, int max)
		{
			int[] v = pixels[c];
			int   k = y * width + x;

			// ---- A new row: the columns brought to its window ----------------------------
			if(y != row)
				moveTo(pixels, y, top);

			// ---- Near the edges: the median predictor (as JPEG-LS), or simpler ----
			if(y < top + 2 || x < 2 || x > width - 3)
			{
				if(y == top && x == 0)
					return (max + 1) / 2;   // the band's very first: the middle value
				if(y == top)
					return v[k - 1];        // the band's first row: the pixel to the left
				if(x == 0)
					return v[k - width];    // the first column: the pixel above
				return median(v[k - 1], v[k - width], v[k - width - 1]);
			}
			int median = median(v[k - 1], v[k - width], v[k - width - 1]);

			// ---- At a solved pixel: the window moved here, and the equations solved ----
			if((x - 2) % EVERY == 0)
			{
				moveWindow(x);
				int columns = Math.min(x + RADIUS, width - 3) - Math.max(x - RADIUS, 2) + 1;
				solved      = rows * columns >= 2 * features && solve();
			}
			if(!solved)
				return median;

			// ---- The prediction: the weights times this pixel's features -----------------
			featuresOf(pixels, k, width);
			double prediction = 0;
			for(int i = 0; i < features; i++)
				prediction += weight[i] * fl[i];
			if(Double.isNaN(prediction))
				return median;
			long rounded = Math.round(prediction);
			return (int) Math.max(0, Math.min(max, rounded));
		}

		/**
		 * Brings the columns to row y's window: rows max(y - RADIUS, top + 2)
		 * to y - 1. Row y - 1 added, row y - 1 - RADIUS dropped; at the band's
		 * start, all emptied.
		 */
		void moveTo(int[][] pixels, int y, int top)
		{
			if(row < 0 || y == top || y != row + 1)
			{
				java.util.Arrays.fill(column, 0);
				rows = 0;
				for(int ty = Math.max(y - RADIUS, top + 2); ty < y; ty++)
					addRow(pixels, ty, 1);
			}
			else
			{
				if(y - 1 >= top + 2)
					addRow(pixels, y - 1, 1);
				if(y - 1 - RADIUS >= top + 2)
					addRow(pixels, y - 1 - RADIUS, -1);
			}
			row      = y;
			window_x = -1;
		}

		/** Adds row ty's pixels to their columns' sums (sign 1), or takes them away (sign -1). */
		void addRow(int[][] pixels, int ty, int sign)
		{
			for(int tx = 2; tx <= width - 3; tx++)
			{
				int t = ty * width + tx;
				featuresOf(pixels, t, width);
				long target = pixels[c][t];
				int  at     = tx * terms;
				for(int i = 0; i < features; i++)
				{
					long fi = sign * fl[i];
					for(int j = i; j < features; j++)
						column[at++] += fi * fl[j];
				}
				for(int i = 0; i < features; i++)
					column[at++] += sign * fl[i] * target;
			}
			rows += sign;
		}

		/**
		 * Moves the window to the solved pixel x: columns max(x - RADIUS, 2)
		 * to min(x + RADIUS, width - 3). The first in a row is added up
		 * afresh; the rest are moved along from the last.
		 */
		void moveWindow(int x)
		{
			int first = Math.max(x - RADIUS, 2), last = Math.min(x + RADIUS, width - 3);
			if(window_x < 0)
			{
				java.util.Arrays.fill(window, 0);
				for(int tx = first; tx <= last; tx++)
					addColumn(tx, 1);
			}
			else
			{
				int old_first = Math.max(window_x - RADIUS, 2), old_last = Math.min(window_x + RADIUS, width - 3);
				for(int tx = old_last + 1; tx <= last; tx++)
					addColumn(tx, 1);
				for(int tx = old_first; tx < first; tx++)
					addColumn(tx, -1);
			}
			window_x = x;
		}

		/** Adds column tx's sums to the window's (sign 1), or takes them away (sign -1). */
		void addColumn(int tx, int sign)
		{
			int at = tx * terms;
			for(int t = 0; t < terms; t++)
				window[t] += sign * column[at + t];
		}

		/**
		 * Solves the window's equations for the weights, by Cholesky's method;
		 * false if they aren't positive (the fit fails).
		 */
		boolean solve()
		{
			// ---- The equations: the sums, a little added to the diagonal -------------
			// (Only the lower half is needed: a[i][j] for j <= i, and the right side.)
			int at = 0;
			for(int i = 0; i < features; i++)
				for(int j = i; j < features; j++)
					a[j][i] = window[at++];
			for(int i = 0; i < features; i++)
			{
				a[i][features]  = window[at++];
				a[i][i]        += 1e-6 * a[i][i] + 1e-3;
			}

			// ---- Solve by Cholesky: the equations are symmetric and positive, so
			// they're L L' w = b, L lower triangular (made in place of a's lower half);
			// then L z = b forward (z in place of b), and L' w = z back ----------------
			for(int i = 0; i < features; i++)
			{
				for(int j = 0; j <= i; j++)
				{
					double sum = a[i][j];
					for(int m = 0; m < j; m++)
						sum -= a[i][m] * a[j][m];
					if(j < i)
						a[i][j] = sum / a[j][j];
					else if(sum > 1e-9)
						a[i][i] = Math.sqrt(sum);
					else
						return false;   // not positive: the fit fails
				}
				double sum = a[i][features];
				for(int m = 0; m < i; m++)
					sum -= a[i][m] * a[m][features];
				a[i][features] = sum / a[i][i];
			}
			for(int row = features - 1; row >= 0; row--)
			{
				double sum = a[row][features];
				for(int j = row + 1; j < features; j++)
					sum -= a[j][row] * weight[j];
				weight[row] = sum / a[row][row];
			}
			return true;
		}

		/**
		 * The features of pixel t, into fl: N, W, NW, NE, WW, NN, 1, then for
		 * each channel before c, its value at t and at W and N.
		 */
		void featuresOf(int[][] pixels, int t, int width)
		{
			int[] v = pixels[c];
			fl[0] = v[t - width];
			fl[1] = v[t - 1];
			fl[2] = v[t - width - 1];
			fl[3] = v[t - width + 1];
			fl[4] = v[t - 2];
			fl[5] = v[t - 2 * width];
			fl[6] = 1;
			for(int j = 0; j < c; j++)
			{
				fl[7 + 3 * j] = pixels[j][t];
				fl[8 + 3 * j] = pixels[j][t - 1];
				fl[9 + 3 * j] = pixels[j][t - width];
			}
		}
	}

	/**
	 * One band's coder: its tANS tables (one for each channel and context) and
	 * its stream of bytes. run() codes the band (so it can be given to a
	 * thread).
	 */
	static class BandCoder implements Runnable
	{
		// ---- The band --------------------------------------------------------------------
		final int[][] pixels;               // the image's channels
		final int     width;
		final int     first_row, end_row;   // the band's rows: first_row .. end_row - 1
		final int     bits;
		final int     near;                // 0, or the errors rounded to multiples of 2 near + 1

		// ---- The stream ------------------------------------------------------------------
		long   bit_buffer;   // bits not yet written: the low bit_count of them
		int    bit_count;
		byte[] out;          // the coded bytes
		int    out_size;     // how many of them are written

		BandCoder(int[][] pixels, int width, int first_row, int end_row, int bits, int near)
		{
			this.pixels    = pixels;
			this.width     = width;
			this.first_row = first_row;
			this.end_row   = end_row;
			this.bits      = bits;
			this.near      = near;
		}

		/** Codes the band into out (out_size bytes). */
		public void run()
		{
			int channels = pixels.length;
			int rows     = end_row - first_row;
			int samples  = width * rows;
			int max      = (1 << bits) - 1;

			// ---- The first time through: predict, and keep each error, its symbol
			// and its context; count the symbols for each channel and context ----------
			int[][]   errors   = new int[channels][samples];
			byte[][]  symbols  = new byte[channels][samples];
			byte[][]  contexts = new byte[channels][samples];
			int[][][] count    = new int[channels][CONTEXTS][SYMBOLS];

			// Each channel's fit (its sums and working space).
			Fit[] fits = new Fit[channels];
			for(int c = 0; c < channels; c++)
				fits[c] = new Fit(c, width);

			for(int y = first_row; y < end_row; y++)
				for(int x = 0; x < width; x++)
				{
					int k    = y * width + x;                 // in the image
					int here = (y - first_row) * width + x;   // in the band
					for(int c = 0; c < channels; c++)
					{
						int prediction  = fits[c].predict(pixels, x, y, first_row, width, max);
						int error       = pixels[c][k] - prediction;
						if(near > 0)
						{
							// Near: the error rounded to a multiple of 2 near + 1, and the value
							// as the reader will make it, which the coding goes on with.
							int step = 2 * near + 1;
							if(error >= 0)
								error = (error + near) / step;
							else
								error = -((near - error) / step);
							pixels[c][k] = Math.max(0, Math.min(max, prediction + error * step));
						}
						errors[c][here] = error;
						int context     = context(errors, c, x, y - first_row, width);
						int symbol      = symbolOf(error);
						symbols[c][here]  = (byte) symbol;
						contexts[c][here] = (byte) context;
						count[c][context][symbol]++;
					}
				}

			// ---- The tables: for each channel and context, its shares, and for
			// each symbol its states in order (symbol s's k-th state is
			// state_list[first_state[s] + k]) --------------------------------------------
			int[][][] share       = new int[channels][CONTEXTS][];
			int[][][] first_state = new int[channels][CONTEXTS][SYMBOLS];
			int[][][] state_list  = new int[channels][CONTEXTS][TABLE_SIZE];
			int[][][] top_bit     = new int[channels][CONTEXTS][SYMBOLS];   // the top bit of each share
			for(int c = 0; c < channels; c++)
				for(int t = 0; t < CONTEXTS; t++)
				{
					share[c][t] = makeShares(count[c][t]);
					int[] f = share[c][t];
					int   next = 0;
					for(int s = 0; s < SYMBOLS; s++)
					{
						first_state[c][t][s] = next;
						next                += f[s];
						if(f[s] > 0)
							top_bit[c][t][s] = 31 - Integer.numberOfLeadingZeros(f[s]);
					}
					int[] symbol_of = spread(f);
					int[] seen      = new int[SYMBOLS];   // each symbol's states listed so far
					for(int state = 0; state < TABLE_SIZE; state++)
					{
						int s = symbol_of[state];
						if(f[s] > 0)
						{
							state_list[c][t][first_state[c][t][s] + seen[s]] = state;
							seen[s]++;
						}
					}
				}

			// ---- Code the band backwards: keep the bits to send in a list, two
			// items for each value (its lower bits, then its state's bits), so
			// that read from the end the list gives them in the reader's order ---------
			int[]  chunk_value = new int[2 * samples * channels];
			byte[] chunk_bits  = new byte[2 * samples * channels];
			int    chunks      = 0;

			// Each table's state x, TABLE_SIZE .. 2 TABLE_SIZE - 1, starting at TABLE_SIZE.
			int[][] state = new int[channels][CONTEXTS];
			for(int c = 0; c < channels; c++)
				java.util.Arrays.fill(state[c], TABLE_SIZE);
			int[] lower_mask = new int[SYMBOLS];   // picks the bits a symbol leaves out of the magnitude (sent as they are)
			for(int i = 0; i < SYMBOLS; i++)
				lower_mask[i] = (1 << rawBits(i)) - 1;

			for(int here = samples - 1; here >= 0; here--)
				for(int c = channels - 1; c >= 0; c--)
				{
					int s = symbols[c][here];
					int t = contexts[c][here];

					// The lower bits, as they are.
					chunk_value[chunks] = Math.abs(errors[c][here]) & lower_mask[s];
					chunk_bits[chunks]  = (byte) Integer.bitCount(lower_mask[s]);
					chunks++;

					// The symbol: shift x right until it's in f .. 2f - 1 (nb bits, sent),
					// then go to s's (x - f)-th state.
					int x  = state[c][t];
					int f  = share[c][t][s];
					int nb = TABLE_LOG - top_bit[c][t][s];
					if((x >> nb) < f)
						nb--;
					chunk_value[chunks] = x & ((1 << nb) - 1);
					chunk_bits[chunks]  = (byte) nb;
					chunks++;
					state[c][t] = TABLE_SIZE + state_list[c][t][first_state[c][t][s] + (x >> nb) - f];
				}

			// ---- Write the stream: the shares, each used table's final state, then
			// the list from its end ---------------------------------------------------------
			out        = new byte[(int) Math.min(Integer.MAX_VALUE - 16, 64 + 8L * CONTEXTS * SYMBOLS * channels
			                                     + 4L * samples * channels)];
			out_size   = 0;
			bit_buffer = 0;
			bit_count  = 0;
			for(int c = 0; c < channels; c++)
				for(int t = 0; t < CONTEXTS; t++)
					for(int s = 0; s < SYMBOLS; s++)
					{
						// A share: how many bits it has (4 bits: 0 for 0), then those below its top one.
						int f = share[c][t][s];
						int n = 32 - Integer.numberOfLeadingZeros(f);
						put(n, 4);
						if(n > 1)
							put(f & ((1 << (n - 1)) - 1), n - 1);
					}
			for(int c = 0; c < channels; c++)
				for(int t = 0; t < CONTEXTS; t++)
					if(used(share[c][t]))
						put(state[c][t] - TABLE_SIZE, TABLE_LOG);
			for(int i = chunks - 1; i >= 0; i--)
				put(chunk_value[i], chunk_bits[i]);

			// ---- Finish: the last bits, the rest of their byte 0s -------------------------
			while(bit_count > 0)
			{
				if(bit_count >= 8)
				{
					bit_count -= 8;
					out[out_size++] = (byte) (bit_buffer >>> bit_count);
				}
				else
				{
					out[out_size++] = (byte) (bit_buffer << (8 - bit_count));
					bit_count = 0;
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

		/** Whether a table is used: whether any of its shares isn't 0. */
		static boolean used(int[] share)
		{
			for(int f : share)
				if(f > 0)
					return true;
			return false;
		}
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
