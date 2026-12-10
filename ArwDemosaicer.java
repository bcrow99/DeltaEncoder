import java.awt.FileDialog;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import javax.swing.BorderFactory;
import javax.swing.BoxLayout;
import javax.swing.ButtonGroup;
import javax.swing.JButton;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JMenu;
import javax.swing.JMenuBar;
import javax.swing.JMenuItem;
import javax.swing.JPanel;
import javax.swing.JRadioButton;
import javax.swing.KeyStroke;
import javax.swing.SwingUtilities;

/**
 * ArwDemosaic in a window: an ARW chosen in a file dialog (or named on the
 * command line) is read and shown in a window of its own (in sRGB, with the
 * camera's white balance); File &gt; Save... asks which output to write (the
 * camera's colours as they are, the same white-balanced, or sRGB:
 * ArwDemosaic.convert) and where, then writes the 16-bit PNG; File &gt;
 * Open... opens another ARW in another window. What it did is shown in the
 * window's title and printed.
 * <p>
 * java ArwDemosaicer [file.ARW]
 */
public class ArwDemosaicer
{
    private final ViewerSupport view;
    private final ArwReader arw;
    private final String arwPath;
    private int output = ArwDemosaic.CAMERA;
    private boolean busy;

    /**
     * Opens the ARW named, or one chosen in a file dialog.
     *
     * @param args an ARW file, or nothing
     */
    public static void main(String[] args)
    {
        ViewerSupport.applyHiDpiFontScaleIfNeeded();
        if (args.length > 0)
            open(args[0], null);
        else
            SwingUtilities.invokeLater(() -> chooseAndOpen(null));
    }

    /** Asks for an ARW and opens it (exits if none is chosen and no window is open). */
    private static void chooseAndOpen(java.awt.Frame parent)
    {
        FileDialog fd = new FileDialog(parent, "Open a Sony raw file (ARW)", FileDialog.LOAD);
        fd.setFilenameFilter((dir, name) -> name.toLowerCase().endsWith(".arw"));
        fd.setVisible(true);
        if (fd.getFile() != null)
            open(new File(fd.getDirectory(), fd.getFile()).getPath(), parent);
        else if (parent == null)
            System.exit(0);
    }

    /** Reads an ARW in the background, then shows it in a window of its own. */
    private static void open(String path, java.awt.Frame parent)
    {
        System.out.println("Reading " + path + "...");
        new Thread(() -> {
            try
            {
                long start = System.nanoTime();
                ArwReader read = ArwReader.read(path);
                BufferedImage preview = preview(read);
                double seconds = (System.nanoTime() - start) / 1e9;
                SwingUtilities.invokeLater(() -> new ArwDemosaicer(path, read, preview, seconds));
            }
            catch (IOException | RuntimeException e)
            {
                SwingUtilities.invokeLater(() -> {
                    ViewerSupport.showError(parent, new File(path).getName() + ": " + e.getMessage());
                    if (parent == null)
                        ViewerSupport.exitIfNoWindows();
                });
            }
        }, "open").start();
    }

    private ArwDemosaicer(String path, ArwReader arw, BufferedImage preview, double seconds)
    {
        this.arwPath = path;
        this.arw = arw;
        view = new ViewerSupport("ARW Demosaicer  " + path, arw.cropWidth, arw.cropHeight);
        JMenuBar bar = view.frame.getJMenuBar();
        JMenu file = new JMenu("File");
        JMenuItem open = new JMenuItem("Open...");
        open.setAccelerator(KeyStroke.getKeyStroke(KeyEvent.VK_O, InputEvent.CTRL_DOWN_MASK));
        open.addActionListener(e -> chooseAndOpen(view.frame));
        JMenuItem save = new JMenuItem("Save...");
        save.setAccelerator(KeyStroke.getKeyStroke(KeyEvent.VK_S, InputEvent.CTRL_DOWN_MASK));
        save.addActionListener(e -> chooseOutput());
        file.add(open);
        file.add(save);
        bar.add(file);
        bar.add(view.makeViewMenu());
        view.setImage(preview);
        view.show();
        String about = String.format("%s, %d x %d, white balance %s; read in %.1f s",
                arw.model, arw.cropWidth, arw.cropHeight,
                arw.whiteBalance != null ? String.format("red %.3f blue %.3f", arw.whiteBalance[0], arw.whiteBalance[2]) : "none",
                seconds);
        System.out.println(new File(path).getName() + ": " + about);
        view.setStatus(about + ". File > Save... writes a PNG");
    }

