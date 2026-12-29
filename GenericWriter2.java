import java.awt.*;
import java.awt.event.*;
import java.awt.image.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import javax.swing.*;

// GenericWriter2 version 1.1 (writes the Generic 2 format, version 2)
//
// GenericWriter's coding with LS_Writer2's switches, on its own: the
// least-squares fit from the rows above (DeltaMapper.RowFit) and the context
// aware coding with the second opinions (DeltaMapper.MixedModels), as
// GenericWriter's LS deltas, context aware; no other deltas or codings.
// GenericWriter's files are NativeWriter's and generic_writer.py's, byte for
// byte; these are NativeWriter2's (NativeEncoder: the bands coded and decoded
// in C) and generic_writer2.py's.
//
// Quantization:
//   Pixel Resolution: the image made smaller (ResizeMapper.resize2, centred).
//   An 8-bit image is coded as Y, Co and Cg (YCoCg-R, exact: red, green and
//   blue become brightness, luma, and two colour differences):
//   Luma Error: each Y value the coder is given (after the Smoothing and the
//        Pixel Resolution) comes back within Luma Error of it (JPEG-LS's
//        near-lossless, its NEAR: in the code, near). The error is quantized
//        in the coding's loop, rounded to a multiple of 2 Luma Error + 1, and
//        the value rebuilt at once, so the fit and the contexts use what the
//        reader will have.
//   Co/Cg (chroma), a submenu:
//     Co/Cg Resolution (in the code and the file, the Chroma Resolution: chroma):
//        Co and Cg made smaller than Y by the same scale as the Pixel
//        Resolution (10: half each way, as JPEG's 4:2:0; 0: the same size as
//        Y, 4:4:4).
//     Co/Cg Error (the Chroma Error: chroma_near): the same as Luma Error,
//        for Co and Cg, in their units (0 to 510); R and B move by up to it,
//        G by up to half.
//     Their dialogs say what their values mean.
//   A deep image (below) is coded as G, then B-G and R-G from G as rebuilt,
//   and its Pixel Error (near) keeps each of red, green and blue within it.
//   (Dropping low bits, the Color Resolutions of the older windows, did
//   worse than the errors at the same quality, so the window doesn't offer
//   it; the file still has room for them, and the reader still undoes them.)
//   Smoothing: as GenericWriter's (SmoothMapper: G, G-R and G-B, each with
//        its own Bilateral and Anisotropic levels), before the rest.
//   Error Correction: the preview blended back toward the original (preview
//        only).
// With them all 0 the image is coded losslessly. Co and Cg's fits use Y as
// rebuilt (made their size) in place of the channel before, and the fits'
// windows grow with the errors (lumaRadius, chromaRadius). Apply codes the image,
// so the preview is the image GenericReader2 will decode; Save writes what
// Apply coded (and with File > Decode Check, decodes it back to check).
//
// Window: a slider being dragged codes when it's let go (arrow keys at each
// step; Error Correction just redraws, live), and Reset codes once. The title
// shows the file's size and compression rate after each Apply. View >
// Decoded, Original and Error (each colour's error around mid grey, scaled so
// the top 1% reach full brightness) choose what's shown; Ctrl+T switches
// between decoded and original.
//
// Bands: up to MAX_BANDS bands of rows, each coded as an image of its own,
// coded and decoded at the same time.
//
// Deep images: a 16-bit PNG whose values have more than 8 bits (such as
// ArwDemosaic's camera colours) is coded at its own precision (DeepImage),
// as GenericWriter codes it; Pixel Error is in its values' units (the slider
// goes as far, in 8-bit levels, as an 8-bit image's), there is no Chroma
// Resolution, and the contexts see the values shifted to about 10 bits
// (DeepImage.contextShift). The file starts with DeepImage's prefix.
//
// Files are read by GenericReader2. See writeFile for the layout.
/**
 * GenericWriter's coding with Chroma and Near (see the comment above).
 */
public class GenericWriter2
{
	/**
	 * The file starts with FORMAT_ID ('G' = Generic 2 format) and its
	 * version, FORMAT_VERSION. Bump the version in the writer and reader
	 * together whenever the file layout or the coding changes.
	 */
	static final char FORMAT_ID      = 'G';
	/**
	 * The Generic 2 format's version: 3, an 8-bit image is always coded as
	 * Y, Co and Cg (a Chroma Resolution of 0: Co and Cg the size of Y); 2
	 * (still read), only with a Chroma Resolution above 0, else as G, B-G and
	 * R-G; 2 and up, Pixel Error and Chroma Error are
	 * unsigned shorts (a deep image's go to 1024 and more), and B - G and R -
	 * G are coded less each band's smallest (codeBand); 1 (still read),
	 * bytes, and B - G and R - G coded plus the largest value. A deep image's file with prefix version 2 (DeepImage) is coded
	 * with its contexts shifted (DeepImage.contextShift).
	 */
	static final int  FORMAT_VERSION = 3;
	/**
	 * The least-squares window radius with no Near (lumaRadius makes it
	 * bigger with Near).
	 */
	static final int  RADIUS = 10;
	/**
	 * How often along a row the fit is solved: at every EVERY-th pixel, the
	 * pixels between using the last solution (DeltaMapper.RowFit).
	 */
	static final int  EVERY = 4;
	/**
	 * The largest Near the Quantization menu offers, and Chroma Near's.
	 */
	static final int  MAX_NEAR = 16, MAX_CHROMA_NEAR = 40;
	/**
	 * What the window shows (View menu): the image as decoded (with the Error
	 * Correction), the original, or the error.
	 */
	static final int  SHOW_DECODED = 0, SHOW_ORIGINAL = 1, SHOW_ERROR = 2;
	/**
	 * The Error view's largest scale: each colour's error (decoded less
	 * original, as shown) is drawn around mid grey, 128 plus the error times
	 * a scale chosen so the top 1% of errors reach full brightness, at most
	 * MAX_ERROR_SCALE.
	 */
	static final int  MAX_ERROR_SCALE = 64;
	/**
	 * The most bands Save offers (the file holds the number in a byte: at
	 * most 255).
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
	 * The image as the last Apply rebuilt it (full size, in source's order,
	 * without the Error Correction): kept so the Error Correction and the
	 * View menu can redraw the preview without coding again.
	 */
	int[][]       rebuilt;
	/**
	 * The original's pixels as shown (the Error view compares with them).
	 */
	int[]         original_pixels;
	/**
	 * What the window shows: SHOW_DECODED, SHOW_ORIGINAL or SHOW_ERROR.
	 */
	int           showing = SHOW_DECODED;
	/**
	 * The settings the last Apply coded with (settingsKey): Apply with the
	 * same ones (a slider let go where it was) does nothing.
	 */
	String        applied_settings;
	/**
	 * The last Apply's file size and compression rate, for the title.
	 */
	String        coded_status;
	/**
	 * The Error view's scale as last drawn (0: no error at all).
	 */
	int           error_scale;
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
	int pixel_quant = 0;
	/**
	 * The Color Resolution (bits dropped from each value): always 0 (the
	 * window doesn't offer it: Luma Error does better), but kept in the
	 * coding and the file.
	 */
	final int pixel_shift = 0;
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
	 * The Chroma Resolution (8-bit images, coded as Y, Co and Cg: YCoCg-R):
	 * Co and Cg made smaller than Y by the same scale as the Pixel
	 * Resolution, 0 (the same size) to 10 (half each way). It starts at 10,
	 * with Luma Error 2 and Chroma Error 8: on the backyard2 crops the
	 * setting closest to JPEG's size at the same quality.
	 */
	int chroma       = 10;
	/**
	 * The Chroma Color Resolution (bits dropped from Co and Cg): always 0,
	 * as pixel_shift.
	 */
	final int chroma_shift = 0;
	/**
	 * Near: the largest error kept, coding Y (Luma Error; a deep image's G,
	 * B-G and R-G, Pixel Error); 0 is lossless.
	 */
	int near         = 2;
	/**
	 * Chroma Near: Near for Co and Cg.
	 */
	int chroma_near  = 8;
	/**
	 * How many independently decodable bands Save writes; at most MAX_BANDS,
	 * and fewer if bands would have under BAND_MIN_ROWS rows.
	 */
	int bands       = 1;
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
	JSlider pquant_slider, corr_slider;
	/**
	 * The Chroma and Near sliders (Reset moves them).
	 */
	JSlider chroma_slider, near_slider, cnear_slider;
	/**
	 * The Smoothing sliders, G's bilateral and anisotropic, then G-R's, then
	 * G-B's (Reset moves them).
	 */
	JSlider[] smooth_slider = new JSlider[6];
	/**
	 * Set while sliders are set together (Reset; the Smoothing levels for an
	 * ISO), so they code once, at the end, not once each.
	 */
	boolean setting_sliders;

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
	 * The parts the last Apply coded (Apply codes the image: the preview is
	 * the image as rebuilt): G, B-G and R-G; or Y, then Co and Cg.
	 */
	Part[] parts;
	/**
	 * The Chroma Resolution they were coded with (0 for a deep image, which
	 * has none).
	 */
	int      coded_chroma;
	/**
	 * How long the last Apply took to code them, in nanoseconds.
	 */
	long     code_time;

