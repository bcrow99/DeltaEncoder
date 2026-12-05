package test;
import java.awt.image.BufferedImage;
import java.io.File;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.stream.IntStream;
import javax.imageio.ImageIO;

/**
 * A folder of test images smoothed as DeltaWriter's Smooth option smooths
 * them: each PNG in a folder, its red, green and blue each through
 * DeltaMapper.bilateralSmooth or anisotropicSmooth at full size, written as
 * a PNG of the same name to another folder (any already there are left as
 * they are), for combination_folder.py in DeltaEncoder3 to compare with the
 * originals.
 *
 * <pre>
 * java -cp classes test.SmoothSet folder_in folder_out bilateral|anisotropic level [rgb|colour]
 * </pre>
 *
 * level: the filter's threshold (DeltaWriter's smooth level), 1 to 5.
 *
 * <p>colour (bilateral only) smooths only the colour, as cameras' colour
 * noise reduction does: B - G and R - G, the coder's own colour channels,
 * each through bilateralSmooth's filter (the same kernel and range weights,
 * its table widened to the differences' -255 to 255: bilateralWide), then
 * blue and red rebuilt from green, which is left as it was. (Smoothing Cb
 * and Cr instead, rounded to whole levels, hardly changed the noise: most
 * of it is under a level there.) rgb, the default, smooths red, green and
 * blue each, as DeltaWriter does.
 * (DeltaMapper is in the default package, so, as in Drive, it's reached by
 * reflection.)
 */
public class SmoothSet
{
	/** Not made: main only. */
	private SmoothSet() { }

	/**
	 * Smooths the folder's images.
	 *
	 * @param args folder_in, folder_out, the filter, its level and,
	 *             optionally, rgb or colour
	 * @throws Exception if an image can't be read or written
	 */
	public static void main(String[] args) throws Exception
	{
		if(args.length < 4 || args.length > 5 || !(args[2].equals("bilateral") || args[2].equals("anisotropic"))
		   || (args.length == 5 && !(args[4].equals("rgb") || args[4].equals("colour"))))
		{
			System.out.println("Usage: java test.SmoothSet folder_in folder_out bilateral|anisotropic level [rgb|colour]");
			return;
		}
		boolean colour = args.length == 5 && args[4].equals("colour");
		if(colour && !args[2].equals("bilateral")) { System.out.println("colour: bilateral only"); return; }
		File in = new File(args[0]), out = new File(args[1]);
		boolean bilateral = args[2].equals("bilateral");
		int level = Integer.parseInt(args[3]);
		Method smooth = Class.forName("DeltaMapper").getMethod(bilateral ? "bilateralSmooth" : "anisotropicSmooth", int[].class, int.class, int.class, int.class);
		out.mkdirs();
		File[] files = in.listFiles((d, n) -> n.toLowerCase().endsWith(".png"));
		if(files == null || files.length == 0) { System.out.println("No PNG files in " + in); return; }
		Arrays.sort(files);
		for(File f : files)
		{
			String stem = f.getName().replaceAll("\\.[^.]*$", "");
			File target = new File(out, stem + ".png");
			if(target.exists()) { System.out.println(target.getName() + " already there"); continue; }
			long start = System.nanoTime();
			BufferedImage image = ImageIO.read(f);
			int xdim = image.getWidth(), ydim = image.getHeight();
			int[] pixel = image.getRGB(0, 0, xdim, ydim, null, 0, xdim);
			image = null;

			// The channels as DeltaWriter splits them (red, green, blue).
			int[][] channel = new int[3][pixel.length];
			for(int k = 0; k < pixel.length; k++)
			{
				channel[0][k] = (pixel[k] >> 16) & 0xff; channel[1][k] = (pixel[k] >> 8) & 0xff; channel[2][k] = pixel[k] & 0xff;
			}
			if(colour)
				smoothColour(channel, xdim, ydim, level);
			else
				// Each smoothed in a thread of its own.
				IntStream.range(0, 3).parallel().forEach(i -> channel[i] = apply(smooth, channel[i], xdim, ydim, level));
			for(int k = 0; k < pixel.length; k++) pixel[k] = (channel[0][k] << 16) | (channel[1][k] << 8) | channel[2][k];

			BufferedImage smoothed = new BufferedImage(xdim, ydim, BufferedImage.TYPE_INT_RGB);
			smoothed.setRGB(0, 0, xdim, ydim, pixel, 0, xdim);
			ImageIO.write(smoothed, "png", target);
			System.out.println(String.format("%s: %d x %d, %s %d%s, %.1f s", target.getName(), xdim, ydim, args[2], level,
			                                 colour ? " (colour)" : "", (System.nanoTime() - start) / 1e9));
		}
	}

