import java.awt.image.*;
import java.io.*;
import javax.swing.*;

// GenericReader2 version 1.2 (reads the Generic 2 format, versions 1 to 3)
//
// Reads GenericWriter2's files: the parts' bands are read, then each part's
// bands decoded at the same time (GenericWriter2.decodePart: the least-squares
// fit from the rows above and the context aware coding, each value rebuilt
// from its prediction and its error's multiple of 2 Near + 1). A deep image
// (and in versions 1 and 2, an 8-bit one without a Chroma Resolution) is one
// part, G, B-G and R-G, and the colours come from G (GenericWriter2.colours);
// an 8-bit image is Y, then Co and Cg (their fits use Y,
// made their size), each made full size and its bits shifted back, and
// YCoCg-R undone. The image is made full size again (ResizeMapper.resize2,
// centred) and its bits shifted back. See GenericWriter2.writeFile for the
// layout.
//
// A deep image's file (a 16-bit PNG with more than 8 bits a value) starts
// with DeepImage's prefix: the depth and the PNG's description. Its values
// are rebuilt at that precision and shown as DeepImage.displayPixels makes
// them. With an output file named, the decoded image is written there: a deep
// image as a 16-bit PNG with its description, an 8-bit one as an ordinary
// PNG.
/**
 * Reads GenericWriter2's files (see the comment above).
 */
public class GenericReader2
{
	/**
	 * The image's width and height.
	 */
	int xdim, ydim;
	/**
	 * The Color Resolution and the Pixel Resolution.
	 */
	int pixel_shift, pixel_quant;
	/**
	 * The Chroma Resolution and the Chroma Color Resolution.
	 */
	int chroma, chroma_shift;
	/**
	 * Near and Chroma Near.
	 */
	int near, chroma_near;
	/**
	 * The parts' fit radii (Y, or G, B-G and R-G; then Co and Cg).
	 */
	int[] radius = new int[2];
	/**
	 * Whether the image is coded as Y, then Co and Cg (YCoCg-R): in version 3
	 * every 8-bit image, in older ones only with a Chroma Resolution above
	 * 0; else as G, B-G and R-G.
	 */
	boolean ycocg;
	/**
	 * The file's version: 3, an 8-bit image always coded as Y, Co and Cg; 2
	 * and up, Pixel Error and Chroma Error are unsigned shorts,
	 * and B - G and R - G are coded less each band's smallest (an offset ahead
	 * of each); 1, bytes, and B - G and R - G coded plus the largest value.
	 */
	int version;
	/**
	 * The number of bands.
	 */
	int bands;
	/**
	 * Each band's length in bytes, the first part's, then the second's.
	 */
	int[] length;
	/**
	 * How long the last decodeFile took to read the file.
	 */
	long read_time;

	/**
	 * The decoded image.
	 */
	BufferedImage decoded_image = null;
	/**
	 * A deep image's description (from the file's prefix), or null.
	 */
	DeepImage deep;
	/**
	 * A deep image's values as last decoded: red, green, blue.
	 */
	int[][] deep_values;
	/**
	 * The window.
	 */
	ViewerSupport view;

	/**
	 * Reads and shows a file, and writes the decoded image if a PNG is named.
	 *
	 * @param args the file, and the PNG
	 */
	public static void main(String[] args)
	{
		ViewerSupport.applyHiDpiFontScaleIfNeeded();
		if(args.length < 1 || args.length > 2)
		{
			System.out.println("Usage: java GenericReader2 <filename> [<output png>]");
			System.exit(0);
		}
		String output = null;
		if(args.length > 1)
			output = args[1];
		new GenericReader2(args[0], output);
	}

	/**
	 * Reads a file's header, opens its window, then reads and decodes the
	 * file (twice, printing both times: the first includes compiling the
	 * code), and writes the decoded image to output if it's given.
	 *
	 * @param filename the file
	 * @param output   the PNG to write, or null
	 */
	public GenericReader2(String filename, String output)
	{
		try
		{
			try(DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(filename))))
			{
				readHeader(in, filename);
			}
			String bits = "";
			if(deep != null)
				bits = ", " + deep.depth + " bits";
			System.out.println("Image:        " + xdim + " x " + ydim + bits);
			if(ycocg)
			{
				String dropped = "";
				if(chroma_shift > 0)
					dropped = ", " + chroma_shift + " bits dropped";
				System.out.println("Chroma:       Resolution " + chroma + dropped + "; Luma Error " + near + ", Chroma Error " + chroma_near);
			}
			else
				System.out.println("Pixel Error:  " + near);
			if(bands > 1)
				System.out.println(SimpleWriter.describeBands(bands, DeltaMapper.getQuantizedSize(xdim, ydim, pixel_quant)[1]));
			System.out.println();

