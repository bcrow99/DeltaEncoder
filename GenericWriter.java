import java.awt.*;
import java.awt.event.*;
import java.awt.image.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import javax.swing.*;

// GenericWriter version 1.4 (writes Simple 2 formats 2 and 3, Context tables
// format 2, Huffman formats 3 and 4, and Neighbour Huffman format 3)
//
// NativeEncoder's NativeWriter in Java alone: the same program and the same
// files, with nothing in C. SimpleWriter2 and HuffmanWriter in one, with a
// choice of deltas: the same image, the same Apply and the same deltas, with
// the coding chosen by the Entropy menu.
//
// One channel set, green, blue-green and red-green (SET_ID; the set
// SimpleWriter's analysis picks most often, and within about 1% of its
// choice on the test images). Nothing is coded until Save. Pixel Resolution
// resizes with ResizeMapper.resize2 (centred). The Bands menu splits the
// image into up to MAX_BANDS bands of rows that a reader can decode at the
// same time, for a small cost per band boundary.
//
// Quantization > Smoothing smooths the image before it's quantized
// (SmoothMapper: G, G-R and G-B, each with its own Bilateral and Anisotropic
// levels, 0, not used, to 10, the bilateral filter first): edge-preserving
// noise reduction, which costs a little detail and saves bits. The files
// are the same format (a reader decodes the smoothed image); the smoothing
// is the same, to the bit, as NativeWriter's and DeltaEncoder3's
// generic_writer.py's.
//
// Deep images: a 16-bit PNG whose values have more than 8 bits (such as
// ArwDemosaic's camera colours, 14 bits) is coded at its own precision
// (DeepImage): Color Resolution then drops up to depth - 1 bits, Smoothing
// works in a square-root domain where the noise is even (SmoothMapper's
// deep images; for now, Java only), and the preview shows the values as
// DeepImage.displayPixels makes them (camera colours with their white
// balance, colour matrix and sRGB curve). The file starts with DeepImage's
// prefix (DeepImage.PREFIX_ID, the depth and the PNG's description: profile,
// gamma, text entries), then is the usual format; 8-bit images' files are
// unchanged.
//
// The Delta menu chooses the deltas:
//   LS:  every interior pixel predicted by the least-squares fit from the rows
//        above (DeltaMapper.RowFit, the wide clamp: the window is the RADIUS
//        rows above, with none of the pixel's own row, so a reader solves a
//        whole row's fits at the same time before decoding it), solved at
//        every EVERY-th pixel along a row; a channel's fit uses the channel
//        before it. The default.
//   Avg: the classic average filter (DeltaMapper.getAverageDeltasFromValues:
//        each pixel from (left + above) / 2), no fit.
//
// The Entropy menu chooses the coding:
//   Context aware: the deltas context-aware coded with the second opinions
//        (DeltaMapper.packMixedDeltas; a channel's contexts use the deltas
//        of the channels before it). Simple 2 format: 2 with LS, the same
//        files as SimpleWriter2; 3 with Avg (the delta type after the Pixel
//        Resolution). The default.
//   Context tables: fixed tables chosen by each delta's context (its
//        neighbours' activity and its second opinion, the channel's own):
//        each channel's deltas counted by context, the counts written as
//        tables, the deltas rANS coded with them (ContextTables.code); a
//        channel's coding uses no other channel. Context tables format
//        ('T') 2, always with the delta type (1, the context aware coding's
//        contexts: read, not written). A little bigger than context aware,
//        several times faster to decode.
//   Huffman: each channel's deltas as HuffmanWriter codes them
//        (HuffmanWriter.huffmanCode: unary strings by frequency rank, then a
//        canonical Huffman code over the strings' bytes); no contexts, so a
//        channel's coding uses no other channel. Huffman format: 3 with LS,
//        the same files as HuffmanWriter; 4 with Avg (1 and 2 had the code
//        lengths Deflated: read, not written). Bigger files (on the test
//        photos 9-29% with LS), faster to decode.
//   Huffman tables (neighbour Huffman): each channel's deltas Huffman coded with tables chosen
//        from the neighbours, a run mode and pairs in the quiet parts
//        (NeighbourMapper.neighbourCode). Neighbour Huffman format ('N') 3
//        (2 and 1, without its second opinions, are read),
//        the same files as HuffmanWriter2.
//        No contexts across channels, as with Huffman; the format always
//        has the delta type, after the Pixel Resolution.
//
// Files are read by GenericReader (formats 2 and 1 by SimpleReader2 and
// HuffmanReader too), and by NativeEncoder's NativeReader: GenericWriter's
// files are NativeWriter's, byte for byte.
/**
 * The generic writer: LS or average deltas, context aware or Huffman coded
 * (see the comment above).
 */
