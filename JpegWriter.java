import java.awt.image.BufferedImage;
import java.awt.image.Raster;
import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageTypeSpecifier;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.metadata.IIOMetadata;
import javax.imageio.plugins.jpeg.JPEGImageWriteParam;
import javax.imageio.stream.ImageOutputStream;

import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * Makes JPEGs from 8-bit PNGs at a range of qualities, and says how small
 * and how close to the PNG each one is: what quantized delta coding has to
 * beat.
 *
 * <pre>
 *   java JpegWriter in out_folder [quality ...] [--444]
 * </pre>
 *
 * in is an 8-bit RGB PNG, or a folder of them (such as Demosaicer's
 * name_srgb8.png files); out_folder gets name_q25.jpg and so on, one for
 * each quality (0 to 100, as the Independent JPEG Group's scale; 10, 25, 50
 * and 75 if none are given), and jpeg_results.csv, all the numbers printed
 * (added to, if it's there from an earlier run).
 * <p>
 * The JPEGs are Java's own (ImageIO's), with optimized Huffman tables, as
 * Photoshop's "Baseline Optimized". By default the colour is kept at half
 * the resolution both ways (4:2:0), as in most JPEGs; --444 keeps it at full
 * resolution, which shows how much of JPEG's size comes from halving it.
 * <p>
 * For each JPEG, read back as a viewer would, against the PNG:
 * <ul>
 * <li>rate: the JPEG's size / the raw samples' size (width x height x 3
 * bytes), as the compression rate of the other coders here;</li>
 * <li>PSNR: 10 log10(255^2 / the mean squared error), in dB, over all the
 * samples;</li>
 * <li>max error: the largest difference in any sample (JPEG gives no bound;
 * quantized delta coding can);</li>
 * <li>SSIM: the structural similarity of the brightness (Y of BT.601), with
 * Wang and others' usual 11 x 11 Gaussian window (sigma 1.5): 1 for the
 * same picture.</li>
 * </ul>
 */
public class JpegWriter
{
	/** Not used: everything here is static. */
	private JpegWriter() {}

	static final int[] DEFAULT_QUALITIES = {10, 25, 50, 75};

	/** The results' columns (LS_Reader's ls_results.csv has the same). */
	static final String CSV_COLUMNS = "image,width,height,png_rate,method,settings,bytes,rate,psnr_db,max_error,ssim";