	/**
	 * The filter on one channel.
	 *
	 * @param smooth the filter (DeltaMapper's)
	 * @param src    the channel (0 to 255)
	 * @param xdim   the width
	 * @param ydim   the height
	 * @param level  the filter's level
	 * @return the smoothed channel
	 */
	private static int[] apply(Method smooth, int[] src, int xdim, int ydim, int level)
	{
		try { return (int[]) smooth.invoke(null, src, xdim, ydim, level); }
		catch(ReflectiveOperationException e) { throw new RuntimeException(e); }
	}

	/**
	 * Smooths only the colour (see the class's comment): B - G and R - G,
	 * each in a thread of its own, then blue and red rebuilt from green.
	 *
	 * @param rgb    red, green and blue (red and blue changed in place)
	 * @param xdim   the width
	 * @param ydim   the height
	 * @param level  the bilateral filter's level
	 */
	private static void smoothColour(int[][] rgb, int xdim, int ydim, int level)
	{
		int n = rgb[0].length;
		int[][] d = new int[2][n];
		for(int k = 0; k < n; k++) { d[0][k] = rgb[2][k] - rgb[1][k]; d[1][k] = rgb[0][k] - rgb[1][k]; }
		int[][] s = new int[2][];
		IntStream.range(0, 2).parallel().forEach(i -> s[i] = bilateralWide(d[i], xdim, ydim, level));
		for(int k = 0; k < n; k++) { rgb[2][k] = clamp(rgb[1][k] + s[0][k]); rgb[0][k] = clamp(rgb[1][k] + s[1][k]); }
	}

	/**
	 * DeltaMapper.bilateralSmooth's filter (a 5x5 kernel, spatial sigma 1.5,
	 * range sigma threshold<sup>2</sup>) for values from -255 to 255: its
	 * range table covers differences up to 510.
	 *
	 * @param src       the channel
	 * @param xdim      the width
	 * @param ydim      the height
	 * @param threshold the strength; 0 returns a copy
	 * @return the smoothed channel
	 */
	static int[] bilateralWide(int[] src, int xdim, int ydim, int threshold)
	{
		if(threshold == 0) return src.clone();
		double sigma_r = threshold * threshold, sigma_s = 1.5;
		int radius = 2, ksize = 2 * radius + 1;
		double[] rw = new double[511];
		double r2 = 2.0 * sigma_r * sigma_r;
		for(int d = 0; d < rw.length; d++) rw[d] = Math.exp(-(d * d) / r2);
		double[][] sw = new double[ksize][ksize];
		double s2 = 2.0 * sigma_s * sigma_s;
		for(int dy = -radius; dy <= radius; dy++)
			for(int dx = -radius; dx <= radius; dx++)
				sw[dy + radius][dx + radius] = Math.exp(-(dx * dx + dy * dy) / s2);

		int[] dst = new int[src.length];
		for(int row = 0; row < ydim; row++)
		{
			for(int col = 0; col < xdim; col++)
			{
				int center = src[row * xdim + col];
				double sum_w = 0.0, sum_v = 0.0;
				for(int dy = -radius; dy <= radius; dy++)
				{
					int ny = row + dy;
					if(ny < 0 || ny >= ydim) continue;
					for(int dx = -radius; dx <= radius; dx++)
					{
						int nx = col + dx;
						if(nx < 0 || nx >= xdim) continue;
						int v = src[ny * xdim + nx];
						double w = sw[dy + radius][dx + radius] * rw[Math.abs(v - center)];
						sum_w += w; sum_v += w * v;
					}
				}
				dst[row * xdim + col] = (int) Math.round(sum_v / sum_w);
			}
		}
		return dst;
	}

	/**
	 * A value kept to 0 to 255.
	 *
	 * @param v the value
	 * @return v, or the nearer end
	 */
	private static int clamp(int v)
	{
		return Math.max(0, Math.min(255, v));
	}
}
