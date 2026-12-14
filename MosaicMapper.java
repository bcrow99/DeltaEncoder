/**
 * A raw colour mosaic, as a camera recorded it, and what's needed to
 * demosaic it: what ArwDemosaic works on. ArwReader (Sony ARW) and
 * DngReader (DNG) read them.
 */
public interface MosaicMapper
{
    /**
     * The mosaic's width.
     *
     * @return the width, in wells
     */
    int width();

    /**
     * The mosaic's height.
     *
     * @return the height, in wells
     */
    int height();

    /**
     * The values, width * height, row by row (the well at (x, y) is
     * data[y * width + x]), from 0 to 32767.
     *
     * @return the values (not a copy)
     */
    short[] data();

    /**
     * The value a well reads in the dark.
     *
     * @return the black level
     */
    int blackLevel();

    /**
     * The value of a full well.
     *
     * @return the white level
     */
    int whiteLevel();

    /**
     * The left of the camera's crop (what JPEGs and converters show).
     *
     * @return the first column
     */
    int cropLeft();

    /**
     * The top of the camera's crop.
     *
     * @return the first row
     */
    int cropTop();

    /**
     * The width of the camera's crop.
     *
     * @return the width
     */
    int cropWidth();

    /**
     * The height of the camera's crop.
     *
     * @return the height
     */
    int cropHeight();

    /**
     * The colour of the filter over the well at (x, y).
     *
     * @param x the column
     * @param y the row
     * @return RED, GREEN or BLUE
     */
    ArwReader.CfaColor colorAt(int x, int y);
}