	/**
	 * Makes the JPEGs and prints how each compares.
	 *
	 * @param args the PNG or folder, the folder for the JPEGs, the qualities, and --444 if wanted
	 * @throws IOException if a file can't be read or written
	 */
	public static void main(String[] args) throws IOException
	{
		if(args.length < 2)
		{
			System.out.println("Usage: java JpegWriter in out_folder [quality ...] [--444]");
			System.out.println("       in: an 8-bit PNG or a folder of them; qualities 0 to 100 (10 25 50 75 if none)");
			return;
		}
		File          in             = new File(args[0]);
		File          out_folder     = new File(args[1]);
		boolean       full_colour    = false;   // --444: the colour at full resolution
		List<Integer> qualities      = new ArrayList<>();
		for(int i = 2; i < args.length; i++)
		{
			if(args[i].equals("--444"))
				full_colour = true;
			else
				qualities.add(Integer.parseInt(args[i]));
		}
		if(qualities.isEmpty())
			for(int q : DEFAULT_QUALITIES)
				qualities.add(q);

		// ---- The PNGs ----------------------------------------------------------------------
		List<File> pngs = new ArrayList<>();
		if(in.isDirectory())
		{
			File[] all = in.listFiles();
			if(all != null)
				for(File f : all)
					if(f.isFile() && f.getName().toLowerCase(Locale.ROOT).endsWith(".png"))
						pngs.add(f);
			pngs.sort((a, b) -> a.getName().compareToIgnoreCase(b.getName()));
		}
		else
			pngs.add(in);
		if(pngs.isEmpty())
		{
			System.out.println("No PNGs in " + in);
			return;
		}
		if(!out_folder.isDirectory() && !out_folder.mkdirs())
		{
			System.out.println("Can't make the folder " + out_folder);
			return;
		}

		// ---- Each PNG at each quality ------------------------------------------------------------
		String subsampling = "4:2:0";
		if(full_colour)
			subsampling = "4:4:4";
		File    csv_file = new File(out_folder, "jpeg_results.csv");
		boolean is_new   = !csv_file.exists();
		try(PrintWriter csv = new PrintWriter(new java.io.OutputStreamWriter(new java.io.FileOutputStream(csv_file, true), "UTF-8")))
		{
			if(is_new)
				csv.println(CSV_COLUMNS);
			for(File png : pngs)
			{
				BufferedImage image = ImageIO.read(png);
				if(image == null)
				{
					System.out.println(png + ": not an image ImageIO can read");
					continue;
				}
				Raster raster = image.getRaster();
				if(raster.getSampleModel().getSampleSize(0) != 8 || raster.getNumBands() < 3)
				{
					System.out.println(png + ": not 8-bit RGB (Demosaicer's --srgb8 writes that)");
					continue;
				}
				int    width     = image.getWidth();
				int    height    = image.getHeight();
				byte[] original  = rgbSamples(image);
				double raw_bytes = 3.0 * width * height;
				double png_rate  = png.length() / raw_bytes;
				float[] original_y = brightness(original, width, height);
				System.out.println(String.format(Locale.ROOT, "%s: %d x %d, PNG rate %.4f", png.getName(), width, height, png_rate));

				String base = png.getName().replaceFirst("(?i)\\.png$", "");
				for(int quality : qualities)
				{
					String name = base + "_q" + quality;
					if(full_colour)
						name += "_444";
					File jpeg = new File(out_folder, name + ".jpg");
					writeJpeg(image, jpeg, quality, full_colour);

					// How close it is, read back as a viewer would.
					BufferedImage back      = ImageIO.read(jpeg);
					byte[]        decoded   = rgbSamples(back);
					back                    = null;   // (it's big)
					long          squares   = 0;
					int           max_error = 0;
					for(int i = 0; i < original.length; i++)
					{
						int d      = (decoded[i] & 0xff) - (original[i] & 0xff);
						squares   += (long) d * d;
						max_error  = Math.max(max_error, Math.abs(d));
					}
					double psnr = Double.POSITIVE_INFINITY;
					if(squares > 0)
						psnr = 10 * Math.log10(255.0 * 255.0 * original.length / squares);
					double ssim = ssim(original_y, brightness(decoded, width, height), width, height, 255);
					double rate = jpeg.length() / raw_bytes;

					System.out.println(String.format(Locale.ROOT, "   quality %3d (%s): %,11d bytes, rate %.4f, PSNR %6.2f dB, max error %3d, SSIM %.4f",
					                                 quality, subsampling, jpeg.length(), rate, psnr, max_error, ssim));
					csv.println(String.format(Locale.ROOT, "%s,%d,%d,%.6f,jpeg,\"quality %d, %s\",%d,%.6f,%.4f,%d,%.6f",
					                          png.getName(), width, height, png_rate, quality, subsampling, jpeg.length(), rate, psnr, max_error, ssim));
				}
			}
		}
		System.out.println("The numbers are also in " + csv_file);
	}

	/**
	 * Writes an image as a JPEG with Java's own writer: the quality (0 to 100),
	 * optimized Huffman tables, and the colour at half resolution both ways
	 * (4:2:0), or at full resolution (4:4:4) if full_colour.
	 */
	static void writeJpeg(BufferedImage image, File file, int quality, boolean full_colour) throws IOException
	{
		// As plain 8-bit RGB (no alpha), so the writer makes an ordinary YCbCr JPEG.
		BufferedImage rgb = image;
		if(image.getType() != BufferedImage.TYPE_3BYTE_BGR)
		{
			rgb = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_3BYTE_BGR);
			rgb.getGraphics().drawImage(image, 0, 0, null);
		}
		Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
		ImageWriter           writer  = writers.next();
		JPEGImageWriteParam   param   = new JPEGImageWriteParam(Locale.ROOT);
		param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
		param.setCompressionQuality(quality / 100f);
		param.setOptimizeHuffmanTables(true);