	/**
	 * The image file's length.
	 */
	long    file_length;
	/**
	 * The last Apply finished; Save needs it.
	 */
	boolean applied  = false;
	/**
	 * Apply is coding on its thread (the menus and the dialogs' controls
	 * greyed out meanwhile: ViewerSupport.setBusy).
	 */
	boolean coding   = false;
	/**
	 * The settings changed while Apply was coding: it codes again when it's done.
	 */
	boolean apply_again = false;
	/**
	 * Apply's thread, while it's coding.
	 */
	Thread  apply_thread;
	/**
	 * Apply's runs so far, threaded or not: a threaded one's results count
	 * only if no other run started after it.
	 */
	int     apply_runs  = 0;

	/**
	 * Opens the image named, or one chosen in a file dialog.
	 *
	 * @param args the image, or nothing
	 */
	public static void main(String[] args)
	{
		ViewerSupport.applyHiDpiFontScaleIfNeeded();
		// The image, and the file Save writes ("foo" if none is given).
		if(args.length >= 1) { new GenericWriter2(args[0], (args.length > 1) ? args[1] : ViewerSupport.DEFAULT_OUTPUT); return; }
		FileDialog fd = new FileDialog((java.awt.Frame) null, "Open Image", FileDialog.LOAD);
		fd.setVisible(true);
		if(fd.getFile() != null) new GenericWriter2(new File(fd.getDirectory(), fd.getFile()).getPath());
		else System.exit(0);
	}

	/**
	 * Loads an image and opens its window.
	 *
	 * @param _filename the image
	 */
	public GenericWriter2(String _filename)
	{
		this(_filename, ViewerSupport.DEFAULT_OUTPUT);
	}

	/**
	 * Loads an image and opens its window; Save writes output_file.
	 *
	 * @param _filename    the image
	 * @param _output_file the file Save writes
	 */
	public GenericWriter2(String _filename, String _output_file)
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
		original_pixels = pixel.clone();
		working_image   = new BufferedImage(image_xdim, image_ydim, BufferedImage.TYPE_INT_RGB);
		ViewerSupport.setPixels(working_image, pixel);

		view = new ViewerSupport("Generic Writer 2  " + filename, image_xdim, image_ydim);
		JFrame   frame    = view.frame;
		JMenuBar menu_bar = frame.getJMenuBar();

		JMenu file_menu = new JMenu("File");
		JMenuItem open_item = new JMenuItem("Open...");
		open_item.setAccelerator(KeyStroke.getKeyStroke(KeyEvent.VK_O, InputEvent.CTRL_DOWN_MASK));
		open_item.addActionListener(e -> { FileDialog fd = new FileDialog(frame, "Open Image", FileDialog.LOAD); fd.setVisible(true); if(fd.getFile() != null) new GenericWriter2(fd.getDirectory() + fd.getFile()); });
		file_menu.add(open_item); file_menu.addSeparator();
		JMenuItem reset_item = new JMenuItem("Reset");
		reset_item.addActionListener(e ->
		{
			// Everything to 0 (lossless), coded once at the end.
			setting_sliders = true;
			pixel_quant  = 0;
			correction   = 0;
			chroma       = 0;
			near         = 0;
			chroma_near  = 0;
			Arrays.fill(smooth_bilateral, 0);
			Arrays.fill(smooth_anisotropic, 0);
			pquant_slider.setValue(0);
			corr_slider.setValue(0);
			chroma_slider.setValue(0);
			near_slider.setValue(0);
			cnear_slider.setValue(0);
			for(JSlider slider : smooth_slider)
				slider.setValue(0);
			setting_sliders = false;
			apply();
		});
		file_menu.add(reset_item);
		JMenuItem save_item = new JMenuItem("Save"); save_item.addActionListener(new SaveHandler()); file_menu.add(save_item);
		JCheckBoxMenuItem check_item = new JCheckBoxMenuItem("Decode Check", decode_check);
		check_item.addActionListener(e -> decode_check = check_item.isSelected());
		file_menu.add(check_item);