public class GenericWriter
{
	/**
	 * A context aware coded file starts with SIMPLE_ID ('F' = Simple 2
	 * format) and its version: SIMPLE_VERSION for the LS deltas,
	 * SIMPLE_VERSION_DELTA_TYPE for the others. Bump them in the writer and
	 * reader together whenever the file layout or a coder's output changes.
	 */
	static final char SIMPLE_ID      = 'F';
	/**
	 * The Simple 2 format's version for the LS deltas: 2 (SimpleWriter2's; 1
	 * was the fit from 8 neighbours, solved at every 3rd
	 * pixel).
	 */
	static final int  SIMPLE_VERSION = 2;
	/**
	 * The Simple 2 format with the delta type: version 2 with a byte, the
	 * delta type (DELTA_LS or DELTA_AVERAGE), after the Pixel Resolution.
	 * Written for the average deltas.
	 */
	static final int  SIMPLE_VERSION_DELTA_TYPE = 3;
	/**
	 * A Huffman coded file starts with HUFFMAN_ID ('H' = Huffman format) and
	 * its version, as above.
	 */
	static final char HUFFMAN_ID      = 'H';
	/**
	 * The Huffman format's version for the LS deltas: 3 (HuffmanWriter's),
	 * the code lengths coded compactly, with no Deflate
	 * (LengthCoding.packLengths).
	 */
	static final int  HUFFMAN_VERSION = 3;
	/**
	 * The Huffman format with the delta type: version 3 with a byte, the
	 * delta type, after the Pixel Resolution. Written for the average deltas.
	 */
	static final int  HUFFMAN_VERSION_DELTA_TYPE = 4;
	/**
	 * The Huffman format's versions before, the same with the code lengths
	 * Deflated (CodeMapper.packRegularTables): 1 for the LS deltas, 2 with
	 * the delta type. Read, not written.
	 */
	static final int  HUFFMAN_VERSION_DEFLATE = 1, HUFFMAN_VERSION_DEFLATE_DELTA_TYPE = 2;
	/**
	 * The entropy types (the Entropy menu): context aware coding
	 * (DeltaMapper.packMixedDeltas), the Simple 2 format.
	 */
	static final int  ENTROPY_MIXED = 0;
	/**
	 * The entropy types (the Entropy menu): Huffman coding (huffmanCode), the
	 * Huffman format.
	 */
	static final int  ENTROPY_HUFFMAN = 1;
	/**
	 * The entropy types (the Entropy menu): neighbour Huffman coding
	 * (NeighbourMapper.neighbourCode), the Neighbour Huffman format.
	 */
	static final int  ENTROPY_NEIGHBOUR = 2;
	/**
	 * The entropy types (the Entropy menu): fixed tables chosen by each
	 * delta's context (ContextTables.code), the Context tables format.
	 */
	static final int  ENTROPY_TABLES = 3;
	/**
	 * The Entropy menu's names for them (neighbour Huffman's is "Huffman
	 * tables": its Huffman tables chosen by each delta's neighbours).
	 */
	static final String[] ENTROPY_NAMES = {"Context aware", "Huffman", "Huffman tables", "Context tables"};
	/**
	 * The Entropy menu's order: each context coding before the Huffman one
	 * like it.
	 */
	static final int[] ENTROPY_MENU = {ENTROPY_MIXED, ENTROPY_TABLES, ENTROPY_HUFFMAN, ENTROPY_NEIGHBOUR};
	/**
	 * The formats' ids by entropy type, for the ones after Huffman: the
	 * Neighbour Huffman format, 'N' (HuffmanWriter2's), its version
	 * FORMAT_VERSION; the Context tables format, 'T', its version
	 * TABLES_VERSION. Both always have the delta type, after the Pixel
	 * Resolution.
	 */
	static final char[] FORMAT_IDS = {0, 0, 'N', 'T'};
	/**
	 * The Context tables format's version, its coding's (ContextTables.VERSION).
	 */
	static final int  TABLES_VERSION = ContextTables.VERSION;
	/**
	 * Its version, its coding's (NeighbourMapper.VERSION): 3, with the
	 * second opinions; and the ones before, 2 (the single deltas' signs
	 * flipped where their neighbours' is negative) and 1 (without), still
	 * read.
	 */
	static final int  FORMAT_VERSION = NeighbourMapper.VERSION, FORMAT_VERSION_FLIPPED = NeighbourMapper.VERSION_FLIPPED,
	                  FORMAT_VERSION_UNFLIPPED = NeighbourMapper.VERSION_UNFLIPPED;
	/**
	 * The delta types (the Delta menu): the least-squares fit from the rows
	 * above (DeltaMapper.RowFit).
	 */
	static final int  DELTA_LS = 0;
	/**
	 * The delta types (the Delta menu): the average of the pixels left and
	 * above (DeltaMapper.getAverageDeltasFromValues).
	 */
	static final int  DELTA_AVERAGE = 1;
	/**
	 * The Delta menu's names for them.
	 */
	static final String[] DELTA_NAMES = {"LS", "Avg"};
	/**
	 * The channel set coded: green, blue-green, red-green (see
	 * DeltaMapper.getChannels).
	 */
	static final int  SET_ID = 7;
	/**
	 * Its channels, in coding order (DeltaMapper's channel ids).
	 */
	static final int[] CHANNELS = DeltaMapper.getChannels(SET_ID);
	/**
	 * The least-squares window radius, for every channel.
	 */
	static final int  RADIUS = 10;
	/**
	 * How often along a row the fit is solved: at every EVERY-th pixel, the
	 * pixels between using the last solution (DeltaMapper.RowFit).
	 */
	static final int  EVERY = 4;
	/**
	 * The most bands Save offers: enough for a reader to use about 96 cores
	 * (three channels' threads a band) on a big image. (The file holds the
	 * number in a byte: at most 255.)
	 */
	static final int  MAX_BANDS = 64;
	/**
	 * The fewest rows (of the quantized image) a band may have: smaller images
	 * get fewer bands.
	 */
	static final int  BAND_MIN_ROWS = 64;

	// ---- Image state --------------------------------------------------------
	/**
	 * The window.
	 */
	ViewerSupport view;
	/**
	 * The image as loaded.
	 */
	BufferedImage original_image;
	/**
	 * The preview.
	 */
	BufferedImage working_image;
	/**
	 * The image's file.
	 */
	String        filename;
	/** The file Save writes (ViewerSupport.DEFAULT_OUTPUT, "foo", unless another is given). */
	String        output_file;
	/**
	 * The image's width and height.
	 */
	int           image_xdim, image_ydim;
	/**
	 * Blue, green and red of the original.
	 */
	int[][]       source;
	/**
	 * A deep image's description and values (null for an 8-bit image).
	 */
	DeepImage     deep;
	/**
	 * The bits of each value: 8, or a deep image's depth.
	 */
	int           depth = 8;

	// ---- Parameters ---------------------------------------------------------
	/**
	 * The Pixel Resolution (ResizeMapper.resize2's reduction).
	 */
	int pixel_quant = 4;
	/**
	 * The Color Resolution (bits dropped from each value).
	 */
	int pixel_shift = 3;
	/**
	 * The Error Correction (preview only).
	 */
	int correction  = 0;
	/**
	 * Quantization &gt; Smoothing: each channel's bilateral level (G, G-R,
	 * G-B; 0: not used, to SmoothMapper.MAX_LEVEL).
	 */
	int[] smooth_bilateral   = new int[3];
	/**
	 * Quantization &gt; Smoothing: each channel's anisotropic level (G, G-R,
	 * G-B; 0: not used, to SmoothMapper.MAX_LEVEL).
	 */
	int[] smooth_anisotropic = new int[3];
	/**
	 * How many independently decodable bands Save writes; at most MAX_BANDS,
	 * and fewer if bands would have under BAND_MIN_ROWS rows.
	 */
	int bands       = 1;
	/**
	 * The deltas Save codes: DELTA_LS or DELTA_AVERAGE (the Delta menu).
	 */
	int delta_type  = DELTA_LS;
	/**
	 * The coding Save uses: ENTROPY_MIXED, ENTROPY_TABLES, ENTROPY_HUFFMAN
	 * or ENTROPY_NEIGHBOUR (the Entropy menu).
	 */
	int entropy_type = ENTROPY_MIXED;
	/**
	 * Whether Save checks its coding by decoding it back (the Decode Check
	 * item in the File menu): off unless switched on. The check decodes
	 * every band again, which takes about as long as decoding the file; off,
	 * Save is that much faster, and a file that doesn't decode right is
	 * found by its reader instead (then, with the check back on, Save says
	 * whether the writer or the reader is at fault).
	 */
	boolean decode_check = false;

	/**
	 * The Quantization sliders (Reset moves them).
	 */
	JSlider pquant_slider, pshift_slider, corr_slider;
	/**
	 * The Smoothing sliders, G's bilateral and anisotropic, then G-R's, then
	 * G-B's (Reset moves them).
	 */
	JSlider[] smooth_slider = new JSlider[6];
	// Set while the Smoothing sliders are set together (the levels for an ISO): one apply() at the end.
	boolean setting_levels;

	/**
	 * The smoothed image (smoothedSource), kept until the smoothing changes.
	 */
	int[][] smoothed;
	/**
	 * The smoothing smoothed was made with: the bilateral levels, then the
	 * anisotropic.
	 */
	int[]   smoothed_with;

