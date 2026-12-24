import java.awt.Color;
import java.awt.FileDialog;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import javax.swing.BorderFactory;
import javax.swing.BoxLayout;
import javax.swing.ButtonGroup;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JDialog;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JMenu;
import javax.swing.JMenuBar;
import javax.swing.JMenuItem;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JRadioButton;
import javax.swing.KeyStroke;
import javax.swing.SwingUtilities;
import javax.swing.WindowConstants;

/**
 * Raw camera files (Sony ARW, ArwReader; DNG, DngReader) into 16-bit PNGs
 * (ArwDemosaic.convert, DngDemosaic.convert), in windows or from the command
 * line, one file or a folder of them.
 * <p>
 * In windows: java Demosaicer [file.ARW | file.dng]. A raw file chosen (or
 * named) is read and shown in a window of its own, upright, in sRGB with the
 * camera's white balance. File &gt; Save... asks which values to write (the
 * camera's colours as they are, white-balanced, sRGB, or sRGB in 8 bits), whether to turn the
 * image upright (as the camera says it was held), and where, then writes the
 * PNG; File &gt; Open... opens another file in another window; File &gt;
 * Convert Folder... converts every ARW and DNG in a folder (the same
 * questions, and a folder for the PNGs), in a window of its own that shows
 * how far it has got. What's done is shown in the windows' titles and
 * printed.
 * <p>
 * From the command line: java Demosaicer in out [--white-balance | --srgb |
 * --srgb8] [--as-stored]. in is a raw file or a folder of them, out the PNG to write
 * or a folder for the PNGs (made if it isn't there). By default the camera's
 * own linear colours, turned upright; --white-balance also applies the
 * camera's white balance; --srgb gives standard sRGB, and --srgb8 the same
 * in 8 bits (as a JPEG holds); --as-stored leaves the
 * image as the sensor recorded it.
 * <p>
 * A folder's PNGs are named after the raw files: name.png, name_wb.png
 * (white-balanced), name_srgb.png or name_srgb8.png.
 */
public class Demosaicer
{
    private final ViewerSupport view;
    private final RawFile raw;
    private static int output = ArwDemosaic.CAMERA;   // the last choices, for the next time
    private static boolean upright = true;
    private boolean busy;

    /**
     * Opens a window (with the raw file named, or a choice of what to do),
     * or converts from the command line.
     *
     * @param args nothing, a raw file, or (from the command line) in, out and options
     */
    public static void main(String[] args)
    {
        if (args.length >= 2)
        {
            System.exit(commandLine(args));
            return;
        }
        ViewerSupport.applyHiDpiFontScaleIfNeeded();
        if (args.length == 1)
            open(args[0], null);
        else
            SwingUtilities.invokeLater(Demosaicer::launcher);
    }

    // ------------------------------------------------------------ raw files

    /** A raw file as read: an ARW or a DNG, with what the windows need of either. */
    static final class RawFile
    {
        final String path;
        final ArwReader arw;   // one of these
        final DngReader dng;

        private RawFile(String path, ArwReader arw, DngReader dng)
        {
            this.path = path;
            this.arw = arw;
            this.dng = dng;
        }

        /** Whether a file's name says it's a raw file this reads. */
        static boolean isRaw(String name)
        {
            String lower = name.toLowerCase(Locale.ROOT);
            return lower.endsWith(".arw") || lower.endsWith(".dng");
        }

        /** Reads a raw file: a DNG by its name, anything else as an ARW. */
        static RawFile read(String path) throws IOException
        {
            if (path.toLowerCase(Locale.ROOT).endsWith(".dng"))
                return new RawFile(path, null, DngReader.read(path));
            return new RawFile(path, ArwReader.read(path), null);
        }

        String model() { return arw != null ? arw.model : (dng.make + " " + dng.model).trim(); }
        double[] whiteBalance() { return arw != null ? arw.whiteBalance : dng.whiteBalance; }
        int orientation() { return arw != null ? arw.orientation : dng.orientation; }
        int width() { return arw != null ? arw.cropWidth : dng.cropWidth; }
        int height() { return arw != null ? arw.cropHeight : dng.cropHeight; }

