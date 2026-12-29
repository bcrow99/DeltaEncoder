import java.awt.*;
import java.awt.event.*;
import java.awt.geom.AffineTransform;
import java.awt.image.*;
import java.io.*;
import javax.imageio.ImageIO;
import javax.swing.*;

// ViewerSupport version 1.0
//
// The window code shared by the writers and readers: an image window with
// zoom and scrolling, the HiDPI font fallback, image loading, slider
// dialogs and a few small helpers.
//
// One ViewerSupport is one window. The program exits when the last one
// closes.
public class ViewerSupport
{
	/** The file a writer's Save writes when no other is given (after the image, on the command line). */
	public static final String DEFAULT_OUTPUT = "foo";

	public static final double ZOOM_FACTOR = 1.25;
	public static final double ZOOM_MIN    = 0.05;
	public static final double ZOOM_MAX    = 32.0;

	// Largest dimension the file formats store (an unsigned short).
	public static final int MAX_DIM = 65535;

	// Set by applyHiDpiFontScaleIfNeeded() at startup (1.0 = no override).
	// Scales the allowances for window borders and sets the 100% zoom level.
	public static double hidpi_scale = 1.0;

	private static int open_windows = 0;
	private static int next_offset  = 0;

	public final JFrame      frame;
	public final JScrollPane scroll_pane;

	private final Canvas  canvas;
	private final String  title;
	private final int     xdim, ydim;
	private BufferedImage image;
	private BufferedImage scaled;   // image at zoom_scale, cached when zoom_scale < 1
	private String        status;   // shown in the title instead of the zoom level
	private double        zoom_scale;

	// ---- Startup ------------------------------------------------------------

	// HiDPI font-scale fallback. Java detects HiDPI scaling itself on Windows
	// (so this is a no-op there); on Linux/X11 it often misses it and renders
	// at an assumed 96 DPI. This detects that case and scales the Swing
	// fonts to match. Must run before any Swing component is created.
	public static void applyHiDpiFontScaleIfNeeded()
	{
		double scale = detectMissingUiScale();
		hidpi_scale  = scale;
		if(scale <= 1.01) return;

		UIDefaults defaults = UIManager.getLookAndFeelDefaults();
		for(Object key : new java.util.Vector<Object>(defaults.keySet()))
		{
			Object value = defaults.get(key);
			if(value instanceof Font)
			{
				Font scaled_font = ((Font) value).deriveFont((float)(((Font) value).getSize() * scale));
				defaults.put(key, scaled_font);
				UIManager.put(key, scaled_font);
			}
		}
	}

	// The extra UI scale to apply on top of Java's own, or 1.0 if none is
	// needed. Checked in order: Java's own transform (> 1 means Java already
	// handled it), GDK_SCALE, Xft.dpi, then Toolkit.getScreenResolution(),
	// which is least reliable (it can report a hardcoded 96 DPI).
	private static double detectMissingUiScale()
	{
		try
		{
			GraphicsConfiguration gc = GraphicsEnvironment.getLocalGraphicsEnvironment()
				.getDefaultScreenDevice().getDefaultConfiguration();
			if(gc.getDefaultTransform().getScaleX() > 1.01) return 1.0;

			String gdk_scale = System.getenv("GDK_SCALE");
			if(gdk_scale != null)
			{
				try { double s = Double.parseDouble(gdk_scale.trim()); if(s >= 1.25) return s; }
				catch(NumberFormatException e) { }
			}

			Object xft_dpi = Toolkit.getDefaultToolkit().getDesktopProperty("gnome.Xft/DPI");
			if(xft_dpi instanceof Integer)
			{
				double s = ((Integer) xft_dpi) / 1024.0 / 96.0;   // the value is DPI*1024
				if(s >= 1.25) return s;
			}

			double s = Toolkit.getDefaultToolkit().getScreenResolution() / 96.0;
			return (s >= 1.25) ? s : 1.0;
		}
		catch(Exception e)
		{
			return 1.0;   // never let detection break startup
		}
	}