	// ---- Results of the last Apply (read by Save) ---------------------------
	/**
	 * The channels as quantized, in coding order, each difference channel
	 * less its minimum: what Save codes.
	 */
	int[][]  value_list = new int[3][];
	/**
	 * Each channel's minimum (added back to the difference channels by the
	 * reader), in coding order.
	 */
	int[]    channel_min = new int[3];
	/**
	 * Their width.
	 */
	int      delta_xdim;

	/**
	 * The image file's length.
	 */
	long    file_length;
	/**
	 * The last Apply finished; Save needs it.
	 */
	boolean applied  = false;

	/**
	 * Opens the image named, or one chosen in a file dialog.
	 *
	 * @param args the image, or nothing
	 */
	public static void main(String[] args)
	{
		ViewerSupport.applyHiDpiFontScaleIfNeeded();
		// The image, and the file Save writes ("foo" if none is given).
		if(args.length >= 1) { new GenericWriter(args[0], (args.length > 1) ? args[1] : ViewerSupport.DEFAULT_OUTPUT); return; }
		FileDialog fd = new FileDialog((java.awt.Frame) null, "Open Image", FileDialog.LOAD);
		fd.setVisible(true);
		if(fd.getFile() != null) new GenericWriter(new File(fd.getDirectory(), fd.getFile()).getPath());
		else System.exit(0);
	}

	/**
	 * Loads an image and opens its window.
	 *
	 * @param _filename the image
	 */
	public GenericWriter(String _filename)
	{
		this(_filename, ViewerSupport.DEFAULT_OUTPUT);
	}

	/**
	 * Loads an image and opens its window; Save writes output_file.
	 *
	 * @param _filename    the image
	 * @param _output_file the file Save writes
	 */
	public GenericWriter(String _filename, String _output_file)
	{
		filename    = _filename;
		output_file = _output_file;
		int[] pixel;
		try
		{
			file_length    = new File(filename).length();
			if(DeepImage.isDeepPng(filename))
			{
				// A deep image: its values at their precision, the preview made from them.
				deep = DeepImage.read(filename);
				if(deep.depth > 8)
				{
					depth = deep.depth;
					source = deep.rgb;
				}
				else deep = null;   // 16-bit, but only 8 bits used: an ordinary image
			}
			if(deep == null) original_image = ViewerSupport.readImage(filename);
			else if(deep.width < DeltaMapper.MIN_DIM || deep.height < DeltaMapper.MIN_DIM || deep.width > ViewerSupport.MAX_DIM || deep.height > ViewerSupport.MAX_DIM)
				throw new IOException(filename + " is " + deep.width + " x " + deep.height + "; images must be " + DeltaMapper.MIN_DIM
				                      + " to " + ViewerSupport.MAX_DIM + " pixels on a side.");
		}
		catch(IOException e)
		{
			ViewerSupport.showError(null, e.getMessage());
			ViewerSupport.exitIfNoWindows();
			return;
		}
		image_xdim = (deep != null) ? deep.width  : original_image.getWidth();
		image_ydim = (deep != null) ? deep.height : original_image.getHeight();
		System.out.println(String.format("Loaded %s, %d x %d (%,d pixels)%s", filename, image_xdim, image_ydim, (long) image_xdim * image_ydim,
		                                 (deep != null) ? ", " + depth + " bits" : ""));

		if(deep != null)
		{
			pixel = deep.displayPixels(source[0], source[1], source[2]);
			original_image = ViewerSupport.makeImage(pixel, image_xdim, image_ydim);
		}
		else
		{
			pixel = original_image.getRGB(0, 0, image_xdim, image_ydim, null, 0, image_xdim);
			source = new int[3][pixel.length];
			for(int i = 0; i < pixel.length; i++)
			{
				source[0][i] = (pixel[i] >> 16) & 0xff; source[1][i] = (pixel[i] >> 8) & 0xff; source[2][i] = pixel[i] & 0xff;
			}
		}
		working_image = new BufferedImage(image_xdim, image_ydim, BufferedImage.TYPE_INT_RGB);
		ViewerSupport.setPixels(working_image, pixel);

		view = new ViewerSupport("Generic Writer  " + filename, image_xdim, image_ydim);
		JFrame   frame    = view.frame;
		JMenuBar menu_bar = frame.getJMenuBar();

		JMenu file_menu = new JMenu("File");
		JMenuItem open_item = new JMenuItem("Open...");
		open_item.setAccelerator(KeyStroke.getKeyStroke(KeyEvent.VK_O, InputEvent.CTRL_DOWN_MASK));
		open_item.addActionListener(e -> { FileDialog fd = new FileDialog(frame, "Open Image", FileDialog.LOAD); fd.setVisible(true); if(fd.getFile() != null) new GenericWriter(fd.getDirectory() + fd.getFile()); });
		file_menu.add(open_item); file_menu.addSeparator();
		JMenuItem reset_item = new JMenuItem("Reset");
		reset_item.addActionListener(e -> { pixel_quant = 0; pixel_shift = 0; correction = 0; Arrays.fill(smooth_bilateral, 0); Arrays.fill(smooth_anisotropic, 0); pquant_slider.setValue(0); pshift_slider.setValue(0); corr_slider.setValue(0); for(JSlider s : smooth_slider) s.setValue(0); apply(); });
		file_menu.add(reset_item);
		JMenuItem save_item = new JMenuItem("Save"); save_item.addActionListener(new SaveHandler()); file_menu.add(save_item);
		JCheckBoxMenuItem check_item = new JCheckBoxMenuItem("Decode Check", decode_check);
		check_item.addActionListener(e -> decode_check = check_item.isSelected());
		file_menu.add(check_item);

		JMenu quant_menu = new JMenu("Quantization");
		JSlider[] ss = new JSlider[1];
		quant_menu.add(ViewerSupport.makeSliderDialog(frame, "Pixel Resolution", 0, 10, pixel_quant, v -> { pixel_quant = v; apply(); }, ss)); pquant_slider = ss[0];
		if(pixel_shift > depth - 1) pixel_shift = depth - 1;
		quant_menu.add(ViewerSupport.makeSliderDialog(frame, "Color Resolution", 0, depth - 1, pixel_shift, v -> { pixel_shift = v; apply(); }, ss)); pshift_slider = ss[0];
		// Smoothing (a submenu): the image smoothed before it's quantized
		// (SmoothMapper): G, G-R and G-B, each opening its two sliders, the
		// bilateral level and the anisotropic (0: not used).
		JMenu smooth_menu = new JMenu("Smoothing");
		for(int c = 0; c < 3; c++)
		{
			int ch = c;
			JSlider[] two = new JSlider[2];
			java.util.function.IntConsumer[] on = {v -> { smooth_bilateral[ch] = v; if(!setting_levels) apply(); },
			                                       v -> { smooth_anisotropic[ch] = v; if(!setting_levels) apply(); }};
			smooth_menu.add(ViewerSupport.makeSlidersDialog(frame, SmoothMapper.CHANNEL_NAMES[c], SmoothMapper.FILTER_NAMES, 0, SmoothMapper.MAX_LEVEL,
			                                                new int[] {smooth_bilateral[c], smooth_anisotropic[c]}, on, two));
			smooth_slider[2 * c] = two[0]; smooth_slider[2 * c + 1] = two[1];
		}
		// The levels measured for the camera and sensor (and its lens, if they were) at the shot's ISO (SmoothMapper.levelsFor),
		// for a PNG that says which camera and ISO (ArwDemosaic's and DngDemosaic's 16-bit
		// ones, and Demosaicer's 8-bit sRGB ones), from the table for its depth.
		smooth_menu.addSeparator();
		JMenuItem iso_item = new JMenuItem("Levels for the Camera and ISO");
		Map<String, String> camera = cameraText();
		int camera_depth = 8;
		if(deep != null)
			camera_depth = deep.depth;
		String  camera_sensor = Exif.sensorOf(camera);
		String  camera_lens   = Exif.lensOf(camera);
		int[][] levels        = SmoothMapper.levelsFor(camera.get("Source"), camera_sensor, camera_lens, Exif.isoOf(camera), camera_depth);
		if(levels == null)
		{
			iso_item.setEnabled(false);
			if(camera.get("Source") == null)
				iso_item.setToolTipText("For camera PNGs (Demosaicer's: 16-bit, or 8-bit sRGB)");
			else
				iso_item.setToolTipText("No levels measured for this camera at this depth (or the PNG doesn't give its ISO)");
		}
		else
		{
			String measured = SmoothMapper.levelsSource(camera.get("Source"), camera_sensor, camera_lens, camera_depth);
			iso_item.setText("Levels for " + measured + " at ISO " + Exif.isoOf(camera));
			if(camera_lens.length() > 0 && !measured.endsWith(camera_lens))
				iso_item.setToolTipText("Not measured with " + camera_lens + ": the camera's levels for any lens");
			iso_item.addActionListener(e ->
			{
				setting_levels = true;
				for(int c = 0; c < 3; c++)
				{
					smooth_bilateral[c] = levels[0][c]; smooth_anisotropic[c] = levels[1][c];
					smooth_slider[2 * c].setValue(levels[0][c]); smooth_slider[2 * c + 1].setValue(levels[1][c]);
				}
				setting_levels = false;
				System.out.println("Smoothing: " + Arrays.toString(levels[0]) + " bilateral, " + Arrays.toString(levels[1]) + " anisotropic");
				apply();
			});
		}
		smooth_menu.add(iso_item);
		quant_menu.add(smooth_menu);
		// Error Correction (below a separator) is not a quantizing step: it blends
		// the preview back toward the original by correction/10. Preview only;
		// the saved file is unaffected.
		quant_menu.addSeparator();
		quant_menu.add(ViewerSupport.makeSliderDialog(frame, "Error Correction", 0, 10, correction, v -> { correction = v; apply(); }, ss)); corr_slider = ss[0];

		// Bands menu: Save codes the image as this many bands of rows, each
		// decodable on its own (so a reader can decode them at the same time),
		// for a small cost per band boundary. Like Save itself, it never
		// changes the preview.
		JMenu bands_menu = new JMenu("Bands");
		JSlider[] bs = new JSlider[1];
		bands_menu.add(ViewerSupport.makeSliderDialog(frame, "Number of Bands", 1, MAX_BANDS, bands, v -> { bands = v; view.setStatus(bandText()); }, bs));

		// Delta menu: the least-squares fit or the average filter. Like Save
		// itself, it never changes the preview.
		JMenu delta_menu = new JMenu("Delta");
		ButtonGroup delta_group = new ButtonGroup();
		for(int t = 0; t < DELTA_NAMES.length; t++)
		{
			int type = t;
			JRadioButtonMenuItem item = new JRadioButtonMenuItem(DELTA_NAMES[t], t == delta_type);
			item.addActionListener(e -> delta_type = type);
			delta_group.add(item);
			delta_menu.add(item);
		}

		// Entropy menu: context aware, Context tables, Huffman or Huffman
		// tables (neighbour Huffman) coding. It too only takes effect at Save.
		JMenu entropy_menu = new JMenu("Entropy");
		ButtonGroup entropy_group = new ButtonGroup();
		for(int type : ENTROPY_MENU)
		{
			JRadioButtonMenuItem item = new JRadioButtonMenuItem(ENTROPY_NAMES[type], type == entropy_type);
			item.addActionListener(e -> entropy_type = type);
			entropy_group.add(item);
			entropy_menu.add(item);
		}

		menu_bar.add(file_menu); menu_bar.add(view.makeViewMenu()); menu_bar.add(quant_menu); menu_bar.add(delta_menu); menu_bar.add(entropy_menu); menu_bar.add(bands_menu);

		view.setImage(original_image);
		view.show();
		SwingUtilities.invokeLater(this::apply);
	}

