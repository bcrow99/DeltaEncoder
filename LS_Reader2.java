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
 * Reads LS_Writer2's files (LS_Writer's, with a Chroma Resolution): a .ls2
 * file in, a PNG out, at the image's full size; and given the original PNG,
 * how close it is, as JpegWriter measures its JPEGs, so the two can be
 * compared.
 *
 * <pre>
 *   java LS_Reader2 in.ls2 out.png [original.png] [threads]
 * </pre>
 *
 * It decodes the image as LS_Writer2 coded it (see LeastSquaresReader3; the
 * prediction is LS_Writer2.Fit, or for an older "LSS2" file, EveryPixelFit),
 * then undoes the switches as GenericReader does: the Pixel Resolution by
 * making it full size again (ResizeMapper.resize2), then the Colour
 * Resolution by shifting the values back up (DeltaMapper.shift); with a
 * Chroma Resolution, Co and Cg are made full size and shifted back (by their
 * own Chroma Colour Resolution), and red, green and blue come back from Y,
 * Co and Cg by YCoCg-R undone (kept to 0 to 255). With a Near (or a Chroma
 * Near, for Co and Cg), each decoded error counts 2 Near + 1 (the value: the
 * prediction plus that, kept to 0 to the largest value), as the writer made
 * it. The smoothing can't be undone; the header only says what it was.
 * <p>
 * Given the original, it prints, and adds to ls_results.csv in the folder of
 * the PNG written (the same columns as JpegWriter's jpeg_results.csv): the
 * compression rate (the .ls2 file's size / the raw samples'), PSNR, the
 * largest error in any sample, and SSIM (of the brightness).
 */
public class LS_Reader2
{
	/** Not used: everything here is static. */
	private LS_Reader2() {}

	// ---- The prediction, the contexts, the symbols and the codes (as LS_Writer2's;
	// RADIUS and OLD_SYMBOLS are "LSS2" files', the rest are both's)
	static final int RADIUS      = 5;
	static final int CONTEXTS    = 16;
	static final int SIZES       = 18;
	static final int OLD_SYMBOLS = 2 * SIZES - 1;   // "LSS2": 0, then each size + and -
	static final int TABLE_LOG   = 12;
	static final int TABLE_SIZE = 1 << TABLE_LOG;

	// ---- The file -----------------------------------------------------------------------
	static byte[] in;   // the coded file

	// ---- The bands (as LS_Writer2's) -------------------------------------------
	static final int BAND_ROWS = 256;
	static int       threads;   // how many threads decode the bands

	// ---- The header ------------------------------------------------------------------
	static final int HEADER = 30;

	// ---- The full image, and the switches, as the header says --------------------------
	static int   image_width, image_height, image_bits, pixel_quant, pixel_shift, chroma, chroma_shift, near, chroma_near;
	/** The file is an "LSS2" one, coded with the older fit (EveryPixelFit); else "LSS3" (LS_Writer2.Fit). */
	static boolean every_pixel_fit;
	static int[] bilateral   = new int[3];
	static int[] anisotropic = new int[3];

	// ---- What was coded: the image as the switches left it, and Co and Cg's size ----
	static int coded_width, coded_height, chroma_width, chroma_height;

	// ---- The part being decoded (the band decoders use these) ----------------------------
	static int width, height, channels, bits;
	static int part_step;   // what an error counts: 2 near + 1 (1 without Near)

	/**
	 * Reads the .lst file, times the decoding, writes the PNG, and checks it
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
			System.out.println("Usage: java LS_Reader2 in.lst out.png [original.png] [threads]");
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

		// ---- Time the decoding and the rebuilding: once ---------------------------------
		long    start   = System.nanoTime();
		int[][] coded_pixels = decode(coded);
		long    decoded_at   = System.nanoTime();

		// Undo the switches as GenericReader does: full size again, then the bits back.
		int[][] pixels = new int[channels][];
		int     first  = coded_pixels.length;   // the first image's channels
		if(chroma > 0)
			first = coded_pixels.length - 2;
		for(int c = 0; c < coded_pixels.length; c++)
		{
			int[] v          = coded_pixels[c];
			int   from_width = coded_width;
			int   shift      = pixel_shift;
			if(c >= first)
			{
				from_width = chroma_width;   // Co and Cg, smaller again, with their own bits
				shift      = chroma_shift;
			}
			if(from_width != image_width)
				v = ResizeMapper.resize2(v, from_width, image_width, image_height);
			if(shift != 0)
				v = DeltaMapper.shift(v, shift);
			coded_pixels[c] = v;
		}
		if(chroma == 0)
			pixels = coded_pixels;
		else
		{
			// Red, green and blue from Y, Co and Cg: YCoCg-R undone, kept to 0 to 255.
			int   n  = image_width * image_height;
			int[] y  = coded_pixels[0];
			int[] co = coded_pixels[first];
			int[] cg = coded_pixels[first + 1];
			int[] r  = new int[n];
			int[] g  = new int[n];
			int[] b  = new int[n];
			for(int k = 0; k < n; k++)
			{
				int o = co[k] - 255;
				int e = cg[k] - 255;
				int t = y[k] - (e >> 1);
				int green = e + t;
				int blue  = t - (o >> 1);
				int red   = blue + o;
				r[k] = Math.max(0, Math.min(255, red));
				g[k] = Math.max(0, Math.min(255, green));
				b[k] = Math.max(0, Math.min(255, blue));
			}
			pixels[0] = r;
			pixels[1] = g;
			pixels[2] = b;
			if(channels == 4)
				pixels[3] = coded_pixels[1];   // alpha
		}
		double seconds = (System.nanoTime() - start) / 1e9;
		System.out.println(String.format("%.3f s (decoding %.3f s, rebuilding %.3f s; %d threads)",
		                                 seconds, (decoded_at - start) / 1e9, (System.nanoTime() - decoded_at) / 1e9, threads));
		String settings = String.format("pixel %d, colour %d, chroma %d, chroma colour %d, near %d, chroma near %d, "
		                                + "smoothing G %d %d, G-R %d %d, G-B %d %d",
		                                pixel_quant, pixel_shift, chroma, chroma_shift, near, chroma_near, bilateral[0], anisotropic[0],
		                                bilateral[1], anisotropic[1], bilateral[2], anisotropic[2]);
		System.out.println(settings + " (coded " + coded_width + " x " + coded_height + ")");

		// ---- Write the PNG, at full size --------------------------------------------------
		int w = image_width;
		int h = image_height;
		int b = image_bits;
		BufferedImage image;
		if(b == 8 && channels == 1)
			image = new BufferedImage(w, h, BufferedImage.TYPE_BYTE_GRAY);
		else if(b == 8 && channels == 3)
			image = new BufferedImage(w, h, BufferedImage.TYPE_3BYTE_BGR);
		else if(b == 8 && channels == 4)
			image = new BufferedImage(w, h, BufferedImage.TYPE_4BYTE_ABGR);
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
			if(b == 8)
				sample_type = DataBuffer.TYPE_BYTE;
			else
				sample_type = DataBuffer.TYPE_USHORT;
			ComponentColorModel model = new ComponentColorModel(space, alpha, false, transparency, sample_type);
			image                     = new BufferedImage(model, model.createCompatibleWritableRaster(w, h), false, null);
		}
		WritableRaster raster = image.getRaster();
		for(int c = 0; c < channels; c++)
			raster.setSamples(0, 0, w, h, c, pixels[c]);
		ImageIO.write(image, "png", new File(args[1]));
		double raw_bytes = (double) w * h * channels * b / 8;   // the full image's samples, uncompressed
		double rate      = coded.length / raw_bytes;
		System.out.println(String.format("%s: %d x %d, %d channel(s), %d bits; %,d bytes, compression rate %.4f "
		                                 + "(the coded size / the raw samples' size); wrote %s",
		                                 args[0], w, h, channels, b, coded.length, rate, args[1]));

		// ---- How close it is to the original, if given --------------------------------------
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
			if(o.getWidth() != w || o.getHeight() != h || o.getNumBands() != channels)
			{
				System.out.println(original_name + ": a different size or number of channels");
				return;
			}
			// PSNR and the largest error, over every sample.
			int[][] samples_o = new int[channels][w * h];
			long    squares   = 0;
			int     max_error = 0;
			for(int c = 0; c < channels; c++)
			{
				o.getSamples(0, 0, w, h, c, samples_o[c]);
				for(int k = 0; k < w * h; k++)
				{
					int d      = pixels[c][k] - samples_o[c][k];
					squares   += (long) d * d;
					max_error  = Math.max(max_error, Math.abs(d));
				}
			}
			double peak = (1 << b) - 1;
			double psnr = Double.POSITIVE_INFINITY;
			if(squares > 0)
				psnr = 10 * Math.log10(peak * peak * channels * w * h / squares);
			// SSIM of the brightness, as JpegWriter measures it.
			double ssim = JpegWriter.ssim(brightness(samples_o, w * h), brightness(pixels, w * h), w, h, peak);
			System.out.println(String.format("Against %s: PSNR %.2f dB, max error %d, SSIM %.4f", original_name, psnr, max_error, ssim));

			// Added to ls_results.csv, beside the PNG written, with JpegWriter's columns.
			File    folder   = new File(args[1]).getAbsoluteFile().getParentFile();
			File    csv_file = new File(folder, "ls_results.csv");
			boolean is_new   = !csv_file.exists();
			try(java.io.PrintWriter csv = new java.io.PrintWriter(new java.io.OutputStreamWriter(new java.io.FileOutputStream(csv_file, true), "UTF-8")))
			{
				if(is_new)
					csv.println(JpegWriter.CSV_COLUMNS);
				double png_rate = new File(original_name).length() / raw_bytes;
				csv.println(String.format(java.util.Locale.ROOT, "%s,%d,%d,%.6f,ls2,\"%s\",%d,%.6f,%.4f,%d,%.6f",
				                          new File(original_name).getName(), w, h, png_rate, settings, coded.length, rate, psnr, max_error, ssim));
			}
		}
	}

	/**
	 * Each pixel's brightness, as SSIM is measured: Y of BT.601 (0.299 R +
	 * 0.587 G + 0.114 B) for colour, the value itself for grey (alpha left out).
	 */
	static float[] brightness(int[][] channels_values, int n)
	{
		float[] y = new float[n];
		if(channels_values.length >= 3)
			for(int k = 0; k < n; k++)
				y[k] = (float) (0.299 * channels_values[0][k] + 0.587 * channels_values[1][k] + 0.114 * channels_values[2][k]);
		else
			for(int k = 0; k < n; k++)
				y[k] = channels_values[0][k];
		return y;
	}

	/**
	 * Decodes a .ls2 file's bytes: reads the header, then decodes the first
	 * image (all the channels, or Y and alpha) and, with a Chroma Resolution,
	 * the second (Co and Cg, plus 255). Returns the channels as coded, the
	 * second image's after the first's (and sets what the header says).
	 */
	static int[][] decode(byte[] coded) throws Exception
	{
		in = coded;
		int magic = readInt(0);
		if(magic != 0x4C535333 && magic != 0x4C535332)
			throw new IOException("not an LS_Writer2 file");
		every_pixel_fit = magic == 0x4C535332;   // "LSS2": the older fit
		image_width  = readInt(4);
		image_height = readInt(8);
		int image_channels = coded[12];
		image_bits   = coded[13];
		pixel_quant  = coded[14];
		pixel_shift  = coded[15];
		for(int c = 0; c < 3; c++)
		{
			bilateral[c]   = coded[16 + 2 * c];
			anisotropic[c] = coded[17 + 2 * c];
		}
		chroma           = coded[22];
		chroma_shift     = coded[23];
		near             = coded[24];
		chroma_near      = coded[25];
		int first_length = readInt(26);

		// The first image: as the switches left it.
		int[] size = DeltaMapper.getQuantizedSize(image_width, image_height, pixel_quant);
		coded_width  = size[0];
		coded_height = size[1];
		int first_channels = image_channels;
		if(chroma > 0)
			first_channels = image_channels - 2;   // Y, and alpha if there is one
		int[][] first = decodePart(HEADER, coded_width, coded_height, first_channels, image_bits - pixel_shift, near);
		if(chroma == 0)
		{
			channels = image_channels;
			return first;
		}

		// The second: Co and Cg, smaller again.
		int[] chroma_size = DeltaMapper.getQuantizedSize(coded_width, coded_height, chroma);
		chroma_width  = chroma_size[0];
		chroma_height = chroma_size[1];
		int[][] second = decodePart(HEADER + first_length, chroma_width, chroma_height, 2, 9 - chroma_shift, chroma_near);
		channels = image_channels;
		int[][] all = new int[first.length + 2][];
		for(int c = 0; c < first.length; c++)
			all[c] = first[c];
		all[first.length]     = second[0];
		all[first.length + 1] = second[1];
		return all;
	}

	/**
	 * Decodes one image's part, starting at a place in the file: its bands
	 * decoded at the same time, shared out among the threads. (The band
	 * decoders use width, bits and channels: set here for the part.)
	 */
	static int[][] decodePart(int start, int part_width, int part_height, int part_channels, int part_bits,
	                          int part_near) throws Exception
	{
		width     = part_width;
		height    = part_height;
		channels  = part_channels;
		bits      = part_bits;
		part_step = 2 * part_near + 1;
		int[][] pixels = new int[channels][width * height];

		// ---- Decode the bands: their streams start after their lengths -------------------
		int             bands   = (height + BAND_ROWS - 1) / BAND_ROWS;
		ExecutorService pool    = Executors.newFixedThreadPool(threads);
		List<Future<?>> results = new ArrayList<>();
		int             at      = start + 4 * bands;
		for(int b = 0; b < bands; b++)
		{
			int first_row = b * BAND_ROWS;
			int end_row   = Math.min(height, first_row + BAND_ROWS);
			int length    = readInt(start + 4 * b);
			results.add(pool.submit(new BandDecoder(pixels, first_row, end_row, in, at, at + length)));
			at += length;
		}
		for(Future<?> result : results)
			result.get();   // waits for it (and passes on anything that went wrong)
		pool.shutdown();
		return pixels;
	}

	/** Deals out the states among the symbols, exactly as LS_Writer2 does. */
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
	 * The context "LSS2" files were coded with (LS_Writer2.context, now):
	 * the pixel at (x, y) in a band, from the sizes of the
	 * errors already made at W, N, NW and NE (those in the band), 0 (small)
	 * to 15 (large). errors is the band's errors for this channel, and y is
	 * counted from the band's first row.
	 */
	static int context(int[] errors, int x, int y, int width)
	{
		int k   = y * width + x;
		int sum = 0;
		if(x > 0)
			sum += 2 * Math.abs(errors[k - 1]);
		if(y > 0)
			sum += 2 * Math.abs(errors[k - width]);
		if(x > 0 && y > 0)
			sum += Math.abs(errors[k - width - 1]);
		if(y > 0 && x < width - 1)
			sum += Math.abs(errors[k - width + 1]);
		int context = 32 - Integer.numberOfLeadingZeros(sum);   // its number of bits: 0 for 0
		return Math.min(context, CONTEXTS - 1);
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
	 * The fit "LSS2" files were coded with (LS_Writer2's now is LS_Writer2.Fit,
	 * for "LSS3" files): one channel's least-squares prediction, in one band:
	 * the prediction of channel c from what's already known, the pixels before
	 * it in its band (which starts at row top), and the channels before c at
	 * this pixel, solved afresh at every pixel. As LeastSquaresCoder's, but a
	 * band's rows are treated as an image of their own, so the bands don't
	 * depend on each other.
	 * <p>
	 * The fit: each pixel of the window (the RADIUS rows above, RADIUS
	 * columns either side, and the RADIUS pixels to its left, those with all
	 * their own neighbours inside the band) gives an equation, its value =
	 * the weights times its features (N, W, NW, NE, WW, NN, a constant, and
	 * for each channel before c its value here and at W and N); the weights
	 * that make the squared misses least solve the normal equations,
	 * (F'F + a little) w = F'v, here by Cholesky's method (the equations are
	 * symmetric and positive). The prediction
	 * is the weights times this pixel's features, rounded and kept in 0..max.
	 * Near the band's edges, or if the fit fails, it's the median predictor
	 * of JPEG-LS.
	 * <p>
	 * The sums F'F and F'v aren't added up afresh for each pixel: from one
	 * pixel to the next along a row, the window gains a column on the right
	 * and loses one on the left (in the rows above), and in the pixel's own
	 * row gains the pixel just before it and loses the one RADIUS + 1 before
	 * it. So the sums are made at the row's first fitted pixel (x = 2), then
	 * each step adds the pixels coming in and takes away those going out:
	 * 12 pixels in place of 60. The features are whole numbers, so the sums
	 * are kept as longs, and are exactly what adding them up afresh gives.
	 * This means predict must be called for every pixel of a row in order,
	 * as the coding does.
	 */
	static class EveryPixelFit implements LS_Writer2.Predictor
	{
		final int     c;          // the channel
		final int     features;   // 6 neighbours, a constant, 3 for each channel before
		final long[][] sums;      // F'F (the upper half: j >= i), with F'v as column features
		int           samples;    // how many pixels are in the sums

		// Working space.
		final long[]     fl;       // a pixel's features, as whole numbers
		final double[][] a;        // the equations being solved
		final double[]   weight;   // the fitted weights

		EveryPixelFit(int c)
		{
			this.c   = c;
			features = 7 + 3 * c;
			sums     = new long[features][features + 1];
			fl       = new long[features];
			a        = new double[features][features + 1];
			weight   = new double[features];
		}

		/** The prediction at (x, y); see the class's description. */
		public int predict(int[][] pixels, int x, int y, int top, int width, int max)
		{
			int[] v = pixels[c];
			int   k = y * width + x;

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

			// ---- The sums over the window: made afresh at x = 2, else moved along ----
			int first_ty = Math.max(y - RADIUS, top + 2);   // the window's rows above: first_ty .. y - 1
			if(x == 2)
			{
				for(int i = 0; i < features; i++)
					java.util.Arrays.fill(sums[i], 0);
				samples = 0;
				int last_tx = Math.min(x + RADIUS, width - 3);
				for(int ty = first_ty; ty < y; ty++)
					for(int tx = 2; tx <= last_tx; tx++)
						add(pixels, ty * width + tx, width, 1);
				// (In this pixel's own row there's nothing yet: the window starts at x = 2.)
			}
			else
			{
				int in_tx  = x + RADIUS;       // the column coming in, in the rows above
				int out_tx = x - RADIUS - 1;   // the column going out, in every row
				for(int ty = first_ty; ty < y; ty++)
				{
					if(in_tx <= width - 3)
						add(pixels, ty * width + in_tx, width, 1);
					if(out_tx >= 2)
						add(pixels, ty * width + out_tx, width, -1);
				}
				add(pixels, y * width + x - 1, width, 1);   // the pixel just before, in this row
				if(out_tx >= 2)
					add(pixels, y * width + out_tx, width, -1);
			}
			if(samples < 2 * features)
				return median;

			// ---- The equations: the sums, a little added to the diagonal -------------
			// (Only the lower half is needed: a[i][j] for j <= i, and the right side.)
			for(int i = 0; i < features; i++)
			{
				for(int j = 0; j <= i; j++)
					a[i][j] = sums[j][i];
				a[i][features]  = sums[i][features];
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
						return median;   // not positive: the fit fails
				}
				double sum = a[i][features];
				for(int m = 0; m < i; m++)
					sum -= a[i][m] * a[m][features];
				a[i][features] = sum / a[i][i];
			}

			// Back-substitution, and the prediction as it goes: weight i times this
			// pixel's feature i.
			featuresOf(pixels, k, width);
			double prediction = 0;
			for(int row = features - 1; row >= 0; row--)
			{
				double sum = a[row][features];
				for(int j = row + 1; j < features; j++)
					sum -= a[j][row] * weight[j];
				weight[row]  = sum / a[row][row];
				prediction  += weight[row] * fl[row];
			}
			if(Double.isNaN(prediction))
				return median;
			long rounded = Math.round(prediction);
			return (int) Math.max(0, Math.min(max, rounded));
		}

		/**
		 * Adds training pixel t's equation to the sums (sign 1), or takes it
		 * away (sign -1).
		 */
		void add(int[][] pixels, int t, int width, int sign)
		{
			featuresOf(pixels, t, width);
			long target = pixels[c][t];
			for(int i = 0; i < features; i++)
			{
				long   fi  = sign * fl[i];
				long[] row = sums[i];
				for(int j = i; j < features; j++)
					row[j] += fi * fl[j];
				row[features] += fi * target;
			}
			samples += sign;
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
	 * One band's decoder: its tANS tables (one for each channel and
	 * context) and its stream. run() decodes the band into pixels (so it can
	 * be given to a thread).
	 */
	static class BandDecoder implements Runnable
	{
		// ---- The band and its stream --------------------------------------------------
		final int[][] pixels;               // the image's channels, filled in here
		final int     first_row, end_row;   // the band's rows: first_row .. end_row - 1
		final byte[]  in;                   // the coded file
		final int     in_end;               // where the stream ends

		// ---- The bits being read --------------------------------------------------------
		long bit_buffer;   // bits read but not yet used: the low bit_count of them
		int  bit_count;
		int  in_at;        // the next byte to read

		BandDecoder(int[][] pixels, int first_row, int end_row, byte[] in, int in_start, int in_end)
		{
			this.pixels    = pixels;
			this.first_row = first_row;
			this.end_row   = end_row;
			this.in        = in;
			this.in_at     = in_start;
			this.in_end    = in_end;
		}

		/** Decodes the band: the same steps as the encoder's, in the same order. */
		public void run()
		{
			int rows = end_row - first_row;
			int max  = (1 << bits) - 1;
			bit_buffer = 0;
			bit_count  = 0;

			// ---- The shares, and a table for each channel and context ----------------
			// Each entry: symbol + nb << 8 + base << 16, so the next state is base
			// + the nb bits read.
			int symbols = LS_Writer2.SYMBOLS;   // this file's
			if(every_pixel_fit)
				symbols = OLD_SYMBOLS;
			int[][][] share = new int[channels][CONTEXTS][symbols];
			for(int c = 0; c < channels; c++)
				for(int t = 0; t < CONTEXTS; t++)
					for(int s = 0; s < symbols; s++)
					{
						int n = read(4);   // how many bits the share has: 0 for 0
						if(n > 0)
							share[c][t][s] = (1 << (n - 1)) | read(n - 1);
					}
			int[][][] table = new int[channels][CONTEXTS][];
			int[][]   state = new int[channels][CONTEXTS];   // each table's state, 0 .. TABLE_SIZE - 1
			for(int c = 0; c < channels; c++)
				for(int t = 0; t < CONTEXTS; t++)
				{
					int[] f = share[c][t];
					int   total = 0;
					for(int s = 0; s < symbols; s++)
						total += f[s];
					if(total == 0)
						continue;   // the table isn't used
					int[] symbol_of = spread(f);
					int[] seen      = new int[symbols];
					table[c][t]     = new int[TABLE_SIZE];
					for(int x = 0; x < TABLE_SIZE; x++)
					{
						// State x is its symbol's k-th: the previous state was (f + k) << nb, plus nb bits.
						int s    = symbol_of[x];
						int next = f[s] + seen[s];
						int nb   = TABLE_LOG - (31 - Integer.numberOfLeadingZeros(next));
						int base = (next << nb) - TABLE_SIZE;
						table[c][t][x] = s | nb << 8 | base << 16;
						seen[s]++;
					}
				}
			for(int c = 0; c < channels; c++)
				for(int t = 0; t < CONTEXTS; t++)
					if(table[c][t] != null)
						state[c][t] = read(TABLE_LOG);

			// For each symbol: its magnitude's top bit, the mask for its lower bits
			// (none for 0 and the size 1 symbols), and its sign: 0 for +, -1 for -.
			int[] top        = new int[symbols];
			int[] lower_mask = new int[symbols];
			int[] sign       = new int[symbols];
			for(int i = 1; i < symbols; i++)
			{
				if(every_pixel_fit)
				{
					// "LSS2": 2 size - 1 for +, 2 size for -, the bits below the top as they are
					int size      = (i + 1) / 2;
					top[i]        = 1 << (size - 1);
					lower_mask[i] = top[i] - 1;
					if(i % 2 == 0)
						sign[i] = -1;
				}
				else
				{
					top[i]        = LS_Writer2.codedMagnitude(i);
					lower_mask[i] = (1 << LS_Writer2.rawBits(i)) - 1;
					if(LS_Writer2.negative(i))
						sign[i] = -1;
				}
			}

			int[][]    errors   = new int[channels][width * rows];
			// Each channel's fit (its sums and working space).
			LS_Writer2.Predictor[] fits = new LS_Writer2.Predictor[channels];
			for(int c = 0; c < channels; c++)
			{
				if(every_pixel_fit)
					fits[c] = new EveryPixelFit(c);
				else
					fits[c] = new LS_Writer2.Fit(c, width);
			}

			for(int y = first_row; y < end_row; y++)
				for(int x = 0; x < width; x++)
				{
					int k    = y * width + x;                 // in the image
					int here = (y - first_row) * width + x;   // in the band
					for(int c = 0; c < channels; c++)
					{
						// ---- Predict, as the encoder did, and the context ----------------
						int prediction = fits[c].predict(pixels, x, y, first_row, width, max);
						int context;
						if(every_pixel_fit)
							context = context(errors[c], x, y - first_row, width);
						else
							context = LS_Writer2.context(errors, c, x, y - first_row, width);

						// ---- The symbol: its state's entry; then the next state, from nb bits
						int entry  = table[c][context][state[c][context]];
						int symbol = entry & 0xff;
						fill();
						int nb     = (entry >>> 8) & 0xff;
						bit_count -= nb;
						state[c][context] = (entry >>> 16) + ((int) (bit_buffer >>> bit_count) & ((1 << nb) - 1));

						// ---- The bits below the top one, as they are ----------------------
						int lower = Integer.bitCount(lower_mask[symbol]);
						bit_count -= lower;
						int magnitude = top[symbol] | ((int) (bit_buffer >>> bit_count) & lower_mask[symbol]);
						int error     = (magnitude ^ sign[symbol]) - sign[symbol];   // - for the - symbols
						errors[c][here] = error;
						pixels[c][k]    = Math.max(0, Math.min(max, prediction + error * part_step));   // (as it is, without Near)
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

	/** Four bytes at a place, high first (as DataOutputStream writes an int). */
	static int readInt(int at)
	{
		return (in[at] & 0xff) << 24 | (in[at + 1] & 0xff) << 16 | (in[at + 2] & 0xff) << 8 | (in[at + 3] & 0xff);
	}
}