		JMenu quant_menu = new JMenu("Quantization");
		JSlider[] ss = new JSlider[1];
		// Pixel Resolution and Luma Error (near: each Y value the coder is given
		// comes back within it, the error quantized in the coding's loop; a
		// deep image's Pixel Error, for each of its colours). Apply codes the
		// image, so the preview is the image as decoded; a slider being dragged
		// codes when it's let go (settled), arrow keys at each step.
		quant_menu.add(ViewerSupport.makeSliderDialog(frame, "Pixel Resolution", 0, 10, pixel_quant, v -> { pixel_quant = v; if(settled(pquant_slider)) apply(); }, ss)); pquant_slider = ss[0];
		// (A deep image's Pixel Error is in its own values' levels: the slider
		// goes as far, in 8-bit levels, as an 8-bit image's, and starts at 2
		// 8-bit levels' worth.)
		int near_top = MAX_NEAR;
		if(deep != null)
		{
			near_top = MAX_NEAR << (depth - 8);
			near     = 2 << (depth - 8);
		}
		String near_name = "Luma Error";
		if(deep != null)
			near_name = "Pixel Error";
		quant_menu.add(ViewerSupport.makeSliderDialog(frame, near_name, 0, near_top, near, v -> { near = v; if(settled(near_slider)) apply(); }, ss));
		near_slider = ss[0];
		// Co/Cg (a submenu, 8-bit images): YCoCg-R's colour differences, Co
		// and Cg, made smaller than Y (Co/Cg Resolution: the Chroma Resolution,
		// chroma), and their own error (Co/Cg Error: chroma_near). Each
		// dialog says what its value means.
		JMenu chroma_menu = new JMenu("Co/Cg (chroma)");
		chroma_menu.add(ViewerSupport.makeSliderDialog(frame, "Co/Cg Resolution", 0, 10, chroma, v -> { chroma = v; if(settled(chroma_slider)) apply(); }, ss,
		                                               this::chromaScaleText));
		chroma_slider = ss[0];
		chroma_menu.add(ViewerSupport.makeSliderDialog(frame, "Co/Cg Error", 0, MAX_CHROMA_NEAR, chroma_near, v -> { chroma_near = v; if(settled(cnear_slider)) apply(); }, ss,
		                                               GenericWriter2::chromaErrorText));
		cnear_slider  = ss[0];
		chroma_menu.setToolTipText("Y, Co, Cg: YCoCg-R; Co and Cg are the colour differences");
		if(deep != null)
		{
			chroma_menu.setEnabled(false);
			chroma_menu.setToolTipText("For 8-bit images");
		}
		quant_menu.add(chroma_menu);
		// Smoothing (a submenu): the image smoothed before it's quantized
		// (SmoothMapper): G, G-R and G-B, each opening its two sliders, the
		// bilateral level and the anisotropic (0: not used).
		JMenu smooth_menu = new JMenu("Smoothing");
		for(int c = 0; c < 3; c++)
		{
			int ch = c;
			JSlider[] two = new JSlider[2];
			java.util.function.IntConsumer[] on = {v -> { smooth_bilateral[ch] = v; if(settled(two[0])) apply(); },
			                                       v -> { smooth_anisotropic[ch] = v; if(settled(two[1])) apply(); }};
			smooth_menu.add(ViewerSupport.makeSlidersDialog(frame, SmoothMapper.CHANNEL_NAMES[c], SmoothMapper.FILTER_NAMES, 0, SmoothMapper.MAX_LEVEL,
			                                                new int[] {smooth_bilateral[c], smooth_anisotropic[c]}, on, two));
			smooth_slider[2 * c] = two[0]; smooth_slider[2 * c + 1] = two[1];
		}
		// The levels measured for the camera and sensor (and its lens and the shot's exposure, f-number and focal length,
		// where they were) at the shot's ISO (SmoothMapper.levelsForShot),
		// for a PNG that says which camera and ISO (ArwDemosaic's and DngDemosaic's 16-bit
		// ones, and Demosaicer's 8-bit sRGB ones), from the table for its depth.
		smooth_menu.addSeparator();
		JMenuItem iso_item = new JMenuItem("Levels for the Camera and ISO");
		Map<String, String> camera = cameraText();
		int camera_depth = 8;
		if(deep != null)
			camera_depth = deep.depth;
		String  camera_lens = Exif.lensOf(camera);
		int[][] levels      = SmoothMapper.levelsForShot(camera, camera_depth);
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
			String measured = SmoothMapper.levelsSourceFor(camera, camera_depth);
			iso_item.setText("Levels for " + measured + " at ISO " + Exif.isoOf(camera));
			if(camera_lens.length() > 0 && !measured.contains(camera_lens))
				iso_item.setToolTipText("Not measured with " + camera_lens + ": the camera's levels for any lens");
			iso_item.addActionListener(e ->
			{
				setting_sliders = true;
				for(int c = 0; c < 3; c++)
				{
					smooth_bilateral[c] = levels[0][c]; smooth_anisotropic[c] = levels[1][c];
					smooth_slider[2 * c].setValue(levels[0][c]); smooth_slider[2 * c + 1].setValue(levels[1][c]);
				}
				setting_sliders = false;
				System.out.println("Smoothing: " + Arrays.toString(levels[0]) + " bilateral, " + Arrays.toString(levels[1]) + " anisotropic");
				apply();
			});
		}
		smooth_menu.add(iso_item);
		quant_menu.add(smooth_menu);
		// Error Correction (below a separator) is not a quantizing step: it blends
		// the preview back toward the original by correction/10. Preview only;
		// the saved file is unaffected, and nothing is coded again (redraw).
		quant_menu.addSeparator();
		quant_menu.add(ViewerSupport.makeSliderDialog(frame, "Error Correction", 0, 10, correction, v -> { correction = v; redraw(); }, ss)); corr_slider = ss[0];

		// Bands menu: Save codes the image as this many bands of rows, each
		// decodable on its own (so a reader can decode them at the same time),
		// for a small cost per band boundary. Like Save itself, it never
		// changes the preview.
		JMenu bands_menu = new JMenu("Bands");
		JSlider[] bs = new JSlider[1];
		bands_menu.add(ViewerSupport.makeSliderDialog(frame, "Number of Bands", 1, MAX_BANDS, bands, v -> { bands = v; view.setStatus(statusText()); }, bs));

		// View menu: the zooms, then what's shown: the image as decoded (with
		// the Error Correction), the original, or the error (each colour's,
		// around mid grey, scaled to show: redraw). Ctrl+T switches between
		// decoded and original, to compare them in place.
		JMenu view_menu = view.makeViewMenu();
		view_menu.addSeparator();
		ButtonGroup          show_group    = new ButtonGroup();
		JRadioButtonMenuItem decoded_item  = new JRadioButtonMenuItem("Decoded", true);
		JRadioButtonMenuItem original_item = new JRadioButtonMenuItem("Original");
		JRadioButtonMenuItem error_item    = new JRadioButtonMenuItem("Error");
		decoded_item.setAccelerator(KeyStroke.getKeyStroke(KeyEvent.VK_D, InputEvent.CTRL_DOWN_MASK));
		original_item.setAccelerator(KeyStroke.getKeyStroke(KeyEvent.VK_G, InputEvent.CTRL_DOWN_MASK));
		error_item.setAccelerator(KeyStroke.getKeyStroke(KeyEvent.VK_E, InputEvent.CTRL_DOWN_MASK));
		decoded_item.addActionListener(e -> show(SHOW_DECODED));
		original_item.addActionListener(e -> show(SHOW_ORIGINAL));
		error_item.addActionListener(e -> show(SHOW_ERROR));
		show_group.add(decoded_item);
		show_group.add(original_item);
		show_group.add(error_item);
		view_menu.add(decoded_item);
		view_menu.add(original_item);
		view_menu.add(error_item);
		JMenuItem switch_item = new JMenuItem("Switch Decoded and Original");
		switch_item.setAccelerator(KeyStroke.getKeyStroke(KeyEvent.VK_T, InputEvent.CTRL_DOWN_MASK));
		switch_item.addActionListener(e ->
		{
			if(showing == SHOW_ORIGINAL)
			{
				decoded_item.setSelected(true);
				show(SHOW_DECODED);
			}
			else
			{
				original_item.setSelected(true);
				show(SHOW_ORIGINAL);
			}
		});
		view_menu.add(switch_item);

		menu_bar.add(file_menu); menu_bar.add(view_menu); menu_bar.add(quant_menu); menu_bar.add(bands_menu);

		view.setImage(original_image);
		view.show();
		SwingUtilities.invokeLater(this::apply);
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
	 * The contexts' shift Apply codes with: a deep image's (DeepImage.contextShift,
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

	// ---- What the Co/Cg sliders mean -----------------------------------------

	/**
	 * What a Co/Cg Resolution (Chroma Resolution) means, for its dialog: Co and
	 * Cg's size against Y's (Y at the Pixel Resolution), as a percentage
	 * and in pixels, and JPEG's name for it at 0 and 10.
	 *
	 * @param scale the Co/Cg Resolution, 0 to 10
	 * @return such as "50%: 1026 x 1026, of Y's 2048 x 2048 (4:2:0)"
	 */
	String chromaScaleText(int scale)
	{
		int[] y  = DeltaMapper.getQuantizedSize(image_xdim, image_ydim, pixel_quant);
		int[] co = DeltaMapper.getQuantizedSize(y[0], y[1], scale);
		long  percent = Math.round(100.0 * co[0] / y[0]);
		String name = "";
		if(scale == 0)
			name = " (4:4:4)";
		else if(scale == 10)
			name = " (4:2:0)";
		return String.format("%d%%: %d x %d, of Y's %d x %d%s", percent, co[0], co[1], y[0], y[1], name);
	}

	/**
	 * What a Co/Cg Error (Chroma Error) means, for its dialog: the largest
	 * error kept in Co and Cg, in their units, and what it does to the
	 * colours. (Inverting YCoCg-R, an error of e in Co and in Cg moves R and
	 * B by up to e, when the two add, and G by up to e / 2; on top of
	 * that, Y's error moves all three.)
	 *
	 * @param error the Co/Cg Error
	 * @return such as "Co and Cg each within 8 (of 0 to 510): R and B within 8, G within 4, plus the Luma Error"
	 */
	static String chromaErrorText(int error)
	{
		if(error == 0)
			return "Co and Cg kept exactly (lossless)";
		return String.format("Co and Cg each within %d (of 0 to 510): R and B within %d, G within %d, plus the Luma Error", error, error, error / 2);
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
	 * preview, on a thread of its own: the window stays drawn meanwhile, its
	 * menus and the dialogs' controls greyed out and the title saying
	 * "coding...", and when it's done the preview is redrawn and they're
	 * given back. Called on the event thread. If it's coding already, it
	 * codes again when that's done.
	 */
	void apply()
	{
		if(coding)
		{
			apply_again = true;
			return;
		}
		String settings = settingsKey();
		if(applied && settings.equals(applied_settings))
			return;
		int run = ++apply_runs;
		applied      = false;
		coding       = true;
		coded_status = null;
		view.setStatus(statusText());
		ViewerSupport.setBusy(view.frame, true);
		apply_thread = new Thread(() ->
		{
			boolean coded = codeNow();
			SwingUtilities.invokeLater(() -> applyDone(coded, settings, run));
		}, "Apply");
		apply_thread.setDaemon(true);
		apply_thread.start();
	}

	/**
	 * Apply's end, on the event thread: the preview redrawn, the controls
	 * given back, and Apply again if the settings changed meanwhile.
	 *
	 * @param coded    whether the coding worked
	 * @param settings the settings it coded with
	 * @param run      which of Apply's runs it was (apply_runs)
	 */
	private void applyDone(boolean coded, String settings, int run)
	{
		coding = false;
		if(coded && run == apply_runs)
		{
			applied          = true;
			applied_settings = settings;
		}
		redraw();
		ViewerSupport.setBusy(view.frame, false);
		if(apply_again)
		{
			apply_again = false;
			apply();
		}
	}

	/**
	 * Apply on the calling thread, waiting for it (Save's, when the last
	 * Apply is out of date): waits for a threaded Apply to finish first,
	 * then codes if the settings changed, and redraws.
	 */
	void applyNow()
	{
		if(coding && apply_thread != null)
		{
			try
			{
				apply_thread.join();
			}
			catch(InterruptedException e)
			{
				Thread.currentThread().interrupt();
				return;
			}
		}
		apply_runs++;
		String settings = settingsKey();
		if(applied && settings.equals(applied_settings))
			return;
		applied = false;
		if(codeNow())
		{
			applied          = true;
			applied_settings = settings;
		}
		redraw();
	}

	/**
	 * Apply's coding (applyImpl), its exceptions caught and printed.
	 *
	 * @return whether it worked
	 */
	private boolean codeNow()
	{
		try
		{
			applyImpl();
			return true;
		}
		catch(Exception e)
		{
			System.out.println("Apply: " + e);
			e.printStackTrace();
			return false;
		}
	}

	/**
	 * Whether a slider's change should code the image now: not while it's
	 * being dragged (it codes when it's let go), nor while sliders are being
	 * set together (setting_sliders).
	 *
	 * @param slider the slider
	 * @return whether to Apply
	 */
	boolean settled(JSlider slider)
	{
		if(setting_sliders)
			return false;
		return !slider.getValueIsAdjusting();
	}

	/**
	 * The settings Apply codes with, as text (the Bands too, since Apply codes
	 * the bands Save will write).
	 *
	 * @return the settings
	 */
	String settingsKey()
	{
		return pixel_quant + " " + pixel_shift + " " + chroma + " " + chroma_shift + " " + near + " " + chroma_near + " " + bandsUsed() + " "
		       + Arrays.toString(smooth_bilateral) + " " + Arrays.toString(smooth_anisotropic);
	}

	/**
	 * Apply's work (apply catches its exceptions): quantizes as LS_Writer2
	 * does, codes the parts (codePart: the coding rebuilds the values as the
	 * reader will), and shows them rebuilt. An 8-bit image's channels are Y
	 * at the Pixel Resolution, and Co and Cg (YCoCg-R, each plus 255) smaller
	 * again by the Chroma Resolution (or not, at 0); a deep image's, G, B-G
	 * and R-G.
	 *
	 * @throws IOException never in practice (fileSize writes nothing)
	 */
	private void applyImpl() throws IOException
	{
		parts = null;
		long    start = System.nanoTime();
		int[]   size  = DeltaMapper.getQuantizedSize(image_xdim, image_ydim, pixel_quant);
		int     w     = size[0];
		int     h     = size[1];
		int     n     = bandsUsed();
		int[][] bgr;
		if(deep != null)
		{
			// G, then B - G and R - G from G as rebuilt (source[1], then [0] and [2]).
			int[][] q   = quantizedChannels(size, pixel_quant, pixel_shift);
			int     max = ((1 << depth) - 1) >> pixel_shift;
			int[][] v   = {q[1], q[0], q[2]};
			int[]   top = {max, 2 * max, 2 * max};
			Part part = codePart(v, null, top, w, h, near, lumaRadius(near, max), n, true, contextShift());
			parts    = new Part[] {part};
			coded_chroma   = 0;
			bgr = colours(part.rebuilt, max);
			ViewerSupport.parallel(3, i ->
			{
				if(pixel_quant != 0)
					bgr[i] = ResizeMapper.resize2(bgr[i], w, image_xdim, image_ydim);
				if(pixel_shift != 0)
					bgr[i] = DeltaMapper.shift(bgr[i], pixel_shift);
			});
		}
		else
		{
			// Y, Co and Cg (source[0] is red, [1] green, [2] blue).
			int[][] src = smoothedSource();
			int     all = image_xdim * image_ydim;
			int[]   y   = new int[all];
			int[]   co  = new int[all];
			int[]   cg  = new int[all];
			for(int k = 0; k < all; k++)
			{
				int o = src[0][k] - src[2][k];
				int t = src[2][k] + (o >> 1);
				int e = src[1][k] - t;
				y[k]  = t + (e >> 1);
				co[k] = o + 255;
				cg[k] = e + 255;
			}
			int[] chroma_size   = DeltaMapper.getQuantizedSize(w, h, chroma);
			int   chroma_width  = chroma_size[0];
			int   chroma_height = chroma_size[1];
			int[] yq            = y;
			if(pixel_quant != 0)
				yq = ResizeMapper.resize2(yq, image_xdim, w, h);
			yq = DeltaMapper.quantizeChannel(yq, pixel_shift, 255);
			int[][] cq = new int[2][];
			cq[0] = DeltaMapper.quantizeChannel(ResizeMapper.resize2(co, image_xdim, chroma_width, chroma_height), chroma_shift, 510);
			cq[1] = DeltaMapper.quantizeChannel(ResizeMapper.resize2(cg, image_xdim, chroma_width, chroma_height), chroma_shift, 510);
			// Y first: Co and Cg's fits use it as rebuilt, made their size.
			Part[] part = new Part[2];
			part[0] = codePart(new int[][] {yq}, null, new int[] {255 >> pixel_shift}, w, h, near, lumaRadius(near, 255 >> pixel_shift), n, false, 0);
			int[] y_small = ResizeMapper.resize2(part[0].rebuilt[0], w, chroma_width, chroma_height);
			part[1] = codePart(cq, y_small, new int[] {510 >> chroma_shift, 510 >> chroma_shift}, chroma_width, chroma_height, chroma_near,
			                   chromaRadius(chroma_near, 510 >> chroma_shift), n, false, 0);
			parts  = part;
			coded_chroma = chroma;
			int[] yy = rebuiltFull(part[0].rebuilt[0], w, pixel_shift);
			int[] oo = rebuiltFull(part[1].rebuilt[0], chroma_width, chroma_shift);
			int[] ee = rebuiltFull(part[1].rebuilt[1], chroma_width, chroma_shift);
			bgr = fromYCoCg(yy, oo, ee);
		}
		code_time = System.nanoTime() - start;
		long bytes = fileSize();
		long raw   = (long) image_xdim * image_ydim * 3;
		if(deep != null)
			raw = raw * 2;
		double rate = (double) bytes / raw;
		coded_status = String.format("%,d bytes, compression rate %.4f", bytes, rate);
		System.out.println(String.format("Apply coded the image in %s: %,d bytes, compression rate %.4f",
		                                 ViewerSupport.formatDuration(code_time), bytes, rate));
		rebuilt = bgr;
	}

	/**
	 * The size of the file Save would write now (writeFile, with a deep
	 * image's prefix).
	 *
	 * @return the size in bytes
	 * @throws IOException never in practice (nothing is written)
	 */
	long fileSize() throws IOException
	{
		long[] count = new long[1];
		OutputStream counter = new OutputStream()
		{
			@Override public void write(int b) { count[0]++; }
			@Override public void write(byte[] b, int off, int len) { count[0] += len; }
		};
		DataOutputStream out = new DataOutputStream(counter);
		if(deep != null)
			deep.writePrefix(out);
		writeFile(out, parts, image_xdim, image_ydim, pixel_shift, pixel_quant, coded_chroma, chroma_shift, near, chroma_near);
		out.flush();
		return count[0];
	}

	/**
	 * The window's title text in place of the zoom: the last Apply's file
	 * size and compression rate, what's shown if it isn't the decoded image,
	 * and the bands.
	 *
	 * @return the text
	 */
	String statusText()
	{
		String text = "coding...";
		if(coded_status != null)
			text = coded_status;
		if(showing == SHOW_ORIGINAL)
			text = text + "  |  showing the original";
		else if(showing == SHOW_ERROR && error_scale == 0)
			text = text + "  |  showing the error: none";
		else if(showing == SHOW_ERROR)
			text = text + "  |  showing the error x" + error_scale + ", grey = none";
		if(bandsUsed() > 1)
			text = text + "  |  " + bandText();
		return text;
	}

	/**
	 * Shows the decoded image, the original or the error (View menu).
	 *
	 * @param what SHOW_DECODED, SHOW_ORIGINAL or SHOW_ERROR
	 */
	void show(int what)
	{
		showing = what;
		redraw();
	}

	/**
	 * Draws what the View menu chose from the last Apply's image, without
	 * coding again: the decoded image with the Error Correction, the
	 * original, or the error (each colour's, decoded less original as shown,
	 * drawn as 128 plus the error times a scale: mid grey where there's none,
	 * brighter where the decoded value is too high, darker where too low; the
	 * scale makes the top 1% of errors full brightness, from 1 to
	 * MAX_ERROR_SCALE); and the title.
	 */
	void redraw()
	{
		if(rebuilt == null)
			return;
		if(showing == SHOW_ORIGINAL)
			view.setImage(original_image);
		else
		{
			int[] decoded = previewPixels(rebuilt);
			if(showing == SHOW_ERROR)
				decoded = errorPixels(decoded);
			ViewerSupport.setPixels(working_image, decoded);
			view.setImage(working_image);
		}
		view.setStatus(statusText());
	}

	/**
	 * A channel as rebuilt made full size again (ResizeMapper.resize2), then
	 * its bits shifted back.
	 *
	 * @param v          the channel
	 * @param from_width its width
	 * @param shift      the bits dropped
	 * @return the channel, full size
	 */
	int[] rebuiltFull(int[] v, int from_width, int shift)
	{
		if(from_width != image_xdim)
			v = ResizeMapper.resize2(v, from_width, image_xdim, image_ydim);
		if(shift != 0)
			v = DeltaMapper.shift(v, shift);
		return v;
	}

	/**
	 * The Error view's pixels (see redraw), and its scale in error_scale.
	 *
	 * @param decoded the decoded image's pixels, as shown
	 * @return the error's pixels
	 */
	private int[] errorPixels(int[] decoded)
	{
		// How many of the colours' errors have each size: the scale puts the
		// top 1% at full brightness.
		long[] count = new long[256];
		for(int i = 0; i < decoded.length; i++)
		{
			for(int shift = 0; shift <= 16; shift += 8)
			{
				int a = (decoded[i] >> shift) & 0xff;
				int b = (original_pixels[i] >> shift) & 0xff;
				count[Math.abs(a - b)]++;
			}
		}
		long    all     = 3L * decoded.length;
		long    so_far  = 0;
		int     top     = 0;
		boolean found   = false;
		int     largest = 0;
		for(int size = 0; size < 256; size++)
		{
			if(count[size] > 0)
				largest = size;
			so_far += count[size];
			if(!found && so_far >= all * 99 / 100)
			{
				top   = size;
				found = true;
			}
		}
		if(top == 0)
			top = largest;
		if(largest == 0)
			error_scale = 0;
		else
			error_scale = Math.max(1, Math.min(MAX_ERROR_SCALE, 127 / top));

		int[] error = new int[decoded.length];
		for(int i = 0; i < decoded.length; i++)
		{
			int pixel = 0;
			for(int shift = 0; shift <= 16; shift += 8)
			{
				int a = (decoded[i] >> shift) & 0xff;
				int b = (original_pixels[i] >> shift) & 0xff;
				int e = 128 + (a - b) * error_scale;
				e     = Math.max(0, Math.min(255, e));
				pixel = pixel | (e << shift);
			}
			error[i] = pixel;
		}
		return error;
	}

	/**
	 * The image as rebuilt, as shown (with the Error Correction, preview
	 * only); the rebuilt image itself isn't changed.
	 *
	 * @param bgr the image's channels, full size, in source's order
	 * @return the pixels
	 */
	private int[] previewPixels(int[][] bgr)
	{
		int[] rgb;
		double f = correction / 10.0;
		if(deep != null)
		{
			// A deep image's preview: corrected at its precision, then shown as DeepImage makes it.
			int[][] shown = bgr;
			if(correction != 0)
			{
				shown = new int[3][];
				for(int c = 0; c < 3; c++)
				{
					shown[c] = bgr[c].clone();
					for(int i = 0; i < shown[c].length; i++) shown[c][i] += (int)((source[c][i] - shown[c][i]) * f);
				}
			}
			rgb = deep.displayPixels(shown[0], shown[1], shown[2]);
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
		return rgb;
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
			if(!applied) applyNow();
			if(!applied) { ViewerSupport.showError(view.frame, "Nothing saved: the last Apply failed."); return; }
			save();
		}
	}

	/**
	 * Save: writes the parts the last Apply coded (writeFile; Apply again
	 * first if the Bands have changed since), and with the Decode Check on,
	 * decodes them back and compares them with the values Apply rebuilt.
	 */
	void save()
	{
		if(parts[0].band.length != bandsUsed())
			applyNow();
		if(!applied || parts == null)
		{
			ViewerSupport.showError(view.frame, "Nothing saved: the last Apply failed.");
			return;
		}
		File file = new File(output_file);
		try
		{
			ByteArrayOutputStream bytes = new ByteArrayOutputStream();
			DataOutputStream      out   = new DataOutputStream(bytes);
			if(deep != null)
				deep.writePrefix(out);
			writeFile(out, parts, image_xdim, image_ydim, pixel_shift, pixel_quant, coded_chroma, chroma_shift, near, chroma_near);
			try(OutputStream o = new BufferedOutputStream(new FileOutputStream(file)))
			{
				o.write(bytes.toByteArray());
			}
		}
		catch(Exception e)
		{
			file.delete();
			ViewerSupport.showError(view.frame, "Save failed: " + e);
			e.printStackTrace();
			return;
		}
		String check = "off";
		if(decode_check)
		{
			long    start = System.nanoTime();
			boolean same  = true;
			for(int i = 0; i < parts.length; i++)
			{
				Part p     = parts[i];
				int[]    given = null;
				if(i == 1)
					given = ResizeMapper.resize2(parts[0].rebuilt[0], parts[0].xdim, p.xdim, p.ydim);
				int[][] back = decodePart(p.band, p.rebuilt.length, given, p.top, p.xdim, p.ydim, p.near, p.radius, p.differences, p.shift);
				for(int c = 0; c < back.length; c++)
					if(!Arrays.equals(back[c], p.rebuilt[c]))
						same = false;
			}
			check = ViewerSupport.formatDuration(System.nanoTime() - start);
			if(!same)
				System.out.println("WARNING: the coding does not decode back to the image Apply rebuilt.");
		}
		long raw = (long) image_xdim * image_ydim * 3;
		if(deep != null)
			raw = raw * 2;
		Part first = parts[0];
		System.out.println(String.format("Saved %s: %,d bytes", file.getName(), file.length()));
		if(parts.length == 2)
		{
			Part second = parts[1];
			System.out.println(String.format("Coded Y %d x %d, Luma Error %d; Co and Cg %d x %d, Co/Cg Error %d; LS deltas, context aware",
			                                 first.xdim, first.ydim, near, second.xdim, second.ydim, chroma_near));
		}
		else
			System.out.println(String.format("Coded %d x %d, Pixel Error %d; LS deltas, context aware", first.xdim, first.ydim, near));
		if(first.band.length > 1)
			System.out.println(SimpleWriter.describeBands(first.band.length, first.ydim));
		System.out.println("Coded in Apply:                   " + ViewerSupport.formatDuration(code_time));
		System.out.println("Decode check:                     " + check);
		System.out.println("Original compression rate: " + String.format("%.4f", (double) file_length / raw));
		System.out.println("Output  compression rate:  " + String.format("%.4f", (double) file.length() / raw));
		System.out.println();
	}

	// ---- The coding ---------------------------------------------------------
	//
	// LS_Writer2's Chroma Resolution and Near on GenericWriter's coding: its
	// RowFit fit and context aware coding (with the second opinions), with
	// each error quantized in the loop when Near is above 0. A band's pixels are
	// coded in order: the prediction (from the values as the reader rebuilds
	// them), the error rounded to a multiple of 2 * near + 1, and the value
	// rebuilt from it at once, so the fit, the predictions and the contexts all
	// use what the reader will have. The coded symbol is the error's multiple;
	// the contexts get the error as rebuilt (the multiple times the step), so
	// they see errors the size they are. The first channel of each part (G,
	// or Y, or Co) also mixes in the error signs' model
	// (DeltaMapper.MixedModels.extraContext), in place of the cross model it
	// has no channel for: about 1% smaller. With Near 0 the coding is otherwise the same as
	// GenericWriter's LS deltas, context aware.

	/**
	 * One image of channels coded in bands with Near: G, B-G and R-G (no
	 * Chroma Resolution), Y, or Co and Cg.
	 */
	static final class Part
	{
		/**
		 * The width and height of the part's channels.
		 */
		int       xdim;
		/**
		 * As xdim.
		 */
		int       ydim;
		/**
		 * The largest error kept (0: lossless).
		 */
		int       near;
		/**
		 * The fit's window radius.
		 */
		int       radius;
		/**
		 * The contexts' shift (a deep image's, DeepImage.contextShift; 0 otherwise).
		 */
		int       shift;
		/**
		 * Whether the channels after the first are coded as their differences from it.
		 */
		boolean   differences;
		/**
		 * Each channel's largest value: the rebuilt values are kept to 0 to top.
		 */
		int[]     top;
		/**
		 * Each band's coded bytes.
		 */
		byte[][]  band;
		/**
		 * The channels as the reader rebuilds them, whole.
		 */
		int[][]   rebuilt;

		/**
		 * An empty part.
		 */
		Part() {}
	}

	/**
	 * A pixel's prediction in Near coding: the first pixel is its own value
	 * (it is written as it is), the top row's from the left, the first
	 * column's from above, the last column's from the left, and the rest
	 * RowFit's; with Near above 0 the prediction is kept to 0 to top.
	 *
	 * @param fit  the channel's fit, its row solved
	 * @param v    the channel, rebuilt up to pixel k
	 * @param k    the pixel
	 * @param x    its column
	 * @param y    its row
	 * @param xdim the width
	 * @param top  the channel's largest value
	 * @param near the largest error kept
	 * @return the prediction
	 */
	static int prediction(DeltaMapper.RowFit fit, int[] v, int k, int x, int y, int xdim, int top, int near)
	{
		int p;
		if(k == 0)
			p = v[0];
		else if(y == 0)
			p = v[k - 1];
		else if(x == 0)
			p = v[k - xdim];
		else if(x == xdim - 1)
			p = v[k - 1];
		else
			p = fit.predict(y, x);
		if(near > 0)
			p = Math.max(0, Math.min(top, p));
		return p;
	}

	/**
	 * The value rebuilt from a prediction and an error's multiple: with Near
	 * above 0, kept to 0 to top.
	 *
	 * @param p    the prediction
	 * @param s    the error's multiple
	 * @param top  the channel's largest value
	 * @param near the largest error kept
	 * @return the value
	 */
	static int rebuiltValue(int p, int s, int top, int near)
	{
		if(near == 0)
			return p + s;
		return Math.max(0, Math.min(top, p + s * (2 * near + 1)));
	}

	/**
	 * The fit's window radius for Y (or G, B-G and R-G) at a Near: with Near
	 * on an 8-bit scale (near8 = Near 255 / max: a deep image's, or one with
	 * a Color Resolution, made comparable), RADIUS up to near8 2, then
	 * 3 near8 + 2, at most 64 (the quantized values need more pixels to fit
	 * from: on the backyard2 crops 0.2% smaller at Near 4, 0.75% at 6).
	 *
	 * @param near Near
	 * @param max  the channel's largest value (G's or Y's)
	 * @return the radius
	 */
	static int lumaRadius(int near, int max)
	{
		int near8 = near * 255 / max;
		return Math.min(64, Math.max(RADIUS, 3 * near8 + 2));
	}

	/**
	 * The fit's window radius for Co and Cg at a Chroma Near: 28 + Chroma
	 * Near (on Co and Cg's full scale, as lumaRadius: Chroma Near 510 / top),
	 * at most 64 (the smooth colour planes fit best from big windows: with Y
	 * as the reference, 1% smaller than radius RADIUS lossless, 8% at Chroma
	 * Near 8, 20% at 16, 34% at 24).
	 *
	 * @param chroma_near Chroma Near
	 * @param top         Co's and Cg's largest value (510 less the Chroma Color Resolution's bits)
	 * @return the radius
	 */
	static int chromaRadius(int chroma_near, int top)
	{
		int near_full = chroma_near * 510 / top;
		return Math.min(64, 28 + near_full);
	}

	/**
	 * Codes one band (an image of its own: the fit and the contexts start at
	 * its top) with Near. Per channel: with differences, after the first,
	 * int offset; int init (its first value), then the multiples as
	 * packMixedDeltas lays them out (int min, the rank table, int coded
	 * length, coded bytes). A channel's fit uses the one before it, as
	 * rebuilt; its contexts the rebuilt errors of all the ones before it.
	 * With differences, the channels after the first are coded as their
	 * differences from the first as rebuilt, less the band's smallest such
	 * difference, the offset (so 0 up: the fit's constant term stays small;
	 * with them plus top[0], a 14-bit image's were 5-10% bigger), at most
	 * top[c], twice top[0]: G, then B - G and R - G, each colour then within
	 * near of itself; they're returned in rebuilt plus top[0] (colours turns
	 * them back). With a reference (given), every
	 * channel's fit uses it instead of the channel before (Co and Cg: Y as
	 * rebuilt, made their size).
	 *
	 * @param value       the band's channels
	 * @param given       the reference every channel's fit uses, or null
	 * @param top         each channel's largest value (as coded)
	 * @param xdim        the width
	 * @param ydim        the band's height
	 * @param near        the largest error kept
	 * @param radius      the fit's window radius
	 * @param differences whether the channels after the first are coded as their differences from it
	 * @param shift       the contexts' shift (a deep image's: DeepImage.contextShift; 0 otherwise)
	 * @param rebuilt     gets the channels as rebuilt (as coded)
	 * @param parallel    whether the fit splits each row across the cores (when there are fewer bands than cores)
	 * @return the coded band
	 * @throws IOException never in practice (a byte stream)
	 */
	static byte[] codeBand(int[][] value, int[] given, int[] top, int xdim, int ydim, int near, int radius, boolean differences, int shift,
	                       int[][] rebuilt, boolean parallel) throws IOException
	{
		int     count    = value.length;
		int     n        = xdim * ydim;
		int     step     = 2 * near + 1;
		int[][] error    = new int[count][];   // each channel's errors as rebuilt (the contexts')
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		DataOutputStream      out   = new DataOutputStream(bytes);
		int[]   offset   = new int[count];     // with differences, each channel's smallest difference
		for(int c = 0; c < count; c++)
		{
			int[] v       = Arrays.copyOf(value[c], n);   // rebuilt as the coding goes
			if(differences && c > 0)
			{
				int smallest = Integer.MAX_VALUE;
				for(int k = 0; k < n; k++)
				{
					v[k]     = value[c][k] - rebuilt[0][k];
					smallest = Math.min(smallest, v[k]);
				}
				for(int k = 0; k < n; k++)
					v[k] = v[k] - smallest;
				offset[c] = smallest;
				out.writeInt(smallest);
			}
			int[] ref     = null;
			int[] symbol  = new int[n];
			int[] predict = new int[n];
			int[] e       = new int[n];
			if(given != null)
				ref = given;
			else if(c > 0)
				ref = rebuilt[c - 1];
			DeltaMapper.RowFit fit = new DeltaMapper.RowFit(v, ref, xdim, radius, EVERY);
			fit.start(1);
			for(int y = 0; y < ydim; y++)
			{
				if(y >= 1)
				{
					fit.moveTo(y, parallel);
					fit.solveRow(y, parallel);
				}
				for(int x = 0; x < xdim; x++)
				{
					int k = y * xdim + x;
					int p = prediction(fit, v, k, x, y, xdim, top[c], near);
					int d = v[k] - p;
					int s;
					if(near == 0)
						s = d;
					else if(d >= 0)
						s = (d + near) / step;
					else
						s = -((near - d) / step);
					v[k]       = rebuiltValue(p, s, top[c], near);
					symbol[k]  = s;
					predict[k] = p;
					e[k]       = v[k] - p;
				}
			}
			rebuilt[c] = v;
			error[c]   = e;

			// The multiples context aware coded (as packMixedDeltas, but the
			// contexts given the rebuilt errors).
			int[]   min      = new int[1];
			int[]   rank     = DeltaMapper.rankTable(symbol, min);
			int[][] previous = Arrays.copyOf(error, c);
			DeltaMapper.MixedModels           models = new DeltaMapper.MixedModels(rank.length, previous, xdim, n, true, true, shift);
			ArithmeticMapper.RangeEncoder     enc    = new ArithmeticMapper.RangeEncoder(n / 2);
			for(int k = 0; k < n; k++)
			{
				models.prediction = predict[k];
				models.encode(enc, k, rank[symbol[k] - min[0]], e, v);
			}
			byte[] coded = enc.finish();
			out.writeInt(v[0]);
			out.writeInt(min[0]);
			DeltaMapper.writeTable(out, rank);
			out.writeInt(coded.length);
			out.write(coded);
		}
		// The differences as the rest of the coding has them: plus top[0].
		for(int c = 1; c < count && differences; c++)
			for(int k = 0; k < n; k++)
				rebuilt[c][k] = rebuilt[c][k] + offset[c] + top[0];
		return bytes.toByteArray();
	}

	/**
	 * Decodes a band codeBand coded.
	 *
	 * @param in          the band's bytes
	 * @param count       the number of channels
	 * @param given       the reference every channel's fit uses, or null
	 * @param top         each channel's largest value
	 * @param xdim        the width
	 * @param ydim        the band's height
	 * @param near        the largest error kept
	 * @param radius      the fit's window radius
	 * @param differences whether the channels after the first were coded as their differences from it
	 * @param shift       the contexts' shift
	 * @param parallel    whether the fit splits each row across the cores (when there are fewer bands than cores)
	 * @return the band's channels (with differences, those after the first plus top[0], as codeBand gives them)
	 * @throws IOException if the bytes are short
	 */
	static int[][] decodeBand(DataInputStream in, int count, int[] given, int[] top, int xdim, int ydim, int near, int radius, boolean differences,
	                          int shift, boolean parallel) throws IOException
	{
		int     n       = xdim * ydim;
		int[][] rebuilt = new int[count][];
		int[][] error   = new int[count][];
		int[]   offset  = new int[count];
		for(int c = 0; c < count; c++)
		{
			if(differences && c > 0)
				offset[c] = in.readInt();
			int   init = in.readInt();
			DeltaMapper.MixedDeltas md = DeltaMapper.readMixedDeltas(in);
			md.shift = shift;
			int[] v    = new int[n];
			int[] e    = new int[n];
			int[] ref  = null;
			if(given != null)
				ref = given;
			else if(c > 0)
				ref = rebuilt[c - 1];
			v[0] = init;
			DeltaMapper.RowFit       fit = new DeltaMapper.RowFit(v, ref, xdim, radius, EVERY);
			DeltaMapper.MixedDecoder dec = new DeltaMapper.MixedDecoder(md, Arrays.copyOf(error, c), xdim, n, true, true);
			fit.start(1);
			for(int y = 0; y < ydim; y++)
			{
				if(y >= 1)
				{
					fit.moveTo(y, parallel);
					fit.solveRow(y, parallel);
				}
				for(int x = 0; x < xdim; x++)
				{
					int k = y * xdim + x;
					int p = prediction(fit, v, k, x, y, xdim, top[c], near);
					dec.next(k, e, v, p);               // the multiple, into e[k]
					v[k] = rebuiltValue(p, e[k], top[c], near);
					e[k] = v[k] - p;                    // the error as rebuilt, for the contexts
				}
			}
			rebuilt[c] = v;
			error[c]   = e;
		}
		for(int c = 1; c < count && differences; c++)
			for(int k = 0; k < n; k++)
				rebuilt[c][k] = rebuilt[c][k] + offset[c] + top[0];
		return rebuilt;
	}

	/**
	 * Codes channels in n bands with Near (codeBand), the bands at the
	 * same time.
	 *
	 * @param value       the channels
	 * @param given       the reference every channel's fit uses (codeBand), or null
	 * @param top         each channel's largest value
	 * @param xdim        the width
	 * @param ydim        the height
	 * @param near        the largest error kept
	 * @param radius      the fit's window radius
	 * @param n           the number of bands
	 * @param differences whether the channels after the first are coded as their differences from it (codeBand)
	 * @param shift       the contexts' shift (a deep image's: DeepImage.contextShift; 0 otherwise)
	 * @return the coded part, with the channels as rebuilt (as coded)
	 */
	static Part codePart(int[][] value, int[] given, int[] top, int xdim, int ydim, int near, int radius, int n, boolean differences, int shift)
	{
		int      count   = value.length;
		Part part    = new Part();
		part.xdim        = xdim;
		part.ydim        = ydim;
		part.near        = near;
		part.radius      = radius;
		part.shift       = shift;
		part.differences = differences;
		part.top         = top;
		part.band        = new byte[n][];
		part.rebuilt     = new int[count][xdim * ydim];
		ViewerSupport.parallel(n, b ->
		{
			int     y0   = SimpleWriter.bandStart(b, n, ydim);
			int     y1   = SimpleWriter.bandStart(b + 1, n, ydim);
			int[][] band = new int[count][];
			int[][] back = new int[count][];
			int[]   ref  = null;
			for(int c = 0; c < count; c++)
				band[c] = Arrays.copyOfRange(value[c], y0 * xdim, y1 * xdim);
			if(given != null)
				ref = Arrays.copyOfRange(given, y0 * xdim, y1 * xdim);
			try
			{
				part.band[b] = codeBand(band, ref, top, xdim, y1 - y0, near, radius, differences, shift, back, n < Runtime.getRuntime().availableProcessors());
			}
			catch(IOException e)
			{
				throw new UncheckedIOException(e);
			}
			for(int c = 0; c < count; c++)
				System.arraycopy(back[c], 0, part.rebuilt[c], y0 * xdim, back[c].length);
		});
		return part;
	}

	/**
	 * Decodes a part's bands (decodeBand), the bands at the same time.
	 *
	 * @param band        each band's bytes
	 * @param count       the number of channels
	 * @param given       the reference every channel's fit uses, or null
	 * @param top         each channel's largest value
	 * @param xdim        the width
	 * @param ydim        the height
	 * @param near        the largest error kept
	 * @param radius      the fit's window radius
	 * @param differences whether the channels after the first were coded as their differences from it
	 * @param shift       the contexts' shift
	 * @return the channels
	 */
	static int[][] decodePart(byte[][] band, int count, int[] given, int[] top, int xdim, int ydim, int near, int radius, boolean differences, int shift)
	{
		int     n       = band.length;
		int[][] channel = new int[count][xdim * ydim];
		ViewerSupport.parallel(n, b ->
		{
			int y0 = SimpleWriter.bandStart(b, n, ydim);
			int y1 = SimpleWriter.bandStart(b + 1, n, ydim);
			int[][] v;
			int[]   ref = null;
			if(given != null)
				ref = Arrays.copyOfRange(given, y0 * xdim, y1 * xdim);
			try
			{
				v = decodeBand(new DataInputStream(new ByteArrayInputStream(band[b])), count, ref, top, xdim, y1 - y0, near, radius, differences, shift,
				               n < Runtime.getRuntime().availableProcessors());
			}
			catch(IOException e)
			{
				throw new UncheckedIOException(e);
			}
			for(int c = 0; c < count; c++)
				System.arraycopy(v[c], 0, channel[c], y0 * xdim, v[c].length);
		});
		return channel;
	}

	/**
	 * YCoCg-R undone (LS_Reader2's): red, green and blue from Y, and Co and Cg
	 * (each plus 255), kept to 0 to 255.
	 *
	 * @param y  Y
	 * @param co Co plus 255
	 * @param cg Cg plus 255
	 * @return red, green, blue
	 */
	static int[][] fromYCoCg(int[] y, int[] co, int[] cg)
	{
		int   n     = y.length;
		int[] red   = new int[n];
		int[] green = new int[n];
		int[] blue  = new int[n];
		for(int k = 0; k < n; k++)
		{
			int o = co[k] - 255;
			int e = cg[k] - 255;
			int t = y[k] - (e >> 1);
			int g = e + t;
			int b = t - (o >> 1);
			int r = b + o;
			red[k]   = Math.max(0, Math.min(255, r));
			green[k] = Math.max(0, Math.min(255, g));
			blue[k]  = Math.max(0, Math.min(255, b));
		}
		return new int[][] {red, green, blue};
	}

	/**
	 * The colours (in source's order: the second, G, coded first) from
	 * G, and B - G and R - G as coded with differences (each plus max), kept
	 * to 0 to max.
	 *
	 * @param coded G, B - G plus max, R - G plus max
	 * @param max   the largest value
	 * @return the colours
	 */
	static int[][] colours(int[][] coded, int max)
	{
		int     n      = coded[0].length;
		int[]   g      = coded[0];
		int[][] colour = new int[3][];
		colour[0] = new int[n];
		colour[1] = g.clone();
		colour[2] = new int[n];
		for(int k = 0; k < n; k++)
		{
			colour[0][k] = Math.max(0, Math.min(max, coded[1][k] - max + g[k]));
			colour[2][k] = Math.max(0, Math.min(max, coded[2][k] - max + g[k]));
		}
		return colour;
	}

	/**
	 * Writes a file in the Generic 2 format: id FORMAT_ID, FORMAT_VERSION,
	 * width and height (unsigned shorts), the Color Resolution, the Pixel
	 * Resolution, the Chroma Resolution and the Chroma Color Resolution
	 * (bytes), Near and Chroma Near (unsigned shorts; bytes in version 1);
	 * each part's fit radius
	 * (a byte each: lumaRadius, then for Y, Co and Cg chromaRadius; Co and
	 * Cg's fits use Y as rebuilt, made their size); the number of
	 * bands n (a byte); per part (Y, then Co and Cg: an 8-bit image's, and
	 * in version 2 only with a Chroma Resolution above 0; or G, B-G and R-G) its n
	 * band lengths (ints); then the parts' bands (codeBand's layout). The
	 * parts' sizes: the Pixel Resolution's (getQuantizedSize), and Co and
	 * Cg's that made smaller again by the Chroma Resolution. Each channel's
	 * largest value (as coded) follows from the depth and the Color
	 * Resolutions: max = (2^depth - 1) &gt;&gt; the Color Resolution for G and
	 * Y, twice max for B-G and R-G (codeBand's differences), 510 &gt;&gt;
	 * the Chroma Color Resolution for Co and Cg.
	 *
	 * @param out          the stream
	 * @param part         the coded parts
	 * @param image_xdim   the image's width
	 * @param image_ydim   the image's height
	 * @param pixel_shift  the Color Resolution
	 * @param pixel_quant  the Pixel Resolution
	 * @param chroma       the Chroma Resolution
	 * @param chroma_shift the Chroma Color Resolution
	 * @param near         Near
	 * @param chroma_near  Chroma Near
	 * @throws IOException if the stream fails
	 */
	static void writeFile(DataOutputStream out, Part[] part, int image_xdim, int image_ydim, int pixel_shift, int pixel_quant,
	                      int chroma, int chroma_shift, int near, int chroma_near) throws IOException
	{
		out.writeByte(FORMAT_ID);
		out.writeByte(FORMAT_VERSION);
		out.writeShort(image_xdim);
		out.writeShort(image_ydim);
		out.writeByte(pixel_shift);
		out.writeByte(pixel_quant);
		out.writeByte(chroma);
		out.writeByte(chroma_shift);
		out.writeShort(near);
		out.writeShort(chroma_near);
		for(Part p : part)
			out.writeByte(p.radius);
		int n = part[0].band.length;
		out.writeByte(n);
		for(Part p : part)
			for(int b = 0; b < n; b++)
				out.writeInt(p.band[b].length);
		for(Part p : part)
			for(int b = 0; b < n; b++)
				out.write(p.band[b]);
	}
}
