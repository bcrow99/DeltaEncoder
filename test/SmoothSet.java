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
 * java -cp classes test.SmoothSet folder_in folder_out bilateral|anisotropic level
 * </pre>
 *
 * level: the filter's threshold (DeltaWriter's smooth level), 1 to 5.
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
	 * @param args folder_in, folder_out, the filter and its level
	 * @throws Exception if an image can't be read or written
	 */
	public static void main(String[] args) throws Exception
	{
		if(args.length != 4 || !(args[2].equals("bilateral") || args[2].equals("anisotropic")))
		{
			System.out.println("Usage: java test.SmoothSet folder_in folder_out bilateral|anisotropic level");
			return;
		}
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

			// The channels as DeltaWriter splits them, each smoothed in a
			// thread of its own.
			int[][] channel = new int[3][pixel.length];
			for(int k = 0; k < pixel.length; k++)
			{
				channel[0][k] = (pixel[k] >> 16) & 0xff; channel[1][k] = (pixel[k] >> 8) & 0xff; channel[2][k] = pixel[k] & 0xff;
			}
			IntStream.range(0, 3).parallel().forEach(i ->
			{
				try { channel[i] = (int[]) smooth.invoke(null, channel[i], xdim, ydim, level); }
				catch(ReflectiveOperationException e) { throw new RuntimeException(e); }
			});
			for(int k = 0; k < pixel.length; k++) pixel[k] = (channel[0][k] << 16) | (channel[1][k] << 8) | channel[2][k];

			BufferedImage smoothed = new BufferedImage(xdim, ydim, BufferedImage.TYPE_INT_RGB);
			smoothed.setRGB(0, 0, xdim, ydim, pixel, 0, xdim);
			ImageIO.write(smoothed, "png", target);
			System.out.println(String.format("%s: %d x %d, %s %d, %.1f s", target.getName(), xdim, ydim, args[2], level, (System.nanoTime() - start) / 1e9));
		}
	}
}