			ViewerSupport.runOnEdt(() ->
			{
				view = new ViewerSupport("Generic Reader 2  " + filename, xdim, ydim);
				view.frame.getJMenuBar().add(view.makeViewMenu());
				view.setStatus("decoding...");
				view.show();
			});

			// Read and decoded twice (ViewerSupport.printRunTimes: the first
			// decoding includes the JIT's warm-up). The image shows after the first.
			long start = System.nanoTime();
			long all   = start;
			decoded_image = decodeFile(filename);
			long first      = System.nanoTime() - start;
			long first_read = read_time;
			SwingUtilities.invokeLater(() ->
			{
				view.setImage(decoded_image);
				view.setStatus(null);
				view.fitAndShrink();
			});
			start = System.nanoTime();
			BufferedImage again = decodeFile(filename);
			long second = System.nanoTime() - start;
			long both   = System.nanoTime() - all;
			int[] p = decoded_image.getRGB(0, 0, xdim, ydim, null, 0, xdim);
			int[] q = again.getRGB(0, 0, xdim, ydim, null, 0, xdim);
			if(!java.util.Arrays.equals(p, q))
				System.out.println("WARNING: the second decoding differs from the first.");
			if(output != null && deep != null)
			{
				deep.writePng(output, deep_values[0], deep_values[1], deep_values[2], xdim, ydim);
				System.out.println("Wrote " + output + " (16-bit PNG, " + deep.depth + " bits a value)");
			}
			else if(output != null)
			{
				javax.imageio.ImageIO.write(decoded_image, "png", new File(output));
				System.out.println("Wrote " + output);
			}
			System.out.println("Image rebuilt (" + xdim + " x " + ydim + "); the file read in " + ViewerSupport.formatDuration(first_read) + ", then "
			                   + ViewerSupport.formatDuration(read_time) + ".");
			ViewerSupport.printRunTimes("GenericReader2", first, second, both);
		}
		catch(Exception e)
		{
			String message = "Can't decode " + filename + ": " + e;
			if(e instanceof IOException && e.getMessage() != null)
				message = e.getMessage();
			if(view != null)
				SwingUtilities.invokeLater(() -> view.setStatus("decode failed"));
			JFrame parent = null;
			if(view != null)
				parent = view.frame;
			ViewerSupport.showError(parent, message);
			ViewerSupport.exitIfNoWindows();
		}
	}

	/**
	 * Reads the header (GenericWriter2.writeFile): a deep image's prefix if
	 * there is one, the format and version, the image's size, the
	 * resolutions, Near and Chroma Near, the parts' radii, the number of
	 * bands and their lengths.
	 *
	 * @param in       the file
	 * @param filename its name, for messages
	 * @throws IOException if it can't be read or isn't a file GenericWriter2 writes
	 */
	private void readHeader(DataInputStream in, String filename) throws IOException
	{
		int id = in.readUnsignedByte();
		deep = null;
		if(id == DeepImage.PREFIX_ID)
		{
			deep = DeepImage.readPrefix(in, 0, 0, filename);
			id   = in.readUnsignedByte();
		}
		if(id != GenericWriter2.FORMAT_ID)
			throw new IOException(filename + " is not a file GenericWriter2 writes.");
		version = in.readUnsignedByte();
		if(version < 1 || version > GenericWriter2.FORMAT_VERSION)
			throw new IOException(filename + " is Generic 2 format version " + version + "; this reader reads versions 1 to "
			                      + GenericWriter2.FORMAT_VERSION + ".");
		xdim         = in.readUnsignedShort();
		ydim         = in.readUnsignedShort();
		pixel_shift  = in.readByte();
		pixel_quant  = in.readByte();
		chroma       = in.readByte();
		chroma_shift = in.readByte();
		if(version >= 2)
		{
			near        = in.readUnsignedShort();
			chroma_near = in.readUnsignedShort();
		}
		else
		{
			near        = in.readByte();
			chroma_near = in.readByte();
		}
		if(version >= 3)
			ycocg = deep == null;
		else
			ycocg = chroma > 0;
		int parts = 1;
		if(ycocg)
			parts = 2;
		for(int i = 0; i < parts; i++)
			radius[i] = in.readUnsignedByte();
		int h = DeltaMapper.getQuantizedSize(xdim, ydim, pixel_quant)[1];
		bands = in.readUnsignedByte();
		if(bands < 1 || h / bands < 2)
			throw new IOException(filename + ": " + bands + " bands of a " + h + "-row image.");
		length = new int[parts * bands];
		for(int b = 0; b < length.length; b++)
			length[b] = in.readInt();
	}

	/**
	 * Reads the header again, checking it's the one the constructor read.
	 *
	 * @param in   the file, at its start
	 * @param name its name, for messages
	 * @throws IOException if it can't be read or has changed
	 */
	private void checkHeader(DataInputStream in, String name) throws IOException
	{
		int   xd  = xdim;
		int   yd  = ydim;
		int   nb  = bands;
		int   ver = version;
		int[] len = length;
		readHeader(in, name);
		if(xdim != xd || ydim != yd || bands != nb || version != ver || !java.util.Arrays.equals(length, len))
			throw new IOException(name + " changed while it was read.");
	}

	/**
	 * Reads the file and decodes it.
	 *
	 * @param filename the file
	 * @return the image
	 * @throws IOException if it can't be read
	 */
	private BufferedImage decodeFile(String filename) throws IOException
	{
		try(InputStream in = new FileInputStream(filename))
		{
			return decode(in, filename);
		}
	}

	/**
	 * Reads a file GenericWriter2 wrote and decodes it: the bands read, each
	 * part's bands decoded at the same time (GenericWriter2.decodePart), the
	 * colours rebuilt, made full size and their bits shifted back. Leaves the
	 * time the reading took in read_time.
	 *
	 * @param raw  the stream (from the start of the file)
	 * @param name its name, for messages
	 * @return the image
	 * @throws IOException if it can't be read, or isn't the file the header was read from
	 */
	private BufferedImage decode(InputStream raw, String name) throws IOException
	{
		long            start = System.nanoTime();
		DataInputStream in    = new DataInputStream(new BufferedInputStream(raw, 1 << 16));
		checkHeader(in, name);
		byte[][] band = new byte[length.length][];
		for(int b = 0; b < band.length; b++)
		{
			band[b] = new byte[length[b]];
			in.readFully(band[b]);
		}
		read_time = System.nanoTime() - start;

		int[]    size  = DeltaMapper.getQuantizedSize(xdim, ydim, pixel_quant);
		int      w     = size[0];
		int      h     = size[1];
		byte[][] first = java.util.Arrays.copyOfRange(band, 0, bands);
		if(ycocg)
		{
			// Y first: Co and Cg's fits use it, made their size.
			byte[][] second        = java.util.Arrays.copyOfRange(band, bands, 2 * bands);
			int[]    chroma_size   = DeltaMapper.getQuantizedSize(w, h, chroma);
			int      chroma_width  = chroma_size[0];
			int      chroma_height = chroma_size[1];
			int[][]  luma    = GenericWriter2.decodePart(first, 1, null, new int[] {255 >> pixel_shift}, w, h, near, radius[0], false, 0);
			int[]    y_small = ResizeMapper.resize2(luma[0], w, chroma_width, chroma_height);
			int[][]  colour  = GenericWriter2.decodePart(second, 2, y_small, new int[] {510 >> chroma_shift, 510 >> chroma_shift},
			                                             chroma_width, chroma_height, chroma_near, radius[1], false, 0);
			int[]   y   = full(luma[0], w, pixel_shift);
			int[]   co  = full(colour[0], chroma_width, chroma_shift);
			int[]   cg  = full(colour[1], chroma_width, chroma_shift);
			int[][] rgb = GenericWriter2.fromYCoCg(y, co, cg);
			return ViewerSupport.makeImage(rgb[0], rgb[1], rgb[2], xdim, ydim, 0);
		}

		// G, B-G and R-G, then the colours from G, full size, the bits back.
		int depth = 8;
		if(deep != null)
			depth = deep.depth;
		int     max    = ((1 << depth) - 1) >> pixel_shift;
		int shift = 0;
		if(deep != null)
			shift = deep.contextShift(pixel_shift);
		int[][] coded  = GenericWriter2.decodePart(first, 3, null, new int[] {max, 2 * max, 2 * max}, w, h, near, radius[0], version >= 2, shift);
		int[][] colour = GenericWriter2.colours(coded, max);
		ViewerSupport.parallel(3, c -> colour[c] = full(colour[c], w, pixel_shift));
		if(deep != null)
		{
			deep_values = colour;
			return ViewerSupport.makeImage(deep.displayPixels(colour[0], colour[1], colour[2]), xdim, ydim);
		}
		return ViewerSupport.makeImage(colour[0], colour[1], colour[2], xdim, ydim, 0);
	}

	/**
	 * A channel made full size again (ResizeMapper.resize2), then its bits
	 * shifted back.
	 *
	 * @param v          the channel
	 * @param from_width its width
	 * @param shift      the bits dropped
	 * @return the channel, full size
	 */
	private int[] full(int[] v, int from_width, int shift)
	{
		if(from_width != xdim)
			v = ResizeMapper.resize2(v, from_width, xdim, ydim);
		if(shift != 0)
			v = DeltaMapper.shift(v, shift);
		return v;
	}
}