        /** The matrix from white-balanced camera colours to linear sRGB, or null if there's none. */
        double[][] srgbFromCamera()
        {
            if (arw != null)
                return ArwDemosaic.srgbFromCamera(arw.model);
            return dng.cameraFromXyz != null ? ArwDemosaic.srgbFromCamera(dng.cameraFromXyz) : null;
        }

        /** What it is, in a few words. */
        String about()
        {
            String kind = arw != null ? "ARW" : dng.isMosaic() ? "DNG, colour mosaic" : "DNG, linear raw";
            boolean sideways = ArwDemosaic.turnsSideways(orientation());
            return String.format("%s (%s), %d x %d%s", model(), kind, sideways ? height() : width(), sideways ? width() : height(),
                    orientation() != 1 ? " upright" : "");
        }

        /** Writes the PNG (ArwDemosaic.convert or DngDemosaic.convert). */
        String convert(String png, int which, boolean turn) throws IOException
        {
            return arw != null ? ArwDemosaic.convert(arw, png, which, turn) : DngDemosaic.convert(dng, png, which, turn);
        }

        /**
         * The preview: sRGB with the camera's white balance, cut to 8 bits,
         * upright (the camera's own colours with the sRGB curve if there's
         * no colour matrix).
         */
        BufferedImage preview()
        {
            double[][] matrix = srgbFromCamera();
            if (matrix == null)
                matrix = new double[][] {{1, 0, 0}, {0, 1, 0}, {0, 0, 1}};
            short[][] rgb = arw != null ? ArwDemosaic.demosaic(arw, arw.whiteBalance, matrix)
                                        : DngDemosaic.demosaic(dng, dng.whiteBalance, matrix);
            int w = width(), h = height();
            rgb = ArwDemosaic.orient(rgb, w, h, orientation());
            if (ArwDemosaic.turnsSideways(orientation()))
            {
                int t = w;
                w = h;
                h = t;
            }
            int n = rgb[0].length;
            int[] pixel = new int[n];
            for (int i = 0; i < n; i++)
                pixel[i] = (rgb[0][i] & 0xff00) << 8 | (rgb[1][i] & 0xff00) | (rgb[2][i] & 0xff00) >> 8;
            return ViewerSupport.makeImage(pixel, w, h);
        }
    }

    /** The PNG's name for a raw file: name.png, name_wb.png, name_srgb.png or name_srgb8.png. */
    static String pngName(String rawPath, int which)
    {
        String base = new File(rawPath).getName().replaceFirst("(?i)\\.(arw|dng)$", "");
        return base + (which == ArwDemosaic.SRGB8 ? "_srgb8" : which == ArwDemosaic.SRGB ? "_srgb" : which == ArwDemosaic.WHITE_BALANCED ? "_wb" : "") + ".png";
    }

    /** Why a file failed, without its path again at the front (the readers' messages start with it). */
    static String reason(Throwable e, File f)
    {
        String m = e.getMessage() != null ? e.getMessage() : e.toString();
        return m.startsWith(f.getPath() + ": ") ? m.substring(f.getPath().length() + 2) : m;
    }