	// Reads any image ImageIO can read, as TYPE_INT_RGB (alpha is dropped;
	// gray images keep their sample values; a JPEG's embedded colour profile
	// is ignored, see withoutIccProfile). Throws IOException with a message
	// for the user if the file can't be used.
	public static BufferedImage readImage(String filename) throws IOException
	{
		byte[] data = java.nio.file.Files.readAllBytes(new File(filename).toPath());
		BufferedImage src = ImageIO.read(new ByteArrayInputStream(withoutIccProfile(data)));
		if(src == null) throw new IOException(filename + " is not an image format Java can read.");
		int w = src.getWidth(), h = src.getHeight();
		if(w < DeltaMapper.MIN_DIM || h < DeltaMapper.MIN_DIM)
			throw new IOException(filename + " is " + w + " x " + h + "; images must be at least "
				+ DeltaMapper.MIN_DIM + " x " + DeltaMapper.MIN_DIM + ".");
		if(w > MAX_DIM || h > MAX_DIM)
			throw new IOException(filename + " is " + w + " x " + h + "; the largest supported dimension is " + MAX_DIM + ".");

		int[] pixel = new int[w * h];
		if(src.getType() == BufferedImage.TYPE_BYTE_GRAY)
		{
			Raster raster = src.getRaster();
			int[] gray = raster.getSamples(0, 0, w, h, 0, (int[]) null);
			for(int k = 0; k < pixel.length; k++) pixel[k] = (gray[k] << 16) | (gray[k] << 8) | gray[k];
		}
		else src.getRGB(0, 0, w, h, pixel, 0, w);

		return makeImage(pixel, w, h);
	}

	// A JPEG with its ICC profile segments (APP2 "ICC_PROFILE") removed;
	// anything else unchanged. ImageIO converts a JPEG with a profile (e.g.
	// Adobe RGB, which Photoshop and many cameras write) to sRGB; without
	// it the stored values are read as they are, as the Python version
	// (OpenCV) reads them. Only the segments before the scan are examined.
	static byte[] withoutIccProfile(byte[] data)
	{
		if(data.length < 4 || (data[0] & 0xff) != 0xff || (data[1] & 0xff) != 0xd8) return data;
		ByteArrayOutputStream out = new ByteArrayOutputStream(data.length);
		out.write(data, 0, 2);
		int k = 2;
		boolean removed = false;
		while(k + 4 <= data.length && (data[k] & 0xff) == 0xff)
		{
			int marker = data[k + 1] & 0xff;
			if(marker == 0xda || marker == 0xd9) break;              // start of scan, end of image
			int length = ((data[k + 2] & 0xff) << 8) | (data[k + 3] & 0xff);
			if(length < 2 || k + 2 + length > data.length) return data;
			boolean icc = marker == 0xe2 && length >= 13
				&& new String(data, k + 4, 11, java.nio.charset.StandardCharsets.US_ASCII).equals("ICC_PROFILE");
			if(icc) removed = true; else out.write(data, k, 2 + length);
			k += 2 + length;
		}
		if(!removed) return data;
		out.write(data, k, data.length - k);
		return out.toByteArray();
	}

	// Prints the message and shows it in a dialog (when there is a screen).
	public static void showError(Component parent, String message)
	{
		System.out.println(message);
		if(!GraphicsEnvironment.isHeadless())
			JOptionPane.showMessageDialog(parent, message, "Error", JOptionPane.ERROR_MESSAGE);
	}