	// ---- Bands --------------------------------------------------------------

	/**
	 * The bands Save will write: bands, but no more than leave BAND_MIN_ROWS
	 * rows in each.
	 *
	 * @return the number of bands
	 */
	int bandsUsed()
	{
		int rows = DeltaMapper.getQuantizedSize(image_xdim, image_ydim, pixel_quant)[1];
		return Math.max(1, Math.min(bands, rows / BAND_MIN_ROWS));
	}

	/**
	 * The Bands dialog's status line.
	 *
	 * @return the bands Save will write, in words
	 */
	private String bandText()
	{
		int n = bandsUsed();
		if(n == 1) return (bands > 1) ? "1 band: the image is too small for more" : "1 band";
		return SimpleWriter.describeBands(n, DeltaMapper.getQuantizedSize(image_xdim, image_ydim, pixel_quant)[1]);
	}

	// ---- Apply --------------------------------------------------------------

	/**
	 * The image to quantize: the original, or, with any of Quantization &gt;
	 * Smoothing's levels above 0, the original smoothed (SmoothMapper), kept
	 * until the smoothing changes.
	 *
	 * @return blue, green and red
	 */
	int[][] smoothedSource()
	{
		int[] with = {smooth_bilateral[0], smooth_bilateral[1], smooth_bilateral[2], smooth_anisotropic[0], smooth_anisotropic[1], smooth_anisotropic[2]};
		if(Arrays.equals(with, new int[6])) return source;
		if(smoothed != null && Arrays.equals(with, smoothed_with)) return smoothed;
		smoothed      = SmoothMapper.smooth(source, image_xdim, image_ydim, smooth_bilateral, smooth_anisotropic, Runtime.getRuntime().availableProcessors(), depth);
		smoothed_with = with;
		return smoothed;
	}

	/**
	 * Blue, green and red (smoothed, if Smoothing is on: smoothedSource),
	 * resized and quantized.
	 *
	 * @param size  the quantized size
	 * @param quant the Pixel Resolution
	 * @param shift the Color Resolution
	 * @return the channels
	 */
	int[][] quantizedChannels(int[] size, int quant, int shift)
	{
		int[][] q = new int[3][], src = smoothedSource();
		ViewerSupport.parallel(3, i ->
		{
			int[] ch = src[i];
			if(quant != 0) ch = ResizeMapper.resize2(ch, image_xdim, size[0], size[1]);
			q[i] = (deep == null) ? DeltaMapper.quantizeChannel(ch, shift) : DeltaMapper.quantizeChannel(ch, shift, (1 << depth) - 1);
		});
		return q;
	}