    /** The raw files in a folder (not its subfolders), by name. */
    static List<File> rawFiles(File folder)
    {
        List<File> files = new ArrayList<>();
        File[] all = folder.listFiles();
        if (all != null)
            for (File f : all)
                if (f.isFile() && RawFile.isRaw(f.getName()))
                    files.add(f);
        files.sort((a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        return files;
    }

    // --------------------------------------------------------- command line

    private static int commandLine(String[] args)
    {
        int which = ArwDemosaic.CAMERA;
        boolean turn = true;
        for (int i = 2; i < args.length; i++)
        {
            if (args[i].equals("--white-balance"))
                which = ArwDemosaic.WHITE_BALANCED;
            else if (args[i].equals("--srgb"))
                which = ArwDemosaic.SRGB;
            else if (args[i].equals("--srgb8"))
                which = ArwDemosaic.SRGB8;
            else if (args[i].equals("--as-stored"))
                turn = false;
            else
            {
                System.out.println("Unknown option " + args[i]);
                System.out.println("Usage: java Demosaicer [file]   (in windows)");
                System.out.println("       java Demosaicer in out [--white-balance | --srgb | --srgb8] [--as-stored]");
                return 1;
            }
        }
        File in = new File(args[0]), out = new File(args[1]);
        List<File> files;
        if (in.isDirectory())
        {
            files = rawFiles(in);
            if (files.isEmpty())
            {
                System.out.println("No ARW or DNG files in " + in);
                return 1;
            }
            if (!out.isDirectory() && !out.mkdirs())
            {
                System.out.println("Can't make the folder " + out);
                return 1;
            }
        }
        else
            files = Arrays.asList(in);
        int failed = 0;
        for (File f : files)
        {
            String png = out.isDirectory() ? new File(out, pngName(f.getPath(), which)).getPath() : out.getPath();
            try
            {
                long start = System.nanoTime();
                String done = RawFile.read(f.getPath()).convert(png, which, turn);
                System.out.printf("%s (%.1f s)%n", done, (System.nanoTime() - start) / 1e9);
            }
            catch (IOException | RuntimeException e)
            {
                System.out.println(f + ": " + reason(e, f));
                failed++;
            }
        }
        if (files.size() > 1)
            System.out.println((files.size() - failed) + " of " + files.size() + " converted");
        return failed == 0 ? 0 : 1;
    }

    // -------------------------------------------------------------- windows

    /** The first window, with nothing open yet: open a file, or convert a folder. */
    private static void launcher()
    {
        JFrame frame = new JFrame("Demosaicer");
        frame.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
        frame.addWindowListener(new java.awt.event.WindowAdapter()
        {
            @Override
            public void windowClosing(java.awt.event.WindowEvent e)
            {
                frame.dispose();
                ViewerSupport.exitIfNoWindows();
            }
        });
        JPanel panel = new JPanel();
        panel.setLayout(new BoxLayout(panel, BoxLayout.Y_AXIS));
        panel.setBorder(BorderFactory.createEmptyBorder(16, 16, 16, 16));
        panel.add(new JLabel("Raw camera files (Sony ARW, DNG) into 16-bit PNGs."));
        panel.add(new JLabel(" "));
        JPanel buttons = new JPanel();
        JButton open = new JButton("Open a Raw File...");
        JButton folder = new JButton("Convert a Folder...");
        open.addActionListener(e -> {
            if (chooseAndOpen(frame))
                frame.dispose();
        });
        folder.addActionListener(e -> {
            if (convertFolder(frame))
                frame.dispose();
        });
        buttons.add(open);
        buttons.add(folder);
        panel.add(buttons);
        for (java.awt.Component c : panel.getComponents())
            ((javax.swing.JComponent) c).setAlignmentX(java.awt.Component.LEFT_ALIGNMENT);
        frame.getContentPane().add(panel);
        frame.pack();
        frame.setLocationRelativeTo(null);
        frame.setVisible(true);
    }

    /** Asks for a raw file and opens it; returns whether one was chosen. */
    private static boolean chooseAndOpen(java.awt.Frame parent)
    {
        FileDialog fd = new FileDialog(parent, "Open a raw camera file (ARW or DNG)", FileDialog.LOAD);
        fd.setFilenameFilter((dir, name) -> RawFile.isRaw(name));
        fd.setVisible(true);
        if (fd.getFile() == null)
            return false;
        open(new File(fd.getDirectory(), fd.getFile()).getPath(), parent);
        return true;
    }

    /** Reads a raw file in the background, then shows it in a window of its own. */
    private static void open(String path, java.awt.Frame parent)
    {
        System.out.println("Reading " + path + "...");
        new Thread(() -> {
            try
            {
                long start = System.nanoTime();
                RawFile read = RawFile.read(path);
                BufferedImage preview = read.preview();
                double seconds = (System.nanoTime() - start) / 1e9;
                SwingUtilities.invokeLater(() -> new Demosaicer(read, preview, seconds));
            }
            catch (IOException | RuntimeException | OutOfMemoryError e)
            {
                SwingUtilities.invokeLater(() -> {
                    ViewerSupport.showError(parent, new File(path).getName() + ": " + reason(e, new File(path)));
                    if (parent == null || !parent.isDisplayable())
                        launcher();   // (nothing else is open: start again)
                });
            }
        }, "open").start();
    }

    private Demosaicer(RawFile raw, BufferedImage preview, double seconds)
    {
        this.raw = raw;
        view = new ViewerSupport("Demosaicer  " + raw.path, preview.getWidth(), preview.getHeight());
        JMenuBar bar = view.frame.getJMenuBar();
        JMenu file = new JMenu("File");
        JMenuItem open = new JMenuItem("Open...");
        open.setAccelerator(KeyStroke.getKeyStroke(KeyEvent.VK_O, InputEvent.CTRL_DOWN_MASK));
        open.addActionListener(e -> chooseAndOpen(view.frame));
        JMenuItem save = new JMenuItem("Save...");
        save.setAccelerator(KeyStroke.getKeyStroke(KeyEvent.VK_S, InputEvent.CTRL_DOWN_MASK));
        save.addActionListener(e -> {
            if (!busy && askOptions(view.frame, "Save a 16-bit PNG", raw, "Save..."))
                chooseFileAndSave();
        });
        JMenuItem folder = new JMenuItem("Convert Folder...");
        folder.addActionListener(e -> convertFolder(view.frame));
        file.add(open);
        file.add(save);
        file.addSeparator();
        file.add(folder);
        bar.add(file);
        bar.add(view.makeViewMenu());
        view.setImage(preview);
        view.show();
        double[] wb = raw.whiteBalance();
        String about = String.format("%s, white balance %s; read in %.1f s", raw.about(),
                wb != null ? String.format("red %.3f blue %.3f", wb[0], wb[2]) : "none", seconds);
        System.out.println(new File(raw.path).getName() + ": " + about);
        view.setStatus(about + ". File > Save... writes a PNG");
    }

    /**
     * Asks which values to write and whether to turn the image upright (for
     * one file, raw; for a folder, null). Returns false if cancelled.
     */
    private static boolean askOptions(java.awt.Frame parent, String title, RawFile raw, String go)
    {
        JDialog dialog = new JDialog(parent, title, true);
        JPanel panel = new JPanel();
        panel.setLayout(new BoxLayout(panel, BoxLayout.Y_AXIS));
        panel.setBorder(BorderFactory.createEmptyBorder(12, 12, 12, 12));
        panel.add(new JLabel("The values to write:"));
        ButtonGroup group = new ButtonGroup();
        JRadioButton[] choice = new JRadioButton[ArwDemosaic.OUTPUT_NAMES.length];
        int[] chosen = {output};
        for (int i = 0; i < choice.length; i++)
        {
            int which = i;
            choice[i] = new JRadioButton(ArwDemosaic.OUTPUT_NAMES[i], output == i);
            choice[i].addActionListener(e -> chosen[0] = which);
            group.add(choice[i]);
            panel.add(choice[i]);
        }
        if (raw != null)
        {
            // What this file has: a white balance, a colour matrix.
            if (raw.whiteBalance() == null)
            {
                choice[ArwDemosaic.WHITE_BALANCED].setEnabled(false);
                choice[ArwDemosaic.SRGB].setEnabled(false);
                choice[ArwDemosaic.SRGB8].setEnabled(false);
            }
            if (raw.srgbFromCamera() == null)
            {
                choice[ArwDemosaic.SRGB].setEnabled(false);
                choice[ArwDemosaic.SRGB8].setEnabled(false);
            }
            if (!choice[chosen[0]].isEnabled())
            {
                chosen[0] = ArwDemosaic.CAMERA;
                choice[chosen[0]].setSelected(true);
            }
        }
        panel.add(new JLabel(" "));
        JCheckBox turn = new JCheckBox("Turn upright (as the camera says it was held)", upright);
        if (raw != null && raw.orientation() == 1)
        {
            turn.setText("Turn upright (this file is already)");
            turn.setEnabled(false);
        }
        panel.add(turn);
        panel.add(new JLabel(" "));
        panel.add(new JLabel("Camera colours compress best; the PNG's colour profile shows them right"));
        panel.add(new JLabel("in colour-managed programs such as Photoshop."));
        if (raw == null)
            panel.add(new JLabel("Files without what's chosen (a white balance, a colour matrix) are skipped."));
        panel.add(new JLabel(" "));
        JPanel buttons = new JPanel();
        JButton ok = new JButton(go);
        JButton cancel = new JButton("Cancel");
        boolean[] accepted = {false};
        ok.addActionListener(e -> {
            accepted[0] = true;
            dialog.dispose();
        });
        cancel.addActionListener(e -> dialog.dispose());
        buttons.add(ok);
        buttons.add(cancel);
        panel.add(buttons);
        for (java.awt.Component c : panel.getComponents())
            ((javax.swing.JComponent) c).setAlignmentX(java.awt.Component.LEFT_ALIGNMENT);
        dialog.getContentPane().add(panel);
        dialog.getRootPane().setDefaultButton(ok);
        dialog.getRootPane().registerKeyboardAction(e -> dialog.dispose(), KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0),
                javax.swing.JComponent.WHEN_IN_FOCUSED_WINDOW);
        dialog.pack();
        dialog.setLocationRelativeTo(parent);
        dialog.setVisible(true);
        if (accepted[0])
        {
            output = chosen[0];
            if (turn.isEnabled())
                upright = turn.isSelected();
        }
        return accepted[0];
    }

    /** Asks where to write the PNG, then writes it in the background. */
    private void chooseFileAndSave()
    {
        File in = new File(raw.path);
        FileDialog fd = new FileDialog(view.frame, "Save the 16-bit PNG", FileDialog.SAVE);
        fd.setDirectory(in.getParent());
        fd.setFile(pngName(raw.path, output));
        fd.setVisible(true);
        if (fd.getFile() == null)
            return;
        String name = fd.getFile().toLowerCase(Locale.ROOT).endsWith(".png") ? fd.getFile() : fd.getFile() + ".png";
        String path = new File(fd.getDirectory(), name).getPath();
        busy = true;
        int which = output;
        boolean turn = upright;
        view.setStatus("writing " + name + "...");
        new Thread(() -> {
            try
            {
                long start = System.nanoTime();
                String done = raw.convert(path, which, turn);
                String message = String.format("Saved %s (%.1f s)", done, (System.nanoTime() - start) / 1e9);
                System.out.println(message);
                SwingUtilities.invokeLater(() -> {
                    view.setStatus(message);
                    busy = false;
                });
            }
            catch (IOException | RuntimeException | OutOfMemoryError e)
            {
                SwingUtilities.invokeLater(() -> {
                    view.setStatus("nothing saved");
                    ViewerSupport.showError(view.frame, "Couldn't save " + name + ": " + e.getMessage());
                    busy = false;
                });
            }
        }, "save").start();
    }

    // -------------------------------------------------------------- folders

    /**
     * Asks for a folder of raw files, what to write and where, then converts
     * them in a window of their own. Returns whether it started.
     */
    private static boolean convertFolder(java.awt.Frame parent)
    {
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle("The folder of raw files (ARW, DNG) to convert");
        chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        if (chooser.showOpenDialog(parent) != JFileChooser.APPROVE_OPTION)
            return false;
        File in = chooser.getSelectedFile();
        List<File> files = rawFiles(in);
        if (files.isEmpty())
        {
            ViewerSupport.showError(parent, "No ARW or DNG files in " + in);
            return false;
        }
        if (!askOptions(parent, "Convert " + files.size() + " raw files to 16-bit PNGs", null, "Destination Folder..."))
            return false;
        chooser.setDialogTitle("The folder for the PNGs");
        chooser.setCurrentDirectory(in);
        chooser.setSelectedFile(in);
        if (chooser.showDialog(parent, "Destination Folder") != JFileChooser.APPROVE_OPTION)
            return false;
        File out = chooser.getSelectedFile();
        if (out.exists() && !out.isDirectory())
        {
            ViewerSupport.showError(parent, out + " is a file, not a folder");
            return false;
        }
        if (!out.exists() && !out.mkdirs())
        {
            ViewerSupport.showError(parent, "Can't make the folder " + out);
            return false;
        }
        int which = output;
        int existing = 0;
        for (File f : files)
            if (new File(out, pngName(f.getPath(), which)).exists())
                existing++;
        if (existing > 0 && JOptionPane.showConfirmDialog(parent, existing + " of the PNGs are there already. Replace them?",
                "Convert Folder", JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION)
            return false;
        new FolderConverter(in, out, files, which, upright).start();
        return true;
    }

    /** A folder's conversion, in a window that shows how far it has got. */
    private static final class FolderConverter
    {
        private final File in, out;
        private final List<File> files;
        private final int which;
        private final boolean turn;
        private final ViewerSupport view;
        private final List<String> lines = new ArrayList<>();

        FolderConverter(File in, File out, List<File> files, int which, boolean turn)
        {
            this.in = in;
            this.out = out;
            this.files = files;
            this.which = which;
            this.turn = turn;
            view = new ViewerSupport("Demosaicer  converting " + in, 900, 420);
            view.frame.getJMenuBar().add(view.makeViewMenu());
            lines.add("From " + in);
            lines.add("To   " + out + ": " + ArwDemosaic.OUTPUT_NAMES[which].toLowerCase(Locale.ROOT)
                      + (turn ? ", upright" : ", as stored"));
            lines.add("");
            draw();
            view.show();
        }

        void start()
        {
            new Thread(this::run, "convert folder").start();
        }

        private void run()
        {
            int done = 0, failed = 0;
            long begin = System.nanoTime();
            for (int i = 0; i < files.size(); i++)
            {
                File f = files.get(i);
                int number = i + 1;
                status(String.format("converting %d of %d: %s", number, files.size(), f.getName()));
                try
                {
                    long start = System.nanoTime();
                    String png = new File(out, pngName(f.getPath(), which)).getPath();
                    String what = RawFile.read(f.getPath()).convert(png, which, turn);
                    String line = String.format("%s -> %s (%.1f s)", f.getName(), what.substring(what.lastIndexOf(File.separatorChar) + 1),
                            (System.nanoTime() - start) / 1e9);
                    System.out.println(line);
                    add(line);
                    done++;
                }
                catch (IOException | RuntimeException | OutOfMemoryError e)
                {
                    String line = f.getName() + ": not converted, " + reason(e, f);
                    System.out.println(line);
                    add(line);
                    failed++;
                }
            }
            String summary = String.format("%d of %d converted%s in %.0f s", done, files.size(),
                    failed > 0 ? " (" + failed + " not)" : "", (System.nanoTime() - begin) / 1e9);
            System.out.println(summary);
            add("");
            add(summary);
            status(summary);
        }

        private void status(String s)
        {
            SwingUtilities.invokeLater(() -> view.setStatus(s));
        }

        private void add(String line)
        {
            SwingUtilities.invokeLater(() -> {
                lines.add(line);
                draw();
            });
        }

        /** The window's picture: the lines so far (the latest that fit). */
        private void draw()
        {
            BufferedImage image = new BufferedImage(900, 420, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = image.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, 900, 420);
            g.setColor(Color.BLACK);
            g.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 13));
            int lineHeight = 17, fit = (420 - 20) / lineHeight;
            int first = lines.size() <= fit ? 0 : lines.size() - fit + 3;
            int y = 24;
            for (int i = 0; i < lines.size(); i++)
            {
                if (i >= 3 && i < first)
                    continue;   // (the first three lines say what's being done: always shown)
                g.drawString(lines.get(i), 12, y);
                y += lineHeight;
            }
            g.dispose();
            view.setImage(image);
        }
    }
}