	// Greys out a window's controls while it's busy (an Apply coding on a
	// thread of its own), and gives them back after: its menus, and every
	// control in the dialogs it owns (the sliders' and the like), with the
	// busy cursor over the window. Only what was enabled is greyed out, and
	// only that is enabled again, so a control disabled for its own reasons
	// stays disabled.
	public static void setBusy(JFrame frame, boolean busy)
	{
		JRootPane root     = frame.getRootPane();
		String    key      = "ViewerSupport.busy";
		Object    disabled = root.getClientProperty(key);
		if(busy)
		{
			if(disabled != null) return;
			java.util.List<Component> greyed = new java.util.ArrayList<>();
			JMenuBar bar = frame.getJMenuBar();
			if(bar != null)
				for(int i = 0; i < bar.getMenuCount(); i++)
					greyOut(bar.getMenu(i), greyed);
			for(Window owned : frame.getOwnedWindows())
				if(owned instanceof JDialog)
					greyOutAll(((JDialog) owned).getContentPane(), greyed);
			root.putClientProperty(key, greyed);
			frame.setCursor(Cursor.getPredefinedCursor(Cursor.WAIT_CURSOR));
		}
		else
		{
			if(disabled == null) return;
			@SuppressWarnings("unchecked")
			java.util.List<Component> greyed = (java.util.List<Component>) disabled;
			for(Component c : greyed)
				c.setEnabled(true);
			root.putClientProperty(key, null);
			frame.setCursor(Cursor.getDefaultCursor());
		}
	}

	// Whether setBusy has greyed out a window's controls.
	public static boolean isBusy(JFrame frame)
	{
		return frame.getRootPane().getClientProperty("ViewerSupport.busy") != null;
	}

	// Disables a control if it's enabled, noting it in greyed.
	private static void greyOut(Component c, java.util.List<Component> greyed)
	{
		if(c == null || !c.isEnabled()) return;
		c.setEnabled(false);
		greyed.add(c);
	}

	// Disables a container's controls (all the way down), noting each in greyed.
	private static void greyOutAll(Container container, java.util.List<Component> greyed)
	{
		for(Component c : container.getComponents())
		{
			if(c instanceof JLabel) continue;
			if(c instanceof Container && ((Container) c).getComponentCount() > 0 && !(c instanceof JSpinner))
				greyOutAll((Container) c, greyed);
			else
				greyOut(c, greyed);
		}
	}

	// For a window that failed to open: exits if no other window is open.
	public static void exitIfNoWindows()
	{
		if(open_windows == 0) System.exit(1);
	}

	// ---- Small helpers --------------------------------------------------------

	// Formats a nanosecond duration with 3 decimals in the smallest unit that
	// keeps the whole part under 1000, e.g. "543.210 usecs".
	public static String formatDuration(long nanos)
	{
		String[] units    = { "ns", "usecs", "ms", "secs", "min" };
		double[] divisors = { 1.0, 1e3, 1e6, 1e9, 60e9 };

		int idx = units.length - 1;
		for(int i = 0; i < units.length; i++)
			if(nanos / divisors[i] < 1000.0) { idx = i; break; }

		double value = nanos / divisors[idx];
		if(value >= 999.9995 && idx < units.length - 1) value = nanos / divisors[++idx];
		return String.format("%.3f %s", value, units[idx]);
	}

	// Runs r on the Swing thread and waits for it (directly if already there).
	public static void runOnEdt(Runnable r)
	{
		if(SwingUtilities.isEventDispatchThread()) { r.run(); return; }
		try { SwingUtilities.invokeAndWait(r); }
		catch(java.lang.reflect.InvocationTargetException e) { throw new RuntimeException(e.getCause()); }
		catch(InterruptedException e) { Thread.currentThread().interrupt(); }
	}

	// Puts packed pixels (0xRRGGBB, as setRGB takes them) into a w x h image.
	// setRGB converts each pixel through the image's colour model, one at a
	// time; a TYPE_INT_RGB image holds a pixel's low 24 bits as they are
	// (what setRGB stores), so for one of those they're copied straight into
	// its own array, masked to 24 bits. Any other image gets setRGB.
	public static void setPixels(BufferedImage image, int[] pixel)
	{
		int w = image.getWidth(), h = image.getHeight();
		if(image.getType() != BufferedImage.TYPE_INT_RGB || !(image.getRaster().getDataBuffer() instanceof DataBufferInt))
		{
			image.setRGB(0, 0, w, h, pixel, 0, w);
			return;
		}
		int[] p = ((DataBufferInt) image.getRaster().getDataBuffer()).getData();
		for(int k = 0; k < w * h; k++) p[k] = pixel[k] & 0xFFFFFF;
	}

	// A new TYPE_INT_RGB image of packed pixels (setPixels).
	public static BufferedImage makeImage(int[] pixel, int w, int h)
	{
		BufferedImage image = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
		setPixels(image, pixel);
		return image;
	}