	/**
	 * Quantizes (the channels Save codes), then rebuilds the image for the
	 * preview.
	 */
	void apply()
	{
		applied = false;
		try { applyImpl(); applied = true; }
		catch(Exception e) { System.out.println("Apply: " + e); e.printStackTrace(); }
	}

	/**
	 * Apply's work (apply catches its exceptions).
	 */
	private void applyImpl()
	{
		int[]   size = DeltaMapper.getQuantizedSize(image_xdim, image_ydim, pixel_quant);
		int     new_xdim = size[0];
		int[]   min = new int[6];
		int[][] q   = quantizedChannels(size, pixel_quant, pixel_shift);
		int[][] qc  = DeltaMapper.getCandidateChannels(q[0], q[1], q[2], min);
		int[][] v = new int[3][];
		int[]   m = new int[3];
		for(int i = 0; i < 3; i++) { v[i] = qc[CHANNELS[i]]; m[i] = min[CHANNELS[i]]; }
		value_list  = v;
		channel_min = m;
		delta_xdim  = new_xdim;

		// As GenericReader: resize (centred: resize2), then shift. The reader
		// rebuilds blue, green and red exactly as quantized, so the preview
		// uses them as they are: no need to decode.
		int[][] bgr = q.clone();
		ViewerSupport.parallel(3, c ->
		{
			if(pixel_quant != 0) bgr[c] = ResizeMapper.resize2(bgr[c], new_xdim, image_xdim, image_ydim);
			if(pixel_shift != 0) bgr[c] = DeltaMapper.shift(bgr[c], pixel_shift);
		});

		int[] rgb;
		double f = correction / 10.0;
		if(deep != null)
		{
			// A deep image's preview: corrected at its precision, then shown as DeepImage makes it.
			if(correction != 0)
				for(int c = 0; c < 3; c++)
					for(int i = 0; i < bgr[c].length; i++) bgr[c][i] += (int)((source[c][i] - bgr[c][i]) * f);
			rgb = deep.displayPixels(bgr[0], bgr[1], bgr[2]);
		}
		else
		{
			rgb = new int[image_xdim * image_ydim];
			for(int i = 0; i < rgb.length; i++)
			{
				int b = bgr[0][i], g = bgr[1][i], r = bgr[2][i];
				if(correction != 0) { b += (int)((source[0][i] - b) * f); g += (int)((source[1][i] - g) * f); r += (int)((source[2][i] - r) * f); }
				rgb[i] = (b << 16) + (g << 8) + r;
			}
		}
		ViewerSupport.setPixels(working_image, rgb);
		view.setImage(working_image);
	}

	// ---- Save ---------------------------------------------------------------

	/**
	 * File &gt; Save: codes the image (encode) into output_file ("foo" unless another is given), twice, and
	 * prints both times (the first includes compiling the code), without the
	 * decode check, and the check's time.
	 */
	class SaveHandler implements ActionListener
	{
		/**
		 * A handler for the Save item.
		 */
		SaveHandler() {}

		/**
		 * Saves.
		 *
		 * @param event the menu item's event
		 */
		public void actionPerformed(ActionEvent event)
		{
			if(!applied) apply();
			if(!applied) { ViewerSupport.showError(view.frame, "Nothing saved: the last Apply failed."); return; }
			// The image is coded twice (ViewerSupport.printRunTimes: the first run
			// of each coding's first Save includes the JIT's warm-up, so its times
			// are printed apart; after that, the two timed together, halved). Both
			// leave out the decode check (if it's on: the Decode Check item), which
			// is timed on its own. Both give the same bytes.
			File file = new File(output_file);
			long[] took = new long[2], check = new long[2];
			long   both;
			try
			{
				// Each run timed, and the two together (the decode checks taken
				// out of both); the bytes compared after them.
				byte[][] got = new byte[2][];
				long all = System.nanoTime();
				for(int pass = 0; pass < 2; pass++)
				{
					ByteArrayOutputStream bytes = new ByteArrayOutputStream();
					long start = System.nanoTime();
					if(deep != null) deep.writePrefix(new DataOutputStream(bytes));   // ahead of the usual format
					check[pass] = encode(new DataOutputStream(bytes), value_list, channel_min, delta_xdim, image_xdim, image_ydim, pixel_shift, pixel_quant, bandsUsed(), delta_type, entropy_type, decode_check, contextShift());
					took[pass] = System.nanoTime() - start - check[pass];
					got[pass] = bytes.toByteArray();
				}
				both = System.nanoTime() - all - check[0] - check[1];
				if(!Arrays.equals(got[0], got[1])) System.out.println("WARNING: the second coding differs from the first.");
				byte[] data = got[1];
				try(OutputStream out = new BufferedOutputStream(new FileOutputStream(file))) { out.write(data); }
			}
			catch(Exception e)
			{
				file.delete();
				ViewerSupport.showError(view.frame, "Save failed: " + e);
				e.printStackTrace();
				return;
			}
			// (Raw: a byte a value, or two for a deep image.)
			long raw = (long) image_xdim * image_ydim * 3 * ((deep != null) ? 2 : 1);
			int n = bandsUsed(), rows = value_list[0].length / delta_xdim;
			if(n > 1) System.out.println(String.format("Saved %s: %,d bytes (%s)", file.getName(), file.length(), SimpleWriter.describeBands(n, rows)));
			else      System.out.println(String.format("Saved %s: %,d bytes", file.getName(), file.length()));
			System.out.println(String.format("Coded %d x %d (%,d pixels), %s deltas, %s", delta_xdim, rows, (long) delta_xdim * rows, DELTA_NAMES[delta_type], ENTROPY_NAMES[entropy_type]));
			boolean averaged = ViewerSupport.printRunTimes("GenericWriter " + DELTA_NAMES[delta_type] + " " + ENTROPY_NAMES[entropy_type], took[0], took[1], both);
			long    check_time = averaged ? (check[0] + check[1]) / 2 : check[1];
			System.out.println("Decode check:                     " + (decode_check ? ViewerSupport.formatDuration(check_time) : "off"));
			System.out.println("Timeline (second run):            " + last_timeline);
			System.out.println("Original compression rate: " + String.format("%.4f", (double) file_length / raw));
			System.out.println("Output  compression rate:  " + String.format("%.4f", (double) file.length() / raw));
			System.out.println();
		}
	}

	/**
	 * The last encode's timeline (from its start: when each channel's fit
	 * ended, when each channel's coding ended, when all were coded), which
	 * Save prints.
	 */
	static volatile String last_timeline = "";