    /**
     * The preview: sRGB with the camera's white balance, cut to 8 bits (the
     * camera's own colours with the sRGB curve if there's no colour matrix
     * for the model).
     */
    private static BufferedImage preview(ArwReader arw)
    {
        double[][] matrix = ArwDemosaic.srgbFromCamera(arw.model);
        double[][] identity = {{1, 0, 0}, {0, 1, 0}, {0, 0, 1}};
        short[][] rgb = ArwDemosaic.demosaic(arw, arw.whiteBalance, matrix != null ? matrix : identity);
        int n = rgb[0].length;
        int[] pixel = new int[n];
        for (int i = 0; i < n; i++)
            pixel[i] = (rgb[0][i] & 0xff00) << 8 | (rgb[1][i] & 0xff00) | (rgb[2][i] & 0xff00) >> 8;
        return ViewerSupport.makeImage(pixel, arw.cropWidth, arw.cropHeight);
    }

    /** Asks which output to write, then where. */
    private void chooseOutput()
    {
        if (busy)
            return;
        JDialog dialog = new JDialog(view.frame, "Save a 16-bit PNG", true);
        JPanel panel = new JPanel();
        panel.setLayout(new BoxLayout(panel, BoxLayout.Y_AXIS));
        panel.setBorder(BorderFactory.createEmptyBorder(12, 12, 12, 12));
        panel.add(new JLabel("The values to write:"));
        ButtonGroup group = new ButtonGroup();
        boolean hasMatrix = ArwDemosaic.srgbFromCamera(arw.model) != null;
        JRadioButton[] choice = new JRadioButton[3];
        for (int i = 0; i < 3; i++)
        {
            int which = i;
            choice[i] = new JRadioButton(ArwDemosaic.OUTPUT_NAMES[i], output == i);
            choice[i].addActionListener(e -> output = which);
            group.add(choice[i]);
            panel.add(choice[i]);
        }
        if (arw.whiteBalance == null)
        {
            choice[ArwDemosaic.WHITE_BALANCED].setEnabled(false);
            choice[ArwDemosaic.SRGB].setEnabled(false);
        }
        if (!hasMatrix)
            choice[ArwDemosaic.SRGB].setEnabled(false);
        if (!choice[output].isEnabled())
        {
            output = ArwDemosaic.CAMERA;
            choice[output].setSelected(true);
        }
        panel.add(new JLabel(" "));
        panel.add(new JLabel("Camera colours compress best; the PNG's colour profile shows them right"));
        panel.add(new JLabel("in colour-managed programs such as Photoshop."));
        panel.add(new JLabel(" "));
        JPanel buttons = new JPanel();
        JButton save = new JButton("Save...");
        JButton cancel = new JButton("Cancel");
        save.addActionListener(e -> {
            dialog.dispose();
            chooseFileAndSave();
        });
        cancel.addActionListener(e -> dialog.dispose());
        buttons.add(save);
        buttons.add(cancel);
        panel.add(buttons);
        for (java.awt.Component c : panel.getComponents())
            ((javax.swing.JComponent) c).setAlignmentX(java.awt.Component.LEFT_ALIGNMENT);
        dialog.getContentPane().add(panel);
        dialog.getRootPane().setDefaultButton(save);
        dialog.pack();
        dialog.setLocationRelativeTo(view.frame);
        dialog.setVisible(true);
    }

    /** Asks where to write the PNG, then writes it in the background. */
    private void chooseFileAndSave()
    {
        File in = new File(arwPath);
        String base = in.getName().replaceFirst("(?i)\\.arw$", "");
        String suffix = output == ArwDemosaic.SRGB ? "_srgb" : output == ArwDemosaic.WHITE_BALANCED ? "_wb" : "";
        FileDialog fd = new FileDialog(view.frame, "Save the 16-bit PNG", FileDialog.SAVE);
        fd.setDirectory(in.getParent());
        fd.setFile(base + suffix + ".png");
        fd.setVisible(true);
        if (fd.getFile() == null)
            return;
        String name = fd.getFile().toLowerCase().endsWith(".png") ? fd.getFile() : fd.getFile() + ".png";
        String path = new File(fd.getDirectory(), name).getPath();
        busy = true;
        int which = output;
        ArwReader source = arw;
        view.setStatus("writing " + name + "...");
        new Thread(() -> {
            try
            {
                long start = System.nanoTime();
                String done = ArwDemosaic.convert(source, path, which);
                String message = String.format("Saved %s (%.1f s)", done, (System.nanoTime() - start) / 1e9);
                System.out.println(message);
                SwingUtilities.invokeLater(() -> {
                    view.setStatus(message);
                    busy = false;
                });
            }
            catch (IOException | RuntimeException e)
            {
                SwingUtilities.invokeLater(() -> {
                    view.setStatus("nothing saved");
                    ViewerSupport.showError(view.frame, "Couldn't save " + name + ": " + e.getMessage());
                    busy = false;
                });
            }
        }, "save").start();
    }
}