	// A new TYPE_INT_RGB image of three channels, each shifted left by
	// pixel_shift: the pixels DeltaMapper.getPixel packs (first channel in
	// the high byte), written straight into the image's own array (masked to
	// 24 bits, as setRGB would store them), in bands of rows in parallel:
	// no pixel array of its own and no copy afterwards.
	public static BufferedImage makeImage(int[] first, int[] second, int[] third, int w, int h, int pixel_shift)
	{
		BufferedImage image = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
		int[] p = ((DataBufferInt) image.getRaster().getDataBuffer()).getData();
		int high = pixel_shift + 16, middle = pixel_shift + 8, low = pixel_shift;
		int parts = Math.max(1, Math.min(h, Runtime.getRuntime().availableProcessors()));
		parallel(parts, part ->
		{
			int start = (int) ((long) h * part / parts) * w, end = (int) ((long) h * (part + 1) / parts) * w;
			for(int k = start; k < end; k++)
				p[k] = ((first[k] << high) + (second[k] << middle) + (third[k] << low)) & 0xFFFFFF;
		});
		return image;
	}

	// How many bands of a least-squares coding (SimpleReader, SimpleReader2,
	// HuffmanReader) a reader decodes at the same time: one for each 6
	// processors, rounded up, at most bands. Each band's channels have threads
	// of their own and solve their fits on the cores too, so with more bands
	// at once their threads take turns on the same processors, each turn
	// bringing another band's fits back into the caches, and waiting threads
	// wake each other more often. Measured with NativeReader (the same
	// decoding, in C): with all of a 64-band file's bands at once, LS
	// decoding was up to 3 times slower than in 1 band (16 threads, Windows)
	// and a quarter slower (4, Linux); one band for each 6 processors was
	// fastest, or close, of one for each 3, 6 and 12 on a Ryzen 7 5700G (8
	// cores, 16 threads).
	public static int lsBandsAtOnce(int bands)
	{
		int cores = Runtime.getRuntime().availableProcessors();
		return Math.max(1, Math.min(bands, (cores + 5) / 6));
	}

	// Starts at_once threads that run body(0), body(1), ... body(bands - 1)
	// between them, in order: each takes the next band when it's done with
	// one (so the bands are decoded in the order a file holds them, and can
	// start while the later ones are still being read). Returns the threads,
	// to join.
	public static Thread[] startBandThreads(int bands, int at_once, java.util.function.IntConsumer body)
	{
		java.util.concurrent.atomic.AtomicInteger next = new java.util.concurrent.atomic.AtomicInteger();
		Thread[] thread = new Thread[at_once];
		for(int t = 0; t < at_once; t++)
		{
			thread[t] = new Thread(() -> { for(int b = next.getAndIncrement(); b < bands; b = next.getAndIncrement()) body.accept(b); });
			thread[t].start();
		}
		return thread;
	}

	// Runs body(0..bands-1), at_once at a time, in order (startBandThreads),
	// and waits for them; exceptions reach the caller.
	public static void forBands(int bands, int at_once, java.util.function.IntConsumer body)
	{
		java.util.concurrent.atomic.AtomicInteger next = new java.util.concurrent.atomic.AtomicInteger();
		parallel(at_once, t -> { for(int b = next.getAndIncrement(); b < bands; b = next.getAndIncrement()) body.accept(b); });
	}

	// The codings (or decodings) that have run in this Java process, by name
	// (e.g. "GenericWriter Avg Huffman"): see printRunTimes.
	private static final java.util.Set<String> ran = java.util.Collections.synchronizedSet(new java.util.HashSet<>());