	/**
	 * Codes the channels and writes the file. Header: the format's id and
	 * version (SIMPLE_ID or HUFFMAN_ID: the version for LS, or the one with
	 * the delta type; or FORMAT_IDS[entropy_type] and FORMAT_VERSION or
	 * TABLES_VERSION), width,
	 * height (unsigned shorts), pixel_shift, pixel_quant, the delta type (an
	 * unsigned byte, only in the versions with it); per channel (coding order) int min; the number of bands n (an
	 * unsigned byte), n int lengths, and the n bands. Band b is rows
	 * SimpleWriter.bandStart(b) to bandStart(b + 1) of the quantized image,
	 * coded as an image of its own (the fit and the contexts start again at
	 * its top): per channel (green, blue-green, red-green), int init, then its
	 * deltas coded: context aware (DeltaMapper.packMixedDeltas, with the
	 * second opinions), or on its own (codeChannel: Context tables, Huffman
	 * or neighbour Huffman; see there). The deltas: LS, from the least-squares fit from the rows
	 * above (DeltaMapper.RowFit: radius RADIUS, solved at every EVERY-th pixel
	 * along a row; channels 1 and 2 use the ones before them), or the average
	 * of the pixels left and above (DeltaMapper.getAverageDeltasFromValues).
	 * With the context aware coding a channel's contexts use the deltas of the
	 * channels before it, so a band's channels are decoded in order, each a
	 * couple of rows behind the one before; the bands can be decoded at the
	 * same time.
	 * <p>
	 * With LS, each channel is fitted once over the whole image (the fit
	 * splits itself across the cores); the bands' deltas come from it, with
	 * only each band's first rows fitted again
	 * (DeltaMapper.getRowFitBandDeltas). The average deltas are found a band
	 * at a time, all at once. A channel's coding needs only the deltas of the
	 * channels before it (context aware) or its own (the others), so its bands
	 * are coded while the next channel is fitted. Once everything is coded,
	 * each band's channels are checked by decoding them back, at the same time
	 * (unless check is false); the time that took is returned, so the coding
	 * can be timed without it.
	 *
	 * @param out          the stream
	 * @param value        the channels as quantized, in coding order (difference channels less their minimum)
	 * @param min          each channel's minimum, in coding order
	 * @param xdim         their width
	 * @param image_xdim   the image's width
	 * @param image_ydim   the image's height
	 * @param pixel_shift  the Color Resolution
	 * @param pixel_quant  the Pixel Resolution
	 * @param n            the number of bands
	 * @param delta_type   DELTA_LS or DELTA_AVERAGE
	 * @param entropy_type ENTROPY_MIXED, ENTROPY_TABLES, ENTROPY_HUFFMAN or ENTROPY_NEIGHBOUR
	 * @param check        whether to check the coding by decoding it back (the Decode Check menu item)
	 * @return the time the decode check took, in nanoseconds (0 without it)
	 * @throws IOException if the stream fails
	 */
	static long encode(DataOutputStream out, int[][] value, int[] min, int xdim, int image_xdim, int image_ydim, int pixel_shift, int pixel_quant, int n,
	                   int delta_type, int entropy_type, boolean check) throws IOException
	{
		return encode(out, value, min, xdim, image_xdim, image_ydim, pixel_shift, pixel_quant, n, delta_type, entropy_type, check, 0);
	}