		IIOMetadata metadata = writer.getDefaultImageMetadata(new ImageTypeSpecifier(rgb), param);
		if(full_colour)
		{
			// Every component sampled 1 x 1: the colour at full resolution.
			String format = "javax_imageio_jpeg_image_1.0";
			Node   tree   = metadata.getAsTree(format);
			setSampling(tree);
			metadata.setFromTree(format, tree);
		}
		file.delete();
		try(ImageOutputStream out = ImageIO.createImageOutputStream(file))
		{
			writer.setOutput(out);
			writer.write(null, new IIOImage(rgb, null, metadata), param);
		}
		writer.dispose();
	}

	/** Sets every componentSpec in the JPEG metadata tree to 1 x 1 sampling (4:4:4). */
	static void setSampling(Node node)
	{
		if(node.getNodeName().equals("componentSpec"))
		{
			org.w3c.dom.Element spec = (org.w3c.dom.Element) node;
			spec.setAttribute("HsamplingFactor", "1");
			spec.setAttribute("VsamplingFactor", "1");
		}
		NodeList children = node.getChildNodes();
		for(int i = 0; i < children.getLength(); i++)
			setSampling(children.item(i));
	}

	/** An image's samples, red, green and blue for each pixel in turn, 0 to 255 (any alpha left out). */
	static byte[] rgbSamples(BufferedImage image)
	{
		int    width   = image.getWidth();
		int    height  = image.getHeight();
		byte[] samples = new byte[3 * width * height];
		int[]  row     = new int[width];
		for(int y = 0; y < height; y++)
		{
			image.getRGB(0, y, width, 1, row, 0, width);
			for(int x = 0; x < width; x++)
			{
				int k = 3 * (y * width + x);
				samples[k]     = (byte) (row[x] >> 16);
				samples[k + 1] = (byte) (row[x] >> 8);
				samples[k + 2] = (byte) row[x];
			}
		}
		return samples;
	}

	/** The brightness of each pixel, Y of BT.601 (0.299 R + 0.587 G + 0.114 B), as SSIM is usually measured. */
	static float[] brightness(byte[] samples, int width, int height)
	{
		float[] y = new float[width * height];
		for(int i = 0; i < y.length; i++)
			y[i] = (float) (0.299 * (samples[3 * i] & 0xff) + 0.587 * (samples[3 * i + 1] & 0xff) + 0.114 * (samples[3 * i + 2] & 0xff));
		return y;
	}

	/**
	 * SSIM (Wang, Bovik, Sheikh and Simoncelli, 2004) between two brightness
	 * images: for each pixel, from the means, variances and covariance of the
	 * two over an 11 x 11 Gaussian window (sigma 1.5), with their constants
	 * (0.01 x peak)^2 and (0.03 x peak)^2, peak the largest value (255 for
	 * 8 bits); averaged over the pixels whose window
	 * is inside the image. Worked out in strips of rows (each with the 5 rows
	 * either side its window needs), so it takes little memory, and the
	 * strips at the same time.
	 */
	static double ssim(float[] a, float[] b, int width, int height, double peak)
	{
		double[] weight = new double[11];
		double   total  = 0;
		for(int i = 0; i < 11; i++)
		{
			weight[i]  = Math.exp(-(i - 5) * (i - 5) / (2 * 1.5 * 1.5));
			total     += weight[i];
		}
		for(int i = 0; i < 11; i++)
			weight[i] /= total;

		final int STRIP  = 64;
		int       strips = (height - 10 + STRIP - 1) / STRIP;
		double[]  sums   = new double[strips];   // each strip's sum (added up in order at the end)
		java.util.stream.IntStream.range(0, strips).parallel().forEach(s ->
		{
			int first = 5 + s * STRIP;                             // the strip's rows: first .. end - 1
			int end   = Math.min(first + STRIP, height - 5);
			int rows  = end - first + 10;                          // with the 5 rows either side
			// Across: a, b, a b, a a, b b, each blurred along its row.
			double[][] across = new double[5][rows * width];
			for(int r = 0; r < rows; r++)
			{
				int row = (first - 5 + r) * width;
				for(int x = 5; x < width - 5; x++)
				{
					double sa = 0, sb = 0, sab = 0, saa = 0, sbb = 0;
					for(int i = 0; i < 11; i++)
					{
						double w  = weight[i];
						double va = a[row + x - 5 + i];
						double vb = b[row + x - 5 + i];
						sa  += w * va;
						sb  += w * vb;
						sab += w * va * vb;
						saa += w * va * va;
						sbb += w * vb * vb;
					}
					int k = r * width + x;
					across[0][k] = sa;
					across[1][k] = sb;
					across[2][k] = sab;
					across[3][k] = saa;
					across[4][k] = sbb;
				}
			}
			// Down, and SSIM at each pixel.
			double c1  = (0.01 * peak) * (0.01 * peak);
			double c2  = (0.03 * peak) * (0.03 * peak);
			double sum = 0;
			for(int y = first; y < end; y++)
				for(int x = 5; x < width - 5; x++)
				{
					double ma = 0, mb = 0, mab = 0, maa = 0, mbb = 0;
					for(int i = 0; i < 11; i++)
					{
						int k = (y - first + i) * width + x;   // rows y - 5 .. y + 5 of the strip
						ma  += weight[i] * across[0][k];
						mb  += weight[i] * across[1][k];
						mab += weight[i] * across[2][k];
						maa += weight[i] * across[3][k];
						mbb += weight[i] * across[4][k];
					}
					double variance_a = maa - ma * ma;
					double variance_b = mbb - mb * mb;
					double covariance = mab - ma * mb;
					sum += (2 * ma * mb + c1) * (2 * covariance + c2) / ((ma * ma + mb * mb + c1) * (variance_a + variance_b + c2));
				}
			sums[s] = sum;
		});
		double sum = 0;
		for(double v : sums)
			sum += v;
		return sum / ((double) (height - 10) * (width - 10));
	}
}