	// Prints the times of the two runs of a coding (or a decoding) that key
	// names, and returns whether it printed their average. first and second
	// are each run's time, both a single timing of the two runs together. The
	// first time it runs in this Java process, Java compiles its code while
	// it runs (the JIT starts it interpreted, and compiles the busy methods
	// along the way), so the first run is printed on its own, and the second,
	// compiled, as the run time. Every time after that both runs are
	// compiled, so the run time printed is the single timing of the two,
	// halved: less noise than either run alone.
	public static boolean printRunTimes(String key, long first, long second, long both)
	{
		if(ran.add(key))
		{
			System.out.println("First run (includes JIT warm-up): " + formatDuration(first));
			System.out.println("Run time:                         " + formatDuration(second));
			return false;
		}
		System.out.println("Run time (2 runs timed, halved):  " + formatDuration(both / 2));
		return true;
	}

	// Runs body(0..n-1) on the shared pool; exceptions reach the caller.
	public static void parallel(int n, java.util.function.IntConsumer body)
	{
		java.util.stream.IntStream.range(0, n).parallel().forEach(body);
	}

	// body(0..n-1): in order when in_order (e.g. block-map channels, which
	// predict from the one before), else in parallel.
	public static void channels(boolean in_order, int n, java.util.function.IntConsumer body)
	{
		if(in_order) for(int i = 0; i < n; i++) body.accept(i);
		else parallel(n, body);
	}

	// A menu item that opens a small dialog with a slider (lo..hi) and its
	// value. onChange gets every new value. If ref is given, ref[0] is set to
	// the slider so the caller can move it.
	public static JMenuItem makeSliderDialog(JFrame parent, String title, int lo, int hi, int init,
	                                         java.util.function.IntConsumer onChange, JSlider[] ref)
	{
		return makeSliderDialog(parent, title, lo, hi, init, onChange, ref, null);
	}

	/**
	 * makeSliderDialog's dialog with a line under the slider saying what its
	 * value means (meaning's text for the value, such as "50%: 1024 x 1024"),
	 * redone as the slider moves and each time the dialog opens.
	 *
	 * @param parent   the window the dialog belongs to
	 * @param title    the menu item's and the dialog's title
	 * @param lo       the slider's lowest value
	 * @param hi       its highest
	 * @param init     its value to start with
	 * @param onChange gets its every new value
	 * @param ref      if given, gets the slider (ref[0])
	 * @param meaning  the text for a value, or null for no line
	 * @return the menu item that opens the dialog
	 */
	public static JMenuItem makeSliderDialog(JFrame parent, String title, int lo, int hi, int init,
	                                         java.util.function.IntConsumer onChange, JSlider[] ref,
	                                         java.util.function.IntFunction<String> meaning)
	{
		JMenuItem  item   = new JMenuItem(title);
		JDialog    dialog = new JDialog(parent, title);
		JSlider    slider = new JSlider(lo, hi, init);
		JTextField field  = new JTextField(3);
		JLabel     says   = new JLabel(" ");
		if(ref != null) ref[0] = slider;
		field.setText(" " + init + " ");
		says.setBorder(BorderFactory.createEmptyBorder(2, 8, 6, 8));
		Runnable explain = () ->
		{
			if(meaning == null) return;
			says.setText(meaning.apply(slider.getValue()));
			if(dialog.isVisible()) dialog.pack();
		};
		slider.addChangeListener(e -> { int v = slider.getValue(); field.setText(" " + v + " "); onChange.accept(v); explain.run(); });
		JPanel panel = new JPanel(new BorderLayout());
		panel.add(slider, BorderLayout.CENTER);
		panel.add(field, BorderLayout.EAST);
		if(meaning != null)
			panel.add(says, BorderLayout.SOUTH);
		dialog.add(panel);
		item.addActionListener(e ->
		{
			explain.run();
			Point p = parent.getLocation();
			dialog.setLocation(p.x, p.y - 60);
			dialog.pack();
			dialog.setVisible(true);
		});
		return item;
	}