	/**
	 * As {@link #encode(DataOutputStream, int[][], int[], int, int, int, int, int, int, int, int, boolean)},
	 * with the contexts' shift: a deep image's (DeepImage.contextShift, the
	 * file's prefix version 2), 0 for an 8-bit image. The context aware
	 * coding and Context tables see the deltas and values shifted right by it
	 * (neighbour Huffman sees them as they are).
	 *
	 * @param out          the stream
	 * @param value        the channels as quantized, in coding order (difference channels less their minimum)
	 * @param min          each channel's minimum, in coding order
	 * @param xdim         their width
	 * @param image_xdim   the image's width
	 * @param image_ydim   the image's height
	 * @param pixel_shift  the Color Resolution
	 * @param pixel_quant  the Pixel Resolution
	 * @param n            the number of bands
	 * @param delta_type   DELTA_LS or DELTA_AVERAGE
	 * @param entropy_type ENTROPY_MIXED, ENTROPY_TABLES, ENTROPY_HUFFMAN or ENTROPY_NEIGHBOUR
	 * @param check        whether to check the coding by decoding it back (the Decode Check menu item)
	 * @param shift        the contexts' shift (0: none)
	 * @return the time the decode check took, in nanoseconds (0 without it)
	 * @throws IOException if the stream fails
	 */
	static long encode(DataOutputStream out, int[][] value, int[] min, int xdim, int image_xdim, int image_ydim, int pixel_shift, int pixel_quant, int n,
	                   int delta_type, int entropy_type, boolean check, int shift) throws IOException
	{
		boolean alone = entropy_type != ENTROPY_MIXED;   // each channel coded on its own
		long check_time = 0, start = System.nanoTime();
		long[] fit_done = new long[3], code_done = new long[3];   // when each channel's deltas, and its last band's coding, were done
		int rows = value[0].length / xdim;
		int[][][]  d = new int[n][3][];      // [band][channel]
		byte[][][] coded = new byte[n][3][];
		ExecutorService coder = Executors.newFixedThreadPool(Math.max(1, Math.min(3 * n, Runtime.getRuntime().availableProcessors())));
		ExecutorService fitter = Executors.newFixedThreadPool(3);
		java.util.List<Future<?>> jobs = new ArrayList<>();
		try
		{
			// The average deltas take no fit: they're found here, a band at a
			// time, all at once (each band's channel is a single pass).
			if(delta_type == DELTA_AVERAGE)
			{
				ViewerSupport.parallel(3 * n, job ->
				{
					int b = job / 3, i = job % 3;
					int y0 = SimpleWriter.bandStart(b, n, rows), y1 = SimpleWriter.bandStart(b + 1, n, rows);
					d[b][i] = new int[(y1 - y0) * xdim];
					DeltaMapper.getAverageDeltas(value[i], y0 * xdim, xdim, y1 - y0, d[b][i]);   // (straight from the channel: no copy of the band)
				});
				long now = System.nanoTime();
				for(int i = 0; i < 3; i++) fit_done[i] = now;
			}
			// The three channels' fits at the same time: each needs only its
			// channel and the one before, all known (each still splits into
			// bands of rows on every core). The coding of channel i waits only
			// for the fits of channels 0 to i (context aware: its contexts use
			// their deltas), or its own (Huffman).
			java.util.List<Future<int[]>> fits = new ArrayList<>();
			for(int i = 0; i < 3 && delta_type == DELTA_LS; i++)
			{
				int[] v = value[i], ref = (i > 0) ? value[i - 1] : null;
				int fi = i;
				fits.add(fitter.submit(() ->
				{
					int[] deltas = DeltaMapper.getRowFitDeltas(v, ref, xdim, rows, RADIUS, EVERY);
					fit_done[fi] = System.nanoTime();
					return deltas;
				}));
			}
			for(int i = 0; i < 3; i++)
			{
				int   fi = i;
				int[] ref = (i > 0) ? value[i - 1] : null;
				int[] whole = (delta_type == DELTA_LS) ? result(fits.get(i)) : null;
				// Each band's deltas from the whole channel's: only its first
				// rows fitted again, all the bands at the same time (one after
				// another, 64 bands took about half a second a channel).
				if(delta_type == DELTA_LS && n == 1) d[0][i] = whole;
				else if(delta_type == DELTA_LS)
					ViewerSupport.parallel(n, b ->
					{
						int y0 = SimpleWriter.bandStart(b, n, rows), y1 = SimpleWriter.bandStart(b + 1, n, rows);
						d[b][fi] = DeltaMapper.getRowFitBandDeltas(whole, value[fi], ref, xdim, y0, y1, RADIUS, EVERY);
					});
				for(int b = 0; b < n; b++)
				{
					int fb = b;
					jobs.add(coder.submit(() ->
					{
						if(alone) coded[fb][fi] = codeChannel(entropy_type, d[fb][fi], value[fi], SimpleWriter.bandStart(fb, n, rows) * xdim, xdim, shift);
						else
						{
							int     y0 = SimpleWriter.bandStart(fb, n, rows), y1 = SimpleWriter.bandStart(fb + 1, n, rows);
							int[]   ch = (n == 1) ? value[fi] : Arrays.copyOfRange(value[fi], y0 * xdim, y1 * xdim);
							int[][] previous = Arrays.copyOf(d[fb], fi);
							coded[fb][fi] = DeltaMapper.packMixedDeltas(d[fb][fi], ch, previous, xdim, true, shift);
						}
						long now = System.nanoTime();
						synchronized(code_done) { code_done[fi] = Math.max(code_done[fi], now); }
						return null;
					}));
				}
			}
			waitFor(jobs);
			// The check, once everything is coded (so its time can be told
			// apart): each band's channels decoded back, at the same time.
			long checked = System.nanoTime(), coded_all = checked;
			jobs.clear();
			for(int b = 0; b < n && check; b++)
				for(int i = 0; i < 3; i++)
				{
					int fb = b, fi = i;
					jobs.add(coder.submit(() ->
					{
						int[] dd = d[fb][fi];
						boolean same;
						if(alone)
						{
							Object coding = withShift(readChannel(entropy_type, new DataInputStream(new ByteArrayInputStream(coded[fb][fi]))), shift);
							int offset = SimpleWriter.bandStart(fb, n, rows) * xdim;
							int[] back = (entropy_type == ENTROPY_NEIGHBOUR) ? NeighbourMapper.neighbourDecodeKnown((NeighbourMapper.NeighbourChannel) coding, value[fi], offset, dd, xdim)
							           : (entropy_type == ENTROPY_TABLES)    ? ContextTables.decodeKnown((ContextTables.TablesChannel) coding, value[fi], offset, dd, xdim)
							           : decodeChannel(entropy_type, coding, xdim, dd.length / xdim);
							// (Delta 0 isn't coded: the band's first value, init, is written instead.)
							same = back.length == dd.length;
							for(int k = 1; k < dd.length && same; k++) same = back[k] == dd[k];
						}
						else
						{
							int y0 = SimpleWriter.bandStart(fb, n, rows), y1 = SimpleWriter.bandStart(fb + 1, n, rows);
							int[][] previous = Arrays.copyOf(d[fb], fi);
							int[] ch = (n == 1) ? value[fi] : Arrays.copyOfRange(value[fi], y0 * xdim, y1 * xdim);
							int[] p = new int[ch.length];
							for(int k = 0; k < p.length; k++) p[k] = ch[k] - dd[k];
							int[] back = DeltaMapper.unpackMixedDeltas(coded[fb][fi], ch, previous, xdim, p, shift);
							same = Arrays.equals(back, dd);
						}
						if(!same)
							System.out.println("WARNING: band " + fb + " channel " + fi + " deltas do not decode back.");
						return null;
					}));
				}
			waitFor(jobs);
			check_time = check ? System.nanoTime() - checked : 0;
			last_timeline = String.format(((delta_type == DELTA_LS) ? "fits" : "deltas") + " done at %.0f, %.0f, %.0f ms; codings at %.0f, %.0f, %.0f ms; all coded at %.0f ms",
				(fit_done[0] - start) / 1e6, (fit_done[1] - start) / 1e6, (fit_done[2] - start) / 1e6,
				(code_done[0] - start) / 1e6, (code_done[1] - start) / 1e6, (code_done[2] - start) / 1e6, (coded_all - start) / 1e6);
		}
		finally { coder.shutdownNow(); fitter.shutdownNow(); }

		byte[][] band = new byte[n][];
		for(int b = 0; b < n; b++)
		{
			int y0 = SimpleWriter.bandStart(b, n, rows);
			ByteArrayOutputStream bytes = new ByteArrayOutputStream();
			DataOutputStream bo = new DataOutputStream(bytes);
			for(int i = 0; i < 3; i++) { bo.writeInt(value[i][y0 * xdim]); bo.write(coded[b][i]); }
			band[b] = bytes.toByteArray();
		}
		boolean with_type = delta_type != DELTA_LS;
		if(entropy_type == ENTROPY_HUFFMAN)    { out.writeByte(HUFFMAN_ID); out.writeByte(with_type ? HUFFMAN_VERSION_DELTA_TYPE : HUFFMAN_VERSION); }
		else if(entropy_type == ENTROPY_MIXED) { out.writeByte(SIMPLE_ID);  out.writeByte(with_type ? SIMPLE_VERSION_DELTA_TYPE  : SIMPLE_VERSION); }
		else                                   { out.writeByte(FORMAT_IDS[entropy_type]); out.writeByte((entropy_type == ENTROPY_TABLES) ? TABLES_VERSION : FORMAT_VERSION); with_type = true; }
		out.writeShort(image_xdim); out.writeShort(image_ydim);
		out.writeByte(pixel_shift); out.writeByte(pixel_quant);
		if(with_type) out.writeByte(delta_type);
		for(int i = 0; i < 3; i++) out.writeInt(min[i]);
		out.writeByte(n);
		for(int b = 0; b < n; b++) out.writeInt(band[b].length);
		for(int b = 0; b < n; b++) out.write(band[b]);
		return check_time;
	}

	// ---- The codings that code a channel on its own --------------------------

	/**
	 * A channel's deltas coded on their own: Context tables
	 * (ContextTables.code), Huffman (HuffmanWriter.huffmanCode) or neighbour
	 * Huffman (NeighbourMapper.neighbourCode); the first and last use the
	 * values too (their second opinions). See there for the layouts.
	 *
	 * @param entropy_type the coding (not ENTROPY_MIXED)
	 * @param delta        the deltas
	 * @param value        the channel's values, as the decoder rebuilds them
	 * @param offset       where the deltas' first value is in value
	 * @param xdim         their width
	 * @return the coded bytes
	 * @throws IOException never in practice (a byte stream)
	 */
	static byte[] codeChannel(int entropy_type, int[] delta, int[] value, int offset, int xdim) throws IOException
	{
		return codeChannel(entropy_type, delta, value, offset, xdim, 0);
	}