	// A menu item that opens a small dialog with a slider (lo..hi) and its
	// value for each of labels, one below the other, each labelled.
	// onChange[i] gets slider i's every new value. ref, if given, gets the
	// sliders so the caller can move them.
	public static JMenuItem makeSlidersDialog(JFrame parent, String title, String[] labels, int lo, int hi, int[] init,
	                                          java.util.function.IntConsumer[] onChange, JSlider[] ref)
	{
		JMenuItem item   = new JMenuItem(title);
		JDialog   dialog = new JDialog(parent, title);
		JPanel    panel  = new JPanel(new GridBagLayout());
		for(int i = 0; i < labels.length; i++)
		{
			JSlider    slider = new JSlider(lo, hi, init[i]);
			JTextField field  = new JTextField(3);
			java.util.function.IntConsumer on = onChange[i];
			if(ref != null) ref[i] = slider;
			field.setText(" " + init[i] + " ");
			slider.addChangeListener(e -> { int v = slider.getValue(); field.setText(" " + v + " "); on.accept(v); });
			GridBagConstraints g = new GridBagConstraints();
			g.gridy = i; g.insets = new Insets(2, 6, 2, 6);
			g.gridx = 0; g.anchor = GridBagConstraints.WEST; panel.add(new JLabel(labels[i]), g);
			g.gridx = 1; g.fill = GridBagConstraints.HORIZONTAL; g.weightx = 1; panel.add(slider, g);
			g.gridx = 2; g.fill = GridBagConstraints.NONE; g.weightx = 0; panel.add(field, g);
		}
		dialog.add(panel);
		item.addActionListener(e ->
		{
			Point p = parent.getLocation();
			dialog.setLocation(p.x, p.y - 60);
			dialog.pack();
			dialog.setVisible(true);
		});
		return item;
	}

	// A menu item that opens a small dialog with a number field and up/down
	// arrows (lo..hi). onChange gets every new value.
	public static JMenuItem makeSpinnerDialog(JFrame parent, String title, int lo, int hi, int init,
	                                          java.util.function.IntConsumer onChange)
	{
		return makeSpinnerDialog(parent, title, lo, hi, init, onChange, null);
	}

	// As above; if ref is given, ref[0] is set to the spinner so the caller
	// can change its value.
	public static JMenuItem makeSpinnerDialog(JFrame parent, String title, int lo, int hi, int init,
	                                          java.util.function.IntConsumer onChange, JSpinner[] ref)
	{
		JMenuItem item    = new JMenuItem(title);
		JDialog   dialog  = new JDialog(parent, title);
		JSpinner  spinner = new JSpinner(new SpinnerNumberModel(init, lo, hi, 1));
		if(ref != null) ref[0] = spinner;
		spinner.addChangeListener(e -> onChange.accept((Integer) spinner.getValue()));
		JPanel panel = new JPanel();
		panel.add(new JLabel(title + ":"));
		panel.add(spinner);
		dialog.add(panel);
		item.addActionListener(e ->
		{
			Point p = parent.getLocation();
			dialog.setLocation(p.x, p.y - 60);
			dialog.pack();
			dialog.setVisible(true);
		});
		return item;
	}

	// A menu item that opens a small dialog of radio buttons, one per name.
	// onChange gets the index of the button chosen.
	public static JMenuItem makeRadioDialog(JFrame parent, String title, String[] names, int init,
	                                        java.util.function.IntConsumer onChange)
	{
		return makeRadioDialog(parent, title, names, init, onChange, null);
	}

	// As above; if buttons is given (length names.length) it receives the
	// radio buttons so the caller can change the selection.
	public static JMenuItem makeRadioDialog(JFrame parent, String title, String[] names, int init,
	                                        java.util.function.IntConsumer onChange, JRadioButton[] buttons)
	{
		JMenuItem   item   = new JMenuItem(title);
		JDialog     dialog = new JDialog(parent, title);
		JPanel      panel  = new JPanel(new GridLayout(names.length, 1, 4, 4));
		ButtonGroup group  = new ButtonGroup();
		for(int i = 0; i < names.length; i++)
		{
			final int index = i;
			JRadioButton button = new JRadioButton(names[i], i == init);
			if(buttons != null) buttons[i] = button;
			button.addActionListener(e -> onChange.accept(index));
			group.add(button);
			panel.add(button);
		}
		panel.setBorder(BorderFactory.createEmptyBorder(8, 12, 8, 12));
		dialog.add(panel);
		item.addActionListener(e ->
		{
			Point p = parent.getLocation();
			dialog.setLocation(p.x, p.y - 60);
			dialog.pack();
			dialog.setVisible(true);
		});
		return item;
	}