	/**
	 * As {@link #codeChannel(int, int[], int[], int, int)}, with the
	 * contexts' shift (a deep image's, DeepImage.contextShift), for Context
	 * tables (neighbour Huffman's contexts aren't shifted: on A7 IV files it
	 * was no smaller with them shifted; Huffman has none).
	 *
	 * @param entropy_type the coding (not ENTROPY_MIXED)
	 * @param delta        the deltas
	 * @param value        the channel's values, as the decoder rebuilds them
	 * @param offset       where the deltas' first value is in value
	 * @param xdim         their width
	 * @param shift        the contexts' shift (0: none)
	 * @return the coded bytes
	 * @throws IOException never in practice (a byte stream)
	 */
	static byte[] codeChannel(int entropy_type, int[] delta, int[] value, int offset, int xdim, int shift) throws IOException
	{
		switch(entropy_type)
		{
			case ENTROPY_TABLES:          return ContextTables.code(delta, value, offset, xdim, shift);
			case ENTROPY_HUFFMAN:         return HuffmanWriter.huffmanCode(delta);
			case ENTROPY_NEIGHBOUR:       return NeighbourMapper.neighbourCode(delta, value, offset, xdim);
			default: throw new IllegalArgumentException("not a coding of a channel on its own: " + entropy_type);
		}
	}

	/**
	 * A channel's coding (readChannel's) given the contexts' shift it was
	 * coded with, for its decoders: Context tables' (neighbour Huffman's
	 * contexts aren't shifted: it was no smaller with them shifted, and Huffman
	 * has none).
	 *
	 * @param coding readChannel's result
	 * @param shift  the contexts' shift (a deep image's, DeepImage.contextShift)
	 * @return coding
	 */
	static Object withShift(Object coding, int shift)
	{
		if(coding instanceof ContextTables.TablesChannel)
			((ContextTables.TablesChannel) coding).shift = shift;
		return coding;
	}

	/**
	 * Reads a channel's coding codeChannel wrote (the coded bytes, read into
	 * the coding's own form, to be decoded by decodeChannel).
	 *
	 * @param entropy_type the coding (not ENTROPY_MIXED)
	 * @param in           the stream, at the start of it
	 * @return the coding
	 * @throws IOException if the stream fails or isn't what codeChannel writes
	 */
	static Object readChannel(int entropy_type, DataInputStream in) throws IOException
	{
		return readChannel(entropy_type, in, FORMAT_VERSION);
	}

	/**
	 * readChannel for a file of an earlier Neighbour Huffman version.
	 *
	 * @param entropy_type the coding (not ENTROPY_MIXED)
	 * @param in           the stream, at the start of it
	 * @param version      the Neighbour Huffman file's version (FORMAT_VERSION, FORMAT_VERSION_FLIPPED or FORMAT_VERSION_UNFLIPPED; for it only)
	 * @return the coding
	 * @throws IOException if the stream fails or isn't what codeChannel writes
	 */
	static Object readChannel(int entropy_type, DataInputStream in, int version) throws IOException
	{
		switch(entropy_type)
		{
			case ENTROPY_HUFFMAN:         return HuffmanWriter.huffmanRead(in);
			case ENTROPY_NEIGHBOUR:       return NeighbourMapper.neighbourRead(in, version);
			case ENTROPY_TABLES:          return ContextTables.read(in);
			default: throw new IllegalArgumentException("not a coding of a channel on its own: " + entropy_type);
		}
	}

	/**
	 * A channel's deltas from its coding (readChannel's): Huffman, or
	 * neighbour Huffman version 1 or 2 (version 3 decodes inside the
	 * rebuilding: GenericReader.neighbourBands).
	 *
	 * @param entropy_type the coding (not ENTROPY_MIXED)
	 * @param coding       readChannel's result
	 * @param xdim         the width
	 * @param ydim         the band's height
	 * @return the deltas (delta 0 is 0)
	 * @throws IOException if the coding isn't what codeChannel writes
	 */
	static int[] decodeChannel(int entropy_type, Object coding, int xdim, int ydim) throws IOException
	{
		switch(entropy_type)
		{
			case ENTROPY_HUFFMAN:         return HuffmanWriter.huffmanDecode((HuffmanWriter.HuffmanChannel) coding, xdim * ydim);
			case ENTROPY_NEIGHBOUR:       return NeighbourMapper.neighbourDecode((NeighbourMapper.NeighbourChannel) coding, xdim, ydim);
			default: throw new IllegalArgumentException("not a coding of a channel on its own: " + entropy_type);
		}
	}

	/**
	 * The camera's text entries, for the Smoothing levels: a deep image's,
	 * or an 8-bit PNG's own (Demosaicer's 8-bit sRGB PNGs name the camera
	 * and give the shot's EXIF too); empty for any other image.
	 *
	 * @return the entries
	 */
	Map<String, String> cameraText()
	{
		if(deep != null)
			return deep.text;
		try
		{
			return DeepImage.readText(filename);
		}
		catch(IOException e)
		{
			return new HashMap<>();
		}
	}

	/**
	 * The contexts' shift Save codes with: a deep image's (DeepImage.contextShift,
	 * at the Color Resolution), 0 for an 8-bit image.
	 *
	 * @return the shift
	 */
	int contextShift()
	{
		if(deep == null)
			return 0;
		return deep.contextShift(pixel_shift);
	}

	// ---- Huffman coding -----------------------------------------------------

	/**
	 * A band's channel Huffman decoded (HuffmanWriter.huffmanDecode) and
	 * rebuilt from its average deltas (DeltaMapper.getValuesFromAverageDeltas),
	 * into dst from offset on.
	 *
	 * @param h      the channel's Huffman coding
	 * @param xdim   the width
	 * @param ydim   the band's height
	 * @param init   its first value
	 * @param dst    gets the values
	 * @param offset where they start in dst
	 */
	static void huffmanAverage(HuffmanWriter.HuffmanChannel h, int xdim, int ydim, int init, int[] dst, int offset)
	{
		DeltaMapper.getValuesFromAverageDeltas(HuffmanWriter.huffmanDecode(h, xdim * ydim), xdim, ydim, init, dst, offset);
	}

	/**
	 * A job's result, waiting for it; if it failed, its failure is thrown
	 * as waitFor throws it.
	 *
	 * @param job the job
	 * @param <T> its result's type
	 * @return its result
	 * @throws IOException if it failed with one, or the wait was interrupted
	 */
	private static <T> T result(Future<T> job) throws IOException
	{
		try { return job.get(); }
		catch(InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException(e); }
		catch(ExecutionException e)
		{
			Throwable c = e.getCause();
			if(c instanceof IOException) throw (IOException) c;
			if(c instanceof RuntimeException) throw (RuntimeException) c;
			if(c instanceof Error) throw (Error) c;
			throw new IOException(c);
		}
	}

	/**
	 * Waits for jobs, passing on the first one's failure.
	 *
	 * @param jobs the jobs
	 * @throws IOException if one failed with one, or was interrupted
	 */
	private static void waitFor(java.util.List<Future<?>> jobs) throws IOException
	{
		for(Future<?> f : jobs)
		{
			try { f.get(); }
			catch(InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException(e); }
			catch(ExecutionException e)
			{
				Throwable c = e.getCause();
				if(c instanceof IOException) throw (IOException) c;
				if(c instanceof RuntimeException) throw (RuntimeException) c;
				if(c instanceof Error) throw (Error) c;
				throw new IOException(c);
			}
		}
	}
}