	// ---- The image window ---------------------------------------------------

	// A window titled `title` for an xdim x ydim image, sized to fit 70% of
	// the screen. Add menus to frame's menu bar (see makeViewMenu), then
	// call show().
	public ViewerSupport(String title, int xdim, int ydim)
	{
		this.title = title;
		this.xdim  = xdim;
		this.ydim  = ydim;

		Dimension screen = Toolkit.getDefaultToolkit().getScreenSize();
		int max_w = (int)(screen.width * 0.70) - (int)(40 * hidpi_scale);
		int max_h = (int)(screen.height * 0.70) - (int)(80 * hidpi_scale);
		zoom_scale = Math.min(hidpi_scale, Math.min((double) max_w / xdim, (double) max_h / ydim));

		canvas      = new Canvas();
		scroll_pane = new JScrollPane(canvas, JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED, JScrollPane.HORIZONTAL_SCROLLBAR_AS_NEEDED);
		scroll_pane.getVerticalScrollBar().setUnitIncrement(16);
		scroll_pane.getHorizontalScrollBar().setUnitIncrement(16);
		scroll_pane.addMouseWheelListener(e ->
		{
			if(!e.isControlDown()) { scroll_pane.dispatchEvent(e); return; }
			Point mouse = e.getPoint();
			zoomAround(e.getWheelRotation() < 0 ? ZOOM_FACTOR : 1.0 / ZOOM_FACTOR, mouse.x, mouse.y);
		});

		frame = new JFrame();
		frame.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
		frame.addWindowListener(new WindowAdapter()
		{
			public void windowClosing(WindowEvent e) { frame.dispose(); if(--open_windows == 0) System.exit(0); }
		});
		frame.getContentPane().add(scroll_pane, BorderLayout.CENTER);
		frame.setJMenuBar(new JMenuBar());
		updateTitle();
	}

	// Sizes the window to the image, places it (each new window a little
	// offset from the last) and shows it.
	public void show()
	{
		Dimension screen = Toolkit.getDefaultToolkit().getScreenSize();
		frame.setSize(Math.min((int)(xdim * zoom_scale) + (int)(40 * hidpi_scale), (int)(screen.width * 0.70)),
		              Math.min((int)(ydim * zoom_scale) + (int)(80 * hidpi_scale), (int)(screen.height * 0.70)));
		int offset = next_offset;
		next_offset = (offset + 30) % 270;
		frame.setLocation((screen.width - frame.getWidth()) / 2 + offset, (screen.height - frame.getHeight()) / 2 + offset);
		open_windows++;
		frame.setVisible(true);
	}

	public JMenu makeViewMenu()
	{
		JMenu menu = new JMenu("View");
		menu.add(menuItem("Zoom In",            KeyEvent.VK_EQUALS, () -> zoomBy(ZOOM_FACTOR)));
		menu.add(menuItem("Zoom Out",           KeyEvent.VK_MINUS,  () -> zoomBy(1.0 / ZOOM_FACTOR)));
		menu.add(menuItem("Fit to Window",      KeyEvent.VK_0,      () -> fitToWindow()));
		menu.add(menuItem("Actual Size (100%)", KeyEvent.VK_1,      () -> setZoom(hidpi_scale)));
		return menu;
	}

	private static JMenuItem menuItem(String name, int key, Runnable action)
	{
		JMenuItem item = new JMenuItem(name);
		item.setAccelerator(KeyStroke.getKeyStroke(key, InputEvent.CTRL_DOWN_MASK));
		item.addActionListener(e -> action.run());
		return item;
	}

	// Enables or disables every menu except View (e.g. while a background
	// job runs that Apply or Save must not overlap).
	public void setMenusEnabled(boolean enabled)
	{
		JMenuBar bar = frame.getJMenuBar();
		for(int i = 0; i < bar.getMenuCount(); i++)
		{
			JMenu menu = bar.getMenu(i);
			if(menu != null && !menu.getText().equals("View")) menu.setEnabled(enabled);
		}
	}

	public void setImage(BufferedImage image)
	{
		this.image  = image;
		this.scaled = null;
		canvas.repaint();
	}

	// Shown in the title in place of the zoom level; null shows the zoom.
	public void setStatus(String status)
	{
		this.status = status;
		updateTitle();
	}

	// Zooms so the whole image fits the window (at most 100%), then shrinks
	// the window if it is larger than the image needs.
	public void fitAndShrink()
	{
		Dimension fit = scroll_pane.getViewport().getSize();
		if(fit.width > 0 && fit.height > 0)
			setZoom(Math.min(hidpi_scale, Math.min((double) fit.width / xdim, (double) fit.height / ydim)));
		Dimension view   = scroll_pane.getViewport().getSize();
		Dimension screen = Toolkit.getDefaultToolkit().getScreenSize();
		int extra_w = frame.getWidth() - view.width, extra_h = frame.getHeight() - view.height;
		frame.setSize(Math.min((int)(xdim * zoom_scale) + extra_w, (int)(screen.width * 0.70)),
		              Math.min((int)(ydim * zoom_scale) + extra_h, (int)(screen.height * 0.70)));
	}

	public void fitToWindow()
	{
		Dimension view = scroll_pane.getViewport().getSize();
		if(view.width > 0 && view.height > 0) setZoom(Math.min((double) view.width / xdim, (double) view.height / ydim));
	}

	public void zoomBy(double factor)
	{
		Dimension view = scroll_pane.getViewport().getSize();
		zoomAround(factor, view.width / 2, view.height / 2);
	}

	public void setZoom(double zoom)
	{
		zoom_scale = Math.max(ZOOM_MIN, Math.min(ZOOM_MAX, zoom));
		scaled     = null;
		canvas.revalidate();
		canvas.repaint();
		updateTitle();
	}

	// Zooms keeping the image point under (x, y) -- viewport coordinates --
	// in place.
	private void zoomAround(double factor, int x, int y)
	{
		double old  = zoom_scale;
		double zoom = Math.max(ZOOM_MIN, Math.min(ZOOM_MAX, zoom_scale * factor));
		if(zoom == old) return;
		JViewport viewport = scroll_pane.getViewport();
		Point     position = viewport.getViewPosition();
		double    r        = zoom / old;
		setZoom(zoom);
		scroll_pane.validate();
		viewport.setViewPosition(new Point(Math.max(0, (int)((position.x + x) * r) - x), Math.max(0, (int)((position.y + y) * r) - y)));
	}

	private void updateTitle()
	{
		frame.setTitle(title + "  [" + (status != null ? status : Math.round(zoom_scale * 100) + "%") + "]");
	}

	// Draws the image at zoom_scale. Below 100% a scaled copy is cached (it
	// is smaller than the image); above, the visible part is scaled while
	// drawing, so zooming in never allocates a huge image.
	private class Canvas extends JPanel
	{
		Canvas() { setOpaque(true); }

		@Override public Dimension getPreferredSize()
		{
			return new Dimension(Math.max(1, (int)(xdim * zoom_scale)), Math.max(1, (int)(ydim * zoom_scale)));
		}

		@Override protected void paintComponent(Graphics g)
		{
			super.paintComponent(g);
			BufferedImage src = image;
			if(src == null) return;
			int w = Math.max(1, (int)(xdim * zoom_scale)), h = Math.max(1, (int)(ydim * zoom_scale));
			if(zoom_scale == 1.0) { g.drawImage(src, 0, 0, null); return; }
			if(zoom_scale < 1.0)
			{
				if(scaled == null || scaled.getWidth() != w || scaled.getHeight() != h)
				{
					AffineTransform t = AffineTransform.getScaleInstance(zoom_scale, zoom_scale);
					scaled = new AffineTransformOp(t, AffineTransformOp.TYPE_BILINEAR).filter(src, new BufferedImage(w, h, src.getType()));
				}
				g.drawImage(scaled, 0, 0, null);
				return;
			}
			Graphics2D g2 = (Graphics2D) g.create();
			g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
			g2.drawImage(src, 0, 0, w, h, null);
			g2.dispose();
		}
	}
}
